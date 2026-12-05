package yb.kernel;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import yb.kernel.KernelRoutesTest.M;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;
import yb.kernel.settings.ModuleSettings;
import yb.kernel.settings.Settings;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Settings mit Audit, RLS auf beiden Tabellen und Cache. Die Module testa und testb deklarieren ihre Settings. */
class SettingsTest extends PostgresTest {

    private static Kernel kernel;
    private static ModuleSettings a;
    private static ModuleSettings b;

    @BeforeAll
    static void start() throws SQLException {
        resetDb();
        AtomicReference<ModuleContext> ctxA = new AtomicReference<>();
        AtomicReference<ModuleContext> ctxB = new AtomicReference<>();
        kernel = Kernel.start(tenant("settings", List.of("testa", "testb")), secrets(), crypto(), List.of(
                new M("testa", ctx -> {
                    ctx.setting("max_items", Integer.class, 10);
                    ctx.setting("greeting", String.class, "hallo");
                    ctx.setting("audit.me", String.class, "start");
                    ctx.setting("direct", Integer.class, 0);
                    ctx.setting("wrong", Integer.class, 7);
                    ctx.setting("coerce.a", Integer.class, 1);
                    ctx.setting("coerce.b", Integer.class, 2);
                    ctx.setting("coerce.c", String.class, "drei");
                    ctx.setting("noop", Integer.class, 0);
                    ctxA.set(ctx);
                }),
                new M("testb", ctx -> {
                    ctx.setting("secret", String.class, "-");
                    ctxB.set(ctx);
                })));
        a = ctxA.get().settings();
        b = ctxB.get().settings();
    }

    @AfterAll
    static void stop() {
        kernel.stop();
    }

    @Test
    void defaultWithoutRow() {
        assertEquals(10, (Integer) a.get("max_items"));
    }

    /** Erst gecacht, dann gesetzt: dieselbe JVM sieht den neuen Wert sofort. */
    @Test
    void setThenGetSeesNewValueImmediately() {
        assertEquals("hallo", a.get("greeting"));

        a.set("greeting", "servus", UUID.randomUUID());

        assertEquals("servus", a.get("greeting"));
    }

    @Test
    void eachSetWritesExactlyOneAuditRow() throws SQLException {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        a.set("audit.me", "eins", first);
        assertEquals(1, auditCount("testa", "audit.me"));
        assertEquals(List.of("null", "\"eins\"", first.toString()), lastAudit("testa", "audit.me"));

        a.set("audit.me", "zwei", second);
        assertEquals(2, auditCount("testa", "audit.me"));
        assertEquals(List.of("\"eins\"", "\"zwei\"", second.toString()), lastAudit("testa", "audit.me"));
    }

    @Test
    void foreignSettingsAreNeitherReadableNorWritable() throws SQLException {
        b.set("secret", "nur-b", null);

        try (Connection c = module("testa"); Statement s = c.createStatement()) {
            assertEquals(0, count(s, "SELECT count(*) FROM kernel.settings WHERE module = 'testb'"));
            assertEquals(0, s.executeUpdate("UPDATE kernel.settings SET value = '\"weg\"' WHERE module = 'testb'"));
            SQLException insert = assertThrows(SQLException.class, () -> s.executeUpdate(
                    "INSERT INTO kernel.settings (module, key, value) VALUES ('testb', 'neu', '1')"));
            assertTrue(insert.getMessage().contains("row-level security"), insert.getMessage());
            assertThrows(SQLException.class, () -> s.executeUpdate("DELETE FROM kernel.settings WHERE module = 'testa'"));
        }
        assertEquals("nur-b", b.get("secret"));
    }

