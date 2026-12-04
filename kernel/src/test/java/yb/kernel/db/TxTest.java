package yb.kernel.db;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import yb.kernel.PostgresTest;

import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static yb.kernel.db.IsolationTest.single;

class TxTest extends PostgresTest {

    private static Db db;

    @BeforeAll
    static void setUp() throws SQLException {
        resetDb();
        Migrator.run(PG.getJdbcUrl(), secrets().migratorPassword(), List.of("testa", "testb"));
        db = Db.open("tx", dbConfig(), secrets().appPassword(), List.of("testa", "testb"));
    }

    @AfterAll
    static void tearDown() {
        db.close();
    }

    @Test
    void currentUserIdIsTheGivenUser() {
        UUID user = UUID.randomUUID();

        assertEquals(user.toString(), db.tx("testa", user, c -> single(c, "SELECT kernel.current_user_id()")));
        assertNull(db.tx("testa", null, c -> single(c, "SELECT kernel.current_user_id()")));
    }

    @Test
    void exceptionRollsBack() {
        assertThrows(IllegalStateException.class, () -> db.tx("testa", null, c -> {
            try (Statement s = c.createStatement()) {
                s.execute("INSERT INTO testa.t VALUES (99, 'weg')");
            }
            throw new IllegalStateException("abbrechen");
        }));

        assertEquals("0", db.tx("testa", null, c -> single(c, "SELECT count(*) FROM testa.t WHERE id = 99")));
    }

    @Test
    void txInTxFails() {
        DbException e = assertThrows(DbException.class,
                () -> db.tx("testa", null, c -> db.tx("testb", null, c2 -> "nie")));
        assertTrue(e.getMessage().contains("tx in tx"), e.getMessage());
    }

    @Test
    void statementTimeoutApplies() {
        DbException e = assertThrows(DbException.class,
                () -> db.tx("testa", null, c -> single(c, "SELECT pg_sleep(2)")));
        assertTrue(e.getMessage().contains("statement timeout"), e.getMessage());
    }

    @Test
    void moduleDbRunsUnderModuleRole() {
        ModuleDb testa = new ModuleDb(db, "testa");

        assertEquals("testa", testa.tx(null, c -> single(c, "SELECT current_user")));
        assertEquals("yb_app", testa.tx(null, c -> single(c, "SELECT session_user")));
    }
}
