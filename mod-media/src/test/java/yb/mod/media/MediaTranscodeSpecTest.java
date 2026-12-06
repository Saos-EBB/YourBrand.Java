package yb.mod.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.ports.media.MediaProcessed;
import yb.ports.security.MediaReviewed;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Transkodier-Jobs des Moduls media (Vertrag PR B, Handoff 14). Echte Prozesse (ffmpeg, ffprobe, vipsthumbnail,
 * vipsheader) mit im Test erzeugten Dateien. Wartet immer mit Deadline auf Jobs, nie mit festem Sleep.
 */
class MediaTranscodeSpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration JOB_WAIT = Duration.ofSeconds(120);

    /** Probe: abonniert MediaProcessed und löst MediaReviewed per later aus. */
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

        void review(UUID id, boolean approved) {
            ModuleContext c = ctx.get();
            c.db().tx(null, conn -> {
                c.events().later(new MediaReviewed(id, approved));
                return null;
            });
        }
    }

    /** Leeres Modul "security", falls media es in uses() nennt. */
    static final class SecurityStub implements Module {
        @Override
        public String name() {
            return "security";
        }

        @Override
        public void start(ModuleContext c) {
        }
    }

    @TempDir
    Path storageRoot;
    @TempDir
    Path inputs;

    Kernel kernel;
    HttpClient http;
    Probe probe;

    private void start(String slug, String mediaConfig) throws Exception {
        resetDb();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        probe = new Probe();
        TenantConfig base = tenant(slug, List.of("auth", "security", "media", "probe"),
                new TenantConfig.Limits(200, 50, 50));
        Map<String, JsonNode> cfg = new HashMap<>();
        cfg.put("media", JSON.readTree(mediaConfig));
        TenantConfig t = new TenantConfig(base.slug(), base.name(), base.http(), base.db(), base.jobs(), base.ws(),
                base.texts(), base.modules(), cfg, null, new TenantConfig.Storage("local", storageRoot.toString()));
        kernel = TestKernel.startFastJobs(t, secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), new SecurityStub(), new MediaModule(), probe));
    }

    private void startDev(String extra) throws Exception {
        start("dev", "{\"maxUploadBytes\":200000000,\"profileBudgetBytes\":900000000,\"autoApprove\":true"
                + (extra.isEmpty() ? "" : "," + extra) + "}");
    }

    @AfterEach
    void tearDown() {
        if (kernel != null) {
            kernel.stop();
        }
        if (http != null) {
            http.close();
        }
    }

    // ---- Prozesse und Testdateien ----

    private static String run(Duration timeout, String... argv) throws Exception {
        Path out = Files.createTempFile("yb-spec-", ".out");
        try {
            Process p = new ProcessBuilder(argv).redirectErrorStream(true).redirectOutput(out.toFile())
                    .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null"))).start();
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                throw new AssertionError("Timeout: " + String.join(" ", argv));
            }
            String text = Files.readString(out, StandardCharsets.ISO_8859_1);
            assertEquals(0, p.exitValue(), String.join(" ", argv) + "\n" + text);
            return text;
        } finally {
            Files.deleteIfExists(out);
        }
    }

    private Path ffmpeg(String name, String... args) throws Exception {
        Path out = inputs.resolve(name);
        List<String> argv = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-y", "-hide_banner", "-loglevel", "error"));
        argv.addAll(List.of(args));
        argv.add(out.toString());
        run(Duration.ofSeconds(180), argv.toArray(String[]::new));
        return out;
    }

    private Path webm(String name, int seconds, String size) throws Exception {
        return ffmpeg(name, "-f", "lavfi", "-i", "testsrc=size=" + size + ":rate=10", "-f", "lavfi", "-i",
                "sine=frequency=440", "-t", Integer.toString(seconds), "-c:v", "libvpx-vp9", "-deadline", "realtime",
                "-cpu-used", "8", "-c:a", "libopus");
    }

    /** Schnell zu erzeugende Matroska-Datei (mpeg4), für große Auflösungen und lange Dauer. */
    private Path mkv(String name, int seconds, String size) throws Exception {
        return ffmpeg(name, "-f", "lavfi", "-i", "testsrc2=size=" + size + ":rate=25", "-t", Integer.toString(seconds),
                "-c:v", "mpeg4", "-q:v", "6");
    }

    private Path ogg(String name, int seconds) throws Exception {
        return ffmpeg(name, "-f", "lavfi", "-i", "sine=frequency=440", "-t", Integer.toString(seconds), "-c:a",
                "libopus");
    }

    /** JPEG per ImageIO, danach APP1-Exif mit Make und GPS-IFD (Breite/Länge) direkt hinter SOI eingefügt. */
    private static byte[] jpegWithGps(int w, int h) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        for (int x = 0; x < w; x += 50) {
            g.setColor(new Color((x * 7) % 256, (x * 3) % 256, 200 - (x % 200)));
            g.fillRect(x, 0, 50, h);
        }
        g.setColor(Color.WHITE);
        g.fillOval(w / 4, h / 4, w / 2, h / 2);
        g.dispose();
        ByteArrayOutputStream plain = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", plain);
        byte[] jpg = plain.toByteArray();

        ByteBuffer t = ByteBuffer.allocate(150).order(ByteOrder.LITTLE_ENDIAN);
        t.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8);
        // IFD0 bei 8: Make (0x010F) und GPSInfo (0x8825), endet bei 38
        t.putShort((short) 2);
        t.putShort((short) 0x010F).putShort((short) 2).putInt(10).putInt(38);
        t.putShort((short) 0x8825).putShort((short) 4).putInt(1).putInt(48);
        t.putInt(0);
        t.put("SecretCam\0".getBytes(StandardCharsets.US_ASCII)); // 38..47
        // GPS-IFD bei 48: 4 Einträge, endet bei 102
        t.putShort((short) 4);
        t.putShort((short) 1).putShort((short) 2).putInt(2).put((byte) 'N').put((byte) 0).putShort((short) 0);
        t.putShort((short) 2).putShort((short) 5).putInt(3).putInt(102);
        t.putShort((short) 3).putShort((short) 2).putInt(2).put((byte) 'E').put((byte) 0).putShort((short) 0);
        t.putShort((short) 4).putShort((short) 5).putInt(3).putInt(126);
        t.putInt(0);
        for (int v : new int[]{48, 1, 12, 1, 30, 1, 16, 1, 22, 1, 5, 1}) {
            t.putInt(v);
        }
        byte[] tiff = new byte[t.position()];
        t.flip().get(tiff);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(jpg, 0, 2); // SOI
        out.write(0xFF);
        out.write(0xE1);
        int len = 2 + 6 + tiff.length;
        out.write(len >> 8);
        out.write(len & 0xFF);
        out.write("Exif\0\0".getBytes(StandardCharsets.US_ASCII));
        out.write(tiff);
        out.write(jpg, 2, jpg.length - 2);
        return out.toByteArray();
    }

    // ---- DB-Helfer (Superuser) ----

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

    private static String col(String col, String id) throws Exception {
        return one("SELECT " + col + " FROM media.files WHERE id = '" + id + "'");
    }

    private static UUID user() throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO auth.users (id, handle, role) VALUES ('" + id + "', 'u" + id.toString().substring(0, 8)
                + "', 'user')");
        return id;
    }

    /** Eine schon vorhandene Profil-Datei, die Budget belegt. */
    private static void existingProfileFile(UUID owner, String kind, int durationMs) throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO media.files (id, owner_id, kind, purpose, status, mime, bytes, duration_ms, storage_key) "
                + "VALUES ('" + id + "', '" + owner + "', '" + kind + "', 'profile', 'approved', 'video/webm', 1, "
                + durationMs + ", 'media/" + owner + "/" + id + ".webm')");
    }

    private Path stored(String key) {
        return storageRoot.resolve("dev").resolve(key);
    }

    private Path original(String id) {
        return stored("media/tmp/" + id);
    }

    private static void await(String what, BooleanSupplier cond) throws Exception {
        Instant end = Instant.now().plus(JOB_WAIT);
        while (!cond.getAsBoolean()) {
            if (Instant.now().isAfter(end)) {
                throw new AssertionError("Timeout beim Warten auf: " + what);
            }
            Thread.sleep(100);
        }
    }

    private static String statusOf(String id) {
        try {
            return col("status", id);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Wartet, bis der Status nicht mehr pending ist, und gibt ihn zurück. */
    private static String awaitDone(String id) throws Exception {
        await("Transkodierung von " + id, () -> !"pending".equals(statusOf(id)));
        return statusOf(id);
    }

    private static long tasks(String like) {
        try {
            return Long.parseLong(one("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name LIKE '" + like + "'"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- HTTP ----

    private String upload(UUID user, String kind, String purpose, Path file) throws Exception {
        return upload(user, kind, purpose, Files.readAllBytes(file));
    }

    private String upload(UUID user, String kind, String purpose, byte[] body) throws Exception {
        HttpResponse<byte[]> r = http.send(HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + "/media/upload?kind=" + kind
                        + "&purpose=" + purpose))
                .header("Origin", ORIGIN).header("X-Test-User", user.toString())
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(201, r.statusCode(), new String(r.body(), StandardCharsets.UTF_8));
        return JSON.readTree(r.body()).path("id").asText();
    }

    // ---- Foto ----

    @Test
    void photoWithGpsExifBecomesWebpWithoutMetadata() throws Exception {
        startDev("\"photoMaxPx\":1600");
        byte[] jpg = jpegWithGps(3000, 2000);
        String raw = new String(jpg, StandardCharsets.ISO_8859_1);
        assertTrue(raw.contains("Exif") && raw.contains("SecretCam"), "Testhelfer baut kein EXIF");
        Path in = inputs.resolve("gps.jpg");
        Files.write(in, jpg);
        assertTrue(run(Duration.ofSeconds(30), "vipsheader", "-a", in.toString()).toLowerCase(Locale.ROOT)
                .contains("exif"), "vips erkennt das Test-EXIF nicht");

        UUID owner = user();
        String id = upload(owner, "photo", "profile", jpg);
        assertEquals("approved", awaitDone(id));

        assertEquals("media/" + owner + "/" + id + ".webp", col("storage_key", id));
        assertEquals("image/webp", col("mime", id));
        Path out = stored("media/" + owner + "/" + id + ".webp");
        assertTrue(Files.isRegularFile(out));
        assertFalse(Files.exists(original(id)), "Original muss weg sein");
        assertEquals(Long.toString(Files.size(out)), col("bytes", id));

        int w = Integer.parseInt(run(Duration.ofSeconds(30), "vipsheader", "-f", "width", out.toString()).strip());
        int h = Integer.parseInt(run(Duration.ofSeconds(30), "vipsheader", "-f", "height", out.toString()).strip());
        assertTrue(Math.max(w, h) <= 1600, w + "x" + h);
        assertEquals(1600, Math.max(w, h), "soll auf die längste Kante 1600 skaliert sein");
        assertEquals(Integer.toString(w), col("width", id));
        assertEquals(Integer.toString(h), col("height", id));

        byte[] bytes = Files.readAllBytes(out);
        assertEquals("RIFF", new String(bytes, 0, 4, StandardCharsets.US_ASCII));
        assertEquals("WEBP", new String(bytes, 8, 4, StandardCharsets.US_ASCII));
        String s = new String(bytes, StandardCharsets.ISO_8859_1);
        for (String bad : List.of("Exif", "EXIF", "GPS", "SecretCam", "XMP")) {
            assertFalse(s.contains(bad), "WebP enthält " + bad);
        }
        String header = run(Duration.ofSeconds(30), "vipsheader", "-a", out.toString()).toLowerCase(Locale.ROOT);
        assertFalse(header.contains("exif"), header);
        assertFalse(header.contains("gps"), header);
    }

    // ---- Video und Audio ----

    @Test
    void twentySecondVideoIsCutToFifteenSecondsWebm() throws Exception {
        startDev("");
        Path in = webm("v20.webm", 20, "320x240");
        UUID owner = user();
        String id = upload(owner, "video", "profile", in);
        assertEquals("approved", awaitDone(id));
        long ms = Long.parseLong(col("duration_ms", id));
        assertTrue(ms <= 15_100 && ms >= 13_000, "duration_ms " + ms);
        assertEquals("video/webm", col("mime", id));
        assertTrue(Integer.parseInt(col("height", id)) <= 720);
        assertEquals("media/" + owner + "/" + id + ".webm", col("storage_key", id));
        assertTrue(Files.isRegularFile(stored(col("storage_key", id))));
        assertFalse(Files.exists(original(id)));
    }

    @Test
    void fullHdVideoIsScaledDownTo720() throws Exception {
        startDev("");
        Path in = mkv("hd.mkv", 3, "1920x1080");
        String id = upload(user(), "video", "profile", in);
        assertEquals("approved", awaitDone(id));
        assertEquals("video/webm", col("mime", id));
        assertTrue(Integer.parseInt(col("height", id)) <= 720, col("height", id));
        assertTrue(Integer.parseInt(col("width", id)) <= 1280, col("width", id));
    }

    @Test
    void ninetySecondAudioIsCutToSixtySecondsOgg() throws Exception {
        startDev("");
        Path in = ogg("a90.ogg", 90);
        UUID owner = user();
        String id = upload(owner, "audio", "profile", in);
        assertEquals("approved", awaitDone(id));
        long ms = Long.parseLong(col("duration_ms", id));
        assertTrue(ms <= 60_100 && ms >= 55_000, "duration_ms " + ms);
        assertEquals("audio/ogg", col("mime", id));
        assertEquals("media/" + owner + "/" + id + ".ogg", col("storage_key", id));
        assertTrue(Files.isRegularFile(stored(col("storage_key", id))));
        assertFalse(Files.exists(original(id)));
    }

    // ---- Fehler ----

    private void assertRejectedWithoutRetry(String id, UUID owner) throws Exception {
        assertEquals("rejected", awaitDone(id));
        assertFalse(Files.exists(original(id)), "Original muss weg sein");
        await("Job-Tabelle ohne media.transcode (kein Retry)", () -> tasks("media.transcode") == 0);
        assertEquals("0", one("SELECT count(*) FROM media.files WHERE status = 'pending'"));
        // Weder Original noch Ergebnis bleiben im Storage.
        Path media = storageRoot.resolve("dev").resolve("media");
        if (Files.exists(media)) {
            try (var s = Files.walk(media)) {
                assertEquals(0, s.filter(Files::isRegularFile).count());
            }
        }
        await("MediaProcessed(ok=false)", () -> probe.processed.stream()
                .anyMatch(p -> p.fileId().toString().equals(id) && p.ownerId().equals(owner) && !p.ok()));
    }

    @Test
    void brokenPhotoIsRejected() throws Exception {
        startDev("");
        byte[] b = new byte[5000];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) (i * 31);
        }
        b[0] = (byte) 0xFF;
        b[1] = (byte) 0xD8;
        b[2] = (byte) 0xFF;
        b[3] = (byte) 0xE0;
        UUID owner = user();
        assertRejectedWithoutRetry(upload(owner, "photo", "profile", b), owner);
    }

    @Test
    void brokenVideoIsRejected() throws Exception {
        startDev("");
        byte[] b = new byte[5000];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) (i * 17 + 3);
        }
        System.arraycopy(new byte[]{0, 0, 0, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'}, 0, b, 0, 12);
        UUID owner = user();
        assertRejectedWithoutRetry(upload(owner, "video", "profile", b), owner);
    }

    @Test
    void webmWithVideoUploadedAsAudioIsRejected() throws Exception {
        startDev("");
        Path in = webm("av.webm", 2, "160x120");
        UUID owner = user();
        assertRejectedWithoutRetry(upload(owner, "audio", "profile", in), owner);
    }

    // ---- Restbudget ----

    @Test
    void secondProfileVideoIsCutToRemainingBudget() throws Exception {
        startDev("");
        UUID owner = user();
        existingProfileFile(owner, "video", 10_000);
        Path in = webm("v20b.webm", 20, "160x120");
        String id = upload(owner, "video", "profile", in);
        assertEquals("approved", awaitDone(id));
        long ms = Long.parseLong(col("duration_ms", id));
        assertTrue(ms <= 5_100 && ms >= 3_500, "duration_ms " + ms);
    }

    @Test
    void videoIsRejectedWhenProfileVideoBudgetIsUsedUp() throws Exception {
        startDev("");
        UUID owner = user();
        existingProfileFile(owner, "video", 15_000);
        Path in = webm("v5.webm", 5, "160x120");
        String id = upload(owner, "video", "profile", in);
        assertEquals("rejected", awaitDone(id));
        assertFalse(Files.exists(original(id)));
        await("MediaProcessed(ok=false)", () -> probe.processed.stream()
                .anyMatch(p -> p.fileId().toString().equals(id) && !p.ok()));
    }

    // ---- Config ----

    @Test
    void autoApproveOutsideDevFailsToStart() throws Exception {
        assertThrows(RuntimeException.class, () -> start("prod", "{\"autoApprove\":true}"));
        kernel = null;
        // Kontrolle: derselbe Mandant ohne autoApprove startet.
        start("prod", "{\"autoApprove\":false}");
    }

    // ---- Events ----

    @Test
    void mediaProcessedIsEmittedWithOkTrue() throws Exception {
        startDev("");
        Path in = ogg("a3.ogg", 3);
        UUID owner = user();
        String id = upload(owner, "audio", "profile", in);
        assertEquals("approved", awaitDone(id));
        await("MediaProcessed(ok=true)", () -> probe.processed.stream()
                .anyMatch(p -> p.fileId().toString().equals(id) && p.ownerId().equals(owner) && p.ok()));
        assertTrue(probe.processed.stream().noneMatch(p -> p.fileId().toString().equals(id) && !p.ok()));
    }

    /** Transkodiert mit autoApprove=false und erzwingt danach pending (ohne security.create_case kann es approved sein). */
    private String processedAndPending(UUID owner) throws Exception {
        Path in = ogg("rev.ogg", 3);
        String id = upload(owner, "audio", "profile", in);
        await("Transkodierung", () -> probe.processed.stream().anyMatch(p -> p.fileId().toString().equals(id)));
        assertNotEquals("rejected", statusOf(id));
        exec("UPDATE media.files SET status = 'pending' WHERE id = '" + id + "'");
        assertTrue(Files.isRegularFile(stored(col("storage_key", id))));
        return id;
    }

    private void startReview() throws Exception {
        start("dev", "{\"maxUploadBytes\":200000000,\"profileBudgetBytes\":900000000,\"autoApprove\":false}");
    }

    @Test
    void mediaReviewedApprovedSetsStatusApproved() throws Exception {
        startReview();
        String id = processedAndPending(user());
        probe.review(UUID.fromString(id), true);
        await("approved", () -> "approved".equals(statusOf(id)));
        assertTrue(Files.isRegularFile(stored(col("storage_key", id))));
    }

    @Test
    void mediaReviewedRejectedSetsStatusAndDeletesFile() throws Exception {
        startReview();
        String id = processedAndPending(user());
        Path file = stored(col("storage_key", id));
        probe.review(UUID.fromString(id), false);
        await("rejected", () -> "rejected".equals(statusOf(id)));
        await("Datei gelöscht", () -> !Files.exists(file));
    }

    @Test
    void mediaReviewedIgnoresUnknownIdsAndNonPendingFiles() throws Exception {
        startDev("");
        Path in = ogg("np.ogg", 3);
        String id = upload(user(), "audio", "profile", in);
        assertEquals("approved", awaitDone(id));
        Path file = stored(col("storage_key", id));
        probe.review(UUID.fromString(id), false);
        probe.review(UUID.randomUUID(), false);
        await("Events verarbeitet", () -> tasks("%.event") == 0);
        assertEquals("approved", statusOf(id));
        assertTrue(Files.isRegularFile(file));
    }

    // ---- Zeitlimit ----

    private static List<ProcessHandle> leftovers() {
        return ProcessHandle.allProcesses()
                .filter(ph -> ph.info().commandLine().map(c -> c.contains("yb-media-")).orElse(false)
                        || ph.info().arguments().map(a -> String.join(" ", a).contains("yb-media-")).orElse(false))
                .toList();
    }

    @Test
    void processTimeoutRejectsAndLeavesNoChildProcess() throws Exception {
        startDev("\"processTimeoutSeconds\":1");
        Path in = mkv("big.mkv", 60, "1920x1080");
        UUID owner = user();
        String id = upload(owner, "video", "profile", in);
        assertEquals("rejected", awaitDone(id));
        assertFalse(Files.exists(original(id)));
        await("MediaProcessed(ok=false)", () -> probe.processed.stream()
                .anyMatch(p -> p.fileId().toString().equals(id) && !p.ok()));
        await("kein ffmpeg/ffprobe/vips-Prozess mit Arbeitsordner", () -> leftovers().isEmpty());
        await("kein Retry", () -> tasks("media.transcode") == 0);
    }
}
