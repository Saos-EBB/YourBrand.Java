package yb.kernel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.Gdpr;
import yb.kernel.gdpr.GdprHook;
import yb.kernel.jobs.JobSettings;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.io.ByteArrayInputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** DSGVO: Export als ZIP, Löschen als Job in umgekehrter Reihenfolge, Rechte auf gdpr_requests. */
class GdprTest extends PostgresTest {

    private static final JobSettings FAST = new JobSettings(Duration.ofMillis(200), Duration.ofMillis(500), Duration.ofSeconds(2));
    private static final ObjectMapper JSON = new ObjectMapper();

    record M(String name, Consumer<ModuleContext> onStart) implements Module {
        @Override
        public void start(ModuleContext ctx) {
            onStart.accept(ctx);
        }
    }

    /** Test-Hook: protokolliert Aufrufe, Rolle (current_user) und kann gezielt werfen. */
    static class Hook implements GdprHook {
        final String name;
        final List<String> exportLog;
        final List<String> deleteLog;
        final AtomicInteger exports = new AtomicInteger();
        final AtomicInteger deletes = new AtomicInteger();
        final AtomicInteger deletedRows = new AtomicInteger();
        volatile boolean failExport;
        /** So viele Löschversuche werfen noch (vor jeder Wirkung). */
        final AtomicInteger deleteFailures = new AtomicInteger();
        /** Löscht echte Zeilen aus t (nur testa darf DELETE). */
        volatile boolean deleteRows;

        Hook(String name, List<String> exportLog, List<String> deleteLog) {
            this.name = name;
            this.exportLog = exportLog;
            this.deleteLog = deleteLog;
        }

        @Override
        public JsonNode export(UUID user, Connection c) throws SQLException {
            exportLog.add(name);
            exports.incrementAndGet();
            if (failExport) {
                throw new IllegalStateException("export kaputt");
            }
            return JSON.createObjectNode().put("role", currentUser(c)).put("user", user.toString());
        }

        @Override
        public void delete(UUID user, DeleteOptions opts, Connection c) throws SQLException {
            deletes.incrementAndGet();
            if (deleteFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                throw new IllegalStateException("delete scheitert absichtlich");
            }
            if (deleteRows) {
                try (Statement s = c.createStatement()) {
                    deletedRows.addAndGet(s.executeUpdate("DELETE FROM t"));
                }
            }
            deleteLog.add(name);
        }
    }

    private final List<String> exportLog = Collections.synchronizedList(new ArrayList<>());
    private final List<String> deleteLog = Collections.synchronizedList(new ArrayList<>());
    private Hook hookA;
    private Hook hookB;
    private Kernel kernel;
    private final AtomicReference<ModuleContext> ctxA = new AtomicReference<>();

