package yb.kernel.db;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import yb.kernel.PostgresTest;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Der Kern der DB-Sicherheit: Jedes Modul ist eine eigene Login-Rolle, keine Rolle ist Mitglied einer anderen.
 * Ein Modul sieht nur sein eigenes Schema und kann die Rolle nicht wechseln, auch nicht per SQL-Injection.
 */
class IsolationTest extends PostgresTest {

    private static Db db;

    @BeforeAll
    static void setUp() throws SQLException {
        resetDb();
        Migrator.run(PG.getJdbcUrl(), secrets(), List.of("testa", "testb"));
        db = Db.open("isolation", dbConfig(), secrets(), List.of("testa", "testb"));
    }

    @AfterAll
    static void tearDown() {
        db.close();
    }

    @Test
    void moduleReadsOwnTable() throws SQLException {
        assertEquals("a", db.tx("testa", null, c -> single(c, "SELECT v FROM testa.t WHERE id = 1")));
        try (Connection c = module("testa")) {
            assertEquals("a", single(c, "SELECT v FROM testa.t WHERE id = 1"));
        }
    }

    @Test
    void moduleCannotReadOtherModule() throws SQLException {
        DbException e = assertThrows(DbException.class,
                () -> db.tx("testa", null, c -> single(c, "SELECT v FROM testb.t")));
        assertPermissionDenied(e);
        try (Connection c = module("testa")) {
            assertPermissionDenied(assertThrows(SQLException.class, () -> single(c, "SELECT v FROM testb.t")));
        }
    }

    @Test
    void moduleCannotSwitchRoleViaSetConfig() throws SQLException {
        try (Connection c = module("testa")) {
            assertPermissionDenied(assertThrows(SQLException.class,
                    () -> single(c, "SELECT set_config('role', 'testb', true)")));
        }
    }

    @Test
    void moduleCannotSetRole() throws SQLException {
        try (Connection c = module("testa"); Statement s = c.createStatement()) {
            for (String role : List.of("testb", Db.KERNEL_USER)) {
                assertPermissionDenied(assertThrows(SQLException.class, () -> s.execute("SET ROLE " + role)));
            }
        }
    }

    /** Die Lücke des alten Modells: eine Injection in testa schaltet per set_config auf testb um. */
    @Test
    void injectedRoleSwitchFails() {
        DbException injected = assertThrows(DbException.class, () -> db.tx("testa", null, c -> single(c,
                "SELECT v FROM testa.t WHERE 1=0 UNION ALL SELECT set_config('role','testb',true)")));
        assertPermissionDenied(injected);

        DbException read = assertThrows(DbException.class,
                () -> db.tx("testa", null, c -> single(c, "SELECT v FROM testb.t")));
        assertPermissionDenied(read);
    }

    @Test
    void kernelReadsNoModuleData() throws SQLException {
        try (Connection c = kernel()) {
            for (String table : List.of("testa.t", "testb.t")) {
                assertPermissionDenied(assertThrows(SQLException.class, () -> single(c, "SELECT v FROM " + table)));
            }
        }
    }

    @Test
    void kernelCannotBecomeMigrator() throws SQLException {
        try (Connection c = kernel(); Statement s = c.createStatement()) {
            assertPermissionDenied(assertThrows(SQLException.class, () -> s.execute("SET ROLE yb_migrator")));
        }
    }

    private static void assertPermissionDenied(Exception e) {
        assertTrue(e.getMessage().contains("permission denied"), e.getMessage());
    }

    static String single(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
