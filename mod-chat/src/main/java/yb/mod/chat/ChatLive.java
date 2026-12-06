package yb.mod.chat;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import yb.kernel.http.ApiError;
import yb.kernel.http.Http;
import yb.kernel.module.ModuleContext;
import yb.kernel.web.Web;
import yb.kernel.ws.WsCall;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Gelesen-Marken, Tippen und Online (WebSocket) und die Einstellungsseite. Alle Daten des Clients werden geprüft.
 * Gesendet wird nur zwischen Verbundenen ohne Block. Auge um Auge: Gelesen und Online zeigt nur, wer es selbst zeigt.
 */
final class ChatLive {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ChatLive.class);
    private static final Pattern UUID_FORM =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    static final int MAX_IDS = 100;

    /** Die drei Schalter eines Users. */
    record Flags(boolean readReceipts, boolean typing, boolean online) {
        static final Flags ALL_ON = new Flags(true, true, true);
    }

    private final ModuleContext ctx;
    private final ChatRoutes routes;
    private final ChatPresence presence;

    ChatLive(ModuleContext ctx, ChatRoutes routes, ChatPresence presence) {
        this.ctx = ctx;
        this.routes = routes;
        this.presence = presence;
    }

    // ---------------------------------------------------------------- Hilfen

    private static UUID uuid(JsonNode n) {
        if (n == null || !n.isTextual() || !UUID_FORM.matcher(n.asText()).matches()) {
            return null;
        }
        return UUID.fromString(n.asText());
    }

    /** Eigene Flags (RLS: nur die eigene Zeile), ohne Zeile alles an. */
    static Flags own(Connection conn, UUID me) throws SQLException {
        try (PreparedStatement p = conn.prepareStatement(
                "SELECT read_receipts, typing, online FROM chat.settings WHERE user_id = ?")) {
            p.setObject(1, me);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? new Flags(rs.getBoolean(1), rs.getBoolean(2), rs.getBoolean(3)) : Flags.ALL_ON;
            }
        }
    }

    /** Flags der Gegenseite über {@code chat.peer_flags}: null, wenn es keine Unterhaltung gibt. */
    static Flags peer(Connection conn, UUID other) throws SQLException {
        try (PreparedStatement p = conn.prepareStatement("SELECT read_receipts, typing, online FROM chat.peer_flags(?)")) {
            p.setObject(1, other);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? new Flags(rs.getBoolean(1), rs.getBoolean(2), rs.getBoolean(3)) : null;
            }
        }
    }

    /** Die eigene Lesemarke in der Unterhaltung (null ohne Marke oder Unterhaltung). */
    private static UUID ownMark(Connection conn, UUID me, UUID other) throws SQLException {
        try (PreparedStatement p = conn.prepareStatement(
                "SELECT CASE WHEN a_id = ? THEN a_read_upto ELSE b_read_upto END FROM chat.conversations "
                        + "WHERE a_id = least(?::uuid, ?::uuid) AND b_id = greatest(?::uuid, ?::uuid)")) {
            p.setObject(1, me);
            p.setObject(2, me);
            p.setObject(3, other);
            p.setObject(4, me);
            p.setObject(5, other);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? rs.getObject(1, UUID.class) : null;
            }
        }
    }

    private void publish(UUID to, String type, Map<String, Object> data) {
        try {
            ctx.wsHub().publish("user:" + to, type, data);
        } catch (RuntimeException e) {
            LOG.warn("chat: WebSocket-Hinweis fehlgeschlagen ({})", e.getClass().getSimpleName());
        }
    }

    // ---------------------------------------------------------------- WebSocket

    /** {@code chat.read}: {@code {other, upto}}. */
    void read(WsCall call) {
        UUID me = call.principal().userId();
        UUID other = uuid(call.data().get("other"));
        if (other == null || other.equals(me)) {
            throw new ApiError(403, "chat.not_connected");
        }
        UUID upto = uuid(call.data().get("upto"));
        boolean[] send = {false};
        ctx.db().tx(me, conn -> {
            if (!routes.connected(conn, me, other)) {
                throw new ApiError(403, "chat.not_connected");
            }
            if (upto == null) {
                throw new ApiError(400, "chat.invalid");
            }
            // mark_read meldet "Unterhaltung getroffen", auch wenn nichts weiterrückt: Änderung selbst messen.
            UUID before = ownMark(conn, me, other);
            try (PreparedStatement p = conn.prepareStatement("SELECT chat.mark_read(?, ?)")) {
                p.setObject(1, other);
                p.setObject(2, upto);
                p.execute();
            }
            if (!java.util.Objects.equals(before, ownMark(conn, me, other))) {
                Flags mine = own(conn, me);
                Flags theirs = peer(conn, other);
                send[0] = mine.readReceipts() && theirs != null && theirs.readReceipts();
            }
            return null;
        });
        if (send[0]) {
            publish(other, "chat.read", Map.of("by", me.toString(), "upto", upto.toString()));
        }
    }

    /** {@code chat.typing}: {@code {to}}. Alles Ungültige wird still verworfen. */
    void typing(WsCall call) {
        UUID me = call.principal().userId();
        UUID to = uuid(call.data().get("to"));
        if (to == null || to.equals(me)) {
            return;
        }
        if (presence.typingBlocked(me)) {
            return;   // Fenster läuft noch: ohne DB verwerfen
        }
        boolean ok = ctx.db().tx(me, conn -> routes.connected(conn, me, to) && own(conn, me).typing());
        if (ok && presence.allowTyping(me)) {
            publish(to, "chat.typing", Map.of("from", me.toString()));
        }
    }

    /** {@code chat.ping}: merkt den User als online. */
    void ping(WsCall call) {
        presence.ping(call.principal().userId());
    }

    /** {@code chat.presence}: {@code {ids: [...]}} (höchstens 100), Antwort {@code {online: [...]}}. */
    void presence(WsCall call) {
        UUID me = call.principal().userId();
        JsonNode ids = call.data().get("ids");
        if (ids == null || !ids.isArray() || ids.size() > MAX_IDS) {
            throw new ApiError(400, "chat.invalid");
        }
        Set<UUID> wanted = new LinkedHashSet<>();
        for (JsonNode n : ids) {
            UUID id = uuid(n);
            if (id == null) {
                throw new ApiError(400, "chat.invalid");
            }
            wanted.add(id);
        }
        if (!presence.allowPresence(me)) {
            call.reply("chat.presence", Map.of("online", List.of()));   // zu oft gefragt: still leer
            return;
        }
        List<UUID> candidates = new ArrayList<>();
        for (UUID id : wanted) {
            if (!id.equals(me) && presence.isOnline(id)) {
                candidates.add(id);
            }
        }
        List<String> result = candidates.isEmpty() ? List.of() : ctx.db().tx(me, conn -> {
            List<String> out = new ArrayList<>();
            if (!own(conn, me).online()) {
                return out;
            }
            // eine Abfrage: verbunden (ohne Block) und online-Schalter der Gegenseite, Reihenfolge der Eingabe
            String sql = "SELECT t.id FROM unnest(?::uuid[]) WITH ORDINALITY AS t(id, ord) "
                    + "WHERE connections.is_accepted(?, t.id) "
                    + (routes.securityActive() ? "AND NOT security.is_blocked(?, t.id) " : "")
                    + "AND COALESCE((SELECT f.online FROM chat.peer_flags(t.id) f), true) ORDER BY t.ord";
            try (PreparedStatement p = conn.prepareStatement(sql)) {
                p.setArray(1, conn.createArrayOf("uuid", candidates.toArray()));
                p.setObject(2, me);
                if (routes.securityActive()) {
                    p.setObject(3, me);
                }
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getObject(1, UUID.class).toString());
                    }
                }
            }
            return out;
        });
        call.reply("chat.presence", Map.of("online", result));
    }

    // ---------------------------------------------------------------- Einstellungen

    void settingsPage(Context c) {
        UUID me = Http.requirePrincipal(c).userId();
        Flags f = ctx.db().tx(me, conn -> own(conn, me));
        Web.render(c, "chat/settings.jte", new ChatViews.Settings(f.readReceipts(), f.typing(), f.online()));
        c.header("Cache-Control", "no-store");
    }

    void settingsSave(Context c) {
        UUID me = Http.requirePrincipal(c).userId();
        boolean rr = c.formParam("read_receipts") != null;
        boolean ty = c.formParam("typing") != null;
        boolean on = c.formParam("online") != null;
        ctx.db().tx(me, conn -> {
            try (PreparedStatement p = conn.prepareStatement(
                    "INSERT INTO chat.settings (user_id, read_receipts, typing, online) VALUES (?, ?, ?, ?) "
                            + "ON CONFLICT (user_id) DO UPDATE SET read_receipts = EXCLUDED.read_receipts, "
                            + "typing = EXCLUDED.typing, online = EXCLUDED.online")) {
                p.setObject(1, me);
                p.setBoolean(2, rr);
                p.setBoolean(3, ty);
                p.setBoolean(4, on);
                p.executeUpdate();
            }
            return null;
        });
        c.redirect("/chat/settings", HttpStatus.SEE_OTHER);
    }
}
