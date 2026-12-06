package yb.mod.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.http.ApiError;
import yb.kernel.module.ModuleContext;
import yb.ports.media.MediaProcessed;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Job {@code media.transcode}: prüft die Datei mit ffprobe bzw. vips, wandelt sie um (WebP, VP9/Opus in WebM, Opus
 * in Ogg, alles ohne Metadaten), misst das Ergebnis, prüft das Budget noch einmal mit den echten Werten und legt sie
 * unter {@code media/<owner>/<id>.<ext>} ab. Eine kaputte oder zu große Datei ist {@code rejected}, nie eine
 * Exception (kein Retry-Loop). Nur Infrastrukturfehler (DB, Storage-I/O) werfen und werden wiederholt.
 */
final class MediaTranscoder implements Transcoder {

    private static final Logger LOG = LoggerFactory.getLogger(MediaTranscoder.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** Namespace des Advisory Locks von {@code media.reserve} ('medi'). */
    private static final int LOCK_NS = 1835363689;
    /** Toleranz für die Dauer: Container und Opus-Frames runden um wenige Millisekunden. */
    private static final int DURATION_SLACK_MS = 100;
    private static final Set<String> PHOTO_LOADERS = Set.of("jpegload", "pngload", "webpload");
    private static final Set<String> AUDIO_FORMATS = Set.of("mp3", "ogg", "mov", "mp4", "m4a", "matroska", "webm");
    private static final Set<String> VIDEO_FORMATS = Set.of("mov", "mp4", "matroska", "webm");

    /** Die Datei wird abgelehnt. {@code code} ist ein fester Grund ohne Inhalt. */
    private static final class Reject extends Exception {
        private final String code;

        Reject(String code) {
            super(code);
            this.code = code;
        }
    }

    private record Row(UUID id, UUID owner, String kind, String purpose, String key) {
    }

    private record Result(Path file, String mime, String ext, long bytes, Integer durationMs, Integer width,
                          Integer height) {
    }

    private final ModuleContext ctx;
    private final MediaConfig cfg;
    private final Proc proc;

    MediaTranscoder(ModuleContext ctx, MediaConfig cfg) {
        this.ctx = ctx;
        this.cfg = cfg;
        this.proc = new Proc(cfg.processTimeoutSeconds(), cfg.maxParallelTranscodes());
    }

    /** Prüft beim Start, ob die vier Programme da sind. */
    void checkTools() {
        Path dir = null;
        try {
            dir = Files.createTempDirectory("yb-media-");
            proc.run(dir, List.of("ffmpeg", "-version"));
            proc.run(dir, List.of("ffprobe", "-version"));
            proc.run(dir, List.of("vipsthumbnail", "--version"));
            proc.run(dir, List.of("vipsheader", "--version"));
        } catch (Proc.ProcFailed | IOException e) {
            throw new yb.kernel.module.ModuleException("media: ffmpeg, ffprobe, vipsthumbnail und vipsheader müssen "
                    + "installiert sein (Debian/Ubuntu: apt-get install libvips-tools ffmpeg)");
        } finally {
            deleteTree(dir);
        }
    }

    @Override
    public void process(UUID fileId, Connection c) throws SQLException {
        Row row = read(c, fileId);
        if (row == null) {
            return;
        }
        Path work;
        try {
            work = Files.createTempDirectory("yb-media-");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String finalKey = null;
        try (Proc.Permit ignored = proc.acquire()) {
            Result r;
            try {
                r = transcode(row, c, work);
            } catch (Reject e) {
                reject(c, row, e.code);
                return;
            }
            finalKey = finish(c, row, r);
        } catch (Reject e) {
            reject(c, row, e.code);
        } catch (SQLException | RuntimeException e) {
            // Die Datei im Endschlüssel gehört nicht zu einer committeten Zeile, also wieder weg.
            if (finalKey != null) {
                safeDelete(finalKey);
            }
            throw e;
        } finally {
            deleteTree(work);
        }
    }

    // ---- Ablauf ----

    private Row read(Connection c, UUID id) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT owner_id, kind, purpose, status, storage_key FROM media.files WHERE id = ?")) {
            p.setObject(1, id);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next() || !"pending".equals(rs.getString(4)) || !rs.getString(5).startsWith("media/tmp/")) {
                    return null;
                }
                return new Row(id, rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(5));
            }
        }
    }

    /** Original holen, prüfen, umwandeln, messen. Hier ist noch nichts in DB oder Storage geändert. */
    private Result transcode(Row row, Connection c, Path work) throws Reject, SQLException {
        Path in = work.resolve("in");
        try (InputStream src = ctx.storage().get(row.key())) {
            Files.copy(src, in);
        } catch (ApiError e) {
            if (e.status() == 404) {
                throw new Reject("original_missing");
            }
            throw e;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            return switch (row.kind()) {
                case "photo" -> photo(in, work);
                case "video" -> video(row, c, in, work);
                case "audio" -> audio(row, c, in, work);
                default -> throw new Reject("kind");
            };
        } catch (Proc.ProcFailed e) {
            throw new Reject("proc_" + e.code());
        }
    }

    private Result photo(Path in, Path work) throws Reject, Proc.ProcFailed {
        // Nur die Lader, die der Upload auch zulässt (Magic Bytes): kein SVG, PDF, TIFF, Magick.
        String loader = proc.run(work, List.of("vipsheader", "-f", "vips-loader", in.toString())).strip();
        if (!PHOTO_LOADERS.contains(loader)) {
            throw new Reject("format");
        }
        long w = header(work, in, "width");
        long h = header(work, in, "height");
        if (w <= 0 || h <= 0 || w * h > cfg.maxPixels()) {
            throw new Reject("pixels");
        }
        Path out = work.resolve("out.webp");
        int max = cfg.photoMaxPx();
        // Nur verkleinern ('>'), die EXIF-Drehung wendet vipsthumbnail an, keep=none entfernt alle Metadaten.
        proc.run(work, List.of("vipsthumbnail", "--vips-concurrency=2", "-s", max + "x" + max + ">",
                "--path=" + out + "[Q=" + cfg.photoQuality() + ",keep=none]", in.toString()));
        long ow = header(work, out, "width");
        long oh = header(work, out, "height");
        long bytes = size(out);
        if (ow <= 0 || oh <= 0 || ow > max || oh > max) {
            throw new Reject("output");
        }
        return new Result(out, "image/webp", "webp", bytes, null, (int) ow, (int) oh);
    }

    private long header(Path work, Path file, String field) throws Reject, Proc.ProcFailed {
        try {
            return Long.parseLong(proc.run(work, List.of("vipsheader", "-f", field, file.toString())).strip());
        } catch (NumberFormatException e) {
            throw new Reject("header");
        }
    }

    private Result video(Row row, Connection c, Path in, Path work) throws Reject, SQLException, Proc.ProcFailed {
        JsonNode probe = probe(work, in);
        Set<String> formats = formats(probe);
        if (disjoint(formats, VIDEO_FORMATS) || streams(probe, "video", false) < 1) {
            throw new Reject("format");
        }
        long seconds = restMs(row, c, cfg.profileVideoMaxMs());
        Path out = work.resolve("out.webm");
        List<String> argv = ffmpegBase(in, seconds);
        argv.addAll(List.of("-vf", "scale=-2:'min(" + cfg.videoMaxHeight() + ",ih)'",
                "-c:v", "libvpx-vp9", "-b:v", cfg.videoBitrateKbps() + "k",
                "-c:a", "libopus", "-b:a", "96k",
                "-map_metadata", "-1", "-map_chapters", "-1", "-sn", "-dn", "-threads", "2"));
        argv.addAll(List.of("-fs", Long.toString(cfg.maxUploadBytes()), out.toString()));
        proc.run(work, argv);
        JsonNode m = probe(work, out);
        int dur = durationMs(m);
        JsonNode v = firstStream(m, "video");
        if (v == null) {
            throw new Reject("output");
        }
        return new Result(out, "video/webm", "webm", size(out), dur, v.path("width").asInt(0), v.path("height").asInt(0));
    }

    private Result audio(Row row, Connection c, Path in, Path work) throws Reject, SQLException, Proc.ProcFailed {
        JsonNode probe = probe(work, in);
        Set<String> formats = formats(probe);
        // Ein Cover (attached_pic) ist erlaubt, ein echter Video-Stream nicht (sonst wäre es ein Video als Audio).
        if (disjoint(formats, AUDIO_FORMATS) || streams(probe, "audio", true) < 1 || streams(probe, "video", false) > 0) {
            throw new Reject("format");
        }
        long seconds = restMs(row, c, cfg.profileAudioMaxMs());
        Path out = work.resolve("out.ogg");
        List<String> argv = ffmpegBase(in, seconds);
        argv.addAll(List.of("-vn", "-c:a", "libopus", "-b:a", cfg.audioBitrateKbps() + "k",
                "-map_metadata", "-1", "-map_chapters", "-1"));
        argv.addAll(List.of("-fs", Long.toString(cfg.maxUploadBytes()), out.toString()));
        proc.run(work, argv);
        JsonNode m = probe(work, out);
        return new Result(out, "audio/ogg", "ogg", size(out), durationMs(m), null, null);
    }

    private List<String> ffmpegBase(Path in, long ms) {
        List<String> argv = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-y", "-hide_banner", "-loglevel", "error",
                "-protocol_whitelist", "file", "-i", in.toString(), "-t", ms / 1000 + "." + String.format("%03d", ms % 1000)));
        return argv;
    }

    /**
     * Restbudget in ms: bei {@code profile} das Maximum minus die Dauer der eigenen anderen Dateien gleicher Art
     * (pending/approved), bei {@code chat} das Maximum. Ohne Rest wird die Datei abgelehnt.
     */
    private long restMs(Row row, Connection c, int maxMs) throws SQLException, Reject {
        long rest = maxMs;
        if ("profile".equals(row.purpose())) {
            rest -= usedDuration(c, row);
        }
        if (rest <= 0) {
            throw new Reject("budget");
        }
        return rest;
    }

    private long usedDuration(Connection c, Row row) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT coalesce(sum(duration_ms), 0) FROM media.files WHERE owner_id = ? AND purpose = 'profile' "
                        + "AND kind = ? AND status IN ('pending', 'approved') AND id <> ?")) {
            p.setObject(1, row.owner());
            p.setString(2, row.kind());
            p.setObject(3, row.id());
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    // ---- ffprobe ----

    private JsonNode probe(Path work, Path file) throws Reject, Proc.ProcFailed {
        String out = proc.run(work, List.of("ffprobe", "-v", "error", "-print_format", "json", "-show_format",
                "-show_streams", "-protocol_whitelist", "file", file.toString()));
        try {
            JsonNode n = JSON.readTree(out);
            if (n == null || !n.path("format").isObject()) {
                throw new Reject("probe");
            }
            return n;
        } catch (IOException e) {
            throw new Reject("probe");
        }
    }

    private static Set<String> formats(JsonNode probe) {
        return Set.of(probe.path("format").path("format_name").asText("").split(","));
    }

    private static boolean disjoint(Set<String> a, Set<String> b) {
        return a.stream().noneMatch(b::contains);
    }

    /** Anzahl Streams einer Art. {@code attachedPicCounts}: ob ein Cover mitzählt. */
    private static int streams(JsonNode probe, String type, boolean attachedPicCounts) {
        int n = 0;
        for (JsonNode s : probe.path("streams")) {
            if (type.equals(s.path("codec_type").asText()) && (attachedPicCounts || s.path("disposition")
                    .path("attached_pic").asInt(0) == 0)) {
                n++;
            }
        }
        return n;
    }

    private static JsonNode firstStream(JsonNode probe, String type) {
        for (JsonNode s : probe.path("streams")) {
            if (type.equals(s.path("codec_type").asText())) {
                return s;
            }
        }
        return null;
    }

    private static int durationMs(JsonNode probe) throws Reject {
        String d = probe.path("format").path("duration").asText(null);
        try {
            double sec = d == null ? 0 : Double.parseDouble(d);
            long ms = Math.round(sec * 1000);
            if (!(sec > 0) || ms > Integer.MAX_VALUE) {
                throw new Reject("duration");
            }
            return (int) ms;
        } catch (NumberFormatException e) {
            throw new Reject("duration");
        }
    }

    private static long size(Path f) throws Reject {
        try {
            long n = Files.size(f);
            if (n <= 0) {
                throw new Reject("output");
            }
            return n;
        } catch (IOException e) {
            throw new Reject("output");
        }
    }

    // ---- Abschluss ----

    /** Budget neu prüfen, Ergebnis speichern, Zeile setzen, Original löschen. Gibt den Endschlüssel zurück. */
    private String finish(Connection c, Row row, Result r) throws SQLException, Reject {
        // Gleicher Lock wie media.reserve: Uploads und Transkodierungen desselben Owners laufen nacheinander.
        try (PreparedStatement p = c.prepareStatement("SELECT pg_advisory_xact_lock(?, hashtext(?))")) {
            p.setInt(1, LOCK_NS);
            p.setString(2, row.owner().toString());
            p.execute();
        }
        // Zeile sperren und noch einmal prüfen: gelöscht oder von einem anderen Lauf erledigt heißt nichts tun.
        try (PreparedStatement p = c.prepareStatement(
                "SELECT 1 FROM media.files WHERE id = ? AND status = 'pending' AND storage_key = ? FOR UPDATE")) {
            p.setObject(1, row.id());
            p.setString(2, row.key());
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
            }
        }
        if ("profile".equals(row.purpose())) {
            recheckBudget(c, row, r);
        }
        String finalKey = "media/" + row.owner() + "/" + row.id() + "." + r.ext();
        try (InputStream in = Files.newInputStream(r.file())) {
            ctx.storage().put(finalKey, in, r.bytes(), r.mime());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String status = status();
        try (PreparedStatement p = c.prepareStatement(
                "UPDATE media.files SET storage_key = ?, mime = ?, bytes = ?, duration_ms = ?, width = ?, height = ?, "
                        + "status = ? WHERE id = ?")) {
            p.setString(1, finalKey);
            p.setString(2, r.mime());
            p.setLong(3, r.bytes());
            p.setObject(4, r.durationMs());
            p.setObject(5, r.width());
            p.setObject(6, r.height());
            p.setString(7, status);
            p.setObject(8, row.id());
            p.executeUpdate();
        }
        ctx.storage().delete(row.key());
        ctx.events().later(new MediaProcessed(row.id(), row.owner(), true));
        return finalKey;
    }

    private String status() {
        if (!cfg.autoApprove()) {
            // Übergang: security.create_case('media_review', …) kommt mit security PR B. Bis dahin gibt es keine Prüfung.
            LOG.warn("media: media_review ohne security.create_case, Datei wird ohne Prüfung freigegeben");
        }
        return "approved";
    }

    /** Echte Bytes und Dauer gegen das Profil-Budget, unter dem Lock des Owners. */
    private void recheckBudget(Connection c, Row row, Result r) throws SQLException, Reject {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT coalesce(sum(bytes), 0), coalesce(sum(duration_ms) FILTER (WHERE kind = ?), 0) "
                        + "FROM media.files WHERE owner_id = ? AND purpose = 'profile' "
                        + "AND status IN ('pending', 'approved') AND id <> ?")) {
            p.setString(1, row.kind());
            p.setObject(2, row.owner());
            p.setObject(3, row.id());
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                long bytes = rs.getLong(1) + r.bytes();
                long dur = rs.getLong(2) + (r.durationMs() == null ? 0 : r.durationMs());
                int max = "audio".equals(row.kind()) ? cfg.profileAudioMaxMs() : cfg.profileVideoMaxMs();
                boolean timed = !"photo".equals(row.kind());
                if (bytes > cfg.profileBudgetBytes() || (timed && dur > max + DURATION_SLACK_MS)) {
                    throw new Reject("budget");
                }
            }
        }
    }

    /** Abgelehnt: Zeile {@code rejected}, Original weg, Event. Kein Throw. */
    private void reject(Connection c, Row row, String code) throws SQLException {
        int n;
        try (PreparedStatement p = c.prepareStatement(
                "UPDATE media.files SET status = 'rejected' WHERE id = ? AND status = 'pending' AND storage_key = ?")) {
            p.setObject(1, row.id());
            p.setString(2, row.key());
            n = p.executeUpdate();
        }
        if (n == 0) {
            return;
        }
        ctx.storage().delete(row.key());
        ctx.events().later(new MediaProcessed(row.id(), row.owner(), false));
        LOG.warn("media: Datei {} abgelehnt ({})", row.id(), code);
    }

    // ---- Hilfen ----

    private void safeDelete(String key) {
        try {
            ctx.storage().delete(key);
        } catch (RuntimeException e) {
            LOG.warn("media: Datei {} nach Fehler nicht gelöscht ({})", key, e.getClass().getSimpleName());
        }
    }

    static void deleteTree(Path dir) {
        if (dir == null) {
            return;
        }
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    LOG.warn("media: Arbeitsordner {} nicht ganz gelöscht", dir.getFileName());
                }
            });
        } catch (IOException e) {
            LOG.warn("media: Arbeitsordner {} nicht lesbar", dir.getFileName());
        }
    }
}
