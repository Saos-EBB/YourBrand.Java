package yb.kernel;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import yb.kernel.db.DbException;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static yb.kernel.JobsTest.FAST;
import static yb.kernel.JobsTest.await;
import static yb.kernel.JobsTest.currentUser;

/** emit synchron in der tx des Auslösers, later als Job mit Fan-out: jeder Abonnent in eigener tx unter eigener Rolle. */
class EventsTest extends PostgresTest {

    /** {@code failIn}: Modul, dessen Abonnent beim ersten Aufruf wirft (oder null). */
    record Hello(String id, String failIn) {
    }

    /** Nie registriert. Würde der Kernel ihn aus dem Payload bauen, ginge das Flag an. */
    record Unregistered(String x) {
        Unregistered {
            UNREGISTERED_BUILT.set(true);
        }
    }

    /** testa schreibt {@code key} in testa.t, testb wirft bei {@code fail}. */
    record Write(int key, boolean fail) {
    }

    record Stamped(String id, Instant at) {
    }

    /** Hat keine Abonnenten. */
    record Nobody(String x) {
    }

    static final AtomicBoolean UNREGISTERED_BUILT = new AtomicBoolean();
    static final AtomicBoolean NULL_SEEN = new AtomicBoolean();
    static final Map<String, Instant> STAMPED = new ConcurrentHashMap<>();
    /** id → Modul → Aufrufe. */
    static final Map<String, Map<String, AtomicInteger>> CALLS = new ConcurrentHashMap<>();
    /** id → Modul → Rolle beim Aufruf. */
    static final Map<String, Map<String, String>> ROLE = new ConcurrentHashMap<>();
    /** id → Modul → Verbindung beim Aufruf. */
    static final Map<String, Map<String, Connection>> CONN = new ConcurrentHashMap<>();
    /** Idempotente Wirkung: id → Module, die sie schon angewendet haben. */
    static final Map<String, Set<String>> EFFECT = new ConcurrentHashMap<>();
    /** id → wie oft eine Wirkung tatsächlich angewendet wurde. */
    static final Map<String, AtomicInteger> EFFECTS_APPLIED = new ConcurrentHashMap<>();

    private static Kernel kernel;
    private static final AtomicReference<ModuleContext> TESTA = new AtomicReference<>();

    record M(String name, java.util.function.Consumer<ModuleContext> onStart) implements Module {
        @Override
        public void start(ModuleContext ctx) {
            onStart.accept(ctx);
        }
    }

    static void subscriber(ModuleContext ctx) {
        String module = ctx.moduleName();
        ctx.events().on(Hello.class, (e, c) -> {
            if (e == null) {
                NULL_SEEN.set(true);
                return;
            }
            int n = CALLS.computeIfAbsent(e.id(), k -> new ConcurrentHashMap<>())
                    .computeIfAbsent(module, k -> new AtomicInteger()).incrementAndGet();
            ROLE.computeIfAbsent(e.id(), k -> new ConcurrentHashMap<>()).put(module, currentUser(c));
            CONN.computeIfAbsent(e.id(), k -> new ConcurrentHashMap<>()).put(module, c);
            if (module.equals(e.failIn()) && n == 1) {
                throw new IllegalStateException(module + " scheitert beim ersten Mal");
            }
            if (EFFECT.computeIfAbsent(e.id(), k -> ConcurrentHashMap.newKeySet()).add(module)) {
                EFFECTS_APPLIED.computeIfAbsent(e.id(), k -> new AtomicInteger()).incrementAndGet();
            }
        });
    }

    @BeforeAll
    static void start() throws SQLException {
        resetDb();
        Module a = new M("testa", ctx -> {
            TESTA.set(ctx);
            subscriber(ctx);
            ctx.events().on(Write.class, (e, c) -> {
                try (Statement s = c.createStatement()) {
                    s.execute("INSERT INTO testa.t (id, v) VALUES (" + e.key() + ", 'subscriber')");
                }
            });
        });
        Module b = new M("testb", ctx -> {
            subscriber(ctx);
            ctx.events().on(Write.class, (e, c) -> {
                if (e.fail()) {
                    throw new IllegalStateException("testb lehnt ab");
                }
            });
            ctx.events().on(Stamped.class, (e, c) -> STAMPED.put(e.id(), e.at()));
        });
        kernel = Kernel.start(tenant("events", List.of("testa", "testb")), secrets(), crypto(), List.of(a, b), FAST);
    }

