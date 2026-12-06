package yb.mod.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.GdprService;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.ports.media.MediaProcessed;

import java.io.ByteArrayInputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Job media.cleanup und DSGVO-Hook (Vertrag PR C, Handoff 14). Dateien liegen direkt im Storage-Ordner, Zeilen und
 * Journal-Einträge stehen per Superuser-SQL (auch zurückdatiert). Der Lauf wird per {@code MediaModule.cleanup()}
 * (Reflection) ausgelöst, sonst über den Scheduler (execution_time = now()).
 */
class MediaCleanupSpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    static final class Probe implements Module {
        final AtomicReference<ModuleContext> ctx = new AtomicReference<>();
        final List<MediaProcessed> processed = new CopyOnWriteArrayList<>();

        @Override
        public String name() {
            return "probe";
        }

        @Override
        public void start(ModuleContext c) {
            ctx.set(c);
            c.events().on(MediaProcessed.class, (e, conn) -> processed.add(e));
        }
    }

    @TempDir
    Path storageRoot;

    Kernel kernel;
    HttpClient http;
    Probe probe;
    MediaModule media;

    @BeforeEach
    void setUp() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        probe = new Probe();
        media = new MediaModule(Transcoder.NOOP);
        TenantConfig base = tenant("dev", List.of("auth", "media", "probe"), new TenantConfig.Limits(200, 50, 50));
        Map<String, JsonNode> cfg = new HashMap<>();
        cfg.put("media", JSON.readTree("{\"maxUploadBytes\":100000,\"profileBudgetBytes\":50000,"
                + "\"chatDailyUploads\":3,\"chatRetentionDays\":7}"));
        TenantConfig t = new TenantConfig(base.slug(), base.name(), base.http(), base.db(), base.jobs(), base.ws(),
                base.texts(), base.modules(), cfg, null, new TenantConfig.Storage("local", storageRoot.toString()));
        kernel = TestKernel.startFastJobs(t, secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), new StubSecurity(), media, probe));
    }

    @AfterEach
    void tearDown() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
    }

    // ---- Helfer ----

    private static String one(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static void exec(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static UUID user() throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO auth.users (id, handle, role) VALUES ('" + id + "', 'u" + id.toString().substring(0, 8)
                + "', 'user')");
        return id;
    }

    private static void await(String what, BooleanSupplier cond) throws Exception {
        long end = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < end) {
            if (cond.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timeout: " + what);
    }

    private static boolean safe(BooleanSupplierEx c) {
        try {
            return c.get();
        } catch (Exception e) {
            return false;
        }
    }

    private interface BooleanSupplierEx {
        boolean get() throws Exception;
    }

    private Path path(String key) {
        return storageRoot.resolve("dev").resolve(key);
    }

    private void putDisk(String key) throws Exception {
        Path p = path(key);
        Files.createDirectories(p.getParent());
        Files.write(p, new byte[]{1, 2, 3, 4});
    }

    /** Zeile in media.files plus Datei auf der Platte. {@code createdAgo} und {@code expiresIn} als SQL-Interval. */
    private String addFile(UUID owner, String purpose, String status, String key, String createdAgo, String expiresIn)
            throws Exception {
        String id = UUID.randomUUID().toString();
        exec("INSERT INTO media.files (id, owner_id, kind, purpose, status, mime, bytes, duration_ms, storage_key, "
                + "expires_at, created_at) VALUES ('" + id + "', '" + owner + "', 'photo', '" + purpose + "', '"
                + status + "', 'image/jpeg', 4, 0, '" + key + "', "
                + (expiresIn == null ? "NULL" : "now() + interval '" + expiresIn + "'") + ", now() - interval '"
                + createdAgo + "')");
        putDisk(key);
        return id;
    }

    /** Pending-Datei mit Original unter media/tmp/<id>. */
    private String addPendingTmp(UUID owner, String createdAgo) throws Exception {
        String id = UUID.randomUUID().toString();
        String key = "media/tmp/" + id;
        exec("INSERT INTO media.files (id, owner_id, kind, purpose, status, mime, bytes, duration_ms, storage_key, "
                + "created_at) VALUES ('" + id + "', '" + owner + "', 'photo', 'profile', 'pending', 'image/jpeg', 4, 0, '"
                + key + "', now() - interval '" + createdAgo + "')");
        putDisk(key);
        return id;
    }

    private void journal(String key, String ago) throws Exception {
        exec("INSERT INTO media.storage_journal (storage_key, created_at) VALUES ('" + key + "', now() - interval '"
                + ago + "')");
    }

    private static long count(String table, String where) throws Exception {
        return Long.parseLong(one("SELECT count(*) FROM media." + table + " WHERE " + where));
    }

    private static boolean row(String id) throws Exception {
        return count("files", "id = '" + id + "'") == 1;
    }

    private static boolean journaled(String key) throws Exception {
        return count("storage_journal", "storage_key = '" + key + "'") == 1;
    }

    private static String status(String id) throws Exception {
        return one("SELECT status FROM media.files WHERE id = '" + id + "'");
    }

    private String diskListing() throws Exception {
        Path dir = storageRoot.resolve("dev").resolve("media");
        if (!Files.exists(dir)) {
            return "";
        }
        try (var s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).map(p -> dir.relativize(p).toString()).sorted()
                    .collect(Collectors.joining(","));
        }
    }

    private String state() throws Exception {
        return one("SELECT coalesce(string_agg(id::text || status, ',' ORDER BY id), '') FROM media.files") + "|"
                + one("SELECT coalesce(string_agg(storage_key, ',' ORDER BY storage_key), '') FROM media.storage_journal")
                + "|" + one("SELECT coalesce(string_agg(owner_id::text || day::text || n, ',' ORDER BY owner_id, day), '') "
                + "FROM media.chat_daily") + "|" + diskListing();
    }

    private static String lastSuccess() throws Exception {
        return one("SELECT last_success::text FROM kernel.scheduled_tasks WHERE task_name = 'media.cleanup'");
    }

    /** Ein vollständiger Lauf von media.cleanup. */
    private void runCleanup() throws Exception {
        Method m = null;
        try {
            m = MediaModule.class.getDeclaredMethod("cleanup");
        } catch (NoSuchMethodException e) {
            // Fallback: über den Scheduler
        }
        if (m != null) {
            m.setAccessible(true);
            try {
                m.invoke(media);
            } catch (InvocationTargetException e) {
                throw e.getCause() instanceof Exception ex ? ex : e;
            }
            return;
        }
        await("Task media.cleanup angelegt", () -> safe(() ->
                "1".equals(one("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'media.cleanup'"))));
        String before = lastSuccess();
        await("media.cleanup gelaufen", () -> safe(() -> {
            String now = lastSuccess();
            if (now != null && !now.equals(before)) {
                return true;
            }
            exec("UPDATE kernel.scheduled_tasks SET execution_time = now() WHERE task_name = 'media.cleanup' "
                    + "AND NOT picked");
            return false;
        }));
    }

    // ---- Schritt 1: abgelaufene Chat-Medien ----

    @Test
    void expiredChatMediaIsRemovedOthersStay() throws Exception {
        UUID u = user();
        String kExpired = "media/final/" + UUID.randomUUID();
        String kAlive = "media/final/" + UUID.randomUUID();
        String kProfile = "media/final/" + UUID.randomUUID();
        String kProfileOld = "media/final/" + UUID.randomUUID();
        String expired = addFile(u, "chat", "approved", kExpired, "9 days", "-1 hour");
        String alive = addFile(u, "chat", "approved", kAlive, "1 day", "5 days");
        String profile = addFile(u, "profile", "approved", kProfile, "30 days", null);
        // Profil mit (unsinnig) abgelaufenem expires_at: nur purpose = 'chat' zählt
        String profileOld = addFile(u, "profile", "approved", kProfileOld, "30 days", "-2 days");

        runCleanup();

        assertFalse(row(expired));
        assertFalse(Files.exists(path(kExpired)));
        assertTrue(row(alive));
        assertTrue(Files.exists(path(kAlive)));
        assertTrue(row(profile));
        assertTrue(Files.exists(path(kProfile)));
        assertTrue(row(profileOld));
        assertTrue(Files.exists(path(kProfileOld)));
    }

    @Test
    void expiredChatMediaIsRemovedRegardlessOfStatus() throws Exception {
        UUID u = user();
        String k1 = "media/final/" + UUID.randomUUID();
        String k2 = "media/final/" + UUID.randomUUID();
        String a = addFile(u, "chat", "rejected", k1, "9 days", "-1 minute");
        String b = addFile(u, "chat", "approved", k2, "9 days", "-1 minute");

        runCleanup();

        assertFalse(row(a));
        assertFalse(row(b));
        assertFalse(Files.exists(path(k1)));
        assertFalse(Files.exists(path(k2)));
    }

    // ---- Schritt 2: Journal ----

    @Test
    void oldJournalKeyWithoutRowDeletesFileAndEntry() throws Exception {
        String key = "media/final/" + UUID.randomUUID();
        putDisk(key);
        journal(key, "2 days");
        String missing = "media/final/" + UUID.randomUUID(); // Datei fehlt schon
        journal(missing, "3 days");

        runCleanup();

        assertFalse(Files.exists(path(key)));
        assertFalse(journaled(key));
        assertFalse(journaled(missing));
    }

    @Test
    void oldJournalKeyWithRowOnlyDropsEntry() throws Exception {
        UUID u = user();
        String key = "media/final/" + UUID.randomUUID();
        String id = addFile(u, "profile", "approved", key, "3 days", null);
        journal(key, "2 days");

        runCleanup();

        assertFalse(journaled(key));
        assertTrue(row(id));
        assertTrue(Files.exists(path(key)));
    }

    @Test
    void freshJournalKeyStays() throws Exception {
        String key = "media/tmp/" + UUID.randomUUID();
        putDisk(key);
        journal(key, "1 hour");

        runCleanup();

        assertTrue(journaled(key));
        assertTrue(Files.exists(path(key)));
    }

    // ---- Schritt 3: hängende pending-Dateien ----

    @Test
    void stuckPendingTmpFileIsRejectedAndOriginalDeleted() throws Exception {
        UUID u = user();
        String id = addPendingTmp(u, "2 days");
        String key = "media/tmp/" + id;
        journal(key, "2 days");

        runCleanup();

        assertEquals("rejected", status(id));
        assertFalse(Files.exists(path(key)));
        await("MediaProcessed(false)", () -> probe.processed.stream()
                .anyMatch(e -> e.fileId().toString().equals(id)));
        List<MediaProcessed> mine = probe.processed.stream().filter(x -> x.fileId().toString().equals(id)).toList();
        assertEquals(1, mine.size());
        assertEquals(u, mine.get(0).ownerId());
        assertFalse(mine.get(0).ok());
    }

    @Test
    void pendingWithScheduledTranscodeJobStays() throws Exception {
        UUID u = user();
        String id = addPendingTmp(u, "2 days");
        String key = "media/tmp/" + id;
        exec("INSERT INTO kernel.scheduled_tasks (task_name, task_instance, execution_time, picked, version) "
                + "VALUES ('media.transcode', '" + id + "', now() + interval '30 days', false, 1)");

        runCleanup();

        assertEquals("pending", status(id));
        assertTrue(Files.exists(path(key)));
        assertTrue(probe.processed.stream().noneMatch(e -> e.fileId().toString().equals(id)));
    }

    @Test
    void recentPendingTmpFileStays() throws Exception {
        UUID u = user();
        String id = addPendingTmp(u, "2 hours");

        runCleanup();

        assertEquals("pending", status(id));
        assertTrue(Files.exists(path("media/tmp/" + id)));
    }

    @Test
    void pendingAfterTranscodeWaitingForReviewStays() throws Exception {
        UUID u = user();
        String key = "media/final/" + UUID.randomUUID();
        String id = addFile(u, "profile", "pending", key, "5 days", null);

        runCleanup();

        assertEquals("pending", status(id));
        assertTrue(Files.exists(path(key)));
        assertTrue(probe.processed.stream().noneMatch(e -> e.fileId().toString().equals(id)));
    }

    // ---- Schritt 4: chat_daily ----

    @Test
    void oldChatDailyRowsAreDeleted() throws Exception {
        UUID u = user();
        exec("INSERT INTO media.chat_daily (owner_id, day, n) VALUES "
                + "('" + u + "', (now() AT TIME ZONE 'UTC')::date - 3, 2),"
                + "('" + u + "', (now() AT TIME ZONE 'UTC')::date - 10, 1),"
                + "('" + u + "', (now() AT TIME ZONE 'UTC')::date - 1, 1),"
                + "('" + u + "', (now() AT TIME ZONE 'UTC')::date, 1)");

        runCleanup();

        assertEquals(2, count("chat_daily", "owner_id = '" + u + "'"));
        assertEquals(1, count("chat_daily", "owner_id = '" + u + "' AND day = (now() AT TIME ZONE 'UTC')::date"));
        assertEquals(1, count("chat_daily", "owner_id = '" + u + "' AND day = (now() AT TIME ZONE 'UTC')::date - 1"));
    }

    // ---- Idempotenz ----

    @Test
    void secondRunChangesNothing() throws Exception {
        UUID u = user();
        addFile(u, "chat", "approved", "media/final/" + UUID.randomUUID(), "9 days", "-1 hour");
        addFile(u, "chat", "approved", "media/final/" + UUID.randomUUID(), "1 day", "5 days");
        addFile(u, "profile", "approved", "media/final/" + UUID.randomUUID(), "30 days", null);
        String orphan = "media/final/" + UUID.randomUUID();
        putDisk(orphan);
        journal(orphan, "2 days");
        String fresh = "media/tmp/" + UUID.randomUUID();
        putDisk(fresh);
        journal(fresh, "1 minute");
        String stuck = addPendingTmp(u, "2 days");
        exec("INSERT INTO media.chat_daily (owner_id, day, n) VALUES ('" + u
                + "', (now() AT TIME ZONE 'UTC')::date - 5, 1)");

        runCleanup();
        await("MediaProcessed", () -> probe.processed.size() >= 1);
        String after1 = state();
        runCleanup();
        // Der später ausgelöste Event-Job eines (falschen) zweiten Laufs bräuchte etwas Zeit
        Thread.sleep(1500);

        assertEquals(after1, state());
        assertEquals(1, probe.processed.size());
        assertEquals("rejected", status(stuck));
        assertFalse(Files.exists(path(orphan)));
        assertTrue(Files.exists(path(fresh)));
    }

    // ---- DSGVO ----

    private static Map<String, String> unzip(byte[] zip) throws Exception {
        Map<String, String> entries = new HashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                entries.put(e.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return entries;
    }

    @Test
    void gdprExportHasMetadataButNoStorageKey() throws Exception {
        UUID a = user();
        UUID b = user();
        String keyA = "media/final/" + UUID.randomUUID();
        String idA = addFile(a, "chat", "approved", keyA, "1 day", "5 days");
        exec("UPDATE media.files SET duration_ms = 1234, width = 640, height = 480 WHERE id = '" + idA + "'");
        String idB = addFile(b, "profile", "approved", "media/final/" + UUID.randomUUID(), "1 day", null);

        GdprService gdpr = probe.ctx.get().port(GdprService.class);
        String json = unzip(gdpr.export(a)).get("media.json");
        assertNotNull(json);
        assertTrue(json.contains(idA), json);
        assertFalse(json.contains(idB), json);
        for (String f : List.of("id", "kind", "purpose", "status", "mime", "bytes", "duration_ms", "width", "height",
                "created_at", "expires_at")) {
            assertTrue(json.contains("\"" + f + "\""), f + " fehlt: " + json);
        }
        assertTrue(json.contains("1234") && json.contains("640") && json.contains("480"), json);
        assertFalse(json.contains("storage_key"), json);
        assertFalse(json.contains(keyA), json);
        assertFalse(json.contains("media/final"), json);
    }

    private void awaitDeleteDone(UUID user, int requests) throws Exception {
        await("gdpr delete done", () -> safe(() -> {
            String total = one("SELECT count(*) FROM kernel.gdpr_requests WHERE user_id = '" + user
                    + "' AND kind = 'delete'");
            String done = one("SELECT count(*) FROM kernel.gdpr_requests WHERE user_id = '" + user
                    + "' AND kind = 'delete' AND status = 'done'");
            return total.equals(Integer.toString(requests)) && done.equals(total);
        }));
    }

    @Test
    void gdprDeleteRemovesFilesRowsJournalAndDailyAndIsIdempotent() throws Exception {
        UUID a = user();
        UUID b = user();
        String kProfile = "media/final/" + UUID.randomUUID();
        String kChat = "media/final/" + UUID.randomUUID();
        String kPending = "media/tmp/" + UUID.randomUUID();
        String profile = addFile(a, "profile", "approved", kProfile, "1 day", null);
        String chat = addFile(a, "chat", "approved", kChat, "1 day", "5 days");
        String pending = addFile(a, "chat", "pending", kPending, "1 hour", "5 days");
        journal(kPending, "1 hour");
        journal(kChat, "2 days");
        exec("INSERT INTO media.chat_daily (owner_id, day, n) VALUES ('" + a
                + "', (now() AT TIME ZONE 'UTC')::date, 2)");
        String kB = "media/final/" + UUID.randomUUID();
        String fileB = addFile(b, "profile", "approved", kB, "1 day", null);
        journal(kB, "1 hour");
        exec("INSERT INTO media.chat_daily (owner_id, day, n) VALUES ('" + b + "', (now() AT TIME ZONE 'UTC')::date, 1)");

        // Betrachter ist b (eingeloggt): freigegebene Profil-Dateien sieht jeder eingeloggte User
        URI profileUri = URI.create("http://127.0.0.1:" + kernel.port() + "/media/" + profile);
        assertEquals(200, http.send(HttpRequest.newBuilder(profileUri).header("X-Test-User", b.toString()).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()).statusCode());

        GdprService gdpr = probe.ctx.get().port(GdprService.class);
        assertNotNull(gdpr.requestDelete(a, DeleteOptions.defaults()));
        awaitDeleteDone(a, 1);

        assertFalse(row(profile));
        assertFalse(row(chat));
        assertFalse(row(pending));
        assertEquals(0, count("files", "owner_id = '" + a + "'"));
        assertFalse(Files.exists(path(kProfile)));
        assertFalse(Files.exists(path(kChat)));
        assertFalse(Files.exists(path(kPending)));
        assertFalse(journaled(kPending));
        assertFalse(journaled(kChat));
        assertEquals(0, count("chat_daily", "owner_id = '" + a + "'"));
        assertEquals(404, http.send(HttpRequest.newBuilder(profileUri).header("X-Test-User", b.toString()).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()).statusCode());

        // Fremde Daten unberührt
        assertTrue(row(fileB));
        assertTrue(Files.exists(path(kB)));
        assertTrue(journaled(kB));
        assertEquals(1, count("chat_daily", "owner_id = '" + b + "'"));

        // Zweiter Lauf: kein Fehler, keine Wirkung
        String state = state();
        assertNotNull(gdpr.requestDelete(a, DeleteOptions.defaults()));
        awaitDeleteDone(a, 2);
        assertEquals(state, state());
    }
}