    @Test
    void moduleHasNoRightsOnAudit() throws SQLException {
        try (Connection c = module("testa"); Statement s = c.createStatement()) {
            for (String sql : List.of(
                    "SELECT * FROM kernel.settings_audit",
                    "INSERT INTO kernel.settings_audit (module, key, new) VALUES ('testa', 'x', '1')",
                    "UPDATE kernel.settings_audit SET new = '1'",
                    "DELETE FROM kernel.settings_audit")) {
                SQLException e = assertThrows(SQLException.class, () -> s.execute(sql), sql);
                assertEquals("42501", e.getSQLState(), sql + ": " + e.getMessage()); // insufficient_privilege
            }
            // Auch die Trigger-Funktion ist nicht direkt aufrufbar.
            SQLException call = assertThrows(SQLException.class, () -> s.execute("SELECT kernel.settings_audit_write()"));
            assertEquals("42501", call.getSQLState(), call.getMessage());
        }
    }

    /** Der Akteur ist der User der ändernden tx, nicht der des letzten set: hier ein direktes UPDATE ohne User. */
    @Test
    void directUpdateByModuleStillWritesAudit() throws SQLException {
        a.set("direct", 1, UUID.randomUUID());
        int before = auditCount("testa", "direct");

        try (Connection c = module("testa"); Statement s = c.createStatement()) {
            assertEquals(1, s.executeUpdate("UPDATE kernel.settings SET value = '2' WHERE module = 'testa' AND key = 'direct'"));
        }

        assertEquals(before + 1, auditCount("testa", "direct"));
        assertEquals(List.of("1", "2", "null"), lastAudit("testa", "direct"));
    }

    @Test
    void moduleCannotRenameLockTruncateOrDisableTrigger() throws SQLException {
        a.set("noop", 1, null);
        try (Connection c = module("testa"); Statement s = c.createStatement()) {
            for (String sql : List.of(
                    "UPDATE kernel.settings SET key = 'anders' WHERE module = 'testa' AND key = 'noop'",
                    "UPDATE kernel.settings SET module = 'testb' WHERE module = 'testa' AND key = 'noop'",
                    "TRUNCATE kernel.settings",
                    "ALTER TABLE kernel.settings DISABLE TRIGGER settings_audit",
                    "CREATE TABLE kernel.fake (x int)",
                    "CREATE FUNCTION kernel.evil() RETURNS uuid LANGUAGE sql AS 'SELECT NULL::uuid'")) {
                SQLException e = assertThrows(SQLException.class, () -> s.execute(sql), sql);
                assertEquals("42501", e.getSQLState(), sql + ": " + e.getMessage());
            }
            c.setAutoCommit(false);
            SQLException lock = assertThrows(SQLException.class,
                    () -> s.execute("LOCK TABLE kernel.settings IN ACCESS EXCLUSIVE MODE"));
            assertEquals("42501", lock.getSQLState(), lock.getMessage());
            c.rollback();
        }
        assertEquals(1, (Integer) a.get("noop"));
    }

    @Test
    void upsertIntoForeignRowIsRejected() throws SQLException {
        b.set("secret", "bleibt", null);
        try (Connection c = module("testa"); Statement s = c.createStatement()) {
            SQLException e = assertThrows(SQLException.class, () -> s.executeUpdate("""
                    INSERT INTO kernel.settings (module, key, value) VALUES ('testb', 'secret', '"geklaut"')
                    ON CONFLICT (module, key) DO UPDATE SET value = EXCLUDED.value"""));
            assertTrue(e.getMessage().contains("row-level security"), e.getMessage());
        }
        try (Connection c = kernel(); Statement s = c.createStatement()) {
            SQLException e = assertThrows(SQLException.class, () -> s.executeUpdate(
                    "UPDATE kernel.settings SET value = '1' WHERE module = 'testb'"));
            assertEquals("42501", e.getSQLState(), "yb_kernel darf Settings nur lesen: " + e.getMessage());
        }
        assertEquals("bleibt", b.get("secret"));
    }

    @Test
    void updateWithoutNewValueWritesNoAudit() throws SQLException {
        a.set("noop", 5, null);
        int before = auditCount("testa", "noop");

        a.set("noop", 5, null);

        assertEquals(before, auditCount("testa", "noop"));
    }

