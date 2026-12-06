package yb.mod.security;

import yb.kernel.http.ApiError;
import yb.kernel.module.ModuleContext;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * Strikes und Sperren. Jede Operation läuft in einer eigenen tx der Rolle security (die DB-Funktionen prüfen den
 * Owner-Schutz und rufen im selben tx auth.set_ban und auth.revoke_sessions). Erst nach dem Commit trennt der Kernel
 * die WebSockets des Users. Nur für Code in diesem Modul (Admin-Aktionen, Tests).
 */
final class Moderation {

    private final ModuleContext ctx;
    private final Policy policy;

    Moderation(ModuleContext ctx, Policy policy) {
        this.ctx = ctx;
        this.policy = policy;
    }

    /** Legt einen Fall über den Port an (source ist security). */
    UUID createCase(String kind, String category, String module, UUID refId, UUID subjectId, UUID reporterId,
                    String detailsJson) {
        return ctx.db().tx(reporterId, c -> createCase(c, kind, category, module, refId, subjectId, reporterId, detailsJson));
    }

    /** Wie der Port, aber SQLSTATEs werden zu {@link ApiError} (YB011 ergibt 404, jede andere Prüfung 400). */
    static UUID createCase(Connection c, String kind, String category, String module, UUID refId, UUID subjectId,
                           UUID reporterId, String detailsJson) {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT security.create_case(?, ?, ?, ?::uuid, ?::uuid, ?::uuid, ?::jsonb)")) {
            p.setString(1, kind);
            p.setString(2, category);
            p.setString(3, module);
            p.setObject(4, refId);
            p.setObject(5, subjectId);
            p.setObject(6, reporterId);
            p.setString(7, detailsJson == null ? "{}" : detailsJson);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        } catch (SQLException e) {
            throw mapped(e);
        }
    }

    /** Strike für den Fall. Gibt das Ende einer ausgelösten Sperre zurück (bei dauerhaft {@link Instant#MAX}). */
    Optional<Instant> strike(UUID user, UUID caseId, UUID actor, String reason) {
        Optional<Instant> until = ctx.db().tx(actor, c -> strike(c, user, caseId, actor, reason));
        if (until.isPresent()) {
            ctx.wsHub().disconnect(user);
        }
        return until;
    }

    /** Wie {@link #strike(UUID, UUID, UUID, String)} in der tx des Aufrufers. Trennt die WebSockets nicht: das macht der Aufrufer nach dem Commit. */
    Optional<Instant> strike(Connection c, UUID user, UUID caseId, UUID actor, String reason) throws SQLException {
        String category;
        try (PreparedStatement p = c.prepareStatement("SELECT category FROM security.cases WHERE id = ?")) {
            p.setObject(1, caseId);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    throw new ApiError(404, "security.not_found");
                }
                category = rs.getString(1);
            }
        }
        try (PreparedStatement p = c.prepareStatement("SELECT security.add_strike(?, ?, ?, ?, ?, ?, ?, ?)")) {
            p.setObject(1, user);
            p.setObject(2, caseId);
            p.setObject(3, actor);
            p.setString(4, reason);
            p.setBoolean(5, category != null && policy.isPerma(category));
            p.setInt(6, policy.count());
            p.setInt(7, policy.days());
            p.setInt(8, policy.banDays());
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return Optional.ofNullable(rs.getObject(1, OffsetDateTime.class)).map(Moderation::instant);
            }
        } catch (SQLException e) {
            throw mapped(e);
        }
    }

    /** Sperrt sofort. {@code untilOrNull == null} heißt dauerhaft. */
    void ban(UUID user, UUID caseId, Instant untilOrNull, UUID actor, String reason) {
        ctx.db().tx(actor, c -> {
            ban(c, user, caseId, untilOrNull, actor, reason);
            return null;
        });
        ctx.wsHub().disconnect(user);
    }

    /** Wie {@link #ban(UUID, UUID, Instant, UUID, String)} in der tx des Aufrufers, ohne WebSocket-Trennung. */
    void ban(Connection c, UUID user, UUID caseId, Instant untilOrNull, UUID actor, String reason) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT security.ban(?, ?::uuid, ?, ?::uuid, ?)")) {
            p.setObject(1, user);
            p.setObject(2, caseId);
            p.setObject(3, untilOrNull == null ? null : untilOrNull.atOffset(java.time.ZoneOffset.UTC));
            p.setObject(4, actor);
            p.setString(5, reason);
            p.execute();
        } catch (SQLException e) {
            throw mapped(e);
        }
    }

    void disconnect(UUID user) {
        ctx.wsHub().disconnect(user);
    }

    private static Instant instant(OffsetDateTime t) {
        return t.getYear() > 9000 ? Instant.MAX : t.toInstant();
    }

    private static RuntimeException mapped(SQLException e) {
        if ("YB010".equals(e.getSQLState())) {
            return new ApiError(409, "security.owner_protected");
        }
        if ("YB011".equals(e.getSQLState())) {
            return new ApiError(404, "security.not_found");
        }
        if ("YB012".equals(e.getSQLState())) {
            return new ApiError(400, "security.case_mismatch");
        }
        if ("YB013".equals(e.getSQLState()) || "P0001".equals(e.getSQLState())) {
            return new ApiError(400, "security.bad_request");
        }
        if ("23503".equals(e.getSQLState())) {
            return new ApiError(404, "security.not_found");
        }
        return new yb.kernel.db.DbException("security moderation failed", e);
    }
}
