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

import java.io.ByteArrayInputStream;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Upload, Budget, Auslieferung, Löschen, Ports und DSGVO des Moduls media (Vertrag PR A, Handoff 14). */
class MediaSpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PROBLEM = "application/problem+json";
    private static final long MAX_UPLOAD = 100_000;
    private static final long BUDGET = 50_000;
    private static final int DAILY = 3;
    private static final int RETENTION_DAYS = 7;

    /** Hält den ModuleContext, damit der Test an den GdprService kommt. */
    static final class Probe implements Module {
        final AtomicReference<ModuleContext> ctx = new AtomicReference<>();

        @Override
        public String name() {
            return "probe";
        }

        @Override
        public void start(ModuleContext c) {
            ctx.set(c);
        }
    }

    @TempDir
    Path storageRoot;

    Kernel kernel;
    HttpClient http;
    Probe probe;

    @BeforeEach
    void setUp() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        probe = new Probe();
        TenantConfig base = tenant("dev", List.of("auth", "media", "probe"), new TenantConfig.Limits(200, 50, 50));
        Map<String, JsonNode> cfg = new HashMap<>();
        cfg.put("media", JSON.readTree("{\"maxUploadBytes\":" + MAX_UPLOAD + ",\"profileBudgetBytes\":" + BUDGET
                + ",\"chatDailyUploads\":" + DAILY + ",\"chatRetentionDays\":" + RETENTION_DAYS + "}"));
        TenantConfig t = new TenantConfig(base.slug(), base.name(), base.http(), base.db(), base.jobs(), base.ws(),
                base.texts(), base.modules(), cfg, null, new TenantConfig.Storage("local", storageRoot.toString()));
        kernel = TestKernel.start(t, secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), new StubSecurity(), new MediaModule(Transcoder.NOOP), probe));
    }

    @AfterEach
    void tearDown() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
    }

    // ---- Testdateien ----

    private static byte[] file(int size, int... prefix) {
        byte[] b = new byte[size];
        for (int i = 0; i < size; i++) {
            b[i] = (byte) (i % 251);
        }
        for (int i = 0; i < prefix.length; i++) {
            b[i] = (byte) prefix[i];
        }
        return b;
    }

    private static byte[] withAscii(int size, int offset, String s, int... prefix) {
        byte[] b = file(size, prefix);
        byte[] a = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(a, 0, b, offset, a.length);
        return b;
    }

    private static byte[] jpeg(int size) {
        return file(size, 0xFF, 0xD8, 0xFF, 0xE0);
    }

    private static byte[] png(int size) {
        return file(size, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A);
    }

    private static byte[] webp(int size) {
        return withAscii(size, 8, "WEBP", 'R', 'I', 'F', 'F');
    }

    private static byte[] ogg(int size) {
        return file(size, 'O', 'g', 'g', 'S', 0, 2);
    }

    private static byte[] ftyp(int size, String brand) {
        byte[] b = withAscii(size, 4, "ftyp", 0, 0, 0, 0x18);
        byte[] a = brand.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(a, 0, b, 8, a.length);
        return b;
    }

    // ---- DB-Helfer (Superuser) ----

    private static String one(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? (rs.getObject(1) instanceof Boolean bo ? bo.toString() : rs.getString(1)) : null;
        }
    }

    private static void exec(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long count(String where) throws Exception {
        return Long.parseLong(one("SELECT count(*) FROM media.files WHERE " + where));
    }

    private static String col(String col, String id) throws Exception {
        return one("SELECT " + col + " FROM media.files WHERE id = '" + id + "'");
    }

    private static UUID user(String role) throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO auth.users (id, handle, role) VALUES ('" + id + "', 'u" + id.toString().substring(0, 8)
                + "', '" + role + "')");
        return id;
    }

    private static UUID user() throws Exception {
        return user("user");
    }

    private Path mediaDir() {
        return storageRoot.resolve("dev").resolve("media");
    }

    private Path stored(String id) {
        return mediaDir().resolve("tmp").resolve(id);
    }

    private long storedFiles() throws Exception {
        if (!Files.exists(mediaDir())) {
            return 0;
        }
        try (var s = Files.walk(mediaDir())) {
            return s.filter(Files::isRegularFile).count();
        }
    }

    // ---- HTTP-Helfer ----

    private HttpResponse<byte[]> send(HttpRequest.Builder b) throws Exception {
        return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpRequest.Builder req(String path, UUID user) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", PROBLEM + ", */*;q=0.1");
        if (user != null) {
            b.header("X-Test-User", user.toString());
        }
        return b;
    }

    private HttpResponse<byte[]> upload(UUID user, String query, byte[] body) throws Exception {
        return send(req("/media/upload" + query, user).header("Origin", ORIGIN)
                .header("Content-Type", "application/octet-stream").POST(HttpRequest.BodyPublishers.ofByteArray(body)));
    }

    private HttpResponse<byte[]> upload(UUID user, String kind, String purpose, byte[] body) throws Exception {
        return upload(user, "?kind=" + kind + "&purpose=" + purpose, body);
    }

    private HttpResponse<byte[]> get(String id, UUID user, String range) throws Exception {
        HttpRequest.Builder b = req("/media/" + id, user).GET();
        if (range != null) {
            b.header("Range", range);
        }
        return send(b);
    }

    private HttpResponse<byte[]> delete(String id, UUID user) throws Exception {
        return send(req("/media/" + id + "/delete", user).header("Origin", ORIGIN)
                .POST(HttpRequest.BodyPublishers.noBody()));
    }

    private static String text(HttpResponse<byte[]> r) {
        return new String(r.body(), StandardCharsets.UTF_8);
    }

    private static JsonNode json(HttpResponse<byte[]> r) throws Exception {
        return JSON.readTree(r.body());
    }

    private static String header(HttpResponse<byte[]> r, String name) {
        return r.headers().firstValue(name).orElse("");
    }

    private static void assertError(int status, String code, HttpResponse<byte[]> r) throws Exception {
        assertEquals(status, r.statusCode(), text(r));
        assertTrue(header(r, "Content-Type").startsWith(PROBLEM), text(r));
        assertEquals(code, json(r).path("code").asText());
    }

    /** Lädt hoch, erwartet 201 und gibt die Id zurück. */
    private String ok(UUID user, String kind, String purpose, byte[] body) throws Exception {
        HttpResponse<byte[]> r = upload(user, kind, purpose, body);
        assertEquals(201, r.statusCode(), text(r));
        return json(r).path("id").asText();
    }

    // ---- Upload: Erfolg ----

    private void assertUploaded(String kind, String mime, byte[] body) throws Exception {
        UUID owner = user();
        HttpResponse<byte[]> r = upload(owner, kind, "profile", body);
        assertEquals(201, r.statusCode(), text(r));
        JsonNode j = json(r);
        assertEquals("pending", j.path("status").asText());
        String id = j.path("id").asText();
        assertEquals(id, UUID.fromString(id).toString());

        assertEquals("pending", col("status", id));
        assertEquals(owner.toString(), col("owner_id", id));
        assertEquals(kind, col("kind", id));
        assertEquals("profile", col("purpose", id));
        assertEquals(Integer.toString(body.length), col("bytes", id));
        assertEquals("media/tmp/" + id, col("storage_key", id));
        assertEquals(mime, col("mime", id));
        assertEquals("true", col("expires_at IS NULL", id));
        assertTrue(Files.isRegularFile(stored(id)));
        assertArrayEquals(body, Files.readAllBytes(stored(id)));
        assertEquals(1, storedFiles());
    }

    @Test
    void uploadJpegCreatesPendingRowAndStoredFile() throws Exception {
        assertUploaded("photo", "image/jpeg", jpeg(2000));
    }

    @Test
    void uploadPngCreatesPendingRowAndStoredFile() throws Exception {
        assertUploaded("photo", "image/png", png(2000));
    }

    @Test
    void uploadWebpCreatesPendingRowAndStoredFile() throws Exception {
        assertUploaded("photo", "image/webp", webp(2000));
    }

    @Test
    void uploadAcceptsAudioAndVideoContainers() throws Exception {
        UUID u = user();
        assertEquals(201, upload(u, "audio", "profile", ogg(500)).statusCode());
        assertEquals(201, upload(u, "audio", "profile", file(500, 'I', 'D', '3', 3, 0)).statusCode());
        assertEquals(201, upload(u, "audio", "profile", file(500, 0x1A, 0x45, 0xDF, 0xA3)).statusCode());
        assertEquals(201, upload(u, "audio", "profile", ftyp(500, "M4A ")).statusCode());
        assertEquals(201, upload(u, "video", "profile", ftyp(500, "isom")).statusCode());
        assertEquals(201, upload(u, "video", "profile", file(500, 0x1A, 0x45, 0xDF, 0xA3)).statusCode());
    }

    @Test
    void uploadIgnoresClientContentType() throws Exception {
        UUID u = user();
        HttpResponse<byte[]> r = send(req("/media/upload?kind=photo&purpose=profile", u).header("Origin", ORIGIN)
                .header("Content-Type", "video/mp4").POST(HttpRequest.BodyPublishers.ofByteArray(png(300))));
        assertEquals(201, r.statusCode(), text(r));
        assertEquals("image/png", col("mime", json(r).path("id").asText()));
    }

    // ---- Upload: Ablehnung ----

    private void assertRejectedWithoutTrace(int status, String code, UUID u, String query, byte[] body) throws Exception {
        assertError(status, code, upload(u, query, body));
        assertEquals(0, count("true"));
        assertEquals(0, storedFiles());
    }

    @Test
    void wrongMagicBytesAre415() throws Exception {
        UUID u = user();
        String q = "?kind=photo&purpose=profile";
        assertRejectedWithoutTrace(415, "media.unsupported_type", u, q, file(500, 'G', 'I', 'F', '8'));
        assertRejectedWithoutTrace(415, "media.unsupported_type", u, q, file(500, 0x00, 0x01, 0x02, 0x03));
        assertRejectedWithoutTrace(415, "media.unsupported_type", u, q, withAscii(500, 8, "AVI ", 'R', 'I', 'F', 'F'));
    }

    @Test
    void kindMismatchIs415() throws Exception {
        UUID u = user();
        assertRejectedWithoutTrace(415, "media.unsupported_type", u, "?kind=audio&purpose=chat", png(500));
        assertRejectedWithoutTrace(415, "media.unsupported_type", u, "?kind=video&purpose=profile", ogg(500));
        assertRejectedWithoutTrace(415, "media.unsupported_type", u, "?kind=photo&purpose=profile", ogg(500));
        assertRejectedWithoutTrace(415, "media.unsupported_type", u, "?kind=video&purpose=profile", jpeg(500));
    }

    @Test
    void heicIs415() throws Exception {
        UUID u = user();
        for (String brand : List.of("heic", "heix", "mif1")) {
            assertRejectedWithoutTrace(415, "media.unsupported_type", u, "?kind=photo&purpose=profile", ftyp(500, brand));
        }
    }

    @Test
    void badKindOrPurposeIs400() throws Exception {
        UUID u = user();
        byte[] jpg = jpeg(500);
        for (String q : List.of("?kind=gif&purpose=profile", "?kind=photo&purpose=public", "?purpose=profile",
                "?kind=photo", "", "?kind=&purpose=profile", "?kind=PHOTO&purpose=profile")) {
            assertRejectedWithoutTrace(400, "media.bad_request", u, q, jpg);
        }
    }

    @Test
    void uploadOverMaxBytesIs413TooLarge() throws Exception {
        UUID u = user();
        assertError(413, "http.too_large", upload(u, "photo", "profile", jpeg((int) MAX_UPLOAD + 1)));
        assertEquals(0, count("true"));
        assertEquals(0, storedFiles());
        assertEquals(201, upload(u, "photo", "chat", jpeg((int) MAX_UPLOAD)).statusCode());
    }

    @Test
    void uploadWithoutPrincipalIs401() throws Exception {
        assertError(401, "http.unauthorized", upload(null, "photo", "profile", jpeg(500)));
        assertEquals(0, count("true"));
        assertEquals(0, storedFiles());
    }

    @Test
    void getAndDeleteWithoutPrincipalAre401() throws Exception {
        String id = ok(user(), "photo", "profile", jpeg(500));
        assertError(401, "http.unauthorized", get(id, null, null));
        assertError(401, "http.unauthorized", delete(id, null));
        assertEquals(1, count("id = '" + id + "'"));
        assertTrue(Files.exists(stored(id)));
    }

    // ---- Budget ----

    @Test
    void profileBudgetExceededIs413AndLeavesNothing() throws Exception {
        UUID u = user();
        ok(u, "photo", "profile", jpeg(30_000));
        assertError(413, "media.budget_exceeded", upload(u, "photo", "profile", png(30_000)));
        assertEquals(1, count("owner_id = '" + u + "'"));
        assertEquals(1, storedFiles());
        // genau am Limit geht
        assertEquals(201, upload(u, "photo", "profile", webp(20_000)).statusCode());
        assertEquals("50000", one("SELECT sum(bytes) FROM media.files WHERE owner_id = '" + u + "'"));
        assertError(413, "media.budget_exceeded", upload(u, "photo", "profile", webp(1_000)));
        assertEquals(2, count("owner_id = '" + u + "'"));
        assertEquals(2, storedFiles());
    }

    @Test
    void budgetIsPerUser() throws Exception {
        ok(user(), "photo", "profile", jpeg(50_000));
        assertEquals(201, upload(user(), "photo", "profile", jpeg(50_000)).statusCode());
    }

    @Test
    void chatUploadsDoNotCountTowardProfileBudget() throws Exception {
        UUID u = user();
        ok(u, "photo", "chat", jpeg(50_000));
        assertEquals(201, upload(u, "photo", "profile", jpeg(50_000)).statusCode());
    }

    @Test
    void rejectedFilesDoNotCountTowardBudget() throws Exception {
        UUID u = user();
        String id = ok(u, "photo", "profile", jpeg(50_000));
        assertError(413, "media.budget_exceeded", upload(u, "photo", "profile", jpeg(1_000)));
        exec("UPDATE media.files SET status = 'rejected' WHERE id = '" + id + "'");
        assertEquals(201, upload(u, "photo", "profile", jpeg(1_000)).statusCode());
    }

    @Test
    void parallelUploadsNeverExceedBudget() throws Exception {
        UUID u = user();
        int n = 10;
        int size = 20_000; // Budget 50000: genau zwei passen
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            List<Future<HttpResponse<byte[]>>> fs = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                fs.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return upload(u, "photo", "profile", jpeg(size));
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            int created = 0;
            for (Future<HttpResponse<byte[]>> f : fs) {
                HttpResponse<byte[]> r = f.get(60, TimeUnit.SECONDS);
                if (r.statusCode() == 201) {
                    created++;
                } else {
                    assertError(413, "media.budget_exceeded", r);
                }
            }
            assertEquals(2, created);
        } finally {
            pool.shutdownNow();
        }
        long sum = Long.parseLong(one("SELECT coalesce(sum(bytes), 0) FROM media.files WHERE owner_id = '" + u
                + "' AND purpose = 'profile' AND status IN ('pending','approved')"));
        assertTrue(sum <= BUDGET, "Summe " + sum);
        assertEquals(2, count("owner_id = '" + u + "'"));
        assertEquals(2, storedFiles());
    }

    // ---- Chat: Tageslimit ----

    @Test
    void chatDailyLimitIs429AndExpiresAtIsSet() throws Exception {
        UUID u = user();
        for (int i = 0; i < DAILY; i++) {
            ok(u, "photo", "chat", jpeg(500));
        }
        assertEquals(DAILY, count("owner_id = '" + u + "' AND purpose = 'chat' AND expires_at BETWEEN now() + interval '"
                + (RETENTION_DAYS * 24 - 1) + " hours' AND now() + interval '" + (RETENTION_DAYS * 24 + 1) + " hours'"));
        assertError(429, "media.daily_limit", upload(u, "photo", "chat", jpeg(500)));
        assertEquals(DAILY, count("owner_id = '" + u + "'"));
        assertEquals(DAILY, storedFiles());
        // anderer User und Profil-Uploads sind nicht betroffen
        assertEquals(201, upload(user(), "photo", "chat", jpeg(500)).statusCode());
        assertEquals(201, upload(u, "photo", "profile", jpeg(500)).statusCode());
    }

    // ---- Auslieferung ----

    @Test
    void ownPendingIsServedWithHeaders() throws Exception {
        UUID u = user();
        byte[] body = jpeg(2000);
        String id = ok(u, "photo", "profile", body);
        HttpResponse<byte[]> r = get(id, u, null);
        assertEquals(200, r.statusCode());
        assertArrayEquals(body, r.body());
        assertEquals("image/jpeg", header(r, "Content-Type"));
        assertEquals("inline", header(r, "Content-Disposition"));
        // Geändert (Review-Fix 4): nicht freigegebene Dateien werden nicht gecacht.
        assertEquals("private, no-store", header(r, "Cache-Control"));
        assertEquals("nosniff", header(r, "X-Content-Type-Options"));
        assertEquals("2000", header(r, "Content-Length"));
    }

    @Test
    void servedMimeFollowsMagicBytes() throws Exception {
        UUID u = user();
        assertEquals("image/png", header(get(ok(u, "photo", "profile", png(300)), u, null), "Content-Type"));
        assertEquals("image/webp", header(get(ok(u, "photo", "profile", webp(300)), u, null), "Content-Type"));
    }

    @Test
    void foreignPendingIs404ButApprovedIsVisible() throws Exception {
        UUID owner = user();
        UUID other = user();
        byte[] body = png(1500);
        String id = ok(owner, "photo", "profile", body);
        assertError(404, "media.not_found", get(id, other, null));

        exec("UPDATE media.files SET status = 'approved' WHERE id = '" + id + "'");
        HttpResponse<byte[]> r = get(id, other, null);
        assertEquals(200, r.statusCode());
        assertArrayEquals(body, r.body());
        assertEquals("nosniff", header(r, "X-Content-Type-Options"));
    }

    @Test
    void foreignRejectedIs404() throws Exception {
        UUID owner = user();
        String id = ok(owner, "photo", "profile", jpeg(500));
        exec("UPDATE media.files SET status = 'rejected' WHERE id = '" + id + "'");
        assertError(404, "media.not_found", get(id, user(), null));
        assertEquals(200, get(id, owner, null).statusCode());
    }

    @Test
    void adminAndOwnerRolesSeePending() throws Exception {
        String id = ok(user(), "photo", "profile", jpeg(500));
        assertEquals(200, get(id, user("admin"), null).statusCode());
        assertEquals(200, get(id, user("owner"), null).statusCode());
        assertError(404, "media.not_found", get(id, user("user"), null));
    }

    @Test
    void nonUuidAndUnknownAre404() throws Exception {
        UUID u = user();
        assertError(404, "media.not_found", get("not-a-uuid", u, null));
        assertError(404, "media.not_found", get(UUID.randomUUID().toString(), u, null));
    }

    @Test
    void rangeReturns206WithContentRange() throws Exception {
        UUID u = user();
        byte[] body = ogg(1000);
        String id = ok(u, "audio", "chat", body);

        HttpResponse<byte[]> r = get(id, u, "bytes=0-9");
        assertEquals(206, r.statusCode());
        assertEquals("bytes 0-9/1000", header(r, "Content-Range"));
        assertArrayEquals(Arrays.copyOfRange(body, 0, 10), r.body());
        assertEquals("nosniff", header(r, "X-Content-Type-Options"));

        HttpResponse<byte[]> mid = get(id, u, "bytes=100-199");
        assertEquals(206, mid.statusCode());
        assertEquals("bytes 100-199/1000", header(mid, "Content-Range"));
        assertArrayEquals(Arrays.copyOfRange(body, 100, 200), mid.body());
    }

    @Test
    void openEndedRange() throws Exception {
        UUID u = user();
        byte[] body = ogg(1000);
        String id = ok(u, "audio", "chat", body);
        HttpResponse<byte[]> r = get(id, u, "bytes=990-");
        assertEquals(206, r.statusCode());
        assertEquals("bytes 990-999/1000", header(r, "Content-Range"));
        assertArrayEquals(Arrays.copyOfRange(body, 990, 1000), r.body());
    }

    @Test
    void rangeOnForeignPendingIs404() throws Exception {
        String id = ok(user(), "audio", "chat", ogg(1000));
        assertError(404, "media.not_found", get(id, user(), "bytes=0-9"));
    }

    @Test
    void expiredIs410ForOwnerAndOthers() throws Exception {
        UUID owner = user();
        UUID other = user();
        String id = ok(owner, "photo", "chat", jpeg(500));
        assertEquals(200, get(id, owner, null).statusCode());
        exec("UPDATE media.files SET expires_at = now() - interval '1 minute', status = 'approved' WHERE id = '" + id + "'");
        assertError(410, "media.expired", get(id, owner, null));
        // Geändert (Review-Fix 3): Chat-Dateien sind privat, ein Fremder bekommt 404 statt 410.
        assertError(404, "media.not_found", get(id, other, null));
        // 410 für Fremde gilt weiter für freigegebene Profil-Dateien mit Ablauf.
        String profile = ok(owner, "photo", "profile", jpeg(500));
        exec("UPDATE media.files SET expires_at = now() - interval '1 minute', status = 'approved' WHERE id = '" + profile + "'");
        assertError(410, "media.expired", get(profile, owner, null));
        assertError(410, "media.expired", get(profile, other, null));
    }

    // ---- Löschen ----

    @Test
    void ownerDeleteRemovesRowAndFileAndFreesBudget() throws Exception {
        UUID u = user();
        String id = ok(u, "photo", "profile", jpeg(50_000));
        assertError(413, "media.budget_exceeded", upload(u, "photo", "profile", jpeg(1_000)));

        HttpResponse<byte[]> r = delete(id, u);
        assertEquals(204, r.statusCode());
        assertEquals(0, r.body().length);
        assertEquals(0, count("id = '" + id + "'"));
        assertFalse(Files.exists(stored(id)));
        assertError(404, "media.not_found", get(id, u, null));

        assertEquals(201, upload(u, "photo", "profile", jpeg(50_000)).statusCode());
    }

    @Test
    void deleteForeignIs404AndKeepsFile() throws Exception {
        String id = ok(user(), "photo", "profile", jpeg(500));
        exec("UPDATE media.files SET status = 'approved' WHERE id = '" + id + "'");
        assertError(404, "media.not_found", delete(id, user()));
        assertError(404, "media.not_found", delete(id, user("admin")));
        assertEquals(1, count("id = '" + id + "'"));
        assertTrue(Files.exists(stored(id)));
    }

    @Test
    void deleteUnknownAndNonUuidAre404() throws Exception {
        UUID u = user();
        assertError(404, "media.not_found", delete(UUID.randomUUID().toString(), u));
        assertError(404, "media.not_found", delete("not-a-uuid", u));
    }

    // ---- Ports ----

    @Test
    void fileInfoPort() throws Exception {
        UUID owner = user();
        String id = ok(owner, "audio", "chat", ogg(500));
        try (Connection c = superuser(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT owner_id, kind, purpose, status, expires_at FROM media.file_info('" + id + "')")) {
            assertTrue(rs.next());
            assertEquals(owner.toString(), rs.getString("owner_id"));
            assertEquals("audio", rs.getString("kind"));
            assertEquals("chat", rs.getString("purpose"));
            assertEquals("pending", rs.getString("status"));
            assertNotNull(rs.getTimestamp("expires_at"));
            assertFalse(rs.next());
        }
        try (Connection c = superuser(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT * FROM media.file_info('" + UUID.randomUUID() + "')")) {
            assertFalse(rs.next());
        }
    }

    private static String claim(String id, UUID user, String purpose) throws Exception {
        return one("SELECT media.claim('" + id + "', '" + user + "', '" + purpose + "')");
    }

    @Test
    void claimPort() throws Exception {
        UUID owner = user();
        String id = ok(owner, "photo", "profile", jpeg(500));
        assertEquals("true", claim(id, owner, "profile"));
        assertEquals("false", claim(id, user(), "profile"));
        assertEquals("false", claim(id, owner, "chat"));
        assertEquals("false", claim(UUID.randomUUID().toString(), owner, "profile"));

        exec("UPDATE media.files SET status = 'approved' WHERE id = '" + id + "'");
        assertEquals("true", claim(id, owner, "profile"));

        exec("UPDATE media.files SET status = 'rejected' WHERE id = '" + id + "'");
        assertEquals("false", claim(id, owner, "profile"));

        exec("UPDATE media.files SET status = 'pending', expires_at = now() - interval '1 minute' WHERE id = '" + id + "'");
        assertEquals("false", claim(id, owner, "profile"));

        exec("UPDATE media.files SET expires_at = now() + interval '1 day' WHERE id = '" + id + "'");
        assertEquals("true", claim(id, owner, "profile"));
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
    void gdprExportListsOwnFilesOnly() throws Exception {
        UUID a = user();
        UUID b = user();
        String a1 = ok(a, "photo", "profile", jpeg(500));
        String a2 = ok(a, "audio", "chat", ogg(500));
        String b1 = ok(b, "photo", "profile", jpeg(500));

        GdprService gdpr = probe.ctx.get().port(GdprService.class);
        Map<String, String> zip = unzip(gdpr.export(a));
        assertTrue(zip.containsKey("media.json"), zip.keySet().toString());
        String mediaJson = zip.get("media.json");
        assertTrue(mediaJson.contains(a1), mediaJson);
        assertTrue(mediaJson.contains(a2), mediaJson);
        assertFalse(mediaJson.contains(b1), mediaJson);
        for (String field : List.of("kind", "purpose", "status", "bytes", "created_at")) {
            assertTrue(mediaJson.contains(field), field + " fehlt: " + mediaJson);
        }
    }

    @Test
    void gdprDeleteRemovesOwnFilesAndKeepsOthers() throws Exception {
        UUID a = user();
        UUID b = user();
        String a1 = ok(a, "photo", "profile", jpeg(500));
        String a2 = ok(a, "audio", "chat", ogg(500));
        String b1 = ok(b, "photo", "profile", jpeg(500));

        GdprService gdpr = probe.ctx.get().port(GdprService.class);
        assertNotNull(gdpr.requestDelete(a, DeleteOptions.defaults()));

        long end = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < end && (count("owner_id = '" + a + "'") > 0 || Files.exists(stored(a1))
                || Files.exists(stored(a2)))) {
            Thread.sleep(100);
        }
        assertEquals(0, count("owner_id = '" + a + "'"));
        assertFalse(Files.exists(stored(a1)));
        assertFalse(Files.exists(stored(a2)));
        assertEquals(1, count("owner_id = '" + b + "'"));
        assertTrue(Files.exists(stored(b1)));
    }
}
