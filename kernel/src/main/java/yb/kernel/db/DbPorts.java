package yb.kernel.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleException;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DB-Ports: Module bieten Funktionen und Views an ({@link Module#dbPorts()}) und benutzen die anderer
 * ({@link Module#dbUses()}). Der Kernel prüft die Deklarationen, vergibt die Rechte und gleicht sie in
 * {@code kernel.port_grants} ab. Läuft im Migrator, auf dessen Verbindung und unter dessen Advisory Lock.
 */
final class DbPorts {

    private static final Logger LOG = LoggerFactory.getLogger(DbPorts.class);

    private static final String ID = "[a-z][a-z0-9_]*";
    private static final String TYPE = "(?:" + ID + "\\.)?[a-z][a-z0-9_ ]*(?:\\[\\])?";
    private static final Pattern FUNCTION = Pattern.compile(
            "^(" + ID + ")\\.(" + ID + ")\\((?:" + TYPE + "(?:, " + TYPE + ")*)?\\)$");
    private static final Pattern VIEW = Pattern.compile("^(" + ID + ")\\.(" + ID + ")$");
    private static final Pattern DYNAMIC_SQL = Pattern.compile("(?i)\\bexecute\\b");
    /** Eingebaute, für PUBLIC ausführbare Funktionen, die SQL-Text ausführen. Lint, keine Sicherheitsgrenze. */
    private static final Pattern SQL_RUNNERS = Pattern.compile(
            "(?i)\\b(query_to_xml\\w*|cursor_to_xml\\w*|table_to_xml\\w*|schema_to_xml\\w*|database_to_xml\\w*"
                    + "|ts_stat|ts_rewrite|dblink\\w*)\\b");
    private static final Pattern SECURITY_BARRIER = Pattern.compile("^security_barrier=(true|on|1|yes)$");

    private record Entry(String module, String text, String schema, boolean function) {
        String kind() {
            return function ? "function" : "view";
        }

        String describe() {
            return "'" + text + "'";
        }
    }

    private record Grant(String grantee, String object, String kind) {
    }

    private final Map<String, Module> byName = new LinkedHashMap<>();
    private final Map<String, List<Entry>> ports = new LinkedHashMap<>();
    private final Map<String, List<Entry>> uses = new LinkedHashMap<>();

    private DbPorts() {
    }

    /** Prüft Format und Zuordnung aller Deklarationen, ohne die DB. */
    static DbPorts parse(List<Module> modules) {
        DbPorts result = new DbPorts();
        for (Module m : modules) {
            result.byName.put(m.name(), m);
        }
        for (Module m : modules) {
            List<Entry> own = new ArrayList<>();
            for (String text : sorted(m.dbPorts())) {
                Entry e = entry(m.name(), "dbPorts", text);
                if (!e.schema().equals(m.name())) {
                    throw new ModuleException("Modul " + m.name() + ": dbPorts-Eintrag '" + text
                            + "' liegt nicht im eigenen Schema " + m.name());
                }
                own.add(e);
            }
            result.ports.put(m.name(), own);
        }
        for (Module m : modules) {
            List<Entry> used = new ArrayList<>();
            for (String text : sorted(m.dbUses())) {
                Entry e = entry(m.name(), "dbUses", text);
                Module provider = result.byName.get(e.schema());
                boolean declared = m.requires().contains(e.schema()) || m.uses().contains(e.schema());
                if (!declared) {
                    throw new ModuleException("Modul " + m.name() + ": dbUses-Eintrag '" + text + "': "
                            + e.schema() + " steht nicht in requires() oder uses()");
                }
                if (provider == null) {
                    LOG.info("Modul {}: dbUses '{}' übersprungen, {} ist nicht aktiv", m.name(), text, e.schema());
                    continue;
                }
                used.add(e);
            }
            result.uses.put(m.name(), used);
        }
        return result;
    }

    private static Set<String> sorted(Set<String> in) {
        return in == null ? Set.of() : new TreeSet<>(in);
    }

    private static Entry entry(String module, String field, String text) {
        if (text != null) {
            Matcher f = FUNCTION.matcher(text);
            if (f.matches()) {
                return new Entry(module, text, f.group(1), true);
            }
            Matcher v = VIEW.matcher(text);
            if (v.matches()) {
                return new Entry(module, text, v.group(1), false);
            }
        }
        throw new ModuleException("Modul " + module + ": " + field + "-Eintrag '" + text
                + "' hat kein gültiges Format (schema.name(argtyp, …) oder schema.name)");
    }

    /** Prüfen, vergeben, abgleichen, in einer Transaktion. */
    void apply(Connection c) throws SQLException {
        c.setAutoCommit(false);
        try {
            Map<String, Set<String>> offered = new LinkedHashMap<>();
            for (Map.Entry<String, List<Entry>> own : ports.entrySet()) {
                Set<String> names = new LinkedHashSet<>();
                for (Entry e : own.getValue()) {
                    String canonical = canonical(c, e, "dbPorts");
                    checkSecurity(c, e, canonical);
                    names.add(canonical);
                }
                offered.put(own.getKey(), names);
            }
            Set<Grant> desired = new LinkedHashSet<>();
            for (Map.Entry<String, List<Entry>> user : uses.entrySet()) {
                for (Entry e : user.getValue()) {
                    String object = canonical(c, e, "dbUses");
                    if (!offered.get(e.schema()).contains(object)) {
                        throw new ModuleException("Modul " + user.getKey() + ": dbUses-Eintrag '" + e.text()
                                + "' steht nicht in den dbPorts von " + e.schema());
                    }
                    desired.add(new Grant(user.getKey(), e.schema(), "schema"));
                    desired.add(new Grant(user.getKey(), object, e.kind()));
                }
            }
            // Jede Funktion im Schema, auf das USAGE vergeben wird, muss geschützt sein, auch wenn sie nicht deklariert ist.
            Set<String> granted = new TreeSet<>();
            desired.stream().filter(g -> g.kind().equals("schema")).forEach(g -> granted.add(g.object()));
            for (String schema : granted) {
                checkUndeclared(c, schema, offered.get(schema));
            }
            for (Grant g : desired) {
                grant(c, g);
            }
            reconcile(c, desired);
            c.commit();
        } catch (SQLException | RuntimeException e) {
            try {
                c.rollback();
            } catch (SQLException r) {
                e.addSuppressed(r);
            }
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    /**
     * SECURITY-DEFINER-Funktionen im Provider-Schema dürfen nie für PUBLIC ausführbar sein. Eine undeklarierte darf
     * außerdem an niemanden außer den Owner und die eigene Modulrolle (gleicher Name wie das Schema) vergeben sein (die Migration des Anbieters vergibt keine Ports).
     */
    private static void checkUndeclared(Connection c, String schema, Set<String> declared) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("""
                SELECT p.oid::regprocedure::text,
                       (p.proacl IS NULL
                        OR exists (SELECT 1 FROM aclexplode(p.proacl) a WHERE a.grantee = 0 AND a.privilege_type = 'EXECUTE')),
                       exists (SELECT 1 FROM aclexplode(p.proacl) a
                               WHERE a.grantee <> p.proowner AND a.grantee <> coalesce(to_regrole(?), 0::oid))
                FROM pg_proc p
                WHERE p.pronamespace = to_regnamespace(?) AND p.prosecdef
                ORDER BY 1""")) {
            p.setString(1, schema);
            p.setString(2, schema);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (rs.getBoolean(2)) {
                        throw new ModuleException("Modul " + schema + ": SECURITY-DEFINER-Funktion '" + name
                                + "' ist für PUBLIC ausführbar, obwohl das Schema für andere Module freigegeben wird");
                    }
                    if (rs.getBoolean(3) && !declared.contains(name)) {
                        throw new ModuleException("Modul " + schema + ": undeklarierte SECURITY-DEFINER-Funktion '" + name
                                + "' ist an eine fremde Rolle vergeben (Ports vergibt nur der Kernel)");
                    }
                }
            }
        }
    }

    /** Kanonischer, von Postgres quotierter Name des Objekts. Fehlt es oder ist der Eintrag unauflösbar: ModuleException. */
    private static String canonical(Connection c, Entry e, String field) throws SQLException {
        String sql = e.function()
                ? "SELECT p.oid::regprocedure::text FROM pg_proc p WHERE p.oid = to_regprocedure(?) AND p.prokind = 'f'"
                : "SELECT k.oid::regclass::text FROM pg_class k WHERE k.oid = to_regclass(?) AND k.relkind = 'v'";
        try (PreparedStatement p = c.prepareStatement(sql)) {
            p.setString(1, e.text());
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    throw new ModuleException("Modul " + e.module() + ": " + field + "-Eintrag '" + e.text()
                            + "' existiert in der DB nicht" + (e.function() ? " (als Funktion)" : " (als View)"));
                }
                return rs.getString(1);
            }
        } catch (SQLException ex) {
            if (ex.getSQLState() != null && ex.getSQLState().startsWith("42")) {
                throw new ModuleException("Modul " + e.module() + ": " + field + "-Eintrag '" + e.text()
                        + "' ist in der DB nicht auflösbar (" + ex.getSQLState() + ")", ex);
            }
            throw ex;
        }
    }

    private static void checkSecurity(Connection c, Entry e, String canonical) throws SQLException {
        String prefix = "Modul " + e.module() + ": dbPorts-Eintrag " + e.describe();
        if (e.function()) {
            try (PreparedStatement p = c.prepareStatement("""
                    SELECT pg_get_userbyid(p.proowner), l.lanname, p.prosrc, p.prosecdef, pg_get_functiondef(p.oid),
                           (SELECT cfg FROM unnest(p.proconfig) cfg WHERE cfg LIKE 'search\\_path=%'),
                           (p.proacl IS NULL
                            OR exists (SELECT 1 FROM aclexplode(p.proacl) a WHERE a.grantee = 0 AND a.privilege_type = 'EXECUTE'))
                    FROM pg_proc p JOIN pg_language l ON l.oid = p.prolang
                    WHERE p.oid = to_regprocedure(?)""")) {
                p.setString(1, canonical);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    if (!Migrator.USER.equals(rs.getString(1))) {
                        throw new ModuleException(prefix + " gehört " + rs.getString(1) + ", nicht " + Migrator.USER);
                    }
                    String lang = rs.getString(2);
                    if (!lang.equals("sql") && !lang.equals("plpgsql")) {
                        throw new ModuleException(prefix + " ist in Sprache " + lang + ", erlaubt sind sql und plpgsql");
                    }
                    if (lang.equals("plpgsql") && DYNAMIC_SQL.matcher(rs.getString(3)).find()) {
                        throw new ModuleException(prefix + " enthält EXECUTE (dynamisches SQL ist in Ports verboten)");
                    }
                    String body = rs.getString(3) + "\n" + rs.getString(5);
                    Matcher runner = SQL_RUNNERS.matcher(body);
                    if (runner.find()) {
                        throw new ModuleException(prefix + " ruft " + runner.group() + " auf (führt SQL-Text aus, in Ports verboten)");
                    }
                    if (!rs.getBoolean(4)) {
                        throw new ModuleException(prefix + " ist nicht SECURITY DEFINER");
                    }
                    checkSearchPath(prefix, rs.getString(6), e.schema());
                    if (rs.getBoolean(7)) {
                        throw new ModuleException(prefix + " ist für PUBLIC ausführbar (REVOKE EXECUTE … FROM PUBLIC fehlt)");
                    }
                }
            }
        } else {
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT pg_get_userbyid(k.relowner), k.reloptions FROM pg_class k WHERE k.oid = to_regclass(?)")) {
                p.setString(1, canonical);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    if (!Migrator.USER.equals(rs.getString(1))) {
                        throw new ModuleException(prefix + " gehört " + rs.getString(1) + ", nicht " + Migrator.USER);
                    }
                    java.sql.Array opts = rs.getArray(2);
                    boolean barrier = false;
                    if (opts != null) {
                        for (Object o : (Object[]) opts.getArray()) {
                            barrier |= SECURITY_BARRIER.matcher(String.valueOf(o)).matches();
                        }
                    }
                    if (!barrier) {
                        throw new ModuleException(prefix + " hat kein security_barrier");
                    }
                }
            }
        }
    }

    /** pg_catalog zuerst, pg_temp zuletzt, dazwischen nur das eigene Schema und ext. */
    private static void checkSearchPath(String prefix, String config, String own) {
        if (config == null) {
            throw new ModuleException(prefix + " hat keinen festen search_path (SET search_path)");
        }
        String value = config.substring("search_path=".length());
        List<String> parts = new ArrayList<>();
        for (String raw : value.split(",", -1)) {
            String part = raw.trim();
            if (part.length() >= 2 && part.startsWith("\"") && part.endsWith("\"")) {
                part = part.substring(1, part.length() - 1);
            }
            parts.add(part);
        }
        boolean ok = parts.size() >= 2 && parts.getFirst().equals("pg_catalog") && parts.getLast().equals("pg_temp");
        for (int i = 1; ok && i < parts.size() - 1; i++) {
            ok = parts.get(i).equals(own) || parts.get(i).equals("ext");
        }
        if (!ok) {
            throw new ModuleException(prefix + " hat einen unzulässigen search_path '" + value
                    + "' (erlaubt: pg_catalog, <eigenes Schema>, ext, pg_temp in dieser Reihenfolge)");
        }
    }

    private static void grant(Connection c, Grant g) throws SQLException {
        String role = Ident.quote(g.grantee());
        String sql = switch (g.kind()) {
            case "schema" -> "GRANT USAGE ON SCHEMA " + Ident.quote(g.object()) + " TO " + role;
            case "function" -> "GRANT EXECUTE ON FUNCTION " + g.object() + " TO " + role;
            default -> "GRANT SELECT ON " + g.object() + " TO " + role;
        };
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
        try (PreparedStatement p = c.prepareStatement(
                "INSERT INTO kernel.port_grants (grantee, object, kind) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")) {
            p.setString(1, g.grantee());
            p.setString(2, g.object());
            p.setString(3, g.kind());
            p.executeUpdate();
        }
    }

    /** Widerruft genau die in port_grants eingetragenen Rechte, die nicht mehr deklariert sind. */
    private static void reconcile(Connection c, Set<Grant> desired) throws SQLException {
        List<Grant> recorded = new ArrayList<>();
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT grantee, object, kind FROM kernel.port_grants ORDER BY grantee, kind, object")) {
            while (rs.next()) {
                recorded.add(new Grant(rs.getString(1), rs.getString(2), rs.getString(3)));
            }
        }
        for (Grant g : recorded) {
            if (desired.contains(g)) {
                continue;
            }
            if (exists(c, "SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = ?)", g.grantee())) {
                revoke(c, g);
            }
            try (PreparedStatement p = c.prepareStatement(
                    "DELETE FROM kernel.port_grants WHERE grantee = ? AND object = ? AND kind = ?")) {
                p.setString(1, g.grantee());
                p.setString(2, g.object());
                p.setString(3, g.kind());
                p.executeUpdate();
            }
        }
    }

    private static void revoke(Connection c, Grant g) throws SQLException {
        String role = Ident.quote(g.grantee());
        String sql;
        switch (g.kind()) {
            case "schema" -> {
                // Nie das eigene Schema und nie kernel.
                if (g.object().equals(g.grantee()) || g.object().equals("kernel")
                        || !exists(c, "SELECT to_regnamespace(?) IS NOT NULL", g.object())) {
                    return;
                }
                sql = "REVOKE USAGE ON SCHEMA " + Ident.quote(g.object()) + " FROM " + role;
            }
            case "function" -> {
                String object = canonical(c, "SELECT to_regprocedure(?)::text", g.object());
                if (object == null) {
                    return; // Funktion weg, Recht mit ihr
                }
                sql = "REVOKE EXECUTE ON FUNCTION " + object + " FROM " + role;
            }
            default -> {
                String object = canonical(c, "SELECT to_regclass(?)::text", g.object());
                if (object == null) {
                    return;
                }
                sql = "REVOKE SELECT ON " + object + " FROM " + role;
            }
        }
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
        LOG.info("DB-Port-Recht widerrufen: {} {} von {}", g.kind(), g.object(), g.grantee());
    }

    private static boolean exists(Connection c, String sql, String arg) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            p.setString(1, arg);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private static String canonical(Connection c, String sql, String arg) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            p.setString(1, arg);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }
}
