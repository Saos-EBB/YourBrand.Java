package yb.mod.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.GdprHook;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;

/** DSGVO-Hook: Export und Löschen der eigenen Blocks. Blocks anderer auf den User, Fälle, Fall-Events, Strikes und Sperren bleiben (Nachweis, siehe docs/decisions.md). */
final class SecurityGdpr implements GdprHook {

    @Override
    public JsonNode export(UUID user, Connection c) throws SQLException {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        ArrayNode blocks = out.putArray("blocks");
        try (PreparedStatement p = c.prepareStatement(
                "SELECT blocked_id, created_at FROM security.blocks WHERE blocker_id = ? ORDER BY created_at, blocked_id")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    ObjectNode b = blocks.addObject();
                    b.put("blocked_id", rs.getObject(1, UUID.class).toString());
                    b.put("created_at", rs.getObject(2, OffsetDateTime.class).toString());
                }
            }
        }
        ArrayNode reports = out.putArray("reports");
        try (PreparedStatement p = c.prepareStatement(
                "SELECT id, category, module, created_at, details ->> 'note' FROM security.cases "
                        + "WHERE kind = 'report' AND reporter_id = ? ORDER BY created_at, id")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    ObjectNode r = reports.addObject();
                    r.put("case_id", rs.getObject(1, UUID.class).toString());
                    r.put("category", rs.getString(2));
                    r.put("module", rs.getString(3));
                    r.put("created_at", rs.getObject(4, OffsetDateTime.class).toString());
                    if (rs.getString(5) != null) {
                        r.put("note", rs.getString(5));
                    }
                }
            }
        }
        // Fälle gegen den User: ohne reporter_id und ohne Details (die Notiz stammt vom Melder)
        ArrayNode against = out.putArray("cases_against");
        try (PreparedStatement p = c.prepareStatement(
                "SELECT id, kind, category, module, status, created_at FROM security.cases "
                        + "WHERE subject_id = ? ORDER BY created_at, id")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    ObjectNode r = against.addObject();
                    r.put("case_id", rs.getObject(1, UUID.class).toString());
                    r.put("kind", rs.getString(2));
                    r.put("category", rs.getString(3));
                    r.put("module", rs.getString(4));
                    r.put("status", rs.getString(5));
                    r.put("created_at", rs.getObject(6, OffsetDateTime.class).toString());
                }
            }
        }
        ArrayNode strikes = out.putArray("strikes");
        try (PreparedStatement p = c.prepareStatement(
                "SELECT case_id, at FROM security.strikes WHERE user_id = ? ORDER BY at, case_id")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    ObjectNode r = strikes.addObject();
                    r.put("case_id", rs.getObject(1, UUID.class).toString());
                    r.put("at", rs.getObject(2, OffsetDateTime.class).toString());
                }
            }
        }
        ArrayNode bans = out.putArray("bans");
        try (PreparedStatement p = c.prepareStatement(
                "SELECT until, created_at FROM security.bans WHERE user_id = ?")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    ObjectNode b = bans.addObject();
                    OffsetDateTime until = rs.getObject(1, OffsetDateTime.class);
                    if (until == null) {
                        b.putNull("until");
                    } else {
                        b.put("until", until.toString());
                    }
                    b.put("created_at", rs.getObject(2, OffsetDateTime.class).toString());
                }
            }
        }
        return out;
    }

    @Override
    public void delete(UUID user, DeleteOptions opts, Connection c) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("DELETE FROM security.blocks WHERE blocker_id = ?")) {
            p.setObject(1, user);
            p.executeUpdate();
        }
    }
}
