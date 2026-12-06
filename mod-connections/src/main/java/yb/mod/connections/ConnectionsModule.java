package yb.mod.connections;

import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import yb.kernel.http.Access;
import yb.kernel.http.ApiError;
import yb.kernel.http.Http;
import yb.kernel.http.RouteClass;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.web.Web;
import yb.ports.security.UserBlocked;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Verbindungen: Like = Anfrage, gegenseitig = Match. Schreiben nur über die DB-Ports ({@code request}, {@code remove}),
 * die den Aufrufer prüfen. Chat nutzt {@code is_accepted}.
 */
public final class ConnectionsModule implements Module {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ConnectionsModule.class);

    private static final Pattern UUID_FORM =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private static final String LOCK_PAIR =
            "SELECT pg_advisory_xact_lock(hashtextextended('connections.pair:' || least(?::uuid, ?::uuid)::text || ':' "
                    + "|| greatest(?::uuid, ?::uuid)::text, 0))";

    @Override
    public String name() {
        return "connections";
    }

    @Override
    public Set<String> requires() {
        return Set.of("auth");
    }

    @Override
    public Set<String> uses() {
        return Set.of("security", "profile");
    }

    @Override
    public Set<String> dbUses() {
        return Set.of("security.is_blocked(uuid, uuid)", "profile.card");
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of("connections.request(uuid, uuid)", "connections.is_accepted(uuid, uuid)",
                "connections.remove(uuid, uuid)");
    }

    @Override
    public void start(ModuleContext ctx) {
        boolean profile = ctx.tenant().isModuleActive("profile");
        ctx.gdpr(new ConnectionsGdpr());
        ctx.nav("connections.nav", "/connections", Access.USER, 700);

        // Block-Event (nur der Weg über later; der Handler läuft dann ohne User). Nur security darf UserBlocked auslösen,
        // das Abo prüft es trotzdem: ohne aktives security passiert nichts, und die Blockierung muss in security
        // stehen (ein gefälschtes Event löst keine Verbindung). Läuft er über emit (User der tx gesetzt), tut er nichts.
        boolean security = ctx.tenant().isModuleActive("security");
        ctx.events().on(UserBlocked.class, (e, c) -> {
            if (!security || e.blocker() == null || e.blocked() == null || e.blocker().equals(e.blocked())) {
                return;
            }
            try (PreparedStatement p = c.prepareStatement("SELECT nullif(current_setting('app.user_id', true), '')")) {
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    if (rs.getString(1) != null) {
                        LOG.warn("UserBlocked über emit wird nicht unterstützt, ignoriert");
                        return;
                    }
                }
            }
            try (PreparedStatement p = c.prepareStatement("SELECT security.is_blocked(?, ?)")) {
                p.setObject(1, e.blocker());
                p.setObject(2, e.blocked());
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    if (!rs.getBoolean(1)) {
                        LOG.info("UserBlocked ohne Blockierung in security, ignoriert");
                        return;
                    }
                }
            }
            // remove verlangt den Blocker als User der tx: nur für diesen Aufruf setzen, danach wieder leer.
            try (PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', ?, true)")) {
                p.setString(1, e.blocker().toString());
                p.execute();
            }
            try (PreparedStatement p = c.prepareStatement("SELECT connections.remove(?, ?)")) {
                p.setObject(1, e.blocker());
                p.setObject(2, e.blocked());
                p.execute();
            } finally {
                try (PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', '', true)")) {
                    p.execute();
                }
            }
        });

        ctx.route(HandlerType.GET, "/connections", RouteClass.NORMAL, Access.USER, c -> {
            UUID me = Http.requirePrincipal(c).userId();
            ConnectionsViews.Lists lists = ctx.db().tx(me, conn -> list(conn, me, profile));
            Web.render(c, "connections/page.jte", lists);
            c.header("Cache-Control", "no-store");   // nach render: render setzt seinen eigenen Wert
        });
        ctx.route(HandlerType.POST, "/connections/{userId}/request", RouteClass.NORMAL, Access.USER,
                c -> request(ctx, c, profile, false));
        ctx.route(HandlerType.POST, "/connections/{userId}/accept", RouteClass.NORMAL, Access.USER,
                c -> request(ctx, c, profile, true));
        ctx.route(HandlerType.POST, "/connections/{userId}/decline", RouteClass.NORMAL, Access.USER,
                c -> deletePending(ctx, c, false));
        ctx.route(HandlerType.POST, "/connections/{userId}/withdraw", RouteClass.NORMAL, Access.USER,
                c -> deletePending(ctx, c, true));
        ctx.route(HandlerType.POST, "/connections/{userId}/remove", RouteClass.NORMAL, Access.USER, c -> remove(ctx, c));
    }

    /** Die Ziel-Id aus dem Pfad: keine UUID ist 404, die eigene Id 400. */
    private static UUID target(Context c, UUID me) {
        String raw = c.pathParam("userId");
        if (!UUID_FORM.matcher(raw).matches()) {
            throw new ApiError(404, "connections.not_found");
        }
        UUID other = UUID.fromString(raw);
        if (other.equals(me)) {
            throw new ApiError(400, "connections.self");
        }
        return other;
    }

    private static void lockPair(Connection conn, UUID a, UUID b) throws SQLException {
        try (PreparedStatement p = conn.prepareStatement(LOCK_PAIR)) {
            p.setObject(1, a);
            p.setObject(2, b);
            p.setObject(3, a);
            p.setObject(4, b);
            p.execute();
        }
    }

    /** Zeile des Paares als {@code status} und {@code requested_by}, oder null. */
    private static String[] row(Connection conn, UUID a, UUID b) throws SQLException {
        try (PreparedStatement p = conn.prepareStatement(
                "SELECT status, requested_by::text FROM connections.connections "
                        + "WHERE a_id = least(?::uuid, ?::uuid) AND b_id = greatest(?::uuid, ?::uuid)")) {
            p.setObject(1, a);
            p.setObject(2, b);
            p.setObject(3, a);
            p.setObject(4, b);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? new String[] {rs.getString(1), rs.getString(2)} : null;
            }
        }
    }

    private static void request(ModuleContext ctx, Context c, boolean profile, boolean accept) {
        UUID me = Http.requirePrincipal(c).userId();
        UUID other = target(c, me);
        record Outcome(String result, boolean created, boolean matched) {
        }
        Outcome out = ctx.db().tx(me, conn -> {
            // Lock pro Paar vor dem Lesen: der alte Zustand passt zum Ergebnis des Ports (richtige Benachrichtigung).
            lockPair(conn, me, other);
            String[] before = row(conn, me, other);
            if (accept && (before == null || !"pending".equals(before[0]) || !other.toString().equals(before[1]))) {
                throw new ApiError(404, "connections.not_found");
            }
            if (!accept && profile && !hasCard(conn, other)) {
                throw new ApiError(404, "connections.not_found");
            }
            String result;
            try (PreparedStatement p = conn.prepareStatement("SELECT connections.request(?, ?)")) {
                p.setObject(1, me);
                p.setObject(2, other);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    result = rs.getString(1);
                }
            } catch (SQLException e) {
                throw mapped(e);
            }
            boolean created = "pending".equals(result) && before == null;
            boolean matched = "accepted".equals(result) && before != null && "pending".equals(before[0]);
            return new Outcome(result, created, matched);
        });
        if ("blocked".equals(out.result())) {
            throw new ApiError(404, "connections.not_found");   // verrät die Blockierung nicht
        }
        if (out.created()) {
            ctx.wsHub().publish("user:" + other, "connections.request", Map.of("from", me.toString()));
        }
        if (out.matched()) {
            ctx.wsHub().publish("user:" + other, "connections.match", Map.of("with", me.toString()));
            ctx.wsHub().publish("user:" + me, "connections.match", Map.of("with", other.toString()));
        }
        c.redirect("/connections", io.javalin.http.HttpStatus.SEE_OTHER);
    }

    private static boolean hasCard(Connection conn, UUID user) throws SQLException {
        try (PreparedStatement p = conn.prepareStatement("SELECT 1 FROM profile.card WHERE user_id = ?")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static ApiError mapped(SQLException e) {
        String state = e.getSQLState();
        if ("YB022".equals(state) || "YB021".equals(state)) {
            return new ApiError(404, "connections.not_found");
        }
        if ("YB024".equals(state)) {
            return new ApiError(429, "connections.cooldown");
        }
        if ("YB023".equals(state)) {
            return new ApiError(429, "connections.too_many");
        }
        throw new yb.kernel.db.DbException("connections.request fehlgeschlagen (SQLState " + state + ")", e);
    }

    /** decline (Anfrage der Gegenseite an mich) und withdraw (meine Anfrage): löscht nur eine pending-Zeile der Richtung. */
    private static void deletePending(ModuleContext ctx, Context c, boolean mine) {
        UUID me = Http.requirePrincipal(c).userId();
        UUID other = target(c, me);
        UUID requester = mine ? me : other;
        int deleted = ctx.db().tx(me, conn -> {
            lockPair(conn, me, other);   // nicht zwischen Prüfung und INSERT eines parallelen accept
            int n;
            try (PreparedStatement p = conn.prepareStatement(
                    "DELETE FROM connections.connections WHERE a_id = least(?::uuid, ?::uuid) "
                            + "AND b_id = greatest(?::uuid, ?::uuid) AND status = 'pending' AND requested_by = ?")) {
                p.setObject(1, me);
                p.setObject(2, other);
                p.setObject(3, me);
                p.setObject(4, other);
                p.setObject(5, requester);
                n = p.executeUpdate();
            }
            if (n > 0) {
                // Abkühlzeit gegen Anfrage-Spam: nach Ablehnen 7 Tage (Anfragender an mich), nach Zurückziehen 24 h
                try (PreparedStatement p = conn.prepareStatement(
                        "INSERT INTO connections.cooldowns (from_id, to_id, until) VALUES (?, ?, now() + ?::interval) "
                                + "ON CONFLICT (from_id, to_id) DO UPDATE SET until = excluded.until")) {
                    p.setObject(1, requester);
                    p.setObject(2, mine ? other : me);
                    p.setString(3, mine ? "24 hours" : "7 days");
                    p.executeUpdate();
                }
            }
            return n;
        });
        if (deleted == 0) {
            throw new ApiError(404, "connections.not_found");
        }
        c.redirect("/connections", io.javalin.http.HttpStatus.SEE_OTHER);
    }

    private static void remove(ModuleContext ctx, Context c) {
        UUID me = Http.requirePrincipal(c).userId();
        UUID other = target(c, me);
        boolean removed = ctx.db().tx(me, conn -> {
            try (PreparedStatement p = conn.prepareStatement("SELECT connections.remove(?, ?)")) {
                p.setObject(1, me);
                p.setObject(2, other);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    return rs.getBoolean(1);
                }
            }
        });
        if (!removed) {
            throw new ApiError(404, "connections.not_found");
        }
        c.redirect("/connections", io.javalin.http.HttpStatus.SEE_OTHER);
    }

    private static ConnectionsViews.Lists list(Connection conn, UUID me, boolean profile) throws SQLException {
        String sql = "SELECT o.other::text, c.status, c.requested_by = ?, "
                + (profile ? "k.display_name" : "NULL::text")
                + " FROM connections.connections c "
                + "CROSS JOIN LATERAL (SELECT CASE WHEN c.a_id = ? THEN c.b_id ELSE c.a_id END AS other) o "
                + (profile ? "LEFT JOIN profile.card k ON k.user_id = o.other " : "")
                + "WHERE c.a_id = ? OR c.b_id = ? ORDER BY c.created_at DESC, o.other LIMIT 1000";
        List<ConnectionsViews.Row> in = new ArrayList<>();
        List<ConnectionsViews.Row> out = new ArrayList<>();
        List<ConnectionsViews.Row> ok = new ArrayList<>();
        try (PreparedStatement p = conn.prepareStatement(sql)) {
            p.setObject(1, me);
            p.setObject(2, me);
            p.setObject(3, me);
            p.setObject(4, me);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    String id = rs.getString(1);
                    String name = rs.getString(4);
                    ConnectionsViews.Row row = new ConnectionsViews.Row(id, name != null ? name : id.substring(0, 8));
                    if ("accepted".equals(rs.getString(2))) {
                        ok.add(row);
                    } else if (rs.getBoolean(3)) {
                        out.add(row);
                    } else {
                        in.add(row);
                    }
                }
            }
        }
        return new ConnectionsViews.Lists(in, out, ok);
    }
}
