package yb.mod.media;

import io.javalin.http.Context;
import yb.kernel.http.ApiError;
import yb.kernel.http.Principal;
import yb.kernel.module.ModuleContext;

import java.io.InputStream;
import java.io.OutputStream;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;

/** {@code GET /media/{id}} (mit Range) und {@code POST /media/{id}/delete}. */
final class MediaServing {

    private record Row(UUID owner, String status, String mime, long bytes, String key, boolean expired) {
    }

    /** Ergebnis von {@link #parseRange}: kein Range-Header (oder einer, der ignoriert wird). */
    private static final long[] NO_RANGE = null;
    private static final long[] UNSATISFIABLE = new long[0];

    private final ModuleContext ctx;

    MediaServing(ModuleContext ctx) {
        this.ctx = ctx;
    }

    void serve(Context c) throws Exception {
        Principal p = yb.kernel.http.Http.requirePrincipal(c);
        UUID id = parseId(c.pathParam("id"));
        Row row = ctx.db().tx(p.userId(), conn -> {
            try (PreparedStatement s = conn.prepareStatement(
                    "SELECT owner_id, status, mime, bytes, storage_key, (expires_at IS NOT NULL AND expires_at <= now()) "
                            + "FROM media.files WHERE id = ?")) {
                s.setObject(1, id);
                try (ResultSet rs = s.executeQuery()) {
                    return rs.next()
                            ? new Row(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getLong(4),
                            rs.getString(5), rs.getBoolean(6))
                            : null;
                }
            }
        });
        // Nicht freigegebene Dateien sieht nur der Besitzer oder ein Admin. Sonst 404, nie 403: Existenz bleibt geheim.
        if (row == null || (!"approved".equals(row.status()) && !row.owner().equals(p.userId()) && !privileged(p))) {
            throw new ApiError(404, "media.not_found");
        }
        if (row.expired()) {
            throw new ApiError(410, "media.expired");
        }
        long[] range = parseRange(c.header("Range"), row.bytes());
        if (range == UNSATISFIABLE) {
            c.header("Content-Range", "bytes */" + row.bytes());
            throw new ApiError(416, "media.range_invalid");
        }
        // Erst öffnen, dann Header setzen: Fehlt die Datei, bleibt eine saubere Fehlerantwort möglich.
        try (InputStream in = ctx.storage().get(row.key())) {
            c.header("Content-Type", row.mime());
            c.header("Content-Disposition", "inline");
            c.header("Cache-Control", "private, max-age=3600");
            c.header("X-Content-Type-Options", "nosniff");
            c.header("Accept-Ranges", "bytes");
            OutputStream out = c.res().getOutputStream();
            if (range == NO_RANGE) {
                c.status(200);
                c.header("Content-Length", Long.toString(row.bytes()));
                in.transferTo(out);
            } else {
                long from = range[0];
                long len = range[1] - range[0] + 1;
                c.status(206);
                c.header("Content-Range", "bytes " + from + "-" + range[1] + "/" + row.bytes());
                c.header("Content-Length", Long.toString(len));
                in.skipNBytes(from);
                byte[] buf = new byte[8192];
                long left = len;
                while (left > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) {
                        break;
                    }
                    out.write(buf, 0, n);
                    left -= n;
                }
            }
            out.flush();
        }
    }

    void delete(Context c) {
        Principal p = yb.kernel.http.Http.requirePrincipal(c);
        UUID id = parseId(c.pathParam("id"));
        boolean deleted = ctx.db().tx(p.userId(), conn -> {
            String key;
            try (PreparedStatement s = conn.prepareStatement(
                    "DELETE FROM media.files WHERE id = ? AND owner_id = ? RETURNING storage_key")) {
                s.setObject(1, id);
                s.setObject(2, p.userId());
                try (ResultSet rs = s.executeQuery()) {
                    if (!rs.next()) {
                        return false;
                    }
                    key = rs.getString(1);
                }
            }
            // In der tx: Scheitert das Löschen der Datei, bleibt auch die Zeile (und das Budget belegt).
            ctx.storage().delete(key);
            return true;
        });
        if (!deleted) {
            throw new ApiError(404, "media.not_found");
        }
        c.status(204);
    }

    private static boolean privileged(Principal p) {
        return p.roles().contains("admin") || p.roles().contains("owner");
    }

    private static UUID parseId(String raw) {
        try {
            // Nur die kanonische Schreibweise: UUID.fromString nimmt auch "1-1-1-1-1".
            UUID id = UUID.fromString(raw);
            if (!id.toString().equals(raw.toLowerCase(java.util.Locale.ROOT))) {
                throw new IllegalArgumentException();
            }
            return id;
        } catch (IllegalArgumentException e) {
            throw new ApiError(404, "media.not_found");
        }
    }

    /**
     * Ein einzelner Bereich nach RFC 9110. {@code NO_RANGE} (null): kein Header, andere Einheit, mehrere Bereiche
     * oder kaputte Syntax, dann wird der ganze Inhalt geliefert. {@code UNSATISFIABLE}: 416. Sonst {from, to},
     * beide einschließlich und auf das Dateiende gekappt.
     */
    static long[] parseRange(String header, long total) {
        if (header == null) {
            return NO_RANGE;
        }
        int eq = header.indexOf('=');
        if (eq < 0 || !"bytes".equalsIgnoreCase(header.substring(0, eq).strip())) {
            return NO_RANGE;
        }
        String spec = header.substring(eq + 1).strip();
        if (spec.contains(",")) {
            return NO_RANGE;
        }
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return NO_RANGE;
        }
        String first = spec.substring(0, dash);
        String last = spec.substring(dash + 1);
        if ((first.isEmpty() && last.isEmpty()) || !digits(first) || !digits(last)) {
            return NO_RANGE;
        }
        long a = first.isEmpty() ? -1 : number(first);
        long b = last.isEmpty() ? -1 : number(last);
        if (a < 0) {
            // Suffix: die letzten b Bytes.
            if (b == 0 || total == 0) {
                return UNSATISFIABLE;
            }
            return new long[]{total - Math.min(b, total), total - 1};
        }
        if (a >= total) {
            return UNSATISFIABLE;
        }
        if (b >= 0 && b < a) {
            return NO_RANGE;
        }
        return new long[]{a, b < 0 ? total - 1 : Math.min(b, total - 1)};
    }

    private static boolean digits(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < '0' || s.charAt(i) > '9') {
                return false;
            }
        }
        return true;
    }

    /** Zu große Zahlen gelten als "hinter dem Ende". */
    private static long number(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }
}
