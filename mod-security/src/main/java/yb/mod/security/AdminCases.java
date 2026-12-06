package yb.mod.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import yb.kernel.http.Access;
import yb.kernel.http.ApiError;
import yb.kernel.http.Http;
import yb.kernel.http.RouteClass;
import yb.kernel.module.ModuleContext;
import yb.kernel.web.Web;
import yb.ports.security.MediaReviewed;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Admin-Warteschlange: offene Fälle, Detail, Aktionen. Alles {@code Access.role("admin")} (Owner zählt mit). */
final class AdminCases {

    private static final Pattern UUID_FORM =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern DAYS = Pattern.compile("^[0-9]{1,4}$");
    private static final Set<String> KINDS = Set.of("report", "media_review", "filter_hit", "admin_action");
    private static final Set<String> ACTIONS = Set.of("strike", "ban_temp", "ban_perma", "approve", "reject", "close");
    private static final int MAX_REASON = 1000;
    private static final int MAX_DAYS = 3650;
    private static final int MAX_NOTE_VIEW = 2000;
    private static final int LIST_LIMIT = 100;
    private static final ObjectMapper JSON = new ObjectMapper();

    private AdminCases() {
    }

    static void register(ModuleContext ctx, Moderation moderation) {
        Access admin = Access.role("admin");
        ctx.nav("security.nav.admin", "/admin/cases", admin, 900);
        ctx.route(HandlerType.GET, "/admin/cases", RouteClass.NORMAL, admin, c -> list(ctx, c));
        ctx.route(HandlerType.GET, "/admin/cases/{id}", RouteClass.NORMAL, admin, c -> detail(ctx, c));
        ctx.route(HandlerType.POST, "/admin/cases/{id}/action", RouteClass.NORMAL, admin, c -> action(ctx, moderation, c));
    }

    private static UUID caseId(Context c) {
        String raw = c.pathParam("id");
        if (!UUID_FORM.matcher(raw).matches()) {
            throw new ApiError(404, "security.not_found");
        }
        return UUID.fromString(raw);
    }

