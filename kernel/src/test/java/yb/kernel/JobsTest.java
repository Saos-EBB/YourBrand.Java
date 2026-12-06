package yb.kernel;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import yb.kernel.db.DbException;
import yb.kernel.jobs.JobSettings;
import yb.kernel.jobs.OneTimeJob;
import yb.kernel.jobs.RecurringJob;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serial;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Jobs gegen echtes Postgres: tx-gebundenes Einplanen, Ausführung unter der Modul-Rolle, RLS, kein Java-Serializing. */
class JobsTest extends PostgresTest {

    static final JobSettings FAST = new JobSettings(Duration.ofMillis(200), Duration.ofMillis(500), Duration.ofSeconds(2));

    record Ping(String id) {
    }

    /** Ausgeführte Jobs: id → Rolle (current_user) des letzten Laufs. */
    static final Map<String, String> RAN_AS = new ConcurrentHashMap<>();
    static final Map<String, AtomicInteger> RUNS = new ConcurrentHashMap<>();
    static final AtomicReference<Boolean> RNOTX_CONN_NULL = new AtomicReference<>();
    static final AtomicInteger RTHROW_RUNS = new AtomicInteger();
    static final AtomicReference<String> RNOTX_USER = new AtomicReference<>();
    static final Map<String, Boolean> NOTX_CONN_NULL = new ConcurrentHashMap<>();
    static final AtomicInteger TICKS = new AtomicInteger();
    static final AtomicBoolean EVIL_DESERIALIZED = new AtomicBoolean();
    /** id → Kernel-Instanz, die den Job ausgeführt hat. */
    static final Map<String, String> RAN_ON = new ConcurrentHashMap<>();

    private static Kernel kernel;
    private static final AtomicReference<ModuleContext> TESTA = new AtomicReference<>();

    record M(String name, java.util.function.Consumer<ModuleContext> onStart) implements Module {
        @Override
        public void start(ModuleContext ctx) {
            onStart.accept(ctx);
        }
    }