    static String currentUser(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT current_user")) {
            rs.next();
            return rs.getString(1);
        }
    }

    @BeforeEach
    void start() throws SQLException {
        resetDb();
        hookA = new Hook("testa", exportLog, deleteLog);
        hookB = new Hook("testb", exportLog, deleteLog);
        Module a = new M("testa", ctx -> {
            ctxA.set(ctx);
            ctx.gdpr(hookA);
        });
        Module b = new M("testb", ctx -> ctx.gdpr(hookB));
        kernel = Kernel.start(tenant("gdpr", List.of("testa", "testb")), secrets(), crypto(), List.of(a, b), FAST);
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
    }

    /** Annahme: ctx.port(Gdpr.class) ist nach dem Start eines Moduls nutzbar. */
    private Gdpr gdpr() {
        return ctxA.get().port(Gdpr.class);
    }

    private static Map<String, String> unzip(byte[] zip) throws Exception {
        Map<String, String> entries = new HashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                entries.put(e.getName(), new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        return entries;
    }

    /** Eine Zeile aus gdpr_requests als Superuser: status, modules_done, done_at. */
    private record Row(String status, Set<String> modulesDone, boolean doneAtSet) {
    }

    private static Row row(UUID id) throws SQLException {
        try (Connection c = superuser();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT status, modules_done, done_at FROM kernel.gdpr_requests WHERE id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String[] done = rs.getArray(2) == null ? new String[0] : (String[]) rs.getArray(2).getArray();
                return new Row(rs.getString(1), new HashSet<>(List.of(done)), rs.getTimestamp(3) != null);
            }
        }
    }

    private static Row awaitDone(UUID id) throws Exception {
        Instant deadline = Instant.now().plusSeconds(15);
        Row r = null;
        while (Instant.now().isBefore(deadline)) {
            r = row(id);
            if (r != null && "done".equals(r.status())) {
                return r;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Request " + id + " wurde nicht 'done', zuletzt: " + r);
    }

    @Test
    void exportContainsOneFilePerModuleUnderOwnRole() throws Exception {
        UUID user = UUID.randomUUID();
        byte[] zip = gdpr().export(user);

        Map<String, String> entries = unzip(zip);
        assertEquals(Set.of("testa.json", "testb.json", "manifest.json"), entries.keySet());
        assertEquals("testa", JSON.readTree(entries.get("testa.json")).get("role").asText());
        assertEquals("testb", JSON.readTree(entries.get("testb.json")).get("role").asText());
        assertEquals(user.toString(), JSON.readTree(entries.get("testa.json")).get("user").asText());

        JsonNode manifest = JSON.readTree(entries.get("manifest.json"));
        assertEquals(List.of("testa", "testb"),
                List.of(manifest.get("modules").get(0).asText(), manifest.get("modules").get(1).asText()));
        assertEquals(2, manifest.get("modules").size());
        Instant.parse(manifest.get("createdAt").asText());

        // Hooks laufen in Start-Reihenfolge (topologisch, hier die Reihenfolge der Modulliste)
        assertEquals(List.of("testa", "testb"), exportLog);

        // Der Export steht als erledigte Zeile in gdpr_requests
        try (Connection c = superuser(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT status FROM kernel.gdpr_requests WHERE kind = 'export' AND user_id = '" + user + "'")) {
            assertTrue(rs.next());
            assertEquals("done", rs.getString(1));
        }
    }

    @Test
    void throwingExportHookFailsWithoutZip() throws Exception {
        hookB.failExport = true;
        UUID user = UUID.randomUUID();
        assertThrows(RuntimeException.class, () -> gdpr().export(user));
        // Kein halber Export: auch kein Nachweis-Eintrag für einen Export, der nicht stattfand.
        try (java.sql.Connection c = superuser(); java.sql.PreparedStatement p = c.prepareStatement(
                "SELECT count(*) FROM kernel.gdpr_requests WHERE user_id = ?")) {
            p.setObject(1, user);
            try (java.sql.ResultSet rs = p.executeQuery()) {
                rs.next();
                assertEquals(0, rs.getInt(1));
            }
        }
    }

    @Test
    void deleteRunsHooksInReverseOrderAndFinishesDone() throws Exception {
        UUID id = gdpr().requestDelete(UUID.randomUUID(), DeleteOptions.defaults());
        assertNotNull(id);

        Row r = awaitDone(id);
        assertEquals(Set.of("testa", "testb"), r.modulesDone());
        assertTrue(r.doneAtSet());
        assertEquals(List.of("testb", "testa"), deleteLog);
    }

    @Test
    void retryDoesNotRepeatFinishedModules() throws Exception {
        // Reihenfolge im Job: testb, dann testa. testa scheitert einmal.
        hookA.deleteFailures.set(1);
        UUID id = gdpr().requestDelete(UUID.randomUUID(), DeleteOptions.defaults());

        Row r = awaitDone(id);
        assertEquals(Set.of("testa", "testb"), r.modulesDone());
        assertTrue(r.doneAtSet());
        assertEquals(1, hookB.deletes.get(), "testb war schon in modules_done und darf nicht nochmal laufen");
        assertEquals(2, hookA.deletes.get(), "testa: ein gescheiterter und ein erfolgreicher Versuch");
    }

    @Test
    void deleteIsIdempotentForRepeatedRequests() throws Exception {
        hookA.deleteRows = true;
        UUID user = UUID.randomUUID();

        UUID first = gdpr().requestDelete(user, DeleteOptions.defaults());
        awaitDone(first);
        assertEquals(1, hookA.deletedRows.get(), "erster Lauf löscht die Zeile aus testa.t");

        UUID second = gdpr().requestDelete(user, new DeleteOptions(false));
        awaitDone(second);
        assertEquals(1, hookA.deletedRows.get(), "zweiter Lauf hat keine Wirkung mehr");
        assertEquals(2, hookA.deletes.get());
        assertEquals(2, hookB.deletes.get());
    }

    @Test
    void moduleRolesHaveNoAccessToGdprRequests() throws Exception {
        String uuid = UUID.randomUUID().toString();
        for (String sql : List.of(
                "SELECT * FROM kernel.gdpr_requests",
                "INSERT INTO kernel.gdpr_requests (id, user_id, kind, status) VALUES ('" + uuid + "', '" + uuid + "', 'delete', 'open')",
                "UPDATE kernel.gdpr_requests SET status = 'done'",
                "DELETE FROM kernel.gdpr_requests")) {
            try (Connection c = module("testa"); Statement s = c.createStatement()) {
                SQLException e = assertThrows(SQLException.class, () -> s.execute(sql), sql);
                assertEquals("42501", e.getSQLState(), sql);
            }
        }
    }

    @Test
    void moduleCannotScheduleKernelTask() throws Exception {
        try (Connection c = module("testa"); Statement s = c.createStatement()) {
            SQLException e = assertThrows(SQLException.class, () -> s.execute("""
                    INSERT INTO kernel.scheduled_tasks (task_name, task_instance, execution_time, picked, version)
                    VALUES ('kernel.gdpr_delete', 'x', now(), false, 1)"""));
            assertTrue("42501".equals(e.getSQLState()) || e.getMessage().contains("row-level security"), e.getMessage());
        }
    }
}
