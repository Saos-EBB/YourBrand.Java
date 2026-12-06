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
import yb.kernel.module.ModuleContext;
import yb.ports.media.MediaProcessed;
import yb.ports.security.MediaReviewed;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Transkodierung (PR B): echte Dateien durch vips, ffmpeg und ffprobe. */
class TranscodeTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Hört auf {@link MediaProcessed} und löst {@link MediaReviewed} aus (so wie später security). */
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
            ctx.get().db().tx(null, c -> {
                ctx.get().events().later(new MediaReviewed(id, approved));
                return null;
            });
        }
    }

    @TempDir
    Path storageDir;
    @TempDir
    Path gen;

    Kernel kernel;
    HttpClient http;
    Probe probe;
    UUID alice;

    @BeforeEach
    void reset() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        probe = new Probe();
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
    }

    // ---- Aufbau ----

    private void start(String slug, String mediaJson) throws Exception {
        TenantConfig base = tenant(slug, List.of("auth", "media", "probe"));
        Map<String, JsonNode> cfg = new HashMap<>();
        cfg.put("media", JSON.readTree(mediaJson));
        TenantConfig t = new TenantConfig(base.slug(), base.name(), base.http(), base.db(), base.jobs(), base.ws(),
                base.texts(), base.modules(), cfg, null, new TenantConfig.Storage("local", storageDir.toString()));
        kernel = TestKernel.startFastJobs(t, secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), new StubSecurity(), new MediaModule(), probe));
        try (Connection c = superuser(); var p = c.prepareStatement(
                "INSERT INTO auth.users (handle, role) VALUES ('alice', 'user') RETURNING id");
             ResultSet rs = p.executeQuery()) {
            rs.next();
            alice = rs.getObject(1, UUID.class);
        }
    }

    private void start(String mediaJson) throws Exception {
        start("dev", mediaJson);
    }

    private String base() {
        return "http://127.0.0.1:" + kernel.port();
    }

    private String upload(String query, byte[] body) throws Exception {
        HttpResponse<byte[]> r = http.send(HttpRequest.newBuilder(URI.create(base() + "/media/upload" + query))
                .header("Origin", ORIGIN).header("Accept", "application/json").header("X-Test-User", alice.toString())
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(201, r.statusCode(), new String(r.body(), StandardCharsets.UTF_8));
        return JSON.readTree(r.body()).path("id").asText();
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

    /** Wartet, bis der Job die Datei bearbeitet hat (Status nicht mehr pending). */
    private String await(String id) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (System.nanoTime() < end) {
            String st = one("SELECT status FROM media.files WHERE id = '" + id + "'");
            if (!"pending".equals(st)) {
                return st;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Datei " + id + " blieb pending");
    }

    private Path stored(String key) {
        return storageDir.resolve("dev").resolve(key);
    }

    private boolean await(java.util.function.BooleanSupplier cond) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < end) {
            if (cond.getAsBoolean()) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }

    // ---- Testdateien ----

    private void run(String... argv) throws Exception {
        Process p = new ProcessBuilder(argv).redirectInput(new File("/dev/null"))
                .redirectErrorStream(true).redirectOutput(gen.resolve("gen.log").toFile()).start();
        assertTrue(p.waitFor(120, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), String.join(" ", argv));
    }

    private byte[] ffmpeg(String name, String... args) throws Exception {
        Path out = gen.resolve(name);
        List<String> argv = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-y", "-loglevel", "error"));
        argv.addAll(List.of(args));
        argv.add(out.toString());
        run(argv.toArray(String[]::new));
        return Files.readAllBytes(out);
    }

    private byte[] webm(int seconds, String size) throws Exception {
        return ffmpeg("v" + seconds + size + ".webm", "-f", "lavfi", "-i", "testsrc=size=" + size + ":rate=10",
                "-f", "lavfi", "-i", "sine", "-t", Integer.toString(seconds), "-c:v", "libvpx-vp9", "-c:a", "libopus");
    }

    private byte[] oggAudio(int seconds) throws Exception {
        return ffmpeg("a" + seconds + ".ogg", "-f", "lavfi", "-i", "sine", "-t", Integer.toString(seconds),
                "-c:a", "libopus");
    }

    /** JPEG aus ImageIO mit von Hand eingefügtem EXIF-Segment (Orientation und GPS-IFD). */
    private static byte[] jpegWithGps(int w, int h) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                img.setRGB(x, y, (x * 255 / w) << 16 | (y * 255 / h) << 8);
            }
        }
        ByteArrayOutputStream jpg = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", jpg);
        byte[] j = jpg.toByteArray();

        ByteBuffer t = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN);
        t.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8);
        // IFD0: Orientation (1) und Zeiger auf das GPS-IFD bei Offset 38
        t.putShort((short) 2);
        t.putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) 1).putShort((short) 0);
        t.putShort((short) 0x8825).putShort((short) 4).putInt(1).putInt(38);
        t.putInt(0);
        // GPS-IFD: LatitudeRef "N", LongitudeRef "E"
        t.putShort((short) 2);
        t.putShort((short) 1).putShort((short) 2).putInt(2).put((byte) 'N').put((byte) 0).putShort((short) 0);
        t.putShort((short) 3).putShort((short) 2).putInt(2).put((byte) 'E').put((byte) 0).putShort((short) 0);
        t.putInt(0);
        byte[] tiff = new byte[t.position()];
        t.flip().get(tiff);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(j, 0, 2);
        int len = 2 + 6 + tiff.length;
        out.write(0xFF);
        out.write(0xE1);
        out.write(len >> 8);
        out.write(len & 0xFF);
        out.write("Exif\0\0".getBytes(StandardCharsets.ISO_8859_1));
        out.write(tiff);
        out.write(j, 2, j.length - 2);
        return out.toByteArray();
    }

    private static boolean contains(byte[] hay, String needle) {
        return new String(hay, StandardCharsets.ISO_8859_1).contains(needle);
    }

    private String vipsHeader(Path f) throws Exception {
        Process p = new ProcessBuilder("vipsheader", "-a", f.toString()).redirectErrorStream(true).start();
        String s = new String(p.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        p.waitFor();
        return s;
    }

    // ---- Tests ----

    @Test
    void photoBecomesWebpWithoutMetadataAndIsDownscaled() throws Exception {
        start("{\"autoApprove\":true}");
        byte[] jpg = jpegWithGps(2400, 1200);
        assertTrue(contains(jpg, "Exif"));
        Path src = gen.resolve("src.jpg");
        Files.write(src, jpg);
        assertTrue(vipsHeader(src).toLowerCase().contains("exif"), "Testdatei trägt EXIF");

        String id = upload("?kind=photo&purpose=profile", jpg);
        assertEquals("approved", await(id));

        assertEquals("image/webp", one("SELECT mime FROM media.files WHERE id = '" + id + "'"));
        String key = one("SELECT storage_key FROM media.files WHERE id = '" + id + "'");
        assertEquals("media/" + alice + "/" + id + ".webp", key);
        assertTrue(Files.exists(stored(key)));
        assertFalse(Files.exists(stored("media/tmp/" + id)), "Original gelöscht");
        byte[] out = Files.readAllBytes(stored(key));
        assertEquals("RIFF", new String(out, 0, 4, StandardCharsets.ISO_8859_1));
        assertFalse(contains(out, "Exif"));
        assertFalse(contains(out, "GPS"));
        String header = vipsHeader(stored(key));
        assertFalse(header.toLowerCase().contains("exif"), header);
        assertFalse(header.contains("GPS"), header);
        assertEquals("1600", one("SELECT width FROM media.files WHERE id = '" + id + "'"));
        assertEquals("800", one("SELECT height FROM media.files WHERE id = '" + id + "'"));
        assertEquals(String.valueOf(out.length), one("SELECT bytes FROM media.files WHERE id = '" + id + "'"));
        assertTrue(await(() -> probe.processed.size() == 1));
        assertEquals(new MediaProcessed(UUID.fromString(id), alice, true), probe.processed.get(0));
    }

    @Test
    void smallPhotoIsNotUpscaled() throws Exception {
        start("{\"autoApprove\":true}");
        String id = upload("?kind=photo&purpose=profile", jpegWithGps(320, 200));
        assertEquals("approved", await(id));
        assertEquals("320", one("SELECT width FROM media.files WHERE id = '" + id + "'"));
    }

    @Test
    void videoIsClippedToBudgetAndScaled() throws Exception {
        start("{\"autoApprove\":true}");
        String id = upload("?kind=video&purpose=profile", webm(20, "320x240"));
        assertEquals("approved", await(id));
        int ms = Integer.parseInt(one("SELECT duration_ms FROM media.files WHERE id = '" + id + "'"));
        assertTrue(ms > 10_000 && ms <= 15_100, "Dauer " + ms);
        assertEquals("video/webm", one("SELECT mime FROM media.files WHERE id = '" + id + "'"));
        assertTrue(Integer.parseInt(one("SELECT height FROM media.files WHERE id = '" + id + "'")) <= 720);
        String key = one("SELECT storage_key FROM media.files WHERE id = '" + id + "'");
        assertEquals("media/" + alice + "/" + id + ".webm", key);
        assertTrue(Files.exists(stored(key)));
        assertFalse(Files.exists(stored("media/tmp/" + id)));
    }

    @Test
    void largeVideoIsScaledDownTo720() throws Exception {
        start("{\"autoApprove\":true}");
        String id = upload("?kind=video&purpose=profile", webm(2, "1920x1080"));
        assertEquals("approved", await(id));
        assertEquals("720", one("SELECT height FROM media.files WHERE id = '" + id + "'"));
        assertEquals("1280", one("SELECT width FROM media.files WHERE id = '" + id + "'"));
    }

    @Test
    void audioIsClippedTo60Seconds() throws Exception {
        start("{\"autoApprove\":true}");
        String id = upload("?kind=audio&purpose=profile", oggAudio(90));
        assertEquals("approved", await(id));
        int ms = Integer.parseInt(one("SELECT duration_ms FROM media.files WHERE id = '" + id + "'"));
        assertTrue(ms > 50_000 && ms <= 60_100, "Dauer " + ms);
        assertEquals("audio/ogg", one("SELECT mime FROM media.files WHERE id = '" + id + "'"));
        assertTrue(Files.exists(stored("media/" + alice + "/" + id + ".ogg")));
    }

    @Test
    void brokenFileIsRejectedWithoutRetry() throws Exception {
        start("{\"autoApprove\":true}");
        byte[] junk = new byte[3000];
        junk[0] = (byte) 0xFF;
        junk[1] = (byte) 0xD8;
        junk[2] = (byte) 0xFF;
        junk[3] = (byte) 0xE0;
        for (int i = 4; i < junk.length; i++) {
            junk[i] = (byte) (i * 31);
        }
        String id = upload("?kind=photo&purpose=profile", junk);
        assertEquals("rejected", await(id));
        assertFalse(Files.exists(stored("media/tmp/" + id)), "Original gelöscht");
        assertTrue(await(() -> {
            try {
                return "0".equals(one("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'media.transcode'"));
            } catch (Exception e) {
                return false;
            }
        }), "Job ist erledigt, kein Retry");
        assertTrue(await(() -> probe.processed.size() == 1));
        assertEquals(new MediaProcessed(UUID.fromString(id), alice, false), probe.processed.get(0));
    }

    @Test
    void brokenVideoIsRejected() throws Exception {
        start("{\"autoApprove\":true}");
        byte[] mp4 = new byte[4000];
        byte[] head = "\0\0\0\u0018ftypisom".getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(head, 0, mp4, 0, head.length);
        for (int i = head.length; i < mp4.length; i++) {
            mp4[i] = (byte) (i * 17);
        }
        String id = upload("?kind=video&purpose=profile", mp4);
        assertEquals("rejected", await(id));
        assertFalse(Files.exists(stored("media/tmp/" + id)));
    }

    @Test
    void videoUploadedAsAudioIsRejected() throws Exception {
        start("{\"autoApprove\":true}");
        String id = upload("?kind=audio&purpose=profile", webm(3, "320x240"));
        assertEquals("rejected", await(id));
        assertFalse(Files.exists(stored("media/tmp/" + id)));
    }

    @Test
    void audioUploadedAsVideoIsRejected() throws Exception {
        start("{\"autoApprove\":true}");
        byte[] webmAudio = ffmpeg("a.webm", "-f", "lavfi", "-i", "sine", "-t", "2", "-c:a", "libopus");
        String id = upload("?kind=video&purpose=profile", webmAudio);
        assertEquals("rejected", await(id));
    }

    @Test
    void tooManyPixelsAreRejected() throws Exception {
        start("{\"autoApprove\":true,\"maxPixels\":1000}");
        String id = upload("?kind=photo&purpose=profile", jpegWithGps(100, 100));
        assertEquals("rejected", await(id));
    }

    @Test
    void secondProfileVideoIsClippedToRemainingBudget() throws Exception {
        start("{\"autoApprove\":true}");
        String first = upload("?kind=video&purpose=profile", webm(10, "320x240"));
        assertEquals("approved", await(first));
        String second = upload("?kind=video&purpose=profile", webm(10, "320x240"));
        assertEquals("approved", await(second));
        int a = Integer.parseInt(one("SELECT duration_ms FROM media.files WHERE id = '" + first + "'"));
        int b = Integer.parseInt(one("SELECT duration_ms FROM media.files WHERE id = '" + second + "'"));
        assertTrue(a >= 9_800 && a <= 10_100, "erste " + a);
        assertTrue(b > 4_000 && a + b <= 15_100, "zweite " + b);
        // Jetzt ist nichts mehr übrig.
        String third = upload("?kind=video&purpose=profile", webm(2, "320x240"));
        assertEquals("rejected", await(third));
    }

    @Test
    void chatVideoIsNotCountedAgainstProfileBudget() throws Exception {
        start("{\"autoApprove\":true}");
        String id = upload("?kind=video&purpose=profile", webm(15, "320x240"));
        assertEquals("approved", await(id));
        String chat = upload("?kind=video&purpose=chat", webm(3, "320x240"));
        assertEquals("approved", await(chat));
    }

    @Test
    void autoApproveOutsideDevFailsAtStart() {
        Exception e = assertThrows(Exception.class, () -> start("prod", "{\"autoApprove\":true}"));
        Throwable t = e;
        boolean found = false;
        while (t != null) {
            if (t.getMessage() != null && t.getMessage().contains("autoApprove")) {
                found = true;
            }
            t = t.getCause();
        }
        assertTrue(found, e.toString());
    }

    @Test
    void withoutAutoApproveFileIsApprovedUntilSecurityCasesExist() throws Exception {
        start("{}");
        String id = upload("?kind=photo&purpose=profile", jpegWithGps(300, 200));
        assertEquals("approved", await(id));
    }

    @Test
    void mediaReviewedSetsStatusAndDeletesRejectedFile() throws Exception {
        start("{}");
        String id = upload("?kind=photo&purpose=profile", jpegWithGps(300, 200));
        assertEquals("approved", await(id));
        String key = one("SELECT storage_key FROM media.files WHERE id = '" + id + "'");

        exec("UPDATE media.files SET status = 'pending' WHERE id = '" + id + "'");
        probe.review(UUID.fromString(id), true);
        assertTrue(await(() -> {
            try {
                return "approved".equals(one("SELECT status FROM media.files WHERE id = '" + id + "'"));
            } catch (Exception e) {
                return false;
            }
        }));
        assertTrue(Files.exists(stored(key)));

        exec("UPDATE media.files SET status = 'pending' WHERE id = '" + id + "'");
        probe.review(UUID.fromString(id), false);
        assertTrue(await(() -> {
            try {
                return "rejected".equals(one("SELECT status FROM media.files WHERE id = '" + id + "'"));
            } catch (Exception e) {
                return false;
            }
        }));
        assertTrue(await(() -> !Files.exists(stored(key))), "Datei gelöscht");

        // Nicht pending: nichts mehr. Unbekannte Id: nichts.
        probe.review(UUID.fromString(id), true);
        probe.review(UUID.randomUUID(), false);
        Thread.sleep(1500);
        assertEquals("rejected", one("SELECT status FROM media.files WHERE id = '" + id + "'"));
    }

    @Test
    void reviewNeverApprovesAnUntranscodedOriginal() throws Exception {
        start("{}");
        String id = upload("?kind=photo&purpose=profile", jpegWithGps(300, 200));
        assertEquals("approved", await(id));
        UUID fake = UUID.randomUUID();
        exec("INSERT INTO media.files (id, owner_id, kind, purpose, status, mime, bytes, storage_key) VALUES ('" + fake
                + "', '" + alice + "', 'photo', 'profile', 'pending', 'image/jpeg', 10, 'media/tmp/" + fake + "')");
        probe.review(fake, true);
        Thread.sleep(2000);
        assertEquals("pending", one("SELECT status FROM media.files WHERE id = '" + fake + "'"));
    }

    @Test
    void timeoutRejectsAndLeavesNoProcess() throws Exception {
        start("{\"autoApprove\":true,\"processTimeoutSeconds\":1}");
        byte[] big = ffmpeg("big.mp4", "-f", "lavfi", "-i", "testsrc2=size=1920x1080:rate=30", "-t", "20",
                "-c:v", "mpeg4", "-q:v", "12");
        String id = upload("?kind=video&purpose=chat", big);
        assertEquals("rejected", await(id));
        assertFalse(Files.exists(stored("media/tmp/" + id)));
        assertTrue(await(() -> ProcessHandle.allProcesses().noneMatch(p -> p.info().arguments()
                .map(a -> String.join(" ", a).contains("yb-media-")).orElse(false))), "kein ffmpeg läuft mehr");
    }

    @Test
    void workDirIsRemoved() throws Exception {
        start("{\"autoApprove\":true}");
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        long before = countWorkDirs(tmp);
        String id = upload("?kind=photo&purpose=profile", jpegWithGps(300, 200));
        assertEquals("approved", await(id));
        assertTrue(await(() -> countWorkDirs(tmp) <= before));
        assertNotNull(id);
    }

    private static long countWorkDirs(Path tmp) {
        try (var s = Files.list(tmp)) {
            return s.filter(p -> p.getFileName().toString().startsWith("yb-media-")).count();
        } catch (Exception e) {
            return 0;
        }
    }
}