    /** Beide Kernel-Instanzen (Blue-Green-Test) registrieren dieselben Jobs. */
    static List<Module> modules(AtomicReference<ModuleContext> testaCtx, String instance) {
        Module a = new M("testa", ctx -> {
            testaCtx.set(ctx);
            ctx.job(new OneTimeJob<>("testa.slow", Ping.class, (data, c) -> {
                RUNS.computeIfAbsent(data.id(), k -> new AtomicInteger()).incrementAndGet();
                RAN_ON.put(data.id(), instance);
                try {
                    Thread.sleep(100); // damit beide Scheduler Arbeit abbekommen
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                RAN_AS.put(data.id(), currentUser(c));
            }));
            ctx.job(new OneTimeJob<>("testa.ping", Ping.class, (data, c) -> {
                RUNS.computeIfAbsent(data.id(), k -> new AtomicInteger()).incrementAndGet();
                RAN_AS.put(data.id(), currentUser(c));
            }));
            ctx.job(OneTimeJob.withoutTx("testa.notx", Ping.class, (data, c) -> {
                RUNS.computeIfAbsent(data.id(), k -> new AtomicInteger()).incrementAndGet();
                NOTX_CONN_NULL.put(data.id(), c == null);
                String user = ctx.db().tx(null, conn -> currentUser(conn));
                RAN_AS.put(data.id(), user);
            }));
            ctx.job(OneTimeJob.withoutTx("testa.notxflaky", Ping.class, (data, c) -> {
                if (RUNS.computeIfAbsent(data.id(), k -> new AtomicInteger()).incrementAndGet() == 1) {
                    throw new IllegalStateException("erster Versuch scheitert absichtlich");
                }
                RAN_AS.put(data.id(), "done");
            }));
            ctx.job(RecurringJob.everyWithoutTx("testa.rnotx", Duration.ofMillis(200), c -> {
                RNOTX_CONN_NULL.set(c == null);
                RNOTX_USER.set(ctx.db().tx(null, conn -> currentUser(conn)));
            }));
            ctx.job(RecurringJob.everyWithoutTx("testa.rthrow", Duration.ofMillis(200), c -> {
                RTHROW_RUNS.incrementAndGet();
                throw new java.sql.SQLException("absichtlich");
            }));
            ctx.job(new OneTimeJob<>("testa.flaky", Ping.class, (data, c) -> {
                if (RUNS.computeIfAbsent(data.id(), k -> new AtomicInteger()).incrementAndGet() == 1) {
                    throw new IllegalStateException("erster Versuch scheitert absichtlich");
                }
                RAN_AS.put(data.id(), currentUser(c));
            }));
        });
        Module b = new M("testb", ctx -> ctx.job(RecurringJob.every("testb.tick", Duration.ofMillis(300), c -> {
            if (currentUser(c).equals("testb")) {
                TICKS.incrementAndGet();
            }
        })));
        return List.of(a, b);
    }

    @BeforeAll
    static void start() throws SQLException {
        resetDb();
        kernel = Kernel.start(tenant("jobs", List.of("testa", "testb")), secrets(), crypto(), modules(TESTA, "erste"), FAST);
    }

    @AfterAll
    static void stop() {
        kernel.stop();
    }

    @Test
    void scheduledInCommittedTxRunsUnderModuleRole() {
        String id = UUID.randomUUID().toString();
        scheduleInTx("testa.ping", id, false);

        await(() -> RAN_AS.containsKey(id), "Job lief nicht");
        assertEquals("testa", RAN_AS.get(id));
    }

    @Test
    void rollbackMeansNoJob() throws Exception {
        String id = UUID.randomUUID().toString();
        assertThrows(IllegalStateException.class, () -> scheduleInTx("testa.ping", id, true));

        Thread.sleep(1000);
        assertFalse(RUNS.containsKey(id));
        assertEquals(0, count("task_instance = '" + id + "'"));
    }

    @Test
    void scheduleOutsideTxFails() {
        DbException e = assertThrows(DbException.class,
                () -> TESTA.get().jobs().schedule("testa.ping", "x", new Ping("x"), Instant.now()));
        assertTrue(e.getMessage().contains("nur innerhalb von db().tx"), e.getMessage());
    }

    @Test
    void otherModulesJobCannotBeScheduled() {
        DbException e = assertThrows(DbException.class, () -> TESTA.get().db().tx(null,
                c -> TESTA.get().jobs().schedule("testb.tick", "x", new Ping("x"), Instant.now())));
        assertTrue(e.getMessage().contains("kein eigener einmaliger Job testb.tick"), e.getMessage());
    }

    @Test
    void rlsAllowsOnlyOwnPrefixAndNoUpdateOrDelete() throws SQLException {
        try (Connection k = kernel(); Statement s = k.createStatement()) {
            s.execute("INSERT INTO kernel.scheduled_tasks (task_name, task_instance, execution_time, picked, version)"
                    + " VALUES ('testb.secret', 'rls', now() + interval '1 day', false, 1)");
        }
        try (Connection a = module("testa"); Statement s = a.createStatement()) {
            SQLException foreign = assertThrows(SQLException.class, () -> s.execute(
                    "INSERT INTO kernel.scheduled_tasks (task_name, task_instance, execution_time, picked, version)"
                            + " VALUES ('testb.x', 'rls', now(), false, 1)"));
            assertTrue(foreign.getMessage().contains("row-level security"), foreign.getMessage());

            try (ResultSet rs = s.executeQuery("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name NOT LIKE 'testa.%'")) {
                rs.next();
                assertEquals(0, rs.getInt(1), "testa sieht fremde Tasks");
            }
            for (String sql : List.of("UPDATE kernel.scheduled_tasks SET picked = true",
                    "DELETE FROM kernel.scheduled_tasks")) {
                SQLException e = assertThrows(SQLException.class, () -> s.execute(sql), sql);
                assertTrue(e.getMessage().contains("permission denied"), sql + ": " + e.getMessage());
            }
        }
    }

    /** Ein Payload, der beim Java-Deserialisieren Code ausführen würde. */
    static final class Evil implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;

        @Serial
        private void readObject(ObjectInputStream in) throws java.io.IOException, ClassNotFoundException {
            in.defaultReadObject();
            EVIL_DESERIALIZED.set(true);
        }
    }

