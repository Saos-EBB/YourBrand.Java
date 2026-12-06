package yb.mod.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.http.ApiError;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;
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
    private static final int MAX_STREAMS = 8;
    /** Ab dem vierten Versuch ({@code attempts > 3}) wird eine Datei mit Infrastrukturfehler abgelehnt. */
    private static final int MAX_ATTEMPTS = 3;
    /**
     * Erlaubte Demuxer für ffmpeg und ffprobe ({@code -format_whitelist}), geprüft mit {@code ffmpeg -demuxers}:
     * mov heißt dort "mov,mp4,m4a,3gp,3g2,mj2", matroska "matroska,webm". Ohne die Liste läse ffmpeg auch concat,
     * hls oder image2 und damit beliebige lokale Dateien, die im Inhalt stehen.
     */
    private static final String VIDEO_WHITELIST = "mov,mp4,m4a,3gp,3g2,mj2,matroska,webm";
    private static final String AUDIO_WHITELIST = VIDEO_WHITELIST + ",ogg,mp3";

    /** Die Datei wird abgelehnt. {@code code} ist ein fester Grund ohne Inhalt. */
    private static final class Reject extends Exception {
        private final String code;

        Reject(String code) {
            super(code);
            this.code = code;
        }
    }

    private record Row(UUID id, UUID owner, String kind, String purpose, String key, long bytes, int attempts) {
    }

    private record Result(Path file, String mime, String ext, long bytes, Integer durationMs, Integer width,
                          Integer height) {
    }

    private final ModuleContext ctx;
    private final MediaConfig cfg;
    private final Proc proc;
    private final yb.kernel.db.ModuleDb db;
    private final boolean securityActive;

    private final MediaJournal journal;

    MediaTranscoder(ModuleContext ctx, MediaConfig cfg, Proc proc, MediaJournal journal) {
        this.journal = journal;
        this.ctx = ctx;
        this.cfg = cfg;
        this.db = ctx.db();
        this.securityActive = ctx.tenant().isModuleActive("security");
        this.proc = proc;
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
        } catch (Proc.ProcFailed | Proc.ProcInfraException | IOException e) {
            throw new ModuleException("media: ffmpeg, ffprobe, vipsthumbnail und vipsheader müssen "
                    + "installiert sein (Debian/Ubuntu: apt-get install libvips-tools ffmpeg)");
        } finally {
            deleteTree(dir);
        }
    }

    /** Läuft ohne tx ({@code c} ist null): Prozesse halten keine DB-Verbindung, jede DB-Arbeit ist eine kurze tx. */
    @Override
    public boolean needsTx() {
        return false;
    }

    private enum Outcome { DONE, REJECTED, GONE }

    @Override
    public void process(UUID fileId, Connection c) {
        // tx 1: lesen, ob es etwas zu tun gibt.
        Row row = db.tx(null, conn -> read(conn, fileId));
        if (row == null) {
            return;
        }
        Path work;
        try {
            work = Files.createTempDirectory("yb-media-");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try (Proc.Permit ignored = proc.acquire()) {
            Result r;
            try {
                r = transcode(row, proc.scope(work), work);
            } catch (Reject e) {
                rejectEarly(row, e.code);
                return;
            } catch (Proc.ProcInfraException e) {
                // Eine Datei, die das Programm immer wieder abstürzen lässt, darf nicht ewig wiederholt werden.
                if (row.attempts() > MAX_ATTEMPTS) {
                    rejectEarly(row, "crash_loop");
                    return;
                }
                throw e;
            }
            // Pro Lauf ein eigener Schlüssel: Ein paralleler Lauf löscht nie die fertige Datei eines anderen.
            String finalKey = "media/" + row.owner() + "/" + row.id() + "-" + UUID.randomUUID() + "." + r.ext();
            // Ohne Lock und ohne Verbindung: erst die Datei, dann die kurze tx.
            journal.add(finalKey);
            try (InputStream in = Files.newInputStream(r.file())) {
                ctx.storage().put(finalKey, in, r.bytes(), r.mime());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            Outcome o;
            String why;
            try {
                Object[] res = db.tx(row.owner(), conn -> finish(conn, row, r, finalKey));
                o = (Outcome) res[0];
                why = (String) res[1];
            } catch (RuntimeException e) {
                // Unklarer Ausgang (z. B. Verbindungsabbruch beim Commit): Steht unser Schlüssel in der Zeile, ist
                // der Commit durch, dann bleibt die Datei.
                if (committedWith(row, finalKey)) {
                    safeDelete(row.key());
                    return;
                }
                safeDelete(finalKey);
                throw e;
            }
            // Erst nach dem Commit löschen: Ein Fehler davor lässt das Original für den Retry stehen.
            switch (o) {
                case DONE -> safeDelete(row.key());
                case REJECTED -> {
                    safeDelete(finalKey);
                    safeDelete(row.key());
                    LOG.warn("media: Datei {} abgelehnt ({})", row.id(), why);
                }
                case GONE -> safeDelete(finalKey);
            }
        } finally {
            deleteTree(work);
        }
    }

    /** Steht {@code key} jetzt als {@code storage_key} in der Zeile? Fehler beim Nachsehen heißt: nicht löschen. */
    private boolean committedWith(Row row, String key) {
        try {
            return Boolean.TRUE.equals(db.tx(row.owner(), conn -> {
                try (PreparedStatement p = conn.prepareStatement("SELECT storage_key FROM media.files WHERE id = ?")) {
                    p.setObject(1, row.id());
                    try (ResultSet rs = p.executeQuery()) {
                        return rs.next() && key.equals(rs.getString(1));
                    }
                }
            }));
        } catch (RuntimeException e) {
            return true;
        }
    }

    // ---- Ablauf ----

    /** Zählt den Versuch (für {@code crash_loop}) und liest die Zeile, nur {@code pending} mit {@code media/tmp/…}. */
    private Row read(Connection c, UUID id) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "UPDATE media.files SET attempts = attempts + 1 WHERE id = ? AND status = 'pending' "
                        + "AND storage_key LIKE 'media/tmp/%' "
                        + "RETURNING owner_id, kind, purpose, storage_key, bytes, attempts")) {
            p.setObject(1, id);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Row(id, rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getLong(5), rs.getInt(6));
            }
        }
    }

    /** Original holen, prüfen, umwandeln, messen. Hier ist noch nichts in DB oder Storage geändert. */
    private Result transcode(Row row, Proc.Scope scope, Path work) throws Reject {
        Path in = work.resolve("in");
        try {
            // Platz für Kopie, Ergebnis und Zwischenstand, sonst später (Retry), nicht ablehnen.
            if (Files.getFileStore(work).getUsableSpace() < 3 * row.bytes()) {
                throw new IllegalStateException("media: zu wenig Platz im Arbeitsordner");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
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
                case "photo" -> photo(in, scope);
                case "video" -> video(row, in, work, scope);
                case "audio" -> audio(row, in, work, scope);
                default -> throw new Reject("kind");
            };
        } catch (Proc.ProcFailed e) {
            throw new Reject("proc_" + e.code());
        }
    }

    private Result photo(Path in, Proc.Scope scope) throws Reject, Proc.ProcFailed {
        // Nur die Lader, die der Upload auch zulässt (Magic Bytes): kein SVG, PDF, TIFF, Magick.
        String loader = scope.run(List.of("vipsheader", "-f", "vips-loader", in.toString())).strip();
        if (!PHOTO_LOADERS.contains(loader)) {
            throw new Reject("format");
        }
        long w = header(scope, in, "width");
        long h = header(scope, in, "height");
        if (w <= 0 || h <= 0 || w * h > cfg.maxPixels()) {
            throw new Reject("pixels");
        }
        Path out = scope.workDir().resolve("out.webp");
        int max = cfg.photoMaxPx();
        // Nur verkleinern ('>'), die EXIF-Drehung wendet vipsthumbnail an, keep=none entfernt alle Metadaten.
        scope.run(List.of("vipsthumbnail", "--vips-concurrency=2", "-s", max + "x" + max + ">",
                "--path=" + out + "[Q=" + cfg.photoQuality() + ",keep=none]", in.toString()));
        long ow = header(scope, out, "width");
        long oh = header(scope, out, "height");
        long bytes = size(out);
        if (ow <= 0 || oh <= 0 || ow > max || oh > max) {
            throw new Reject("output");
        }
        return new Result(out, "image/webp", "webp", bytes, null, (int) ow, (int) oh);
    }

    private long header(Proc.Scope scope, Path file, String field) throws Reject, Proc.ProcFailed {
        try {
            return Long.parseLong(scope.run(List.of("vipsheader", "-f", field, file.toString())).strip());
        } catch (NumberFormatException e) {
            throw new Reject("header");
        }
    }

    private Result video(Row row, Path in, Path work, Proc.Scope scope) throws Reject, Proc.ProcFailed {
        JsonNode probe = probe(scope, in, VIDEO_WHITELIST);
        if (disjoint(formats(probe), VIDEO_FORMATS) || streams(probe, "video", false) < 1) {
            throw new Reject("format");
        }
        checkStreams(probe);
        int vIdx = firstIndex(probe, "video", false);
        int aIdx = firstIndex(probe, "audio", true);
        long seconds = restMs(row, cfg.profileVideoMaxMs());
        Path out = work.resolve("out.webm");
        List<String> argv = ffmpegBase(in, seconds, VIDEO_WHITELIST);
        argv.addAll(List.of("-filter_threads", "2", "-vf", "scale=-2:'min(" + cfg.videoMaxHeight() + ",ih)'",
                "-c:v", "libvpx-vp9", "-b:v", cfg.videoBitrateKbps() + "k",
                "-c:a", "libopus", "-b:a", "96k", "-map", "0:" + vIdx));
        if (aIdx >= 0) {
            argv.addAll(List.of("-map", "0:" + aIdx));
        }
        argv.addAll(List.of("-sn", "-dn"));
        outputOptions(argv, out);
        scope.run(argv);
        JsonNode m = probe(scope, out, VIDEO_WHITELIST);
        int dur = durationMs(m);
        JsonNode v = firstStream(m, "video");
        if (v == null) {
            throw new Reject("output");
        }
        return new Result(out, "video/webm", "webm", size(out), dur, v.path("width").asInt(0), v.path("height").asInt(0));
    }

    private Result audio(Row row, Path in, Path work, Proc.Scope scope) throws Reject, Proc.ProcFailed {
        JsonNode probe = probe(scope, in, AUDIO_WHITELIST);
        // Ein Cover (attached_pic) ist erlaubt, ein echter Video-Stream nicht (sonst wäre es ein Video als Audio).
        if (disjoint(formats(probe), AUDIO_FORMATS) || streams(probe, "audio", true) < 1
                || streams(probe, "video", false) > 0) {
            throw new Reject("format");
        }
        checkStreams(probe);
        int aIdx = firstIndex(probe, "audio", true);
        long seconds = restMs(row, cfg.profileAudioMaxMs());
        Path out = work.resolve("out.ogg");
        List<String> argv = ffmpegBase(in, seconds, AUDIO_WHITELIST);
        argv.addAll(List.of("-vn", "-c:a", "libopus", "-b:a", cfg.audioBitrateKbps() + "k", "-map", "0:" + aIdx));
        outputOptions(argv, out);
        scope.run(argv);
        JsonNode m = probe(scope, out, AUDIO_WHITELIST);
        return new Result(out, "audio/ogg", "ogg", size(out), durationMs(m), null, null);
    }

    /** Eingabe-Optionen: nur die erlaubten Demuxer (kein concat, hls, image2 …) und nur lokale Dateien. */
    private List<String> ffmpegBase(Path in, long ms, String whitelist) {
        return new ArrayList<>(List.of("ffmpeg", "-nostdin", "-y", "-hide_banner", "-loglevel", "error",
                "-protocol_whitelist", "file", "-format_whitelist", whitelist, "-fflags", "+bitexact",
                "-threads", "2", "-i", in.toString(), "-t", ms / 1000 + "." + String.format("%03d", ms % 1000)));
    }

    /** Ausgabe-Optionen: keine Metadaten (global, pro Stream, Kapitel), bitexact, Größenobergrenze. */
    private void outputOptions(List<String> argv, Path out) {
        argv.addAll(List.of("-map_metadata", "-1", "-map_metadata:s:v", "-1", "-map_metadata:s:a", "-1",
                "-map_chapters", "-1", "-fflags", "+bitexact", "-flags:v", "+bitexact", "-flags:a", "+bitexact",
                "-threads", "2", "-fs", Long.toString(cfg.maxUploadBytes()), out.toString()));
    }

    /** Höchstens 8 Streams, jedes Video höchstens {@code maxPixels} Pixel. */
    private void checkStreams(JsonNode probe) throws Reject {
        if (probe.path("streams").size() > MAX_STREAMS) {
            throw new Reject("streams");
        }
        for (JsonNode s : probe.path("streams")) {
            if ("video".equals(s.path("codec_type").asText())
                    && (long) s.path("width").asInt(0) * s.path("height").asInt(0) > cfg.maxPixels()) {
                throw new Reject("pixels");
            }
        }
    }

    /**
     * Restbudget in ms: bei {@code profile} das Maximum minus die Dauer der eigenen anderen Dateien gleicher Art
     * (pending/approved), bei {@code chat} das Maximum. Ohne Rest wird die Datei abgelehnt. Kurze eigene tx.
     */
    private long restMs(Row row, int maxMs) throws Reject {
        long rest = maxMs;
        if ("profile".equals(row.purpose())) {
            rest -= db.tx(row.owner(), conn -> usedDuration(conn, row));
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

    private JsonNode probe(Proc.Scope scope, Path file, String whitelist) throws Reject, Proc.ProcFailed {
        String out = scope.run(List.of("ffprobe", "-v", "error", "-print_format", "json", "-show_format",
                "-show_streams", "-protocol_whitelist", "file", "-format_whitelist", whitelist, file.toString()));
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

    /** Index des ersten Streams der Art (ohne Cover, außer {@code withCover}), -1 wenn keiner. */
    private static int firstIndex(JsonNode probe, String type, boolean withCover) {
        for (JsonNode s : probe.path("streams")) {
            if (type.equals(s.path("codec_type").asText()) && (withCover
                    || s.path("disposition").path("attached_pic").asInt(0) == 0)) {
                return s.path("index").asInt(-1);
            }
        }
        return -1;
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

    private long size(Path f) throws Reject {
        try {
            long n = Files.size(f);
            if (n <= 0) {
                throw new Reject("output");
            }
            // ffmpeg bricht bei -fs ab: eine Ausgabe an der Grenze ist abgeschnitten.
            if (n >= cfg.maxUploadBytes()) {
                throw new Reject("output_too_large");
            }
            return n;
        } catch (IOException e) {
            throw new Reject("output");
        }
    }

    // ---- Abschluss ----

    /**
     * Kurze tx 2: Lock wie {@code media.reserve}, Zeile sperren, noch pending?, Budget mit echten Werten, setzen.
     * Ein gesprengtes Budget wird hier als {@code rejected} festgeschrieben (Commit), nicht per Exception.
     * Gibt {Outcome, Grund} zurück.
     */
    private Object[] finish(Connection c, Row row, Result r, String finalKey) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT pg_advisory_xact_lock(?, hashtext(?))")) {
            p.setInt(1, LOCK_NS);
            p.setString(2, row.owner().toString());
            p.execute();
        }
        // Gelöscht oder von einem anderen Lauf erledigt heißt nichts tun.
        try (PreparedStatement p = c.prepareStatement(
                "SELECT 1 FROM media.files WHERE id = ? AND status = 'pending' AND storage_key = ? FOR UPDATE")) {
            p.setObject(1, row.id());
            p.setString(2, row.key());
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    return new Object[]{Outcome.GONE, null};
                }
            }
        }
        if ("profile".equals(row.purpose()) && budgetExceeded(c, row, r)) {
            return setRejected(c, row) ? new Object[]{Outcome.REJECTED, "budget"} : new Object[]{Outcome.GONE, null};
        }
        int updated;
        boolean needsCase = !cfg.autoApprove() && securityActive;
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
            updated = p.executeUpdate();
        }
        if (updated != 1) {
            return new Object[]{Outcome.GONE, null};
        }
        // Die fertige Datei steht jetzt in files, das Original ist ab hier eine Waise, bis es gelöscht ist.
        MediaJournal.removeIn(c, finalKey);
        MediaJournal.addIn(c, row.key());
        if (needsCase) {
            createCase(c, row);
        }
        ctx.events().later(new MediaProcessed(row.id(), row.owner(), true));
        return new Object[]{Outcome.DONE, null};
    }

    /**
     * Status nach der Umwandlung. {@code autoApprove}: freigegeben. Sonst wartet die Datei auf die Prüfung durch
     * security ({@code pending}), dafür legt {@link #createCase} in derselben tx einen Fall an. Ohne security
     * (nur im Mandanten dev möglich, sonst Startfehler): freigegeben mit WARN.
     */
    private String status() {
        if (cfg.autoApprove()) {
            return "approved";
        }
        if (securityActive) {
            return "pending";
        }
        LOG.warn("media: security ist nicht aktiv, Datei wird ohne Prüfung freigegeben");
        return "approved";
    }

    /** Echte Bytes und Dauer gegen das Profil-Budget, unter dem Lock des Owners. */
    private boolean budgetExceeded(Connection c, Row row, Result r) throws SQLException {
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
                return bytes > cfg.profileBudgetBytes() || (timed && dur > max + DURATION_SLACK_MS);
            }
        }
    }

    /**
     * Fall {@code media_review} über den Port von security, in der tx des UPDATE (kein Fall ohne Status, kein Status
     * ohne Fall). {@code details.kind} sagt der Admin-Oberfläche, wie sie die Datei anzeigt (security kennt media nicht).
     */
    private void createCase(Connection c, Row row) throws SQLException {
        String details = JSON.createObjectNode().put("kind", row.kind()).toString();
        try (PreparedStatement p = c.prepareStatement(
                "SELECT security.create_case('media_review', NULL::text, 'media', ?, ?, NULL::uuid, ?::jsonb)")) {
            p.setObject(1, row.id());
            p.setObject(2, row.owner());
            p.setString(3, details);
            p.execute();
        }
    }

    /** Setzt {@code rejected} und löst das Event nur aus, wenn genau eine Zeile geändert wurde. */
    private boolean setRejected(Connection c, Row row) throws SQLException {
        int n;
        try (PreparedStatement p = c.prepareStatement(
                "UPDATE media.files SET status = 'rejected', storage_key = NULL WHERE id = ? AND status = 'pending' "
                        + "AND storage_key = ?")) {
            p.setObject(1, row.id());
            p.setString(2, row.key());
            n = p.executeUpdate();
        }
        if (n != 1) {
            return false;
        }
        // Eine abgelehnte Zeile hält nie einen Schlüssel: Der alte geht ins Journal, gelöscht wird nach dem Commit.
        MediaJournal.addIn(c, row.key());
        ctx.events().later(new MediaProcessed(row.id(), row.owner(), false));
        return true;
    }

    /** Abgelehnt vor dem Speichern: Status festschreiben, danach das Original löschen. Kein Throw. */
    private void rejectEarly(Row row, String code) {
        boolean changed = db.tx(row.owner(), conn -> setRejected(conn, row));
        if (!changed) {
            return;
        }
        safeDelete(row.key());
        LOG.warn("media: Datei {} abgelehnt ({})", row.id(), code);
    }

    // ---- Hilfen ----

    private void safeDelete(String key) {
        try {
            ctx.storage().delete(key);
            journal.remove(key);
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
