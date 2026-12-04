package yb.kernel;

import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import yb.kernel.config.ConfigLoader;
import yb.kernel.config.DbSecrets;
import yb.kernel.config.TenantConfig;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Basis für alle Tests mit DB: ein Postgres-19-Container pro Test-JVM, statisch gestartet
 * (bewusst ohne die JUnit-Extension von Testcontainers). Initialisiert mit dem echten
 * deploy/db/init/00-roles.sh und denselben Env-Namen wie in Dev.
 */
public abstract class PostgresTest {

    private static final String MIGRATOR_PASSWORD = "test-migrator-pw";
    private static final String APP_PASSWORD = "test-app-pw";

    protected static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:19")
            .withDatabaseName("yb")
            .withEnv(ConfigLoader.ENV_MIGRATOR_PASSWORD, MIGRATOR_PASSWORD)
            .withEnv(ConfigLoader.ENV_APP_PASSWORD, APP_PASSWORD)
            .withCopyFileToContainer(
                    MountableFile.forHostPath("../deploy/db/init/00-roles.sh", 0755),
                    "/docker-entrypoint-initdb.d/00-roles.sh");

    static {
        PG.start();
    }

    protected static DbSecrets secrets() {
        return ConfigLoader.dbSecrets(Map.of(
                ConfigLoader.ENV_MIGRATOR_PASSWORD, MIGRATOR_PASSWORD,
                ConfigLoader.ENV_APP_PASSWORD, APP_PASSWORD));
    }

    protected static TenantConfig.Db dbConfig() {
        return new TenantConfig.Db(PG.getJdbcUrl(), 4, 1000);
    }

    /** Tenant auf zufälligem Port gegen den Test-Container. */
    protected static TenantConfig tenant(String slug, List<String> modules) {
        return new TenantConfig(slug, "Test", new TenantConfig.Http(0), dbConfig(), modules, Map.of());
    }

    protected static Connection connectAs(String user, String password) throws SQLException {
        return DriverManager.getConnection(PG.getJdbcUrl(), user, password);
    }

    protected static Connection superuser() throws SQLException {
        return connectAs(PG.getUsername(), PG.getPassword());
    }

    protected static Connection app() throws SQLException {
        return connectAs("yb_app", APP_PASSWORD);
    }

    /** Frische DB: alle Schemas außer public und alle Rollen außer den beiden Login-Rollen weg. */
    protected static void resetDb() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            for (String schema : strings(s, """
                    SELECT nspname FROM pg_namespace
                    WHERE nspname NOT LIKE 'pg\\_%' AND nspname NOT IN ('information_schema', 'public')""")) {
                s.execute("DROP SCHEMA \"" + schema + "\" CASCADE");
            }
            for (String role : strings(s, """
                    SELECT rolname FROM pg_roles
                    WHERE rolname NOT LIKE 'pg\\_%' AND rolname NOT IN ('yb_migrator', 'yb_app', current_user)""")) {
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