    private static void list(ModuleContext ctx, Context c) {
        UUID me = Http.requirePrincipal(c).userId();
        String kind = c.queryParam("kind");
        if (kind != null && !KINDS.contains(kind)) {
            throw new ApiError(400, "security.bad_request");
        }
        List<SecurityViews.CaseRow> rows = ctx.db().tx(me, conn -> {
            List<SecurityViews.CaseRow> out = new ArrayList<>();
            String sql = "SELECT id, kind, category, module, created_at FROM security.cases WHERE status = 'open'"
                    + (kind == null ? "" : " AND kind = ?") + " ORDER BY created_at DESC, id DESC LIMIT " + LIST_LIMIT;
            try (PreparedStatement p = conn.prepareStatement(sql)) {
                if (kind != null) {
                    p.setString(1, kind);
                }
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        out.add(new SecurityViews.CaseRow(rs.getObject(1, UUID.class).toString(), rs.getString(2),
                                rs.getString(3), rs.getString(4), rs.getTimestamp(5).toInstant().toString()));
                    }
                }
            }
            return out;
        });
        Web.render(c, "security/admin_cases.jte", new SecurityViews.Cases(rows, kind));
        c.header("Cache-Control", "no-store");
    }

    private static void detail(ModuleContext ctx, Context c) {
        UUID me = Http.requirePrincipal(c).userId();
        UUID id = caseId(c);
        SecurityViews.CaseDetail view = ctx.db().tx(me, conn -> {
            CaseRow row = load(conn, id, false);
            List<SecurityViews.Event> events = new ArrayList<>();
            try (PreparedStatement p = conn.prepareStatement(
                    "SELECT action, actor_id, reason, at FROM security.case_events WHERE case_id = ? ORDER BY at, id")) {
                p.setObject(1, id);
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        UUID actor = rs.getObject(2, UUID.class);
                        events.add(new SecurityViews.Event(rs.getString(1), actor == null ? null : actor.toString(),
                                rs.getString(3), rs.getTimestamp(4).toInstant().toString()));
                    }
                }
            }
            // details.kind kommt von media und ist Eingabe: nur diese drei Werte steuern das Element
            String mediaKind = null;
            if ("media_review".equals(row.kind) && row.refId != null) {
                String k = row.details.path("kind").asText("");
                if (k.equals("photo") || k.equals("audio") || k.equals("video")) {
                    mediaKind = k;
                }
            }
            String note = row.details.path("note").isTextual() ? row.details.path("note").asText() : null;
            if (note != null && note.codePointCount(0, note.length()) > MAX_NOTE_VIEW) {
                note = note.substring(0, note.offsetByCodePoints(0, MAX_NOTE_VIEW));
            }
            return new SecurityViews.CaseDetail(id.toString(), row.kind, row.category, row.source, row.module,
                    str(row.refId), str(row.subjectId), str(row.reporterId), row.status, row.createdAt, note,
                    mediaKind, "open".equals(row.status), "media_review".equals(row.kind) && row.refId != null, events);
        });
        Web.render(c, "security/admin_case.jte", view);
        c.header("Cache-Control", "no-store");
    }

    private static String str(UUID u) {
        return u == null ? null : u.toString();
    }

    private record CaseRow(String kind, String category, String source, String module, UUID refId, UUID subjectId,
                           UUID reporterId, String status, String createdAt, JsonNode details) {
    }

    private static CaseRow load(Connection conn, UUID id, boolean lock) throws SQLException {
        try (PreparedStatement p = conn.prepareStatement(
                "SELECT kind, category, source, module, ref_id, subject_id, reporter_id, status, created_at, details::text "
                        + "FROM security.cases WHERE id = ?" + (lock ? " FOR UPDATE" : ""))) {
            p.setObject(1, id);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    throw new ApiError(404, "security.not_found");
                }
                JsonNode details;
                try {
                    details = JSON.readTree(rs.getString(10));
                } catch (java.io.IOException e) {
                    throw new IllegalStateException("details ist kein JSON", e);
                }
                return new CaseRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getObject(5, UUID.class), rs.getObject(6, UUID.class), rs.getObject(7, UUID.class),
                        rs.getString(8), rs.getTimestamp(9).toInstant().toString(), details);
            }
        }
    }

    private static boolean hasControl(String s) {
        return s.codePoints().anyMatch(cp -> Character.isISOControl(cp) && cp != '\n' && cp != '\r');
    }

    private static void action(ModuleContext ctx, Moderation moderation, Context c) {
        UUID me = Http.requirePrincipal(c).userId();
        UUID id = caseId(c);
        String action = c.formParam("action");
        String rawReason = c.formParam("reason");
        String daysRaw = c.formParam("days");
        // Alles in einer tx mit Zeilensperre auf den Fall: ein paralleles close/approve kann nicht dazwischenkommen.
        // Reihenfolge: Fall (404), Felder (400), Status (409), Betroffener (400), doppelter Strike (409).
        UUID disconnect = ctx.db().tx(me, conn -> {
            CaseRow row = load(conn, id, true);
            if (action == null || !ACTIONS.contains(action) || rawReason == null || rawReason.isBlank()
                    || rawReason.codePointCount(0, rawReason.length()) > MAX_REASON || hasControl(rawReason)) {
                throw new ApiError(400, "security.bad_request");
            }
            String reason = rawReason.strip();
            int days = 0;
            if (action.equals("ban_temp")) {
                if (daysRaw == null || !DAYS.matcher(daysRaw).matches()) {
                    throw new ApiError(400, "security.bad_request");
                }
                days = Integer.parseInt(daysRaw);
                if (days < 1 || days > MAX_DAYS) {
                    throw new ApiError(400, "security.bad_request");
                }
            }
            boolean review = action.equals("approve") || action.equals("reject");
            if (review && (!"media_review".equals(row.kind) || row.refId == null)) {
                throw new ApiError(400, "security.bad_request");
            }
            boolean sanction = action.equals("strike") || action.startsWith("ban_");
            // Strike und Sperre gehen bei open und decided (Medium ablehnen, dann Uploader sperren), nur closed blockt
            boolean allowed = sanction ? !"closed".equals(row.status) : "open".equals(row.status);
            if (!allowed) {
                throw new ApiError(409, "security.case_closed");
            }
            if (sanction) {
                if (row.subjectId == null) {
                    throw new ApiError(400, "security.bad_request");
                }
                boolean cut = true;
                switch (action) {
                    case "strike" -> {
                        try (PreparedStatement p = conn.prepareStatement(
                                "SELECT 1 FROM security.strikes WHERE user_id = ? AND case_id = ?")) {
                            p.setObject(1, row.subjectId);
                            p.setObject(2, id);
                            try (ResultSet rs = p.executeQuery()) {
                                if (rs.next()) {
                                    throw new ApiError(409, "security.already_struck");
                                }
                            }
                        }
                        cut = moderation.strike(conn, row.subjectId, id, me, reason).isPresent();
                    }
                    case "ban_temp" -> moderation.ban(conn, row.subjectId, id,
                            Instant.now().plus(Duration.ofDays(days)), me, reason);
                    default -> moderation.ban(conn, row.subjectId, id, null, me, reason);
                }
                return cut ? row.subjectId : null;
            }
            try (PreparedStatement p = conn.prepareStatement(
                    "INSERT INTO security.case_events (case_id, actor_id, action, reason) VALUES (?, ?, ?, ?)")) {
                p.setObject(1, id);
                p.setObject(2, me);
                p.setString(3, action);
                p.setString(4, reason);
                p.executeUpdate();
            }
            try (PreparedStatement p = conn.prepareStatement("UPDATE security.cases SET status = ? WHERE id = ?")) {
                p.setString(1, review ? "decided" : "closed");
                p.setObject(2, id);
                p.executeUpdate();
            }
            if (review) {
                ctx.events().later(new MediaReviewed(row.refId, action.equals("approve")));
            }
            return null;
        });
        if (disconnect != null) {
            moderation.disconnect(disconnect);   // erst nach dem Commit
        }
        c.status(303).header("Location", "/admin/cases/" + id);
    }
}
