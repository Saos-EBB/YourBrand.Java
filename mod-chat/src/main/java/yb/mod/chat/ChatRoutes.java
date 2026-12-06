package yb.mod.chat;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import yb.kernel.crypto.CryptoException;
import yb.kernel.crypto.FieldCrypto;
import yb.kernel.http.ApiError;
import yb.kernel.http.Http;
import yb.kernel.http.Negotiation;
import yb.kernel.module.ModuleContext;
import yb.kernel.web.Web;
import yb.ports.security.ContentFilter;
import yb.ports.security.Verdict;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Senden, Lesen, Bearbeiten, Löschen. Jede Route prüft zuerst, ob der Aufrufer zur Unterhaltung gehört (RLS in der DB
 * ist die zweite Schicht), und antwortet für fremde Unterhaltungen und Nachrichten mit 404, nie mit 403 (die Existenz
 * bleibt geheim). Gesendet und gelesen wird nur mit angenommener Verbindung und ohne Blockierung.
 */
final class ChatRoutes {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ChatRoutes.class);

    private static final Pattern UUID_FORM =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    static final int PAGE = 50;
    private static final int LAST_PREVIEW = 80;

    private final ModuleContext ctx;
    private final ChatConfig cfg;
    private final FieldCrypto crypto;
    private final ContentFilter filter;      // null ohne aktives security
    private final boolean security;
    private final Cache<UUID, AtomicInteger> rate = Caffeine.newBuilder().maximumSize(100_000)
            .expireAfterWrite(Duration.ofMinutes(1)).build();

    ChatRoutes(ModuleContext ctx, ChatConfig cfg) {
        this.ctx = ctx;
        this.cfg = cfg;
        this.crypto = ctx.crypto().fields();
        this.security = ctx.tenant().isModuleActive("security");
        this.filter = security ? ctx.optionalPort(ContentFilter.class).orElse(null) : null;
    }

    static String aad(UUID messageId) {
        return "chat.messages.body_enc:" + messageId;
    }

    // ---------------------------------------------------------------- Hilfen

    private static UUID parse(String raw, String code) {
        if (raw == null || !UUID_FORM.matcher(raw).matches()) {
            throw new ApiError(404, code);
        }
        return UUID.fromString(raw);
    }

    private UUID other(Context c, UUID me) {
        UUID other = parse(c.pathParam("otherId"), "chat.not_found");
        if (other.equals(me)) {
            throw new ApiError(404, "chat.not_found");
        }
        return other;
    }

    /** Angenommene Verbindung und (mit security) keine Blockierung in einer der beiden Richtungen. */
    private boolean connected(Connection conn, UUID me, UUID other) throws SQLException {
        String sql = security
                ? "SELECT connections.is_accepted(?, ?) AND NOT security.is_blocked(?, ?)"
                : "SELECT connections.is_accepted(?, ?)";
        try (PreparedStatement p = conn.prepareStatement(sql)) {
            p.setObject(1, me);
            p.setObject(2, other);
            if (security) {
                p.setObject(3, me);
                p.setObject(4, other);
            }
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    /** Text prüfen: Zeilenenden vereinheitlichen, strip, Länge in Code Points, keine Steuerzeichen außer Zeilenumbruch. */
    private String clean(String raw, boolean emptyAllowed) {
        String text = raw == null ? "" : raw.replace("\r\n", "\n").replace('\r', '\n').strip();
        int len = text.codePointCount(0, text.length());
        if ((len == 0 && !emptyAllowed) || len > cfg.maxLength()) {
            throw new ApiError(400, "chat.invalid");
        }
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if ((Character.isISOControl(cp) && cp != '\n') || cp == 0x2028 || cp == 0x2029) {
                throw new ApiError(400, "chat.invalid");
            }
            i += Character.charCount(cp);
        }
        return text;
    }

    private void rateLimit(UUID me) {
        if (rate.get(me, k -> new AtomicInteger()).incrementAndGet() > cfg.ratePerMinute()) {
            throw new ApiError(429, "chat.rate_limited");
        }
    }

    /** {@code BLOCK} ergibt 422, sonst die Liste eines {@code FLAG}-Treffers (oder null). */
    private String filterList(String text) {
        if (filter == null) {
            return null;
        }
        Verdict v = filter.check(text);
        if (v == null) {
            return null;
        }
        if (v.kind() == Verdict.Kind.BLOCK) {
            throw new ApiError(422, "chat.blocked_content");
        }
        return v.kind() == Verdict.Kind.FLAG ? v.list() : null;
    }

    /** Fall {@code filter_hit} ohne Nachrichtentext (siehe docs/decisions.md). */
    private static void flag(Connection conn, String list, UUID messageId, UUID me) throws SQLException {
        try (PreparedStatement p = conn.prepareStatement(
                "SELECT security.create_case('filter_hit', ?, 'chat', ?, ?, NULL, ?::jsonb)")) {
            p.setString(1, list);
            p.setObject(2, messageId);
            p.setObject(3, me);
            p.setString(4, "{\"lists\":[" + jsonString(list) + "]}");
            p.execute();
        }
    }

    private static String jsonString(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private String decrypt(byte[] enc, UUID id) {
        return new String(crypto.decrypt(enc, aad(id)), StandardCharsets.UTF_8);
    }

    private void publish(UUID a, UUID b, String type, Map<String, Object> data) {
        try {
            ctx.wsHub().publish("user:" + a, type, data);
            ctx.wsHub().publish("user:" + b, type, data);
        } catch (RuntimeException e) {
            LOG.warn("chat: WebSocket-Hinweis fehlgeschlagen ({})", e.getClass().getSimpleName());
        }
    }

    private static void done(Context c, UUID other, UUID id) {
        if (Negotiation.isFetch(c)) {
            c.status(200).json(Map.of("id", id.toString()));
        } else {
            c.redirect("/chat/" + other, HttpStatus.SEE_OTHER);
        }
    }

    // ---------------------------------------------------------------- Senden

    void send(Context c) {
        UUID me = Http.requirePrincipal(c).userId();
        UUID other = other(c, me);
        if (!ctx.db().tx(me, conn -> connected(conn, me, other))) {
            throw new ApiError(403, "chat.not_connected");
        }
        String mediaRaw = c.formParam("media_id");
        UUID media = null;
        if (mediaRaw != null && !mediaRaw.isBlank()) {
            if (!UUID_FORM.matcher(mediaRaw.strip()).matches()) {
                throw new ApiError(400, "chat.media_invalid");
            }
            media = UUID.fromString(mediaRaw.strip());
        }
        String text = clean(c.formParam("text"), media != null);
        rateLimit(me);
        String list = filterList(text);

        UUID id = Uuid7.next();
        byte[] enc = crypto.encrypt(text.getBytes(StandardCharsets.UTF_8), aad(id));
        UUID file = media;
        ctx.db().tx(me, conn -> {
            if (!connected(conn, me, other)) {
                throw new ApiError(403, "chat.not_connected");
            }
            // Reihenfolge a < b bestimmt die DB (least/greatest): UUID.compareTo in Java ist vorzeichenbehaftet.
            try (PreparedStatement p = conn.prepareStatement(
                    "INSERT INTO chat.conversations (a_id, b_id) VALUES (least(?::uuid, ?::uuid), greatest(?::uuid, ?::uuid)) "
                            + "ON CONFLICT DO NOTHING")) {
                p.setObject(1, me);
                p.setObject(2, other);
                p.setObject(3, me);
                p.setObject(4, other);
                p.executeUpdate();
            }
            if (file != null) {
                checkMedia(conn, me, other, file);
            }
            try (PreparedStatement p = conn.prepareStatement(
                    "INSERT INTO chat.messages (id, a_id, b_id, sender_id, body_enc, media_id) "
                            + "VALUES (?, least(?::uuid, ?::uuid), greatest(?::uuid, ?::uuid), ?, ?, ?)")) {
                p.setObject(1, id);
                p.setObject(2, me);
                p.setObject(3, other);
                p.setObject(4, me);
                p.setObject(5, other);
                p.setObject(6, me);
                p.setBytes(7, enc);
                p.setObject(8, file);
                p.executeUpdate();
            }
            if (list != null) {
                flag(conn, list, id, me);
            }
            return null;
        });
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id.toString());
        data.put("from", me.toString());
        data.put("to", other.toString());
        data.put("text", text);
        data.put("mediaId", media == null ? null : media.toString());
        data.put("at", Uuid7.instant(id).toString());
        publish(me, other, "chat.message.new", data);
        done(c, other, id);
    }

    /** Eigene, freigegebene, nicht abgelaufene Chat-Datei, und die Gegenseite darf sie sehen (Share). */
    private static void checkMedia(Connection conn, UUID me, UUID other, UUID file) throws SQLException {
        boolean ok;
        try (PreparedStatement p = conn.prepareStatement(
                "SELECT media.claim(?, ?, 'chat') AND EXISTS (SELECT 1 FROM media.file_info(?) WHERE status = 'approved')")) {
            p.setObject(1, file);
            p.setObject(2, me);
            p.setObject(3, file);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                ok = rs.getBoolean(1);
            }
        }
        if (ok) {
            try (PreparedStatement p = conn.prepareStatement("SELECT media.share(?, ?)")) {
                p.setObject(1, file);
                p.setObject(2, other);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    ok = rs.getBoolean(1);
                }
            }
        }
        if (!ok) {
            throw new ApiError(400, "chat.media_invalid");
        }
    }

    // ---------------------------------------------------------------- Nachricht finden

    private record Found(UUID id, UUID sender, UUID other, boolean deleted) {
    }

    /** Die Nachricht, wenn sie in einer Unterhaltung des Users liegt (RLS), sonst 404. */
    private Found find(Connection conn, UUID me, UUID id) throws SQLException {
        try (PreparedStatement p = conn.prepareStatement(
                "SELECT sender_id, CASE WHEN a_id = ? THEN b_id ELSE a_id END, deleted_at IS NOT NULL "
                        + "FROM chat.messages WHERE id = ? AND (a_id = ? OR b_id = ?)")) {
            p.setObject(1, me);
            p.setObject(2, id);
            p.setObject(3, me);
            p.setObject(4, me);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    throw new ApiError(404, "chat.not_found");
                }
                return new Found(id, rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getBoolean(3));
            }
        }
    }

    // ---------------------------------------------------------------- Bearbeiten

    void edit(Context c) {
        UUID me = Http.requirePrincipal(c).userId();
        UUID id = parse(c.pathParam("id"), "chat.not_found");
        Found m = ctx.db().tx(me, conn -> find(conn, me, id));
        if (!m.sender().equals(me) || m.deleted()) {
            throw new ApiError(403, "chat.forbidden");
        }
        if (!ctx.db().tx(me, conn -> connected(conn, me, m.other()))) {
            throw new ApiError(403, "chat.not_connected");
        }
        String text = clean(c.formParam("text"), false);
        rateLimit(me);
        String list = filterList(text);
        byte[] enc = crypto.encrypt(text.getBytes(StandardCharsets.UTF_8), aad(id));
        boolean changed = ctx.db().tx(me, conn -> {
            if (!connected(conn, me, m.other())) {
                throw new ApiError(403, "chat.not_connected");
            }
            int n;
            try (PreparedStatement p = conn.prepareStatement(
                    "UPDATE chat.messages SET body_enc = ?, edited_at = now() "
                            + "WHERE id = ? AND sender_id = ? AND deleted_at IS NULL")) {
                p.setBytes(1, enc);
                p.setObject(2, id);
                p.setObject(3, me);
                n = p.executeUpdate();
            }
            if (n == 1 && list != null) {
                flag(conn, list, id, me);
            }
            return n == 1;
        });
        if (!changed) {
            throw new ApiError(403, "chat.forbidden");   // parallel gelöscht
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id.toString());
        data.put("from", me.toString());
        data.put("to", m.other().toString());
        data.put("text", text);
        publish(me, m.other(), "chat.message.edited", data);
        done(c, m.other(), id);
    }

    // ---------------------------------------------------------------- Löschen

    void delete(Context c) {
        UUID me = Http.requirePrincipal(c).userId();
        UUID id = parse(c.pathParam("id"), "chat.not_found");
        String scope = c.formParam("scope");
        Found m = ctx.db().tx(me, conn -> find(conn, me, id));
        if (!"me".equals(scope) && !"all".equals(scope)) {
            throw new ApiError(400, "chat.invalid");
        }
        if ("me".equals(scope)) {
            ctx.db().tx(me, conn -> {
                try (PreparedStatement p = conn.prepareStatement(
                        "INSERT INTO chat.hidden (user_id, message_id) VALUES (?, ?) ON CONFLICT DO NOTHING")) {
                    p.setObject(1, me);
                    p.setObject(2, id);
                    p.executeUpdate();
                }
                return null;
            });
            done(c, m.other(), id);
            return;
        }
        if (!m.sender().equals(me)) {
            throw new ApiError(403, "chat.forbidden");
        }
        boolean changed = ctx.db().tx(me, conn -> {
            try (PreparedStatement p = conn.prepareStatement(
                    "UPDATE chat.messages SET body_enc = NULL, media_id = NULL, deleted_at = now() "
                            + "WHERE id = ? AND sender_id = ? AND deleted_at IS NULL")) {
                p.setObject(1, id);
                p.setObject(2, me);
                return p.executeUpdate() == 1;
            }
        });
        if (changed) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("id", id.toString());
            data.put("from", me.toString());
            data.put("to", m.other().toString());
            publish(me, m.other(), "chat.message.deleted", data);
        }
        done(c, m.other(), id);
    }

    // ---------------------------------------------------------------- Seiten

    void conversation(Context c) {
        UUID me = Http.requirePrincipal(c).userId();
        UUID other = other(c, me);
        String beforeRaw = c.queryParam("before");
        UUID before = null;
        if (beforeRaw != null && !beforeRaw.isEmpty()) {
            if (!UUID_FORM.matcher(beforeRaw).matches()) {
                throw new ApiError(400, "chat.invalid");
            }
            before = UUID.fromString(beforeRaw);
        }
        UUID cursor = before;
        ChatViews.Conversation view = ctx.db().tx(me, conn -> {
            if (!connected(conn, me, other)) {
                throw new ApiError(404, "chat.not_found");
            }
            String name = null;
            try (PreparedStatement p = conn.prepareStatement("SELECT display_name FROM profile.card WHERE user_id = ?")) {
                p.setObject(1, other);
                try (ResultSet rs = p.executeQuery()) {
                    if (rs.next()) {
                        name = rs.getString(1);
                    }
                }
            }
            String sql = "SELECT m.id, m.sender_id, m.body_enc, m.media_id, m.edited_at IS NOT NULL, "
                    + "m.deleted_at IS NOT NULL, fi.kind "
                    + "FROM chat.messages m LEFT JOIN LATERAL media.file_info(m.media_id) fi ON true "
                    + "WHERE m.a_id = least(?::uuid, ?::uuid) AND m.b_id = greatest(?::uuid, ?::uuid) "
                    + (cursor != null ? "AND m.id < ? " : "")
                    + "AND NOT EXISTS (SELECT 1 FROM chat.hidden h WHERE h.user_id = ? AND h.message_id = m.id) "
                    + "ORDER BY m.id DESC LIMIT " + (PAGE + 1);
            List<ChatViews.Message> list = new ArrayList<>();
            try (PreparedStatement p = conn.prepareStatement(sql)) {
                int i = 1;
                p.setObject(i++, me);
                p.setObject(i++, other);
                p.setObject(i++, me);
                p.setObject(i++, other);
                if (cursor != null) {
                    p.setObject(i++, cursor);
                }
                p.setObject(i, me);
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        UUID mid = rs.getObject(1, UUID.class);
                        boolean deleted = rs.getBoolean(6);
                        String text = null;
                        boolean unreadable = false;
                        byte[] enc = rs.getBytes(3);
                        if (!deleted && enc != null) {
                            try {
                                text = decrypt(enc, mid);
                            } catch (CryptoException e) {
                                unreadable = true;
                                LOG.warn("chat: Nachricht {} nicht entschlüsselbar", mid);
                            }
                        }
                        UUID media = rs.getObject(4, UUID.class);
                        list.add(new ChatViews.Message(mid.toString(), me.equals(rs.getObject(2, UUID.class)), text,
                                deleted, unreadable, rs.getBoolean(5), media == null ? null : media.toString(),
                                rs.getString(7), Uuid7.instant(mid).toString()));
                    }
                }
            }
            String older = null;
            if (list.size() > PAGE) {
                list.remove(PAGE);
                older = list.get(PAGE - 1).id();
            }
            Collections.reverse(list);
            return new ChatViews.Conversation(other.toString(), name, list, older);
        });
        Web.render(c, "chat/conversation.jte", view);
        c.header("Cache-Control", "no-store");
    }

    void overview(Context c) {
        UUID me = Http.requirePrincipal(c).userId();
        ChatViews.Overview view = ctx.db().tx(me, conn -> {
            String sql = "SELECT o.other, k.display_name, lm.body_enc, lm.id, lm.deleted_at IS NOT NULL, lm.media_id IS NOT NULL, u.n "
                    + "FROM chat.conversations c "
                    + "CROSS JOIN LATERAL (SELECT CASE WHEN c.a_id = ? THEN c.b_id ELSE c.a_id END AS other, "
                    + "  CASE WHEN c.a_id = ? THEN c.a_read_upto ELSE c.b_read_upto END AS read_upto) o "
                    + "LEFT JOIN profile.card k ON k.user_id = o.other "
                    + "CROSS JOIN LATERAL (SELECT m.id, m.body_enc, m.deleted_at, m.media_id FROM chat.messages m "
                    + "  WHERE m.a_id = c.a_id AND m.b_id = c.b_id "
                    + "  AND NOT EXISTS (SELECT 1 FROM chat.hidden h WHERE h.user_id = ? AND h.message_id = m.id) "
                    + "  ORDER BY m.id DESC LIMIT 1) lm "
                    + "CROSS JOIN LATERAL (SELECT count(*) AS n FROM (SELECT 1 FROM chat.messages m "
                    + "  WHERE m.a_id = c.a_id AND m.b_id = c.b_id AND m.sender_id <> ? AND m.deleted_at IS NULL "
                    + "  AND (o.read_upto IS NULL OR m.id > o.read_upto) "
                    + "  AND NOT EXISTS (SELECT 1 FROM chat.hidden h WHERE h.user_id = ? AND h.message_id = m.id) "
                    + "  LIMIT 100) x) u "
                    + "WHERE (c.a_id = ? OR c.b_id = ?) AND connections.is_accepted(?, o.other) "
                    + (security ? "AND NOT security.is_blocked(?, o.other) " : "")
                    + "ORDER BY lm.id DESC LIMIT 200";
            List<ChatViews.Row> rows = new ArrayList<>();
            try (PreparedStatement p = conn.prepareStatement(sql)) {
                int n = security ? 9 : 8;
                for (int i = 1; i <= n; i++) {
                    p.setObject(i, me);
                }
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        UUID lastId = rs.getObject(4, UUID.class);
                        boolean deleted = rs.getBoolean(5);
                        String last = null;
                        boolean unreadable = false;
                        byte[] enc = rs.getBytes(3);
                        if (!deleted && enc != null) {
                            try {
                                String full = decrypt(enc, lastId);
                                int cps = full.codePointCount(0, full.length());
                                last = cps <= LAST_PREVIEW ? full : full.substring(0, full.offsetByCodePoints(0, LAST_PREVIEW));
                            } catch (CryptoException e) {
                                unreadable = true;
                            }
                        }
                        rows.add(new ChatViews.Row(rs.getObject(1, UUID.class).toString(), rs.getString(2), last,
                                deleted, unreadable, rs.getInt(7)));
                    }
                }
            }
            return new ChatViews.Overview(rows);
        });
        Web.render(c, "chat/index.jte", view);
        c.header("Cache-Control", "no-store");
    }
}