    /** Jackson wandelt hier nichts um: "5" ist kein Integer, 1.5 auch nicht, 5 ist kein String. */
    @Test
    void lenientValuesInDbAreWrongTypes() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("""
                    INSERT INTO kernel.settings (module, key, value) VALUES
                    ('testa', 'coerce.a', '"5"'), ('testa', 'coerce.b', '1.5'), ('testa', 'coerce.c', '5')""");
        }
        assertEquals(1, (Integer) a.get("coerce.a"));
        assertEquals(2, (Integer) a.get("coerce.b"));
        assertEquals("drei", a.get("coerce.c"));
    }

    @Test
    void wrongTypeInDbWarnsAndUsesDefault() throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO kernel.settings (module, key, value) VALUES ('testa', 'wrong', '\"kein int\"')");
        }
        ListAppender<ILoggingEvent> log = new ListAppender<>();
        log.start();
        Logger logger = (Logger) LoggerFactory.getLogger(Settings.class);
        logger.addAppender(log);
        try {
            assertEquals(7, (Integer) a.get("wrong"));
        } finally {
            logger.detachAppender(log);
        }
        assertTrue(log.list.stream().anyMatch(e -> e.getFormattedMessage()
                .contains("Setting testa.wrong: Wert in der DB passt nicht zu Integer")), log.list.toString());
    }

    @Test
    void undeclaredNameIsAnError() {
        ModuleException get = assertThrows(ModuleException.class, () -> a.get("gibts_nicht"));
        assertTrue(get.getMessage().contains("Setting gibts_nicht ist nicht deklariert"), get.getMessage());
        // Auch nicht über den Namen eines fremden Moduls.
        assertThrows(ModuleException.class, () -> a.set("secret", "x", null));
    }

    @Test
    void wrongTypeOnSetIsAnError() {
        ModuleException e = assertThrows(ModuleException.class, () -> a.set("max_items", "zehn", null));
        assertTrue(e.getMessage().contains("Setting max_items muss ein Integer und nicht null sein"), e.getMessage());
        assertThrows(ModuleException.class, () -> a.set("max_items", null, null));
    }

    @Test
    void declarationRules() {
        Settings s = new Settings(null);
        s.declare("testx", "ok.name_1", Integer.class, 1);

        assertThrows(ModuleException.class, () -> s.declare("testx", "ok.name_1", Integer.class, 2));
        assertThrows(ModuleException.class, () -> s.declare("testx", "Bad", Integer.class, 1));
        assertThrows(ModuleException.class, () -> s.declare("testx", "x", Integer.class, 1));
        assertThrows(ModuleException.class, () -> s.declare("testx", "nodefault", Integer.class, null));
        ModuleException primitive = assertThrows(ModuleException.class, () -> s.declare("testx", "prim", int.class, 1));
        assertTrue(primitive.getMessage().contains("braucht den Wrapper-Typ"), primitive.getMessage());
        s.start();
        ModuleException late = assertThrows(ModuleException.class, () -> s.declare("testx", "late", Integer.class, 1));
        assertTrue(late.getMessage().contains("setting() nach dem Start"), late.getMessage());
    }

    private static int auditCount(String module, String key) throws SQLException {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "SELECT count(*) FROM kernel.settings_audit WHERE module = ? AND key = ?")) {
            p.setString(1, module);
            p.setString(2, key);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** old, new und by des letzten Audit-Eintrags, als Text ({@code "null"} für SQL-NULL). */
    private static List<String> lastAudit(String module, String key) throws SQLException {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement("""
                SELECT coalesce(old::text, 'null'), new::text, coalesce(by::text, 'null')
                FROM kernel.settings_audit WHERE module = ? AND key = ? ORDER BY id DESC LIMIT 1""")) {
            p.setString(1, module);
            p.setString(2, key);
            try (ResultSet rs = p.executeQuery()) {
                assertTrue(rs.next());
                return List.of(rs.getString(1), rs.getString(2), rs.getString(3));
            }
        }
    }

    private static int count(Statement s, String sql) throws SQLException {
        try (ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

}
