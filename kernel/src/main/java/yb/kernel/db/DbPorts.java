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
    private static final String TYPE = "[a-z][a-z0-9_ ]*(?:\\[\\])?";
    private static final Pattern FUNCTION = Pattern.compile(
            "^(" + ID + ")\\.(" + ID + ")\\((?:" + TYPE + "(?:, " + TYPE + ")*)?\\)$");
    private static final Pattern VIEW = Pattern.compile("^(" + ID + ")\\.(" + ID + ")$");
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
                    LOG.debug("Modul {}: dbUses '{}' übersprungen, {} ist nicht aktiv", m.name(), text, e.schema());
                    continue;
                }
                if (result.ports.get(e.schema()).stream().noneMatch(p -> p.text().equals(text))) {
                    throw new ModuleException("Modul " + m.name() + ": dbUses-Eintrag '" + text
                            + "' steht nicht in den dbPorts von " + e.schema());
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
            for (List<Entry> list : ports.values()) {
                for (Entry e : list) {
                    checkSecurity(c, e);
                }
            }
            Set<Grant> desired = new LinkedHashSet<>();
            for (Map.Entry<String, List<Entry>> user : uses.entrySet()) {
                for (Entry e : user.getValue()) {
                    String object = resolve(c, e, user.getKey());
                    desired.add(new Grant(user.getKey(), e.schema(), "schema"));
                    desired.add(new Grant(user.getKey(), object, e.kind()));
                }
            }
            for (Grant g : desired) {
                grant(c, g);
            }
            reconcile(c, desired);
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    /** Kanonischer, von Postgres quotierter Name des Objekts. */
    private static String resolve(Connection c, Entry e, String user) throws SQLException {
        String sql = e.function()
                ? "SELECT p.oid::regprocedure::text FROM pg_proc p WHERE p.oid = to_regprocedure(?) AND p.prokind = 'f'"
                : "SELECT k.oid::regclass::text FROM pg_class k WHERE k.oid = to_regclass(?) AND k.relkind = 'v'";
        try (PreparedStatement p = c.prepareStatement(sql)) {
            p.setString(1, e.text());
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    throw new ModuleException("Modul " + user + ": dbUses-Eintrag '" + e.text()
                            + "' existiert in der DB nicht" + (e.function() ? " (als Funktion)" : " (als View)"));
                }
                return rs.getString(1);
            }
        }
    }

    private static void checkSecurity(Connection c, Entry e) throws SQLException {
        String what = "dbPorts-Eintrag " + e.describe();
        if (e.function()) {
            try (PreparedStatement p = c.prepareStatement("""
                    SELECT p.prosecdef,
                           coalesce(exists (SELECT 1 FROM unnest(p.proconfig) cfg WHERE cfg LIKE 'search\\_path=%'), false),
                           (p.proacl IS NULL
                            OR exists (SELECT 1 FROM aclexplode(p.proacl) a WHERE a.grantee = 0 AND a.privilege_type = 'EXECUTE'))
                    FROM pg_proc p WHERE p.oid = to_regprocedure(?) AND p.prokind = 'f'""")) {
                p.setString(1, e.text());
                try (ResultSet rs = p.executeQuery()) {
                    if (!rs.next()) {
                        throw new ModuleException("Modul " + e.module() + ": " + what + " existiert in der DB nicht (als Funktion)");
                    }
                    if (!rs.getBoolean(1)) {
                        throw new ModuleException("Modul " + e.module() + ": " + what + " ist nicht SECURITY DEFINER");
                    }
                    if (!rs.getBoolean(2)) {
                        throw new ModuleException("Modul " + e.module() + ": " + what + " hat keinen festen search_path (SET search_path)");
                    }
                    if (rs.getBoolean(3)) {
                        throw new ModuleException("Modul " + e.module() + ": " + what
                                + " ist für PUBLIC ausführbar (REVOKE EXECUTE … FROM PUBLIC fehlt)");
                    }
                }
            }
        } else {
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT k.reloptions FROM pg_class k WHERE k.oid = to_regclass(?) AND k.relkind = 'v'")) {
                p.setString(1, e.text());
                try (ResultSet rs = p.executeQuery()) {
                    if (!rs.next()) {
                        throw new ModuleException("Modul " + e.module() + ": " + what + " existiert in der DB nicht (als View)");
                    }
                    java.sql.Array opts = rs.getArray(1);
                    boolean barrier = false;
                    if (opts != null) {
                        for (Object o : (Object[]) opts.getArray()) {
                            barrier |= SECURITY_BARRIER.matcher(String.valueOf(o)).matches();
                        }
                    }
                    if (!barrier) {
                        throw new ModuleException("Modul " + e.module() + ": " + what + " hat kein security_barrier");
                    }
                }
            }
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