    @AfterAll
    static void stop() {
        kernel.stop();
    }

    @Test
    void emitWithThrowingHandlerRollsBackTheWholeTx() {
        String id = UUID.randomUUID().toString();
        int key = Math.abs(id.hashCode());

        assertThrows(IllegalStateException.class, () -> TESTA.get().db().tx(null, c -> {
            try (Statement s = c.createStatement()) {
                s.execute("INSERT INTO testa.t (id, v) VALUES (" + key + ", 'emit')");
            }
            TESTA.get().events().emit(new Hello(id, "testb"));
            return null;
        }));

        assertEquals("0", TESTA.get().db().tx(null, c -> single(c, "SELECT count(*) FROM testa.t WHERE id = " + key)));
    }

    /** Auch der Abonnent testb läuft auf der Verbindung und unter der Rolle des Auslösers testa (bewusste Grenze). */
    @Test
    void emitRunsOnTheSameConnection() {
        String id = UUID.randomUUID().toString();
        Connection outer = TESTA.get().db().tx(null, c -> {
            TESTA.get().events().emit(new Hello(id, null));
            return c;
        });

        assertSame(outer, CONN.get(id).get("testa"));
        assertSame(outer, CONN.get(id).get("testb"));
        assertEquals("testa", ROLE.get(id).get("testb"));
    }

    @Test
    void emitOutsideTxFails() {
        DbException e = assertThrows(DbException.class, () -> TESTA.get().events().emit(new Hello("x", null)));
        assertTrue(e.getMessage().contains("nur innerhalb von db().tx"), e.getMessage());
    }

