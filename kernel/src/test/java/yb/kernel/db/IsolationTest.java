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

/** Der Kern der DB-Sicherheit: ein Modul sieht nur sein eigenes Schema, ohne tx sieht yb_app gar nichts. */
class IsolationTest extends PostgresTest {

    private static Db db;

    @BeforeAll
    static void setUp() throws SQLException {
        resetDb();
        Migrator.run(PG.getJdbcUrl(), secrets().migratorPassword(), List.of("testa", "testb"));
        db = Db.open("isolation", dbConfig(), secrets().appPassword(), List.of("testa", "testb"));
    }

    @AfterAll
    static void tearDown() {
        db.close();
    }

    @Test
    void moduleReadsOwnTable() {
        assertEquals("a", db.tx("testa", null, c -> single(c, "SELECT v FROM testa.t WHERE id = 1")));
    }

    @Test
    void moduleCannotReadOtherModule() {
        DbException e = assertThrows(DbException.class,
                () -> db.tx("testa", null, c -> single(c, "SELECT v FROM testb.t")));
        assertTrue(e.getMessage().contains("permission denied"), e.getMessage());
    }

    @Test
    void rawAppConnectionWithoutTxReadsNothing() throws SQLException {
        try (Connection c = app()) {
            for (String table : List.of("testa.t", "testb.t")) {
                SQLException e = assertThrows(SQLException.class, () -> single(c, "SELECT v FROM " + table));
                assertTrue(e.getMessage().contains("permission denied"), table + ": " + e.getMessage());
            }
        }
    }

    @Test
    void appCannotBecomeMigrator() throws SQLException {
        try (Connection c = app(); Statement s = c.createStatement()) {
            SQLException e = assertThrows(SQLException.class, () -> s.execute("SET ROLE yb_migrator"));
            assertTrue(e.getMessage().contains("permission denied"), e.getMessage());
        }
    }

    static String single(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
