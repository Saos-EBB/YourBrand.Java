package yb.mod.security;

import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import yb.kernel.http.Access;
import yb.kernel.http.ApiError;
import yb.kernel.http.Http;
import yb.kernel.http.RouteClass;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.web.Web;
import yb.ports.security.ContentFilter;
import yb.ports.security.UserBlocked;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.ResultSet;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Moderation und Schutz: Blockieren (Port is_blocked) und Wortfilter (Port ContentFilter). */
public final class SecurityModule implements Module {

    /** Obergrenze pro User, weiche Grenze (parallele Requests können sie knapp überschreiten). */
    static final int MAX_BLOCKS = 1000;

    private static final Pattern UUID_FORM =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    @Override
    public String name() {
        return "security";
    }

    @Override
    public Set<String> requires() {
        return Set.of("auth");
    }

    @Override
    public Set<String> dbUses() {
        return Set.of("auth.role_of(uuid)", "auth.set_ban(uuid, timestamptz)", "auth.revoke_sessions(uuid)");
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of("security.is_blocked(uuid, uuid)",
                "security.create_case(text, text, text, uuid, uuid, uuid, jsonb)");
    }

    private volatile Moderation moderation;

    /** Für Tests und Admin-Aktionen in diesem Modul, erst nach {@code start}. */
    Moderation moderation() {
        Moderation m = moderation;
        if (m == null) {
            throw new IllegalStateException("security ist noch nicht gestartet");
        }
        return m;
    }

    @Override
    public void start(ModuleContext ctx) {
        Policy policy = Policy.parse(ctx.config());
        moderation = new Moderation(ctx, policy);
        ctx.provide(ContentFilter.class, WordFilter.parse(ctx.config()));
        ctx.gdpr(new SecurityGdpr());
        ctx.nav("security.nav.blocks", "/security/blocks", Access.USER, 800);

        ctx.route(HandlerType.POST, "/security/report", RouteClass.NORMAL, Access.USER, c -> report(ctx, policy, c));
        ctx.route(HandlerType.POST, "/security/block/{userId}", RouteClass.NORMAL, Access.USER, c -> block(ctx, c));
        ctx.route(HandlerType.POST, "/security/unblock/{userId}", RouteClass.NORMAL, Access.USER, c -> unblock(ctx, c));
        ctx.route(HandlerType.GET, "/security/blocks", RouteClass.NORMAL, Access.USER, c -> {
            UUID me = Http.requirePrincipal(c).userId();
            List<String> ids = ctx.db().tx(me, conn -> {
                List<String> out = new ArrayList<>();
                try (PreparedStatement p = conn.prepareStatement(
                        "SELECT blocked_id FROM security.blocks WHERE blocker_id = ? ORDER BY created_at DESC, blocked_id")) {
                    p.setObject(1, me);
                    try (ResultSet rs = p.executeQuery()) {
                        while (rs.next()) {
                            out.add(rs.getObject(1, UUID.class).toString());
                        }
                    }
                }
                return out;
            });
            Web.render(c, "security/blocks.jte", new SecurityViews.Blocks(ids));
            c.header("Cache-Control", "no-store");   // nach render: render setzt seinen eigenen Wert
        });
    }

    /** 10 Meldungen pro User in 24 h, in der DB gezählt (pro User serialisiert, damit parallele Requests nicht vorbeikommen). */
    static final int MAX_REPORTS_PER_DAY = 10;
    private static final Pattern MODULE = Pattern.compile("^[a-z][a-z0-9_]{1,30}$");
    private static final int MAX_NOTE = 1000;
    private static final ObjectMapper JSON = new ObjectMapper();

    private static UUID optionalUuid(String raw, boolean required) {
        if (raw == null || raw.isEmpty()) {
            if (required) {
                throw new ApiError(400, "security.bad_request");
            }
            return null;
        }
        if (!UUID_FORM.matcher(raw).matches()) {
            throw new ApiError(400, "security.bad_request");
        }
        return UUID.fromString(raw);
    }

