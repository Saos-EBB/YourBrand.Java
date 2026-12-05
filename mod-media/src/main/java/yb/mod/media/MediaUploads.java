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

    MediaUploads(ModuleContext ctx, MediaConfig cfg) {
        this.ctx = ctx;
        this.cfg = cfg;
    }

    void upload(Context c, InputStream body) throws Exception {
        UUID user = Http.requirePrincipal(c).userId();
        String kind = c.queryParam("kind");
        String purpose = c.queryParam("purpose");
        if (kind == null || !KINDS.contains(kind) || purpose == null || !PURPOSES.contains(purpose)) {
            throw new ApiError(400, "media.bad_request");
        }
        // Der Kernel hat Content-Length schon gegen maxUploadBytes geprüft, der Storage prüft sie gegen die Bytes.
        long size = c.contentLength();
        // Die Stream-Exception (zu groß) darf hier nie gefangen werden, der Kernel macht daraus 413.
        byte[] head = body.readNBytes(MagicBytes.HEAD);
        String mime = MagicBytes.detect(kind, head).orElseThrow(() -> new ApiError(415, "media.unsupported_type"));

        UUID id = uuidV7();
        String key = "media/tmp/" + id;
        // Erst speichern, dann reservieren: Die Reservierung hält den Advisory Lock und soll nicht auf einen
        // langsamen Client warten. Scheitert sie, räumt das finally die Datei wieder weg.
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
                    ctx.jobs().schedule("media.transcode", id.toString(), new Transcode(id), Instant.now());
                }
                return r;
            });
            switch (result) {
                case "ok" -> reserved = true;
                case "budget" -> throw new ApiError(413, "media.budget_exceeded");
                case "daily" -> throw new ApiError(429, "media.daily_limit");
                default -> throw new IllegalStateException("media.reserve: unbekanntes Ergebnis " + result);
            }
        } finally {
            if (!reserved) {
                try {
                    ctx.storage().delete(key);
                } catch (RuntimeException e) {
                    // Die eigentliche Ausnahme zählt, die Datei bleibt als Waise in media/tmp.
                    LOG.warn("media: tmp-Datei {} nach Fehler nicht gelöscht ({})", id, e.getClass().getSimpleName());
                }
            }
        }
        c.status(201).json(Map.of("id", id.toString(), "status", "pending"));
    }

    /** UUID Version 7: 48 Bit Millisekunden, sonst Zufall. */
    static UUID uuidV7() {
        long ms = System.currentTimeMillis();
        long hi = (ms << 16) | 0x7000L | (RANDOM.nextInt() & 0x0FFF);
        long lo = (RANDOM.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new UUID(hi, lo);
    }
}
