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
import yb.kernel.module.Module;
import yb.kernel.module.ModuleException;
import yb.kernel.storage.LocalDiskStorage;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Upload, Budget, Tageslimit, Auslieferung mit Range, Löschen, Ports und GDPR-Hook (PR A). */
class MediaUploadTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path storageDir;

    Kernel kernel;
    HttpClient http;
    UUID alice;
    UUID bob;
    UUID admin;

    @BeforeEach
    void reset() throws Exception {
        resetDb();
        http = HttpClient.newHttpClient();
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
    }

    // ---- Aufbau ----

    private void start(String mediaJson) throws Exception {
        start(mediaJson, new TenantConfig.Storage("local", storageDir.toString()));
    }

    private void start(String mediaJson, TenantConfig.Storage storage) throws Exception {
        TenantConfig base = tenant("dev", List.of("auth", "media"));
        Map<String, JsonNode> cfg = mediaJson == null ? Map.of() : Map.of("media", JSON.readTree(mediaJson));
        TenantConfig t = new TenantConfig(base.slug(), base.name(), base.http(), base.db(), base.jobs(), base.ws(),
                base.texts(), base.modules(), cfg, null, storage);
        kernel = TestKernel.start(t, secrets(), crypto(), null, List.<Module>of(new StubAuth(), new StubSecurity(), new MediaModule(Transcoder.NOOP)));
        alice = user("alice", "user");
        bob = user("bob", "user");
        admin = user("adm", "admin");
    }

    private UUID user(String handle, String role) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO auth.users (handle, role) VALUES (?, ?) RETURNING id")) {
            p.setString(1, handle);
            p.setString(2, role);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static byte[] jpeg(int n) {
        byte[] b = new byte[n];
        b[0] = (byte) 0xFF;
        b[1] = (byte) 0xD8;
        b[2] = (byte) 0xFF;
        b[3] = (byte) 0xE0;
        for (int i = 4; i < n; i++) {
            b[i] = (byte) (i % 251);
        }
        return b;
    }

    private static byte[] ogg(int n) {
        byte[] b = jpeg(n);
        System.arraycopy("OggS".getBytes(StandardCharsets.ISO_8859_1), 0, b, 0, 4);
        return b;
    }

    private static byte[] ftyp(String brand, int n) {
        byte[] b = jpeg(n);
        byte[] head = ("\0\0\0\u0018ftyp" + brand).getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(head, 0, b, 0, head.length);
        return b;
    }

    private static byte[] png(int n) {
        byte[] b = jpeg(n);
        byte[] head = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        System.arraycopy(head, 0, b, 0, head.length);
        return b;
    }

    private String base() {
        return "http://127.0.0.1:" + kernel.port();
    }

    private HttpResponse<byte[]> send(HttpRequest.Builder b) throws Exception {
        return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> upload(UUID user, String query, byte[] body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + "/media/upload" + query))
                .header("Origin", ORIGIN).header("Accept", "application/json")
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (user != null) {
            b.header("X-Test-User", user.toString());
        }
        return send(b);
    }

    private HttpResponse<byte[]> get(UUID user, String id, String range) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + "/media/" + id))
                .header("Accept", "application/json");
        if (user != null) {
            b.header("X-Test-User", user.toString());
        }
        if (range != null) {
            b.header("Range", range);
        }
        return send(b);
    }

    private HttpResponse<byte[]> delete(UUID user, String id) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(base() + "/media/" + id + "/delete"))
                .header("Origin", ORIGIN).header("Accept", "application/json").header("X-Test-User", user.toString())
                .POST(HttpRequest.BodyPublishers.noBody()));
    }

    private static String code(HttpResponse<byte[]> r) throws Exception {
        return JSON.readTree(r.body()).path("code").asText();
    }

    private String uploadOk(UUID user, String query, byte[] body) throws Exception {
        HttpResponse<byte[]> r = upload(user, query, body);
        assertEquals(201, r.statusCode(), new String(r.body(), StandardCharsets.UTF_8));
        JsonNode j = JSON.readTree(r.body());
        assertEquals("pending", j.path("status").asText());
        return j.path("id").asText();
    }

    private String one(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private void exec(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private boolean stored(String id) {
        return Files.exists(storageDir.resolve("dev").resolve("media").resolve("tmp").resolve(id));
    }

    // ---- Upload ----

    @Test
    void uploadStoresPendingFileAndSchedulesJob() throws Exception {
        start(null);
        byte[] data = jpeg(5000);
        String id = uploadOk(alice, "?kind=photo&purpose=profile", data);

        assertEquals("pending", one("SELECT status FROM media.files WHERE id = '" + id + "'"));
        assertEquals("image/jpeg", one("SELECT mime FROM media.files WHERE id = '" + id + "'"));
        assertEquals("5000", one("SELECT bytes FROM media.files WHERE id = '" + id + "'"));
        assertEquals("0", one("SELECT duration_ms FROM media.files WHERE id = '" + id + "'"));
        assertEquals("media/tmp/" + id, one("SELECT storage_key FROM media.files WHERE id = '" + id + "'"));
        assertEquals(alice.toString(), one("SELECT owner_id FROM media.files WHERE id = '" + id + "'"));
        assertNull(one("SELECT expires_at FROM media.files WHERE id = '" + id + "'"));
        assertArrayEquals(data, Files.readAllBytes(storageDir.resolve("dev/media/tmp/" + id)));
        assertEquals("1", one("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'media.transcode' "
                + "AND task_instance = '" + id + "'"));
    }

    @Test
    void uploadNeedsLogin() throws Exception {
        start(null);
        assertEquals(401, upload(null, "?kind=photo&purpose=profile", jpeg(100)).statusCode());
        assertEquals("0", one("SELECT count(*) FROM media.files"));
    }

    @Test
    void badParametersAre400() throws Exception {
        start(null);
        for (String q : new String[]{"", "?kind=photo", "?purpose=profile", "?kind=doc&purpose=profile",
                "?kind=photo&purpose=public", "?kind=PHOTO&purpose=profile"}) {
            HttpResponse<byte[]> r = upload(alice, q, jpeg(100));
            assertEquals(400, r.statusCode(), q);
            assertEquals("media.bad_request", code(r), q);
        }
        assertEquals("0", one("SELECT count(*) FROM media.files"));
    }

    @Test
    void clientContentTypeIsIgnoredAndWrongTypeIs415() throws Exception {
        start(null);
        // Der Client behauptet image/jpeg, der Inhalt ist Text.
        HttpResponse<byte[]> r = send(HttpRequest.newBuilder(URI.create(base() + "/media/upload?kind=photo&purpose=profile"))
                .header("Origin", ORIGIN).header("Accept", "application/json").header("X-Test-User", alice.toString())
                .header("Content-Type", "image/jpeg")
                .POST(HttpRequest.BodyPublishers.ofString("<html><script>alert(1)</script></html>")));
        assertEquals(415, r.statusCode());
        assertEquals("media.unsupported_type", code(r));
        assertEquals(400, upload(alice, "?kind=photo&purpose=profile", new byte[0]).statusCode());
        assertEquals("0", one("SELECT count(*) FROM media.files"));
        assertFalse(Files.exists(storageDir.resolve("dev/media/tmp")) && Files.list(storageDir.resolve("dev/media/tmp")).findAny().isPresent());
    }

    @Test
    void heicIsRejected() throws Exception {
        start(null);
        for (String brand : new String[]{"heic", "heix", "mif1", "msf1"}) {
            HttpResponse<byte[]> r = upload(alice, "?kind=photo&purpose=profile", ftyp(brand, 2000));
            assertEquals(415, r.statusCode(), brand);
            assertEquals("media.unsupported_type", code(r), brand);
        }
    }

    @Test
    void kindAndContainerMustMatch() throws Exception {
        start(null);
        assertEquals(415, upload(alice, "?kind=audio&purpose=profile", png(2000)).statusCode());
        assertEquals(415, upload(alice, "?kind=video&purpose=profile", jpeg(2000)).statusCode());
        assertEquals(415, upload(alice, "?kind=audio&purpose=profile", ftyp("isom", 2000)).statusCode());
        assertEquals(415, upload(alice, "?kind=video&purpose=profile", ogg(2000)).statusCode());
        assertEquals(415, upload(alice, "?kind=photo&purpose=profile", ogg(2000)).statusCode());
        assertEquals("0", one("SELECT count(*) FROM media.files"));
        // Passende Container gehen durch und bekommen ihren MIME-Typ.
        String a = uploadOk(alice, "?kind=audio&purpose=profile", ogg(2000));
        String v = uploadOk(alice, "?kind=video&purpose=profile", ftyp("isom", 2000));
        String p = uploadOk(alice, "?kind=photo&purpose=profile", png(2000));
        assertEquals("audio/ogg", one("SELECT mime FROM media.files WHERE id = '" + a + "'"));
        assertEquals("video/mp4", one("SELECT mime FROM media.files WHERE id = '" + v + "'"));
        assertEquals("image/png", one("SELECT mime FROM media.files WHERE id = '" + p + "'"));
    }

    @Test
    void tooLargeUploadIs413BeforeAnythingIsStored() throws Exception {
        start("{\"maxUploadBytes\":1000}");
        HttpResponse<byte[]> r = upload(alice, "?kind=photo&purpose=profile", jpeg(1001));
        assertEquals(413, r.statusCode());
        assertEquals("http.too_large", code(r));
        assertEquals("0", one("SELECT count(*) FROM media.files"));
        uploadOk(alice, "?kind=photo&purpose=profile", jpeg(1000));
    }

    // ---- Budget ----

    @Test
    void profileBudgetIs413AndDeletesTheStoredFile() throws Exception {
        start("{\"profileBudgetBytes\":10000}");
        uploadOk(alice, "?kind=photo&purpose=profile", jpeg(6000));
        HttpResponse<byte[]> r = upload(alice, "?kind=photo&purpose=profile", jpeg(4001));
        assertEquals(413, r.statusCode());
        assertEquals("media.budget_exceeded", code(r));
        assertEquals("1", one("SELECT count(*) FROM media.files"));
        assertEquals(1, Files.list(storageDir.resolve("dev/media/tmp")).count());
        // Genau bis zur Grenze geht.
        uploadOk(alice, "?kind=photo&purpose=profile", jpeg(4000));
        // Das Budget gilt pro User, und chat zählt nicht.
        uploadOk(bob, "?kind=photo&purpose=profile", jpeg(9000));
        uploadOk(alice, "?kind=photo&purpose=chat", jpeg(9000));
    }

    @Test
    void rejectedFilesDoNotCountButPendingAndApprovedDo() throws Exception {
        start("{\"profileBudgetBytes\":10000}");
        String a = uploadOk(alice, "?kind=photo&purpose=profile", jpeg(6000));
        assertEquals(413, upload(alice, "?kind=photo&purpose=profile", jpeg(6000)).statusCode());
        exec("UPDATE media.files SET status = 'approved' WHERE id = '" + a + "'");
        assertEquals(413, upload(alice, "?kind=photo&purpose=profile", jpeg(6000)).statusCode());
        exec("UPDATE media.files SET status = 'rejected' WHERE id = '" + a + "'");
        uploadOk(alice, "?kind=photo&purpose=profile", jpeg(6000));
    }

    @Test
    void parallelUploadsCannotExceedTheBudget() throws Exception {
        start("{\"profileBudgetBytes\":100000}");
        // 4 parallele Uploads à 40000 Bytes: höchstens 2 passen ins Budget.
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Integer>> calls = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                calls.add(() -> upload(alice, "?kind=photo&purpose=profile", jpeg(40000)).statusCode());
            }
            int ok = 0;
            int over = 0;
            for (Future<Integer> f : pool.invokeAll(calls)) {
                int s = f.get();
                if (s == 201) {
                    ok++;
                } else {
                    assertEquals(413, s);
                    over++;
                }
            }
            assertEquals(2, ok);
            assertEquals(2, over);
        } finally {
            pool.shutdownNow();
        }
        assertEquals("80000", one("SELECT sum(bytes) FROM media.files"));
        assertEquals(2, Files.list(storageDir.resolve("dev/media/tmp")).count());
    }

    @Test
    void deleteFreesTheBudgetAndTheFile() throws Exception {
        start("{\"profileBudgetBytes\":10000}");
        String id = uploadOk(alice, "?kind=photo&purpose=profile", jpeg(9000));
        assertEquals(413, upload(alice, "?kind=photo&purpose=profile", jpeg(9000)).statusCode());
        assertTrue(stored(id));

        assertEquals(204, delete(alice, id).statusCode());
        assertFalse(stored(id));
        assertEquals("0", one("SELECT count(*) FROM media.files"));
        assertEquals(404, get(alice, id, null).statusCode());
        uploadOk(alice, "?kind=photo&purpose=profile", jpeg(9000));
        // Ein zweites Löschen ist 404.
        assertEquals(404, delete(alice, id).statusCode());
    }

    @Test
    void onlyTheOwnerCanDelete() throws Exception {
        start(null);
        String id = uploadOk(alice, "?kind=photo&purpose=profile", jpeg(500));
        HttpResponse<byte[]> r = delete(bob, id);
        assertEquals(404, r.statusCode());
        assertEquals("media.not_found", code(r));
        assertEquals(404, delete(admin, id).statusCode());
        assertEquals("1", one("SELECT count(*) FROM media.files"));
        assertTrue(stored(id));
        assertEquals(404, delete(alice, "not-a-uuid").statusCode());
    }

    // ---- Chat ----

    @Test
    void chatDailyLimitIs429AndSetsExpiry() throws Exception {
        start("{\"chatDailyUploads\":2,\"chatRetentionDays\":3}");
        String id = uploadOk(alice, "?kind=photo&purpose=chat", jpeg(500));
        uploadOk(alice, "?kind=photo&purpose=chat", jpeg(500));
        HttpResponse<byte[]> r = upload(alice, "?kind=photo&purpose=chat", jpeg(500));
        assertEquals(429, r.statusCode());
        assertEquals("media.daily_limit", code(r));
        assertEquals("2", one("SELECT count(*) FROM media.files"));
        assertEquals(2, Files.list(storageDir.resolve("dev/media/tmp")).count());
        // Pro User, und profile zählt nicht.
        uploadOk(bob, "?kind=photo&purpose=chat", jpeg(500));
        uploadOk(alice, "?kind=photo&purpose=profile", jpeg(500));
        // expires_at = jetzt + 3 Tage
        assertEquals("t", one("SELECT (expires_at > now() + interval '2 days 23 hours' AND expires_at < now() + interval '3 days 1 hour') "
                + "FROM media.files WHERE id = '" + id + "'"));
        // Gestern zählt nicht mehr.
        exec("UPDATE media.chat_daily SET day = day - 1 WHERE owner_id = '" + alice + "'");
        uploadOk(alice, "?kind=photo&purpose=chat", jpeg(500));
    }

    // ---- Auslieferung ----

    @Test
    void pendingFileIsInvisibleToOthers() throws Exception {
        start(null);
        byte[] data = jpeg(3000);
        String id = uploadOk(alice, "?kind=photo&purpose=profile", data);

        HttpResponse<byte[]> r = get(bob, id, null);
        assertEquals(404, r.statusCode());
        assertEquals("media.not_found", code(r));
        // Gleiche Antwort wie für eine Datei, die es nicht gibt.
        HttpResponse<byte[]> none = get(bob, UUID.randomUUID().toString(), null);
        assertEquals(404, none.statusCode());
        assertEquals("media.not_found", code(none));
        assertEquals(401, get(null, id, null).statusCode());
        assertEquals(404, get(bob, "nope", null).statusCode());

        // Besitzer sieht sie, mit den Auslieferungs-Headern.
        HttpResponse<byte[]> own = get(alice, id, null);
        assertEquals(200, own.statusCode());
        assertArrayEquals(data, own.body());
        assertEquals("image/jpeg", own.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("inline", own.headers().firstValue("Content-Disposition").orElseThrow());
        assertEquals("private, no-store", own.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("nosniff", own.headers().firstValue("X-Content-Type-Options").orElseThrow());
        assertEquals("3000", own.headers().firstValue("Content-Length").orElseThrow());
    }

    @Test
    void adminSeesPendingAndRejectedButNotAUserOfTheSameName() throws Exception {
        start(null);
        String id = uploadOk(alice, "?kind=photo&purpose=profile", jpeg(1000));
        assertEquals(200, get(admin, id, null).statusCode());
        exec("UPDATE media.files SET status = 'rejected' WHERE id = '" + id + "'");
        assertEquals(200, get(admin, id, null).statusCode());
        assertEquals(404, get(bob, id, null).statusCode());
        UUID owner = user("boss", "owner");
        assertEquals(200, get(owner, id, null).statusCode());
    }

    @Test
    void approvedFileIsVisibleToEveryLoggedInUser() throws Exception {
        start(null);
        byte[] data = jpeg(1000);
        String id = uploadOk(alice, "?kind=photo&purpose=profile", data);
        exec("UPDATE media.files SET status = 'approved' WHERE id = '" + id + "'");
        HttpResponse<byte[]> r = get(bob, id, null);
        assertEquals(200, r.statusCode());
        assertArrayEquals(data, r.body());
        assertEquals(401, get(null, id, null).statusCode());
    }

    @Test
    void expiredFileIs410ForEveryoneWhoMaySeeIt() throws Exception {
        start(null);
        String id = uploadOk(alice, "?kind=photo&purpose=profile", jpeg(1000));
        exec("UPDATE media.files SET status = 'approved' WHERE id = '" + id + "'");
        assertEquals(200, get(bob, id, null).statusCode());
        exec("UPDATE media.files SET expires_at = now() - interval '1 second' WHERE id = '" + id + "'");
        HttpResponse<byte[]> r = get(bob, id, null);
        assertEquals(410, r.statusCode());
        assertEquals("media.expired", code(r));
        assertEquals(410, get(alice, id, null).statusCode());
        // Eine nicht freigegebene abgelaufene Datei verrät nichts: 404.
        exec("UPDATE media.files SET status = 'pending' WHERE id = '" + id + "'");
        assertEquals(404, get(bob, id, null).statusCode());
    }

    @Test
    void rangeRequestsReturn206() throws Exception {
        start(null);
        byte[] data = ogg(10000);
        String id = uploadOk(alice, "?kind=audio&purpose=profile", data);

        HttpResponse<byte[]> r = get(alice, id, "bytes=100-199");
        assertEquals(206, r.statusCode());
        assertEquals("bytes 100-199/10000", r.headers().firstValue("Content-Range").orElseThrow());
        assertEquals("100", r.headers().firstValue("Content-Length").orElseThrow());
        assertEquals("bytes", r.headers().firstValue("Accept-Ranges").orElseThrow());
        assertEquals("audio/ogg", r.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("inline", r.headers().firstValue("Content-Disposition").orElseThrow());
        assertEquals("nosniff", r.headers().firstValue("X-Content-Type-Options").orElseThrow());
        assertArrayEquals(java.util.Arrays.copyOfRange(data, 100, 200), r.body());

        r = get(alice, id, "bytes=9900-");
        assertEquals(206, r.statusCode());
        assertEquals("bytes 9900-9999/10000", r.headers().firstValue("Content-Range").orElseThrow());
        assertArrayEquals(java.util.Arrays.copyOfRange(data, 9900, 10000), r.body());

        r = get(alice, id, "bytes=-50");
        assertEquals(206, r.statusCode());
        assertEquals("bytes 9950-9999/10000", r.headers().firstValue("Content-Range").orElseThrow());
        assertArrayEquals(java.util.Arrays.copyOfRange(data, 9950, 10000), r.body());

        r = get(alice, id, "bytes=0-0");
        assertEquals(206, r.statusCode());
        assertEquals(1, r.body().length);
    }

    @Test
    void rangeWorksForPhotosAndVideosToo() throws Exception {
        start(null);
        byte[] photo = jpeg(2000);
        byte[] video = ftyp("isom", 2000);
        String p = uploadOk(alice, "?kind=photo&purpose=profile", photo);
        String v = uploadOk(alice, "?kind=video&purpose=profile", video);
        HttpResponse<byte[]> r = get(alice, p, "bytes=10-19");
        assertEquals(206, r.statusCode());
        assertEquals("bytes 10-19/2000", r.headers().firstValue("Content-Range").orElseThrow());
        assertArrayEquals(java.util.Arrays.copyOfRange(photo, 10, 20), r.body());
        r = get(alice, v, "bytes=1000-1999");
        assertEquals(206, r.statusCode());
        assertEquals("video/mp4", r.headers().firstValue("Content-Type").orElseThrow());
        assertArrayEquals(java.util.Arrays.copyOfRange(video, 1000, 2000), r.body());
    }

    @Test
    void unsatisfiableRangeIs416AndBrokenRangeIsIgnored() throws Exception {
        start(null);
        byte[] data = ogg(1000);
        String id = uploadOk(alice, "?kind=audio&purpose=profile", data);
        HttpResponse<byte[]> r = get(alice, id, "bytes=1000-");
        assertEquals(416, r.statusCode());
        assertEquals("bytes */1000", r.headers().firstValue("Content-Range").orElseThrow());
        for (String ignored : new String[]{"bytes=0-1,5-6", "items=0-1", "bytes=abc", "bytes=5-2"}) {
            r = get(alice, id, ignored);
            assertEquals(200, r.statusCode(), ignored);
            assertArrayEquals(data, r.body(), ignored);
        }
        // Range auf einer unsichtbaren Datei verrät nichts.
        assertEquals(404, get(bob, id, "bytes=0-1").statusCode());
    }

    // ---- Budget-Anzeige ----

    @Test
    void budgetShowsOnlyOwnProfileUsage() throws Exception {
        start(null);
        String a = uploadOk(alice, "?kind=photo&purpose=profile", jpeg(500));
        uploadOk(alice, "?kind=photo&purpose=chat", jpeg(700));   // Chat zählt nicht
        uploadOk(bob, "?kind=photo&purpose=profile", jpeg(900));
        String au = uploadOk(alice, "?kind=audio&purpose=profile", ogg(300));
        exec("UPDATE media.files SET duration_ms = 12000 WHERE id = '" + au + "'");
        exec("UPDATE media.files SET status = 'rejected' WHERE id = '" + a + "'");   // abgelehnt zählt nicht
        HttpResponse<byte[]> r = send(HttpRequest.newBuilder(URI.create(base() + "/media/budget"))
                .header("Accept", "application/json").header("X-Test-User", alice.toString()).GET());
        assertEquals(200, r.statusCode());
        assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(""));
        JsonNode j = JSON.readTree(r.body());
        assertEquals(300, j.path("usedBytes").asLong());
        assertEquals(10485760, j.path("budgetBytes").asLong());
        assertEquals(12000, j.path("audioMs").asLong());
        assertEquals(60000, j.path("audioMaxMs").asLong());
        assertEquals(0, j.path("videoMs").asLong());
        assertEquals(15000, j.path("videoMaxMs").asLong());
        HttpResponse<byte[]> anon = send(HttpRequest.newBuilder(URI.create(base() + "/media/budget"))
                .header("Accept", "application/json").GET());
        assertEquals(401, anon.statusCode());
    }

    // ---- Ports ----

    @Test
    void fileInfoAndClaimPorts() throws Exception {
        start(null);
        String id = uploadOk(alice, "?kind=photo&purpose=profile", jpeg(500));
        String chat = uploadOk(alice, "?kind=photo&purpose=chat", jpeg(500));
        try (Connection c = superuser()) {
            try (PreparedStatement p = c.prepareStatement("SELECT owner_id, kind, purpose, status, expires_at FROM media.file_info(?)")) {
                p.setObject(1, UUID.fromString(id));
                try (ResultSet rs = p.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(alice, rs.getObject(1, UUID.class));
                    assertEquals("photo", rs.getString(2));
                    assertEquals("profile", rs.getString(3));
                    assertEquals("pending", rs.getString(4));
                    assertNull(rs.getObject(5));
                    assertFalse(rs.next());
                }
                p.setObject(1, UUID.randomUUID());
                try (ResultSet rs = p.executeQuery()) {
                    assertFalse(rs.next());
                }
            }
            assertTrue(claim(c, id, alice, "profile"));
            assertFalse(claim(c, id, bob, "profile"), "fremder User");
            assertFalse(claim(c, id, alice, "chat"), "falscher Zweck");
            assertFalse(claim(c, UUID.randomUUID().toString(), alice, "profile"), "unbekannte Datei");
            assertFalse(claim(c, id, null, "profile"), "kein User");
            assertTrue(claim(c, chat, alice, "chat"));

            exec("UPDATE media.files SET status = 'approved' WHERE id = '" + id + "'");
            assertTrue(claim(c, id, alice, "profile"));
            exec("UPDATE media.files SET status = 'rejected' WHERE id = '" + id + "'");
            assertFalse(claim(c, id, alice, "profile"), "abgelehnt");
            exec("UPDATE media.files SET expires_at = now() - interval '1 minute' WHERE id = '" + chat + "'");
            assertFalse(claim(c, chat, alice, "chat"), "abgelaufen");
        }
    }

    private static boolean claim(Connection c, String id, UUID user, String purpose) throws Exception {
        try (PreparedStatement p = c.prepareStatement("SELECT media.claim(?, ?, ?)")) {
            p.setObject(1, UUID.fromString(id));
            p.setObject(2, user);
            p.setString(3, purpose);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    @Test
    void portsAreNotCallableByPublic() throws Exception {
        start(null);
        // Der Kernel hat nach dem Start nur die Ports freigegeben, die ein Modul in dbUses nennt: media selbst nicht.
        try (Connection c = module("media"); Statement s = c.createStatement()) {
            for (String call : new String[]{"SELECT * FROM media.file_info(gen_random_uuid())",
                    "SELECT media.claim(gen_random_uuid(), gen_random_uuid(), 'profile')"}) {
                var e = assertThrows(java.sql.SQLException.class, () -> s.execute(call));
                assertEquals("42501", e.getSQLState(), call);
            }
        }
    }

    // ---- GDPR ----

    @Test
    void gdprHookExportsAndDeletesIdempotently() throws Exception {
        start(null);
        String a = uploadOk(alice, "?kind=photo&purpose=profile", jpeg(500));
        String b = uploadOk(alice, "?kind=audio&purpose=chat", ogg(500));
        String other = uploadOk(bob, "?kind=photo&purpose=profile", jpeg(500));
        MediaGdpr hook = new MediaGdpr(new LocalDiskStorage(storageDir.resolve("dev"), "media"));

        try (Connection c = module("media")) {
            c.setAutoCommit(false);
            JsonNode ex = hook.export(alice, c);
            assertEquals(2, ex.path("files").size());
            JsonNode f = ex.path("files").get(0);
            assertEquals(a, f.path("id").asText());
            assertEquals("photo", f.path("kind").asText());
            assertEquals("profile", f.path("purpose").asText());
            assertEquals("pending", f.path("status").asText());
            assertEquals(500, f.path("bytes").asLong());
            assertNotNull(f.path("created_at").asText(null));
            assertFalse(ex.toString().contains("storage"), "kein Storage-Key im Export");
            c.rollback();
        }
        for (int i = 0; i < 2; i++) {
            try (Connection c = module("media")) {
                c.setAutoCommit(false);
                hook.delete(alice, new yb.kernel.gdpr.DeleteOptions(true), c);
                c.commit();
            }
        }
        assertEquals("0", one("SELECT count(*) FROM media.files WHERE owner_id = '" + alice + "'"));
        assertFalse(stored(a));
        assertFalse(stored(b));
        assertEquals("1", one("SELECT count(*) FROM media.files"));
        assertTrue(stored(other));
    }

    // ---- Review-Fixes ----

    @Test
    void uploadDeleteRepeatCannotExceedTheDailyLimit() throws Exception {
        start("{\"chatDailyUploads\":2}");
        for (int i = 0; i < 2; i++) {
            String id = uploadOk(alice, "?kind=photo&purpose=chat", jpeg(500));
            assertEquals(204, delete(alice, id).statusCode());
        }
        HttpResponse<byte[]> r = upload(alice, "?kind=photo&purpose=chat", jpeg(500));
        assertEquals(429, r.statusCode());
        assertEquals("media.daily_limit", code(r));
        assertEquals("0", one("SELECT count(*) FROM media.files"));
        assertEquals("2", one("SELECT n FROM media.chat_daily WHERE owner_id = '" + alice + "'"));
    }

    @Test
    void rejectedUploadsWriteNothingToStorage() throws Exception {
        start("{\"profileBudgetBytes\":1000,\"chatDailyUploads\":1}");
        assertEquals(413, upload(alice, "?kind=photo&purpose=profile", jpeg(1001)).statusCode());
        uploadOk(alice, "?kind=photo&purpose=chat", jpeg(500));
        java.nio.file.Path tmp = storageDir.resolve("dev/media/tmp");
        long before = Files.list(tmp).count();
        assertEquals(429, upload(alice, "?kind=photo&purpose=chat", jpeg(500)).statusCode());
        assertEquals(before, Files.list(tmp).count());
        uploadOk(bob, "?kind=photo&purpose=profile", jpeg(1000));
        assertEquals(413, upload(bob, "?kind=photo&purpose=profile", jpeg(4)).statusCode());
        assertEquals(before + 1, Files.list(tmp).count(), "nur die erfolgreichen Uploads liegen im Storage");
    }

    @Test
    void emptyBodyIs400() throws Exception {
        start(null);
        HttpResponse<byte[]> r = upload(alice, "?kind=photo&purpose=profile", new byte[0]);
        assertEquals(400, r.statusCode());
        assertEquals("media.bad_request", code(r));
    }

    @Test
    void chatFilesArePrivateEvenWhenApproved() throws Exception {
        start(null);
        String chat = uploadOk(alice, "?kind=photo&purpose=chat", jpeg(500));
        String profile = uploadOk(alice, "?kind=photo&purpose=profile", jpeg(500));
        exec("UPDATE media.files SET status = 'approved'");
        assertEquals(404, get(bob, chat, null).statusCode());
        assertEquals(200, get(bob, profile, null).statusCode());
        assertEquals(200, get(alice, chat, null).statusCode());
        assertEquals(200, get(admin, chat, null).statusCode());
    }

    @Test
    void cacheControlDependsOnStatusAndExpiry() throws Exception {
        start(null);
        String p = uploadOk(alice, "?kind=photo&purpose=profile", jpeg(500));
        String chat = uploadOk(alice, "?kind=photo&purpose=chat", jpeg(500));
        assertEquals("private, no-store", get(alice, p, null).headers().firstValue("Cache-Control").orElseThrow());
        exec("UPDATE media.files SET status = 'approved'");
        assertEquals("private, max-age=3600", get(bob, p, null).headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("private, no-store", get(alice, chat, null).headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("private, no-store", get(alice, chat, "bytes=0-9").headers().firstValue("Cache-Control").orElseThrow());
    }

    @Test
    void reserveIsNotExecutableByPublic() throws Exception {
        start(null);
        String sig = "media.reserve(uuid, uuid, text, text, bigint, text, text, bigint, int, int)";
        assertEquals("f", one("SELECT has_function_privilege('yb_kernel', '" + sig + "', 'EXECUTE')"));
        assertEquals("t", one("SELECT has_function_privilege('media', '" + sig + "', 'EXECUTE')"));
        assertEquals("f", one("SELECT has_function_privilege('auth', '" + sig + "', 'EXECUTE')"));
    }

    // ---- Konfiguration ----

    @Test
    void invalidConfigIsAStartError() throws Exception {
        for (String bad : new String[]{"{\"maxUploadBytes\":0}", "{\"maxUploadBytes\":4294967297}",
                "{\"profileBudgetBytes\":-1}", "{\"chatDailyUploads\":0}", "{\"chatRetentionDays\":\"7\"}",
                "{\"profileVideoMaxMs\":1.5}", "{\"profileAudioMaxMs\":0}"}) {
            assertThrows(ModuleException.class, () -> start(bad), bad);
            resetDb();
        }
    }

    @Test
    void maxUploadBytesOfFourGiBIsAllowed() throws Exception {
        start("{\"maxUploadBytes\":4294967296}");
    }

    @Test
    void missingStorageIsAStartError() {
        assertThrows(ModuleException.class, () -> start(null, null));
    }

    // ---- share (Chat-Dateien für die Gegenseite) ----

    /** Ruft den Port als {@code owner} auf (Superuser, {@code app.user_id} gesetzt: der Port prüft den User der tx). */
    private boolean share(UUID owner, String file, UUID viewer) throws Exception {
        try (Connection c = superuser()) {
            c.setAutoCommit(false);
            try (PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', ?, true)")) {
                p.setString(1, owner == null ? "" : owner.toString());
                p.execute();
            }
            try (PreparedStatement p = c.prepareStatement("SELECT media.share(?, ?)")) {
                p.setObject(1, UUID.fromString(file));
                p.setObject(2, viewer);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    boolean r = rs.getBoolean(1);
                    c.commit();
                    return r;
                }
            }
        }
    }

    @Test
    void sharePortOnlyForOwnApprovedLiveChatFile() throws Exception {
        start(null);
        UUID carol = user("carol", "user");
        String chat = uploadOk(alice, "?kind=photo&purpose=chat", jpeg(500));
        assertFalse(share(alice, chat, bob), "noch pending");
        exec("UPDATE media.files SET status = 'approved' WHERE id = '" + chat + "'");
        assertFalse(share(bob, chat, carol), "nicht der Besitzer");
        assertFalse(share(null, chat, bob), "kein User in der tx");
        assertFalse(share(alice, chat, alice), "an sich selbst");
        assertFalse(share(alice, chat, null), "ohne Betrachter");
        assertFalse(share(alice, chat, UUID.randomUUID()), "unbekannter Betrachter");
        assertFalse(share(alice, UUID.randomUUID().toString(), bob), "unbekannte Datei");
        assertEquals("0", one("SELECT count(*) FROM media.shares"));
        assertTrue(share(alice, chat, bob));
        assertTrue(share(alice, chat, bob), "idempotent");
        assertEquals("1", one("SELECT count(*) FROM media.shares"));

        String profile = uploadOk(alice, "?kind=photo&purpose=profile", jpeg(500));
        exec("UPDATE media.files SET status = 'approved' WHERE id = '" + profile + "'");
        assertFalse(share(alice, profile, bob), "Profil-Dateien sind schon offen");
        String old = uploadOk(alice, "?kind=photo&purpose=chat", jpeg(500));
        exec("UPDATE media.files SET status = 'approved', expires_at = now() - interval '1 minute' WHERE id = '" + old + "'");
        assertFalse(share(alice, old, bob), "abgelaufen");
        assertEquals("1", one("SELECT count(*) FROM media.shares"));
        // Der Port ist für die Rolle media (und PUBLIC) nicht ausführbar: nur Module mit dbUses bekommen ihn.
        try (Connection c = module("media"); Statement s = c.createStatement()) {
            assertEquals("42501", assertThrows(java.sql.SQLException.class,
                    () -> s.executeQuery("SELECT media.share(gen_random_uuid(), gen_random_uuid())")).getSQLState());
        }
    }

    @Test
    void sharedViewerSeesApprovedChatFileUntilItExpires() throws Exception {
        start(null);
        UUID carol = user("carol", "user");
        byte[] data = jpeg(700);
        String chat = uploadOk(alice, "?kind=photo&purpose=chat", data);
        exec("UPDATE media.files SET status = 'approved' WHERE id = '" + chat + "'");
        assertEquals(404, get(bob, chat, null).statusCode());
        assertTrue(share(alice, chat, bob));
        HttpResponse<byte[]> r = get(bob, chat, null);
        assertEquals(200, r.statusCode());
        assertEquals("private, no-store", r.headers().firstValue("Cache-Control").orElse(null));
        assertEquals(206, get(bob, chat, "bytes=0-9").statusCode());
        assertEquals(404, get(carol, chat, null).statusCode(), "ohne Share weiter 404");
        assertEquals(200, get(alice, chat, null).statusCode());
        // Share gilt nur für freigegebene Dateien: abgelehnt oder zurück auf pending ist wieder 404.
        exec("UPDATE media.files SET status = 'rejected' WHERE id = '" + chat + "'");
        assertEquals(404, get(bob, chat, null).statusCode());
        exec("UPDATE media.files SET status = 'approved', expires_at = now() - interval '1 minute' WHERE id = '" + chat + "'");
        assertEquals(404, get(bob, chat, null).statusCode(), "abgelaufen: für Betrachter 404");
        assertEquals(410, get(alice, chat, null).statusCode(), "für den Besitzer 410");
        // Ohne Ablauf wieder sichtbar, und Löschen der Datei nimmt den Share mit (Cascade).
        exec("UPDATE media.files SET expires_at = NULL WHERE id = '" + chat + "'");
        assertEquals(200, get(bob, chat, null).statusCode());
        assertEquals(204, delete(alice, chat).statusCode());
        assertEquals("0", one("SELECT count(*) FROM media.shares"));
        assertEquals(404, get(bob, chat, null).statusCode());
    }

    @Test
    void gdprDeleteRemovesSharesAsViewer() throws Exception {
        start(null);
        String chat = uploadOk(alice, "?kind=photo&purpose=chat", jpeg(500));
        exec("UPDATE media.files SET status = 'approved' WHERE id = '" + chat + "'");
        assertTrue(share(alice, chat, bob));
        MediaGdpr hook = new MediaGdpr(new LocalDiskStorage(storageDir.resolve("dev"), "media"));
        try (Connection c = module("media")) {
            c.setAutoCommit(false);
            hook.delete(bob, new yb.kernel.gdpr.DeleteOptions(true), c);
            hook.delete(bob, new yb.kernel.gdpr.DeleteOptions(true), c);
            c.commit();
        }
        assertEquals("0", one("SELECT count(*) FROM media.shares"));
        assertEquals("1", one("SELECT count(*) FROM media.files"), "Datei des Besitzers bleibt");
    }

    private boolean unshare(UUID owner, String file, UUID viewer) throws Exception {
        try (Connection c = superuser()) {
            c.setAutoCommit(false);
            try (PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', ?, true)")) {
                p.setString(1, owner == null ? "" : owner.toString());
                p.execute();
            }
            try (PreparedStatement p = c.prepareStatement("SELECT media.unshare(?, ?)")) {
                p.setObject(1, UUID.fromString(file));
                p.setObject(2, viewer);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    boolean r = rs.getBoolean(1);
                    c.commit();
                    return r;
                }
            }
        }
    }

    @Test
    void unshareOnlyByOwnerAndShareExpiryIsChecked() throws Exception {
        start(null);
        String chat = uploadOk(alice, "?kind=photo&purpose=chat", jpeg(500));
        exec("UPDATE media.files SET status = 'approved' WHERE id = '" + chat + "'");
        assertTrue(share(alice, chat, bob));
        assertNotNull(one("SELECT expires_at::text FROM media.shares"), "Share erbt den Ablauf der Datei");
        assertEquals(200, get(bob, chat, null).statusCode());
        assertFalse(unshare(bob, chat, bob), "nicht der Besitzer");
        assertFalse(unshare(null, chat, bob), "kein User in der tx");
        assertEquals(200, get(bob, chat, null).statusCode());
        assertTrue(unshare(alice, chat, bob));
        assertFalse(unshare(alice, chat, bob), "zweites Mal nichts");
        assertEquals(404, get(bob, chat, null).statusCode());
        assertTrue(share(alice, chat, bob));
        exec("UPDATE media.shares SET expires_at = now() - interval '1 minute'");
        assertEquals(404, get(bob, chat, null).statusCode(), "Share abgelaufen");
        assertTrue(share(alice, chat, bob), "erneutes Freigeben setzt den Ablauf neu");
        assertEquals(200, get(bob, chat, null).statusCode());
    }
}