    private static void report(ModuleContext ctx, Policy policy, Context c) {
        UUID me = Http.requirePrincipal(c).userId();
        String module = c.formParam("module");
        String category = c.formParam("category");
        String note = c.formParam("note");
        String refRaw = c.formParam("ref_id");
        String subjectRaw = c.formParam("subject_id");
        UUID id = ctx.db().tx(me, conn -> {
            try (PreparedStatement p = conn.prepareStatement(
                    "SELECT pg_advisory_xact_lock(hashtextextended('security.report:' || ?::text, 0))")) {
                p.setObject(1, me);
                p.execute();
            }
            try (PreparedStatement p = conn.prepareStatement(
                    "SELECT count(*) FROM security.cases WHERE kind = 'report' AND reporter_id = ? "
                            + "AND created_at > now() - interval '24 hours'")) {
                p.setObject(1, me);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    if (rs.getInt(1) >= MAX_REPORTS_PER_DAY) {
                        throw new ApiError(429, "security.rate_limited");
                    }
                }
            }
            if (module == null || !MODULE.matcher(module).matches() || !policy.knows(category)) {
                throw new ApiError(400, "security.bad_request");
            }
            UUID ref = optionalUuid(refRaw, false);
            UUID subject = optionalUuid(subjectRaw, true);
            if (note != null && (note.codePointCount(0, note.length()) > MAX_NOTE || hasControl(note))) {
                throw new ApiError(400, "security.bad_request");
            }
            if (subject.equals(me)) {
                throw new ApiError(400, "security.report_self");
            }
            try (PreparedStatement p = conn.prepareStatement("SELECT auth.role_of(?)")) {
                p.setObject(1, subject);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    if (rs.getString(1) == null) {
                        throw new ApiError(404, "security.not_found");
                    }
                }
            }
            ObjectNode details = JSON.createObjectNode();
            if (note != null && !note.isBlank()) {
                details.put("note", note);
            }
            try {
                return Moderation.createCase(conn, "report", category, module, ref, subject, me, details.toString());
            } catch (SQLException e) {
                if ("23503".equals(e.getSQLState())) {   // Ziel zwischen role_of und INSERT gelöscht
                    throw new ApiError(404, "security.not_found");
                }
                throw e;
            }
        });
        c.status(201).json(Map.of("id", id.toString()));
    }

    private static boolean hasControl(String s) {
        return s.codePoints().anyMatch(cp -> Character.isISOControl(cp) && cp != '\n' && cp != '\t' && cp != '\r');
    }

    private static UUID target(Context c) {
        String raw = c.pathParam("userId");
        if (!UUID_FORM.matcher(raw).matches()) {
            throw new ApiError(404, "security.not_found");
        }
        return UUID.fromString(raw);
    }

    private static void block(ModuleContext ctx, Context c) {
        UUID me = Http.requirePrincipal(c).userId();
        UUID target = target(c);
        if (target.equals(me)) {
            throw new ApiError(400, "security.block_self");
        }
        ctx.db().tx(me, conn -> {
            try (PreparedStatement p = conn.prepareStatement("SELECT auth.role_of(?)")) {
                p.setObject(1, target);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    if (rs.getString(1) == null) {
                        throw new ApiError(404, "security.not_found");
                    }
                }
            }
            try (PreparedStatement p = conn.prepareStatement(
                    "SELECT count(*) FROM security.blocks WHERE blocker_id = ? AND blocked_id <> ?")) {
                p.setObject(1, me);
                p.setObject(2, target);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    if (rs.getInt(1) >= MAX_BLOCKS) {
                        throw new ApiError(409, "security.too_many_blocks");
                    }
                }
            }
            int n;
            try (PreparedStatement p = conn.prepareStatement(
                    "INSERT INTO security.blocks (blocker_id, blocked_id) VALUES (?, ?) ON CONFLICT DO NOTHING")) {
                p.setObject(1, me);
                p.setObject(2, target);
                n = p.executeUpdate();
            } catch (SQLException e) {
                if ("23503".equals(e.getSQLState())) {   // Ziel zwischen role_of und INSERT gelöscht
                    throw new ApiError(404, "security.not_found");
                }
                throw e;
            }
            if (n == 1) {
                ctx.events().later(new UserBlocked(me, target));
            }
            return null;
        });
        c.status(303).header("Location", "/security/blocks");
    }

    private static void unblock(ModuleContext ctx, Context c) {
        UUID me = Http.requirePrincipal(c).userId();
        UUID target = target(c);
        ctx.db().tx(me, conn -> {
            try (PreparedStatement p = conn.prepareStatement(
                    "DELETE FROM security.blocks WHERE blocker_id = ? AND blocked_id = ?")) {
                p.setObject(1, me);
                p.setObject(2, target);
                p.executeUpdate();
            }
            return null;
        });
        c.status(303).header("Location", "/security/blocks");
    }
}
