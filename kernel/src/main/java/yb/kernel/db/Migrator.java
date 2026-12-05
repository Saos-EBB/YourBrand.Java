package yb.kernel.db;

import yb.kernel.config.DbSecrets;
import yb.kernel.module.Module;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Mini-Migrator: pro Modul ein Schema und eine Login-Rolle gleichen Namens (Passwort aus {@link ModulePasswords}),
 * Migrationen aus {@code db/<modul>/NNN.sql} im Classpath, lückenlos ab 001.
 * Arbeitet mit genau einer Verbindung als {@value #USER}.
 */
public final class Migrator {

    public static final String USER = "yb_migrator";

    /** Fester Schlüssel für pg_advisory_lock: bei Blue-Green migriert nur eine JVM gleichzeitig. */
    static final long LOCK_KEY = 0x5942_4D49_4752_4154L; // "YBMIGRAT"

    private static final String KERNEL = "kernel";

    private record Migration(int version, String description, String checksum, String sql) {
    }

    private Migrator() {
    }

    /** Migriert erst den Kernel, dann die Module in der gegebenen (Start-)Reihenfolge. */
    public static void run(String url, DbSecrets secrets, List<String> modules) {
        run(url, secrets, modules, Migrator.class.getClassLoader());
    }

    static void run(String url, DbSecrets secrets, List<String> modules, ClassLoader resources) {
        migrateAll(url, secrets, modules, null, resources);
    }

    /**
     * Wie {@link #run}, danach der Port-Schritt ({@link DbPorts}): {@code dbPorts} prüfen, {@code dbUses} vergeben
     * und abgleichen. Reihenfolge der Liste = Startreihenfolge. Verstöße sind {@code ModuleException}.
     */
    public static void runModules(String url, DbSecrets secrets, List<Module> modules) {
        runModules(url, secrets, modules, Migrator.class.getClassLoader());
    }

    static void runModules(String url, DbSecrets secrets, List<Module> modules, ClassLoader resources) {
        DbPorts ports = DbPorts.parse(modules); // vor der DB: Formatfehler und Deklarationen
        migrateAll(url, secrets, modules.stream().map(Module::name).toList(), ports, resources);
    }

    private static void migrateAll(String url, DbSecrets secrets, List<String> modules, DbPorts ports,
                                   ClassLoader resources) {
        try (Connection c = DriverManager.getConnection(url, USER, secrets.migratorPassword())) {
            execute(c, "select pg_advisory_lock(" + LOCK_KEY + ")");
            try {
                bootstrap(c);
                migrate(c, KERNEL, resources);
                for (String module : modules) {
                    setUpModule(c, module, secrets.moduleSecret());
                    migrate(c, module, resources);
                }
                if (ports != null) {
                    ports.apply(c);
                }
            } finally {
                execute(c, "select pg_advisory_unlock(" + LOCK_KEY + ")");
            }
        } catch (SQLException e) {
            throw new DbException("Migration abgebrochen: " + e.getMessage(), e);
        }
    }

    private static void bootstrap(Connection c) throws SQLException {
        execute(c, "CREATE SCHEMA IF NOT EXISTS kernel");
        execute(c, """
                CREATE TABLE IF NOT EXISTS kernel.migrations (
                    module      text        NOT NULL,
                    version     int         NOT NULL,
                    checksum    text        NOT NULL,
                    description text        NOT NULL,
                    applied_at  timestamptz NOT NULL DEFAULT now(),
                    PRIMARY KEY (module, version)
                )""");
    }

    /**
     * Login-Rolle und Schema des Moduls. Das Passwort wird bei jedem Start gesetzt (Rotation = Secret tauschen
     * und neu starten). Die Rolle wird nirgends Mitglied, und keine Rolle wird Mitglied von ihr.
     */
    private static void setUpModule(Connection c, String module, String moduleSecret) throws SQLException {
        String m = Ident.quote(module);
        if (!roleExists(c, module)) {
            execute(c, "CREATE ROLE " + m + " LOGIN NOINHERIT");
        } else {
            refuseForeignRole(c, module);
        }
        String password = ModulePasswords.of(moduleSecret, module);
        if (!ModulePasswords.FORMAT.matcher(password).matches()) {
            throw new DbException("Passwort für Modul '" + module + "' hat ein unerwartetes Format");
        }
        // ALTER ROLE kennt keine Bind-Parameter; das Literal ist geprüftes Hex.
        execute(c, "ALTER ROLE " + m + " WITH LOGIN PASSWORD '" + password + "'");
        execute(c, "GRANT CONNECT ON DATABASE " + Ident.quote(currentDatabase(c)) + " TO " + m);
        execute(c, "CREATE SCHEMA IF NOT EXISTS " + m);
        execute(c, "GRANT USAGE ON SCHEMA " + m + " TO " + m);
        execute(c, "GRANT USAGE ON SCHEMA kernel TO " + m);
        // Genau das, was SchedulerClient.scheduleIfNotExists absetzt. RLS lässt nur das eigene Präfix zu (kernel/002.sql).
        execute(c, "GRANT SELECT, INSERT ON kernel.scheduled_tasks TO " + m);
        // Settings: nur eigene Zeilen (RLS, kernel/003.sql). UPDATE nur auf den Wert, nicht auf module/key.
        // Kein DELETE, und auf settings_audit gar nichts.
        execute(c, "GRANT SELECT, INSERT, UPDATE (value, updated_at, updated_by) ON kernel.settings TO " + m);
    }

    private static void migrate(Connection c, String module, ClassLoader resources) throws SQLException {
        List<Migration> files = load(module, resources);
        Map<Integer, String> applied = applied(c, module);

        for (Map.Entry<Integer, String> entry : applied.entrySet()) {
            int version = entry.getKey();
            if (version > files.size()) {
                throw new DbException("Migration " + module + "/" + version
                        + " ist in der DB eingetragen, aber " + path(module, version) + " fehlt");
            }
            if (!files.get(version - 1).checksum().equals(entry.getValue())) {
                throw new DbException("Migration " + module + "/" + version
                        + " wurde nach dem Anwenden geändert (Checksumme weicht ab)");
            }
        }
        for (Migration migration : files) {
            if (!applied.containsKey(migration.version())) {
                apply(c, module, migration);
            }
        }
    }

    /** Jede Datei in einer eigenen Transaktion, search_path nur auf das Modul-Schema. */
    private static void apply(Connection c, String module, Migration m) throws SQLException {
        c.setAutoCommit(false);
        try (Statement s = c.createStatement();
             PreparedStatement log = c.prepareStatement(
                     "INSERT INTO kernel.migrations (module, version, checksum, description) VALUES (?, ?, ?, ?)")) {
            s.execute("SET LOCAL search_path = " + Ident.quote(module));
            s.execute(m.sql());
            log.setString(1, module);
            log.setInt(2, m.version());
            log.setString(3, m.checksum());
            log.setString(4, m.description());
            log.executeUpdate();
            c.commit();
        } catch (SQLException e) {
            c.rollback();
            throw new DbException("Migration " + module + "/" + m.version() + " fehlgeschlagen: " + e.getMessage(), e);
        } finally {
            c.setAutoCommit(true);
        }
    }

    /** Lädt 001.sql, 002.sql, … bis eine Nummer fehlt. So muss kein Ordner im JAR aufgelistet werden. */
    private static List<Migration> load(String module, ClassLoader resources) {
        List<Migration> result = new ArrayList<>();
        for (int version = 1; ; version++) {
            String path = path(module, version);
            try (InputStream in = resources.getResourceAsStream(path)) {
                if (in == null) {
                    return result;
                }
                byte[] bytes = in.readAllBytes();
                String sql = new String(bytes, StandardCharsets.UTF_8);
                String firstLine = sql.lines().findFirst().orElse("");
                if (!firstLine.startsWith("--")) {
                    throw new DbException(path + ": erste Zeile muss ein Kommentar mit der Beschreibung sein");
                }
                result.add(new Migration(version, firstLine.substring(2).trim(), sha256(bytes), sql));
            } catch (IOException e) {
                throw new DbException(path + " ist nicht lesbar", e);
            }
        }
    }

    private static Map<Integer, String> applied(Connection c, String module) throws SQLException {
        Map<Integer, String> result = new TreeMap<>();
        try (PreparedStatement p = c.prepareStatement(
                "SELECT version, checksum FROM kernel.migrations WHERE module = ?")) {
            p.setString(1, module);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    result.put(rs.getInt(1), rs.getString(2));
                }
            }
        }
        return result;
    }

    /** Defense in depth: eine vorhandene Rolle gleichen Namens darf nie privilegiert oder eine Kernel-Rolle sein. */
    private static void refuseForeignRole(Connection c, String module) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT rolsuper OR rolcreaterole OR rolbypassrls OR rolname IN ('yb_migrator', 'yb_kernel') "
                        + "FROM pg_roles WHERE rolname = ?")) {
            p.setString(1, module);
            try (ResultSet rs = p.executeQuery()) {
                if (rs.next() && rs.getBoolean(1)) {
                    throw new DbException("Modul '" + module + "': die Rolle existiert schon und ist privilegiert "
                            + "(Superuser, CREATEROLE, BYPASSRLS) oder eine Kernel-Rolle");
                }
            }
        }
    }

    private static boolean roleExists(Connection c, String role) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT 1 FROM pg_roles WHERE rolname = ?")) {
            p.setString(1, role);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static String currentDatabase(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT current_database()")) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String path(String module, int version) {
        return "db/" + module + "/" + "%03d".formatted(version) + ".sql";
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 fehlt in der JVM", e);
        }
    }
}
