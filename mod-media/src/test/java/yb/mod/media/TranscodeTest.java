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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
        start(slug, mediaJson, false);
    }

    private void start(String slug, String mediaJson, boolean securityActive) throws Exception {
        start(slug, mediaJson, securityActive, null);
    }

    private void start(String slug, String mediaJson, boolean securityActive, Proc.ProcFactory procs) throws Exception {
        TenantConfig base = tenant(slug, securityActive ? List.of("auth", "security", "media", "probe")
                : List.of("auth", "media", "probe"));
        Map<String, JsonNode> cfg = new HashMap<>();
        cfg.put("media", JSON.readTree(mediaJson));
        TenantConfig t = new TenantConfig(base.slug(), base.name(), base.http(), base.db(), base.jobs(), base.ws(),
                base.texts(), base.modules(), cfg, null, new TenantConfig.Storage("local", storageDir.toString()));
        kernel = TestKernel.startFastJobs(t, secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), new StubSecurity(), procs == null ? new MediaModule() : new MediaModule(procs), probe));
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
        assertTrue(key.matches("media/" + alice + "/" + id + "-[0-9a-f-]{36}\\.webp"), key);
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
        assertTrue(key.matches("media/" + alice + "/" + id + "-[0-9a-f-]{36}\\.webm"), key);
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
        assertTrue(Files.exists(stored(one("SELECT storage_key FROM media.files WHERE id = '" + id + "'"))));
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

    // ---- Härtung (Review) ----

    @Test
    void id3PrefixWithHlsPlaylistIsRejected() throws Exception {
        start("{\"autoApprove\":true}");
        Path target = gen.resolve("target.webm");
        Files.write(target, webm(1, "320x240"));
        String playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:3\n#EXTINF:2,\nfile:" + target + "\n#EXT-X-ENDLIST\n";
        String id = upload("?kind=audio&purpose=profile", join(id3(), playlist.getBytes(StandardCharsets.UTF_8)));
        assertEquals("rejected", await(id));
        assertFalse(Files.exists(stored("media/tmp/" + id)));
    }

    @Test
    void id3PrefixWithConcatScriptIsRejected() throws Exception {
        start("{\"autoApprove\":true}");
        Path target = gen.resolve("target2.webm");
        Files.write(target, webm(1, "320x240"));
        String script = "ffconcat version 1.0\nfile " + target + "\n";
        String id = upload("?kind=audio&purpose=profile", join(id3(), script.getBytes(StandardCharsets.UTF_8)));
        assertEquals("rejected", await(id));
    }

    private static byte[] id3() {
        return new byte[]{'I', 'D', '3', 3, 0, 0, 0, 0, 0, 0};
    }

    private static byte[] join(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    private String info(Path f) throws Exception {
        Process p = new ProcessBuilder("ffprobe", "-v", "error", "-print_format", "json", "-show_format",
                "-show_streams", f.toString()).redirectErrorStream(true).start();
        String s = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        return s;
    }

    @Test
    void videoMetadataIsStripped() throws Exception {
        start("{\"autoApprove\":true}");
        byte[] src = ffmpeg("meta.mkv", "-f", "lavfi", "-i", "testsrc=size=320x240:rate=10", "-f", "lavfi", "-i", "sine",
                "-t", "2", "-c:v", "libvpx-vp9", "-c:a", "libopus", "-metadata", "title=GLOBALSECRET",
                "-metadata:s:v", "title=VIDSECRET", "-metadata:s:a", "title=AUDSECRET", "-metadata:s:a", "language=deu",
                "-metadata:s:v", "handler_name=HANDLERSECRET");
        assertTrue(contains(src, "GLOBALSECRET"));
        String id = upload("?kind=video&purpose=profile", src);
        assertEquals("approved", await(id));
        Path out = stored(one("SELECT storage_key FROM media.files WHERE id = '" + id + "'"));
        String info = info(out);
        byte[] bytes = Files.readAllBytes(out);
        for (String secret : new String[]{"GLOBALSECRET", "VIDSECRET", "AUDSECRET", "HANDLERSECRET", "deu"}) {
            assertFalse(info.contains(secret), secret + " in " + info);
            assertFalse(contains(bytes, secret), secret);
        }
    }

    @Test
    void audioMetadataAndCoverAreStripped() throws Exception {
        start("{\"autoApprove\":true}");
        Path cover = gen.resolve("cover.jpg");
        ffmpeg("cover.jpg", "-f", "lavfi", "-i", "testsrc=size=64x64:rate=1", "-frames:v", "1");
        Path mp3 = gen.resolve("tagged.mp3");
        run("ffmpeg", "-nostdin", "-y", "-loglevel", "error", "-f", "lavfi", "-i", "sine", "-i", cover.toString(),
                "-t", "2", "-map", "0:a", "-map", "1:v", "-c:a", "libmp3lame", "-c:v", "mjpeg", "-id3v2_version", "3",
                "-disposition:v", "attached_pic", "-metadata", "title=SONGSECRET", "-metadata", "artist=ARTISTSECRET",
                mp3.toString());
        assertTrue(contains(Files.readAllBytes(mp3), "SONGSECRET"));
        String id = upload("?kind=audio&purpose=profile", Files.readAllBytes(mp3));
        assertEquals("approved", await(id));
        Path out = stored(one("SELECT storage_key FROM media.files WHERE id = '" + id + "'"));
        String info = info(out);
        byte[] bytes = Files.readAllBytes(out);
        assertFalse(info.contains("SONGSECRET") || info.contains("ARTISTSECRET"), info);
        assertFalse(info.contains("\"video\""), "kein Cover-Stream: " + info);
        assertFalse(contains(bytes, "SONGSECRET"));
        assertFalse(contains(bytes, "ARTISTSECRET"));
    }

    @Test
    void outputAtTheSizeCapIsRejected() throws Exception {
        // Der Upload (niedrige Bitrate) passt unter das Limit, die Umwandlung mit 1500 kbit/s nicht.
        byte[] small = ffmpeg("small.webm", "-f", "lavfi", "-i", "testsrc=size=640x480:rate=25", "-t", "3",
                "-c:v", "libvpx-vp9", "-b:v", "20k");
        assertTrue(small.length < 30_000, "Eingabe " + small.length);
        start("{\"autoApprove\":true,\"maxUploadBytes\":30000}");
        String id = upload("?kind=video&purpose=profile", small);
        assertEquals("rejected", await(id));
    }

    @Test
    void tooManyStreamsAreRejected() throws Exception {
        start("{\"autoApprove\":true}");
        List<String> args = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            args.addAll(List.of("-f", "lavfi", "-i", "sine=frequency=" + (200 + i * 50)));
        }
        args.addAll(List.of("-t", "1", "-c:a", "libopus"));
        for (int i = 0; i < 9; i++) {
            args.addAll(List.of("-map", Integer.toString(i)));
        }
        byte[] src = ffmpeg("many.mkv", args.toArray(String[]::new));
        String id = upload("?kind=audio&purpose=profile", src);
        assertEquals("rejected", await(id));
    }

    @Test
    void outsideDevWithoutSecurityAndWithoutAutoApproveFailsToStart() {
        Exception e = assertThrows(Exception.class, () -> start("prod", "{}", false));
        Throwable t = e;
        boolean found = false;
        while (t != null) {
            found |= t.getMessage() != null && t.getMessage().contains("braucht security");
            t = t.getCause();
        }
        assertTrue(found, e.toString());
    }

    @Test
    void withSecurityActiveTheProcessedFileStaysPending() throws Exception {
        start("dev", "{}", true);
        String id = upload("?kind=photo&purpose=profile", jpegWithGps(300, 200));
        assertTrue(await(() -> {
            try {
                return one("SELECT storage_key FROM media.files WHERE id = '" + id + "'").startsWith("media/" + alice);
            } catch (Exception e) {
                return false;
            }
        }));
        assertEquals("pending", one("SELECT status FROM media.files WHERE id = '" + id + "'"));
        // Ein Fall media_review, in derselben tx angelegt, mit details.kind für die Admin-Oberfläche.
        assertEquals("1", one("SELECT count(*) FROM security.cases WHERE ref_id = '" + id + "'"));
        assertEquals("media_review", one("SELECT kind FROM security.cases WHERE ref_id = '" + id + "'"));
        assertEquals("media", one("SELECT module FROM security.cases WHERE ref_id = '" + id + "'"));
        assertEquals("media", one("SELECT source FROM security.cases WHERE ref_id = '" + id + "'"));
        assertEquals(alice.toString(), one("SELECT subject_id FROM security.cases WHERE ref_id = '" + id + "'"));
        assertNull(one("SELECT reporter_id FROM security.cases WHERE ref_id = '" + id + "'"));
        assertEquals("{\"kind\": \"photo\"}", one("SELECT details FROM security.cases WHERE ref_id = '" + id + "'"));
        assertTrue(Files.exists(stored(one("SELECT storage_key FROM media.files WHERE id = '" + id + "'"))));
        assertFalse(Files.exists(stored("media/tmp/" + id)));
    }

    @Test
    void noDbTransactionStaysOpenWhileFfmpegRuns() throws Exception {
        start("{\"autoApprove\":true}");
        String id = upload("?kind=video&purpose=profile", webm(15, "1280x720"));
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        boolean checked = false;
        while (System.nanoTime() < end && "pending".equals(one("SELECT status FROM media.files WHERE id = '" + id + "'"))) {
            boolean running = ProcessHandle.allProcesses().anyMatch(p -> p.info().arguments()
                    .map(a -> String.join(" ", a).contains("yb-media-") && String.join(" ", a).contains("libvpx-vp9"))
                    .orElse(false));
            if (running) {
                assertEquals("0", one("SELECT count(*) FROM pg_stat_activity WHERE usename = 'media' "
                        + "AND state LIKE 'idle in transaction%'"), "keine offene tx während ffmpeg läuft");
                checked = true;
                break;
            }
            Thread.sleep(20);
        }
        await(id);
        assertTrue(checked, "ffmpeg wurde während des Tests nicht beobachtet");
    }

    @Test
    void poisonFileIsRejectedAfterRepeatedCrashes() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Proc.ProcFactory crashing = cfg -> new Proc(cfg.processTimeoutSeconds(), cfg.maxParallelTranscodes()) {
            @Override
            String run(Path workDir, List<String> argv, long deadline) throws ProcFailed {
                if (argv.contains("-show_format")) {
                    calls.incrementAndGet();
                    throw new ProcInfraException("simuliertes Signal");
                }
                return super.run(workDir, argv, deadline);
            }
        };
        start("dev", "{\"autoApprove\":true}", false, crashing);
        String id = upload("?kind=video&purpose=profile", webm(2, "320x240"));
        assertEquals("rejected", await(id));
        assertEquals(4, calls.get(), "3 Wiederholungen, dann crash_loop");
        assertEquals("4", one("SELECT attempts FROM media.files WHERE id = '" + id + "'"));
        assertFalse(Files.exists(stored("media/tmp/" + id)));
        assertTrue(await(() -> probe.processed.stream().anyMatch(p -> !p.ok())));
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
