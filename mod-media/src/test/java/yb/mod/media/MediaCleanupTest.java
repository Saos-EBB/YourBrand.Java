package yb.mod.media;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.ports.media.MediaProcessed;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Job media.cleanup, Storage-Journal und DSGVO-Hook (PR C). Der Job läuft direkt über {@code MediaModule.cleanup()}. */
class MediaCleanupTest extends PostgresTest {

    static final class Probe implements Module {
        final List<MediaProcessed> processed = new CopyOnWriteArrayList<>();

        @Override
        public String name() {
            return "probe";
        }

        @Override
        public void start(ModuleContext c) {
            c.events().on(MediaProcessed.class, (e, conn) -> processed.add(e));
        }
    }

    @TempDir
    Path storageDir;

    Kernel kernel;
    MediaModule media;
    Probe probe;
    UUID alice;
    UUID bob;

    @BeforeEach
    void start() throws Exception {
        resetDb();
        TenantConfig base = tenant("dev", List.of("auth", "media", "probe"));
        TenantConfig t = new TenantConfig(base.slug(), base.name(), base.http(), base.db(), base.jobs(), base.ws(),
                base.texts(), base.modules(), Map.of(), null, new TenantConfig.Storage("local", storageDir.toString()));
        media = new MediaModule(Transcoder.NOOP);
        probe = new Probe();
        kernel = TestKernel.startFastJobs(t, secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), new StubSecurity(), media, probe));
        alice = user("alice");
        bob = user("bob");
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
    }

    // ---- Hilfen ----

    private static void exec(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String one(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static UUID user(String handle) throws Exception {
        return UUID.fromString(one("INSERT INTO auth.users (handle, role) VALUES ('" + handle + "', 'user') RETURNING id"));
    }

    private Path path(String key) {
        return storageDir.resolve("dev").resolve(key);
    }

    private boolean stored(String key) {
        return Files.exists(path(key));
    }

    private void store(String key) throws Exception {
        Files.createDirectories(path(key).getParent());
        Files.writeString(path(key), "x");
    }

    /** Zeile plus Datei. {@code ageHours} datiert created_at zurück, {@code expired} setzt expires_at in die Vergangenheit. */
    private UUID file(UUID owner, String purpose, String status, String key, int ageHours, boolean expired) throws Exception {
        UUID id = UUID.randomUUID();
        String exp = "chat".equals(purpose) ? (expired ? "now() - interval '1 minute'" : "now() + interval '1 day'") : "NULL";
        exec("INSERT INTO media.files (id, owner_id, kind, purpose, status, mime, bytes, duration_ms, storage_key, expires_at, created_at) "
                + "VALUES ('" + id + "', '" + owner + "', 'photo', '" + purpose + "', '" + status + "', 'image/jpeg', 1, 0, '"
                + key + "', " + exp + ", now() - interval '" + ageHours + " hours')");
        store(key);
        return id;
    }

    private void journal(String key, int ageHours) throws Exception {
        exec("INSERT INTO media.storage_journal (storage_key, created_at) VALUES ('" + key + "', now() - interval '"
                + ageHours + " hours')");
    }

    private void scheduleTranscode(UUID id) throws Exception {
        exec("INSERT INTO kernel.scheduled_tasks (task_name, task_instance, task_data, execution_time, picked, version) "
                + "VALUES ('media.transcode', '" + id + "', convert_to('{\"fileId\":\"" + id + "\"}', 'UTF8'), "
                + "now() + interval '30 days', false, 1)");
    }

    private String status(UUID id) throws Exception {
        return one("SELECT coalesce((SELECT status FROM media.files WHERE id = '" + id + "'), 'gone')");
    }

    // ---- Job ----

    @Test
    void expiredChatFilesAreRemovedOthersStay() throws Exception {
        UUID expired = file(alice, "chat", "approved", "media/" + alice + "/e.jpg", 1, true);
        UUID fresh = file(alice, "chat", "approved", "media/" + alice + "/f.jpg", 1, false);
        UUID profile = file(alice, "profile", "approved", "media/" + alice + "/p.jpg", 1, false);

        media.cleanup();

        assertEquals("gone", status(expired));
        assertFalse(stored("media/" + alice + "/e.jpg"));
        assertEquals("approved", status(fresh));
        assertTrue(stored("media/" + alice + "/f.jpg"));
        assertEquals("approved", status(profile));
        assertTrue(stored("media/" + alice + "/p.jpg"));
        assertEquals("0", one("SELECT count(*) FROM media.storage_journal"));
    }

    @Test
    void journalOrphansAreDeletedUsedKeysOnlyLoseTheEntryFreshOnesStay() throws Exception {
        store("media/tmp/orphan");
        journal("media/tmp/orphan", 30);
        UUID used = file(alice, "profile", "approved", "media/" + alice + "/u.jpg", 30, false);
        journal("media/" + alice + "/u.jpg", 30);
        store("media/tmp/fresh");
        journal("media/tmp/fresh", 1);

        media.cleanup();

        assertFalse(stored("media/tmp/orphan"));
        assertTrue(stored("media/" + alice + "/u.jpg"), "Datei mit Zeile bleibt");
        assertEquals("approved", status(used));
        assertTrue(stored("media/tmp/fresh"));
        assertEquals("1", one("SELECT count(*) FROM media.storage_journal"));
        assertEquals("media/tmp/fresh", one("SELECT storage_key FROM media.storage_journal"));
    }

    @Test
    void stuckPendingTmpFileIsRejectedWithEvent() throws Exception {
        String key = "media/tmp/" + UUID.randomUUID();
        UUID stuck = file(alice, "profile", "pending", key, 30, false);
        UUID withJob = file(alice, "profile", "pending", "media/tmp/" + UUID.randomUUID(), 30, false);
        scheduleTranscode(withJob);
        UUID reviewed = file(alice, "profile", "pending", "media/" + alice + "/r.jpg", 30, false);
        UUID young = file(alice, "profile", "pending", "media/tmp/" + UUID.randomUUID(), 1, false);

        media.cleanup();

        assertEquals("rejected", status(stuck));
        assertFalse(stored(key));
        assertEquals("0", one("SELECT count(*) FROM media.storage_journal WHERE storage_key = '" + key + "'"));
        assertEquals("pending", status(withJob), "mit geplantem Job");
        assertEquals("pending", status(reviewed), "wartet auf Review");
        assertEquals("pending", status(young));
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (probe.processed.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertEquals(List.of(new MediaProcessed(stuck, alice, false)), probe.processed);
    }

    @Test
    void oldChatDailyRowsAreRemoved() throws Exception {
        exec("INSERT INTO media.chat_daily (owner_id, day, n) VALUES ('" + alice + "', (now() AT TIME ZONE 'UTC')::date - 3, 1), "
                + "('" + alice + "', (now() AT TIME ZONE 'UTC')::date - 1, 1)");
        media.cleanup();
        assertEquals("1", one("SELECT count(*) FROM media.chat_daily"));
    }

    @Test
    void secondRunChangesNothing() throws Exception {
        file(alice, "chat", "approved", "media/" + alice + "/e.jpg", 1, true);
        store("media/tmp/orphan");
        journal("media/tmp/orphan", 30);
        UUID stuck = file(alice, "profile", "pending", "media/tmp/" + UUID.randomUUID(), 30, false);
        media.cleanup();
        String sql = "SELECT (SELECT count(*) FROM media.files) || '/' || (SELECT count(*) FROM media.storage_journal)";
        String before = one(sql);
        media.cleanup();
        assertEquals(before, one(sql));
        assertEquals("rejected", status(stuck));
    }

    // ---- DSGVO ----

    @Test
    void gdprExportHasNoStorageKeyAndDeleteIsIdempotent() throws Exception {
        UUID a = file(alice, "profile", "approved", "media/" + alice + "/a.jpg", 1, false);
        UUID chat = file(alice, "chat", "approved", "media/" + alice + "/c.jpg", 1, false);
        UUID other = file(bob, "profile", "approved", "media/" + bob + "/b.jpg", 1, false);
        exec("INSERT INTO media.chat_daily (owner_id, day, n) VALUES ('" + alice + "', (now() AT TIME ZONE 'UTC')::date, 1)");
        journal("media/" + alice + "/a.jpg", 1);
        MediaGdpr hook = new MediaGdpr(new yb.kernel.storage.LocalDiskStorage(storageDir.resolve("dev"), "media"));

        try (Connection c = module("media")) {
            c.setAutoCommit(false);
            var ex = hook.export(alice, c);
            assertEquals(2, ex.path("files").size());
            var f = ex.path("files").get(0);
            for (String k : List.of("id", "kind", "purpose", "status", "mime", "bytes", "duration_ms", "width", "height",
                    "created_at", "expires_at")) {
                assertTrue(f.has(k), k);
            }
            assertFalse(ex.toString().contains("storage"));
            assertFalse(ex.toString().contains("media/"));
            c.rollback();
        }
        for (int i = 0; i < 2; i++) {
            try (Connection c = module("media")) {
                c.setAutoCommit(false);
                hook.delete(alice, new DeleteOptions(true), c);
                c.commit();
            }
        }
        assertEquals("gone", status(a));
        assertEquals("gone", status(chat));
        assertFalse(stored("media/" + alice + "/a.jpg"));
        assertFalse(stored("media/" + alice + "/c.jpg"));
        assertEquals("0", one("SELECT count(*) FROM media.storage_journal"));
        assertEquals("0", one("SELECT count(*) FROM media.chat_daily WHERE owner_id = '" + alice + "'"));
        assertEquals("approved", status(other));
        assertTrue(stored("media/" + bob + "/b.jpg"));
    }

    // ---- Review-Fixes ----

    private void symlink(String key) throws Exception {
        Files.createDirectories(path(key).getParent());
        Files.createSymbolicLink(path(key), storageDir.resolve("target-" + UUID.randomUUID()));
    }

    @Test
    void rejectedFileWithFailingDeleteIsCleanedLater() throws Exception {
        String key = "media/tmp/" + UUID.randomUUID();
        UUID id = UUID.randomUUID();
        exec("INSERT INTO media.files (id, owner_id, kind, purpose, status, mime, bytes, duration_ms, storage_key, created_at) "
                + "VALUES ('" + id + "', '" + alice + "', 'photo', 'profile', 'pending', 'image/jpeg', 1, 0, '" + key
                + "', now() - interval '30 hours')");
        symlink(key);

        media.cleanup();

        assertEquals("rejected", status(id));
        assertEquals("NULL", one("SELECT coalesce(storage_key, 'NULL') FROM media.files WHERE id = '" + id + "'"));
        assertEquals("1", one("SELECT attempts FROM media.storage_journal WHERE storage_key = '" + key + "'"));

        Files.delete(path(key));
        exec("UPDATE media.storage_journal SET created_at = now() - interval '2 days'");
        media.cleanup();
        assertEquals("0", one("SELECT count(*) FROM media.storage_journal"));
    }

    @Test
    void failingEntriesDoNotStarveHealthyOnesAndGiveUpAfterTenAttempts() throws Exception {
        int old = MediaCleanup.batch;
        MediaCleanup.batch = 3;
        try {
            for (int i = 0; i < 5; i++) {
                String k = "media/tmp/fail" + i;
                symlink(k);
                journal(k, 30);
                exec("UPDATE media.storage_journal SET attempts = 5 WHERE storage_key = '" + k + "'");
            }
            store("media/tmp/healthy");
            journal("media/tmp/healthy", 30);
            store("media/tmp/gaveup");
            journal("media/tmp/gaveup", 30);
            exec("UPDATE media.storage_journal SET attempts = 10 WHERE storage_key = 'media/tmp/gaveup'");

            media.cleanup();

            assertFalse(stored("media/tmp/healthy"));
            assertEquals("0", one("SELECT count(*) FROM media.storage_journal WHERE storage_key = 'media/tmp/healthy'"));
            assertTrue(stored("media/tmp/gaveup"), "nach 10 Versuchen nicht mehr angefasst");
            assertEquals("1", one("SELECT count(*) FROM media.storage_journal WHERE storage_key = 'media/tmp/gaveup'"));
        } finally {
            MediaCleanup.batch = old;
        }
    }

    @Test
    void journalRejectsBadKeys() {
        for (String bad : List.of("tmp/x", "media/../x", "media/a b")) {
            org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                    () -> exec("INSERT INTO media.storage_journal (storage_key) VALUES ('" + bad + "')"), bad);
        }
    }

    @Test
    void expiredPendingChatWithScheduledJobStaysWithoutJobGoes() throws Exception {
        UUID withJob = file(alice, "chat", "pending", "media/tmp/" + UUID.randomUUID(), 1, true);
        scheduleTranscode(withJob);
        UUID without = file(alice, "chat", "pending", "media/tmp/" + UUID.randomUUID(), 1, true);
        media.cleanup();
        assertEquals("pending", status(withJob));
        assertEquals("gone", status(without));
    }
}