    @Test
    void javaSerializedPayloadIsNeverDeserialized() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(new Evil());
        }
        try (Connection k = kernel(); PreparedStatement p = k.prepareStatement(
                "INSERT INTO kernel.scheduled_tasks (task_name, task_instance, task_data, execution_time, picked, version)"
                        + " VALUES ('testa.ping', 'evil', ?, now(), false, 1)")) {
            p.setBytes(1, bytes.toByteArray());
            p.execute();
        }
        try {
            await(() -> count("task_instance = 'evil' AND consecutive_failures > 0") > 0, "Job mit Java-Payload ist nicht gescheitert");
            assertFalse(EVIL_DESERIALIZED.get(), "Java-Serialisierung wurde ausgeführt");
            assertFalse(RUNS.containsKey("evil"));
        } finally {
            try (Connection k = kernel(); Statement s = k.createStatement()) {
                s.execute("DELETE FROM kernel.scheduled_tasks WHERE task_instance = 'evil'");
            }
        }
    }

    @Test
    void taskDataIsJson() throws Exception {
        String id = UUID.randomUUID().toString();
        // weit in der Zukunft, damit der Job die Zeile nicht vorher abarbeitet
        TESTA.get().db().tx(null, c -> TESTA.get().jobs().schedule("testa.ping", id, new Ping(id),
                Instant.now().plus(Duration.ofDays(1))));
        try (Connection s = superuser(); PreparedStatement p = s.prepareStatement(
                "SELECT task_data FROM kernel.scheduled_tasks WHERE task_instance = ?")) {
            p.setString(1, id);
            try (ResultSet rs = p.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("{\"id\":\"" + id + "\"}", new String(rs.getBytes(1), StandardCharsets.UTF_8));
            }
        }
    }

    @Test
    void twoSchedulersRunAJobExactlyOnce() throws Exception {
        Kernel second = Kernel.start(tenant("jobs2", List.of("testa", "testb")), secrets(), crypto(),
                modules(new AtomicReference<>(), "zweite"), FAST);
        try {
            List<String> ids = new java.util.ArrayList<>();
            TESTA.get().db().tx(null, c -> {
                for (int i = 0; i < 20; i++) {
                    String id = UUID.randomUUID().toString();
                    ids.add(id);
                    TESTA.get().jobs().schedule("testa.slow", id, new Ping(id), Instant.now());
                }
                return null;
            });
            await(() -> ids.stream().allMatch(RAN_AS::containsKey), "nicht alle Jobs liefen");
            Thread.sleep(1000);
            for (String id : ids) {
                assertEquals(1, RUNS.get(id).get(), "Job " + id + " lief mehrfach");
            }
            assertEquals(java.util.Set.of("erste", "zweite"), ids.stream().map(RAN_ON::get).collect(
                    java.util.stream.Collectors.toSet()), "nicht beide Scheduler haben Jobs ausgeführt");
        } finally {
            second.stop();
        }
    }

    @Test
    void sameIdTwiceSchedulesOnce() {
        String id = UUID.randomUUID().toString();
        Instant later = Instant.now().plus(Duration.ofDays(1));
        boolean first = TESTA.get().db().tx(null, c -> TESTA.get().jobs().schedule("testa.ping", id, new Ping(id), later));
        boolean second = TESTA.get().db().tx(null, c -> TESTA.get().jobs().schedule("testa.ping", id, new Ping(id), later));
        assertTrue(first);
        assertFalse(second);
        assertEquals(1, count("task_instance = '" + id + "'"));
    }

    /** Zwei txs planen gleichzeitig dieselbe id. Die zweite bekommt false, ihre tx bleibt intakt und committet. */
    @Test
    void concurrentSameIdKeepsSecondTxAlive() throws Exception {
        String id = UUID.randomUUID().toString();
        int key = Math.abs(id.hashCode());
        Instant later = Instant.now().plus(Duration.ofDays(1));
        java.util.concurrent.CountDownLatch scheduled = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);

        var first = java.util.concurrent.CompletableFuture.supplyAsync(() -> TESTA.get().db().tx(null, c -> {
            boolean created = TESTA.get().jobs().schedule("testa.ping", id, new Ping(id), later);
            scheduled.countDown();
            await(() -> release.getCount() == 0, "Freigabe kam nicht");
            return created;
        }));
        scheduled.await();
        var second = java.util.concurrent.CompletableFuture.supplyAsync(() -> TESTA.get().db().tx(null, c -> {
            boolean created = TESTA.get().jobs().schedule("testa.ping", id, new Ping(id), later); // blockiert am Unique-Key
            try (Statement s = c.createStatement()) {
                s.execute("INSERT INTO testa.t (id, v) VALUES (" + key + ", 'nach Konflikt')");
            }
            return created;
        }));
        Thread.sleep(500);
        assertFalse(second.isDone(), "zweite tx hätte am Unique-Key warten sollen");
        release.countDown();

        assertTrue(first.get(15, java.util.concurrent.TimeUnit.SECONDS));
        assertFalse(second.get(15, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(1, count("task_instance = '" + id + "'"));
        try (Connection s = superuser(); Statement st = s.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM testa.t WHERE id = " + key)) {
            rs.next();
            assertEquals(1, rs.getInt(1), "Arbeit der zweiten tx ging verloren");
        }
    }

    @Test
    void recurringJobRunsRepeatedly() {
        int before = TICKS.get();
        await(() -> TICKS.get() >= before + 2, "wiederkehrender Job lief nicht mindestens zweimal");
    }

    @Test
    void throwingHandlerIsRetried() {
        String id = UUID.randomUUID().toString();
        scheduleInTx("testa.flaky", id, false);

        await(() -> RAN_AS.containsKey(id), "kein erfolgreicher Retry");
        assertEquals(2, RUNS.get(id).get());
        assertEquals("testa", RAN_AS.get(id));
    }

    @Test
    void jobWithoutTxGetsNoConnectionButCanOpenShortTxs() {
        String id = UUID.randomUUID().toString();
        scheduleInTx("testa.notx", id, false);

        await(() -> RAN_AS.containsKey(id), "Job ohne tx lief nicht");
        assertTrue(NOTX_CONN_NULL.get(id), "c ist null");
        assertEquals("testa", RAN_AS.get(id), "eigene tx unter der Rolle des Moduls");
    }

    @Test
    void recurringJobWithoutTxGetsNoConnectionButCanOpenShortTxs() {
        await(() -> RNOTX_USER.get() != null, "wiederkehrender Job ohne tx lief nicht");
        assertTrue(RNOTX_CONN_NULL.get(), "c ist null");
        assertEquals("testa", RNOTX_USER.get(), "eigene tx unter der Rolle des Moduls");
    }

    @Test
    void throwingRecurringJobWithoutTxKeepsItsSchedule() {
        await(() -> RTHROW_RUNS.get() >= 3, "wiederkehrender Job ohne tx lief nach dem Fehler nicht erneut");
    }

    @Test
    void jobWithoutTxIsRetriedOnException() {
        String id = UUID.randomUUID().toString();
        scheduleInTx("testa.notxflaky", id, false);

        await(() -> RAN_AS.containsKey(id), "kein erfolgreicher Retry");
        assertEquals(2, RUNS.get(id).get());
    }

    private static void scheduleInTx(String name, String id, boolean rollback) {
        TESTA.get().db().tx(null, c -> {
            TESTA.get().jobs().schedule(name, id, new Ping(id), Instant.now());
            if (rollback) {
                throw new IllegalStateException("Rollback");
            }
            return null;
        });
    }

    static String currentUser(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT current_user")) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static int count(String where) {
        try (Connection c = superuser(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT count(*) FROM kernel.scheduled_tasks WHERE " + where)) {
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    static void await(BooleanSupplier condition, String message) {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(message);
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(message, e);
            }
        }
    }
}
