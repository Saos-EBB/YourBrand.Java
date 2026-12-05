package yb.kernel;

import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import yb.kernel.config.ConfigLoader;
import yb.kernel.config.DbSecrets;
import yb.kernel.config.TenantConfig;
import yb.kernel.crypto.Crypto;
import yb.kernel.db.Db;
import yb.kernel.db.ModulePasswords;
import yb.kernel.texts.Texts;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Basis für alle Tests mit DB: ein Postgres-19-Container pro Test-JVM, statisch gestartet
 * (bewusst ohne die JUnit-Extension von Testcontainers). Initialisiert mit dem echten
 * deploy/db/init/00-roles.sh und denselben Env-Namen wie in Dev.
 */
public abstract class PostgresTest {

    private static final String MIGRATOR_PASSWORD = "test-migrator-pw";
    private static final String KERNEL_PASSWORD = "test-kernel-pw";
    private static final String MODULE_SECRET = "test-module-secret-mindestens-32-zeichen";

    /** Der einzige erlaubte Origin der Test-Mandanten. */
    protected static final String ORIGIN = "https://app.yb.example";
    /** Die Dev-Werte aus tenants/dev/tenant.json. */
    protected static final TenantConfig.Ws WS = new TenantConfig.Ws(1000, 5, 16384, 20, 60);
    protected static final TenantConfig.Texts TEXTS = new TenantConfig.Texts("de", List.of("de", "en"));

    protected static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:19")
            .withDatabaseName("yb")
            .withEnv(ConfigLoader.ENV_MIGRATOR_PASSWORD, MIGRATOR_PASSWORD)
            .withEnv(ConfigLoader.ENV_KERNEL_PASSWORD, KERNEL_PASSWORD)
            .withCopyFileToContainer(
                    MountableFile.forHostPath("../deploy/db/init/00-roles.sh", 0755),
                    "/docker-entrypoint-initdb.d/00-roles.sh");

    static {
        PG.start();
    }

    protected static DbSecrets secrets() {
        return ConfigLoader.dbSecrets(Map.of(
                ConfigLoader.ENV_MIGRATOR_PASSWORD, MIGRATOR_PASSWORD,
                ConfigLoader.ENV_KERNEL_PASSWORD, KERNEL_PASSWORD,
                ConfigLoader.ENV_MODULE_SECRET, MODULE_SECRET));
    }

    protected static TenantConfig.Db dbConfig() {
        return new TenantConfig.Db(PG.getJdbcUrl(), 2, 1000);
    }

    /** Tenant auf zufälligem Port gegen den Test-Container. */
    protected static TenantConfig tenant(String slug, List<String> modules) {
        return tenant(slug, modules, new TenantConfig.Limits(200, 50, 5));
    }

    protected static TenantConfig tenant(String slug, List<String> modules, TenantConfig.Limits limits) {
        return new TenantConfig(slug, "Test", new TenantConfig.Http(0, 1024 * 1024, limits, List.of(ORIGIN)),
                dbConfig(), new TenantConfig.Jobs(2), WS, TEXTS, modules, Map.of());
    }

    /** Fester Test-Key-Satz: Key 1 aktiv, Such-Key getrennt. Nur für Tests. */
    protected static Crypto crypto() {
        return Crypto.fromEnv(Map.of(
                Crypto.ENV_KEYS, "1:" + Base64.getEncoder().encodeToString(new byte[32]),
                Crypto.ENV_ACTIVE, "1",
                Crypto.ENV_SEARCH_KEY, Base64.getEncoder().encodeToString("s".repeat(32).getBytes())));
    }

    /** Der title eines Fehlers: Kernel-Text in der Standardsprache de, ohne Text der Code selbst. */
    protected static String title(String code) {
        return KERNEL_TEXTS.get("de", code);
    }

    private static final Texts KERNEL_TEXTS = Texts.load(Map.of(), TEXTS, null);

    protected static Connection connectAs(String user, String password) throws SQLException {
        return DriverManager.getConnection(PG.getJdbcUrl(), user, password);
    }

    protected static Connection superuser() throws SQLException {
        return connectAs(PG.getUsername(), PG.getPassword());
    }

    protected static Connection kernel() throws SQLException {
        return connectAs(Db.KERNEL_USER, KERNEL_PASSWORD);
    }

    /** Angemeldet als Login-Rolle des Moduls, mit dem Passwort, das der Migrator gesetzt hat. */
    protected static Connection module(String name) throws SQLException {
        return connectAs(name, ModulePasswords.of(MODULE_SECRET, name));
    }

    /** Frische DB: alle Schemas außer public und alle Rollen außer den beiden festen Login-Rollen weg. */
    protected static void resetDb() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            for (String schema : strings(s, """
                    SELECT nspname FROM pg_namespace
                    WHERE nspname NOT LIKE 'pg\\_%' AND nspname NOT IN ('information_schema', 'public', 'ext')""")) {
                s.execute("DROP SCHEMA \"" + schema + "\" CASCADE");
            }
            for (String role : strings(s, """
                    SELECT rolname FROM pg_roles
                    WHERE rolname NOT LIKE 'pg\\_%' AND rolname NOT IN ('yb_migrator', 'yb_kernel', current_user)""")) {
                s.execute("DROP OWNED BY \"" + role + "\"");
                s.execute("DROP ROLE \"" + role + "\"");
            }
        }
    }

    private static List<String> strings(Statement s, String sql) throws SQLException {
        List<String> result = new ArrayList<>();
        try (ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                result.add(rs.getString(1));
            }
        }
        return result;
    }
}