    @Test
    void laterWithRollbackDoesNothing() throws Exception {
        String id = UUID.randomUUID().toString();
        assertThrows(IllegalStateException.class, () -> TESTA.get().db().tx(null, c -> {
            TESTA.get().events().later(new Hello(id, null));
            throw new IllegalStateException("Rollback");
        }));

        Thread.sleep(1000);
        assertFalse(CALLS.containsKey(id));
        try (Connection s = superuser(); PreparedStatement p = s.prepareStatement(
                "SELECT count(*) FROM kernel.scheduled_tasks WHERE convert_from(task_data, 'UTF8') LIKE ?")) {
            p.setString(1, "%" + id + "%");
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                assertEquals(0, rs.getInt(1), "Job wurde trotz Rollback eingeplant");
            }
        }
    }

    @Test
    void laterOutsideTxFailsEvenWithoutSubscribers() {
        DbException e = assertThrows(DbException.class, () -> TESTA.get().events().later(new Nobody("x")));
        assertTrue(e.getMessage().contains("nur innerhalb von db().tx"), e.getMessage());
    }

    /** Der Auslöser fängt die Exception: Die Wirkung des Abonnenten testa ist trotzdem weg, der Rest der tx bleibt. */
    @Test
    void caughtEmitFailureUndoesSubscriberEffects() {
        int key = 900_000 + (int) (Math.random() * 99_999);
        TESTA.get().db().tx(null, c -> {
            assertThrows(IllegalStateException.class, () -> TESTA.get().events().emit(new Write(key, true)));
            try (Statement s = c.createStatement()) {
                s.execute("INSERT INTO testa.t (id, v) VALUES (" + (key + 100_000) + ", 'nach emit')");
            }
            return null;
        });
        assertEquals("0", TESTA.get().db().tx(null, c -> single(c, "SELECT count(*) FROM testa.t WHERE id = " + key)));
        assertEquals("1", TESTA.get().db().tx(null, c -> single(c, "SELECT count(*) FROM testa.t WHERE id = " + (key + 100_000))));
    }

    @Test
    void laterCarriesJavaTimeFields() {
        String id = UUID.randomUUID().toString();
        Instant at = Instant.parse("2026-12-05T10:15:30.123456Z");
        TESTA.get().db().tx(null, c -> {
            TESTA.get().events().later(new Stamped(id, at));
            return null;
        });
        await(() -> STAMPED.containsKey(id), "Stamped kam nicht an");
        assertEquals(at, STAMPED.get(id));
    }

    @Test
    void nullOrMalformedPayloadNeverReachesSubscribers() throws Exception {
        String type = Hello.class.getName();
        Map<String, String> rows = Map.of(
                "nullpayload", "{\"type\":\"" + type + "\",\"payload\":null}",
                "nopayload", "{\"type\":\"" + type + "\"}",
                "malformed", "{\"type\":\"" + type + "\",\"payload\":\"kein objekt\"}");
        try (Connection k = kernel(); PreparedStatement p = k.prepareStatement(
                "INSERT INTO kernel.scheduled_tasks (task_name, task_instance, task_data, execution_time, picked, version)"
                        + " VALUES ('testa.event', ?, ?, now(), false, 1)")) {
            for (var row : rows.entrySet()) {
                p.setString(1, row.getKey());
                p.setBytes(2, row.getValue().getBytes(StandardCharsets.UTF_8));
                p.execute();
            }
        }
        try {
            for (String instance : rows.keySet()) {
                await(() -> failures(instance) > 0, "Job " + instance + " ist nicht gescheitert");
            }
            assertFalse(NULL_SEEN.get(), "ein Abonnent bekam null");
        } finally {
            try (Connection k = kernel(); Statement s = k.createStatement()) {
                s.execute("DELETE FROM kernel.scheduled_tasks WHERE task_instance IN ('nullpayload', 'nopayload', 'malformed')");
            }
        }
    }

    @Test
    void laterRunsEverySubscriberUnderItsOwnRole() {
        String id = UUID.randomUUID().toString();
        TESTA.get().db().tx(null, c -> {
            TESTA.get().events().later(new Hello(id, null));
            return null;
        });

        await(() -> ROLE.containsKey(id) && ROLE.get(id).size() == 2, "nicht beide Abonnenten liefen");
        assertEquals(Map.of("testa", "testa", "testb", "testb"), ROLE.get(id));
    }

    /** testb wirft beim ersten Mal, der ganze Job läuft erneut. Die idempotente Wirkung bleibt bei genau einmal pro Abonnent. */
    @Test
    void failingSubscriberRetriesWholeJobAndIdempotentEffectsHappenOnce() {
        String id = UUID.randomUUID().toString();
        TESTA.get().db().tx(null, c -> {
            TESTA.get().events().later(new Hello(id, "testb"));
            return null;
        });

        await(() -> EFFECT.containsKey(id) && EFFECT.get(id).size() == 2, "Wirkung nicht bei beiden angekommen");
        assertEquals(2, CALLS.get(id).get("testa").get(), "testa lief beim Retry nicht erneut");
        assertEquals(2, CALLS.get(id).get("testb").get());
        assertEquals(Set.of("testa", "testb"), EFFECT.get(id));
        assertEquals(2, EFFECTS_APPLIED.get(id).get(), "eine Wirkung wurde mehrfach angewendet");
    }

    @Test
    void unknownTypeInPayloadFailsWithoutDeserializing() throws Exception {
        String json = "{\"type\":\"" + Unregistered.class.getName() + "\",\"payload\":{\"x\":\"boom\"}}";
        try (Connection k = kernel(); PreparedStatement p = k.prepareStatement(
                "INSERT INTO kernel.scheduled_tasks (task_name, task_instance, task_data, execution_time, picked, version)"
                        + " VALUES ('testa.event', 'unknown', ?, now(), false, 1)")) {
            p.setBytes(1, json.getBytes(StandardCharsets.UTF_8));
            p.execute();
        }
        try {
            await(() -> failures("unknown") > 0, "Job mit unbekanntem Typ ist nicht gescheitert");
            assertFalse(UNREGISTERED_BUILT.get(), "unbekannter Typ wurde gebaut");
        } finally {
            try (Connection k = kernel(); Statement s = k.createStatement()) {
                s.execute("DELETE FROM kernel.scheduled_tasks WHERE task_instance = 'unknown'");
            }
        }
    }

    private static int failures(String instance) {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "SELECT coalesce(max(consecutive_failures), 0) FROM kernel.scheduled_tasks WHERE task_instance = ?")) {
            p.setString(1, instance);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String single(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
