package yb.mod.media;

import io.javalin.http.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.http.ApiError;
import yb.kernel.http.Http;
import yb.kernel.module.ModuleContext;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** {@code POST /media/upload?kind=…&purpose=…}: rohe Datei im Body, Original nach {@code media/tmp/<id>}. */
final class MediaUploads {

    private static final Logger LOG = LoggerFactory.getLogger(MediaUploads.class);
    private static final Set<String> KINDS = Set.of("photo", "audio", "video");
    private static final Set<String> PURPOSES = Set.of("profile", "chat");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ModuleContext ctx;
    private final MediaConfig cfg;
    private final MediaJournal journal;

    MediaUploads(ModuleContext ctx, MediaConfig cfg, MediaJournal journal) {
        this.ctx = ctx;
        this.cfg = cfg;
        this.journal = journal;
    }

    void upload(Context c, InputStream body) throws Exception {
        UUID user = Http.requirePrincipal(c).userId();
        // Der Kernel hat Content-Length schon gegen maxUploadBytes geprüft, der Storage prüft sie gegen die Bytes.
        long size = c.contentLength();
        if (size <= 0) {
            throw new ApiError(400, "media.bad_request");
        }
        String kind = c.queryParam("kind");
        String purpose = c.queryParam("purpose");
        if (kind == null || !KINDS.contains(kind) || purpose == null || !PURPOSES.contains(purpose)) {
            throw new ApiError(400, "media.bad_request");
        }
        UUID id = store(user, kind, purpose, size, body);
        c.status(201).json(Map.of("id", id.toString(), "status", "pending"));
    }

    /**
     * Speichert den Body wie ein Upload (Magic Bytes, Vorprüfung, Journal, {@code media.reserve}, Job
     * {@code media.transcode}) und gibt die Datei-Id zurück. Gemeinsam für {@code POST /media/upload} und den Dev-Seed.
     */
    UUID store(UUID user, String kind, String purpose, long size, InputStream body) throws Exception {
        // Die Stream-Exception (zu groß) darf hier nie gefangen werden, der Kernel macht daraus 413.
        byte[] head = body.readNBytes(MagicBytes.HEAD);
        String mime = MagicBytes.detect(kind, head).orElseThrow(() -> new ApiError(415, "media.unsupported_type"));

        // Billige Vorprüfung ohne Lock: Wer offensichtlich über dem Limit liegt, schreibt nichts auf die Platte.
        // Maßgeblich bleibt media.reserve unter dem Lock.
        String pre = ctx.db().tx(user, conn -> precheck(conn, user, purpose, size));
        throwFor(pre);

        UUID id = uuidV7();
        String key = "media/tmp/" + id;
        // Erst speichern, dann reservieren: Die Reservierung hält den Advisory Lock und soll nicht auf einen
        // langsamen Client warten. Scheitert sie, räumt das finally die Datei wieder weg.
        // Journal vor dem put: Jede Datei steht in files oder im Journal (media.cleanup räumt Waisen).
        journal.add(key);
        ctx.storage().put(key, new SequenceInputStream(new ByteArrayInputStream(head), body), size, mime);
        boolean reserved = false;
        try {
            String result = ctx.db().tx(user, conn -> {
                String r;
                try (PreparedStatement s = conn.prepareStatement("SELECT media.reserve(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                    s.setObject(1, id);
                    s.setObject(2, user);
                    s.setString(3, kind);
                    s.setString(4, purpose);
                    s.setLong(5, size);
                    s.setString(6, mime);
                    s.setString(7, key);
                    s.setLong(8, cfg.profileBudgetBytes());
                    s.setInt(9, cfg.chatDailyUploads());
                    s.setInt(10, cfg.chatRetentionDays());
                    try (var rs = s.executeQuery()) {
                        rs.next();
                        r = rs.getString(1);
                    }
                }
                if ("ok".equals(r)) {
                    MediaJournal.removeIn(conn, key);
                    ctx.jobs().schedule("media.transcode", id.toString(), new Transcode(id), Instant.now());
                }
                return r;
            });
            throwFor(result);
            reserved = true;
        } finally {
            if (!reserved) {
                try {
                    ctx.storage().delete(key);
                    journal.remove(key);
                } catch (RuntimeException e) {
                    // Die eigentliche Ausnahme zählt, die Datei bleibt als Waise in media/tmp.
                    LOG.warn("media: tmp-Datei {} nach Fehler nicht gelöscht ({})", id, e.getClass().getSimpleName());
                }
            }
        }
        return id;
    }

    private static void throwFor(String result) {
        switch (result) {
            case "ok" -> {
            }
            case "budget" -> throw new ApiError(413, "media.budget_exceeded");
            case "daily" -> throw new ApiError(429, "media.daily_limit");
            default -> throw new IllegalStateException("media: unbekanntes Ergebnis " + result);
        }
    }

    /**
     * {@code GET /media/budget}: Verbrauch und Grenzen des eigenen Profil-Budgets (Summe der eigenen
     * {@code profile}-Dateien mit Status pending oder approved). Nur eigene Zahlen, nie die eines anderen Users.
     */
    void budget(io.javalin.http.Context c) {
        UUID user = yb.kernel.http.Http.requirePrincipal(c).userId();
        long[] v = ctx.db().tx(user, conn -> {
            try (PreparedStatement s = conn.prepareStatement(
                    "SELECT coalesce(sum(bytes), 0), "
                            + "coalesce(sum(duration_ms) FILTER (WHERE kind = 'audio'), 0), "
                            + "coalesce(sum(duration_ms) FILTER (WHERE kind = 'video'), 0) "
                            + "FROM media.files WHERE owner_id = ? AND purpose = 'profile' "
                            + "AND status IN ('pending', 'approved')")) {
                s.setObject(1, user);
                try (java.sql.ResultSet rs = s.executeQuery()) {
                    rs.next();
                    return new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)};
                }
            }
        });
        c.header("Cache-Control", "no-store");
        c.json(Map.of("usedBytes", v[0], "budgetBytes", cfg.profileBudgetBytes(),
                "audioMs", v[1], "audioMaxMs", cfg.profileAudioMaxMs(),
                "videoMs", v[2], "videoMaxMs", cfg.profileVideoMaxMs()));
    }

    /** Dieselben Regeln wie {@code media.reserve}, nur lesend und ohne Lock. */
    private String precheck(java.sql.Connection conn, UUID user, String purpose, long size) throws java.sql.SQLException {
        String sql = "profile".equals(purpose)
                ? "SELECT coalesce(sum(bytes), 0) FROM media.files WHERE owner_id = ? AND purpose = 'profile' "
                + "AND status IN ('pending', 'approved')"
                : "SELECT coalesce((SELECT n FROM media.chat_daily WHERE owner_id = ? "
                + "AND day = (now() AT TIME ZONE 'UTC')::date), 0)";
        try (PreparedStatement s = conn.prepareStatement(sql)) {
            s.setObject(1, user);
            try (java.sql.ResultSet rs = s.executeQuery()) {
                rs.next();
                long v = rs.getLong(1);
                if ("profile".equals(purpose)) {
                    return v + size > cfg.profileBudgetBytes() ? "budget" : "ok";
                }
                return v >= cfg.chatDailyUploads() ? "daily" : "ok";
            }
        }
    }

    /** UUID Version 7: 48 Bit Millisekunden, sonst Zufall. */
    static UUID uuidV7() {
        long ms = System.currentTimeMillis();
        long hi = (ms << 16) | 0x7000L | (RANDOM.nextInt() & 0x0FFF);
        long lo = (RANDOM.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new UUID(hi, lo);
    }
}
