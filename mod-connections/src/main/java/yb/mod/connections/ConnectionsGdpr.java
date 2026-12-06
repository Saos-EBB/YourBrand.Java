package yb.mod.connections;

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

/** DSGVO-Hook: Export der eigenen Verbindungen, Löschen aller Zeilen mit dem User (beide Seiten). */
final class ConnectionsGdpr implements GdprHook {

    @Override
    public JsonNode export(UUID user, Connection c) throws SQLException {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        ArrayNode rows = out.putArray("connections");
        try (PreparedStatement p = c.prepareStatement(
                "SELECT CASE WHEN a_id = ? THEN b_id ELSE a_id END, status, requested_by = ?, created_at, accepted_at "
                        + "FROM connections.connections WHERE a_id = ? OR b_id = ? ORDER BY created_at, a_id, b_id")) {
            p.setObject(1, user);
            p.setObject(2, user);
            p.setObject(3, user);
            p.setObject(4, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    ObjectNode r = rows.addObject();
                    r.put("other_id", rs.getObject(1, UUID.class).toString());
                    r.put("status", rs.getString(2));
                    r.put("requested_by_me", rs.getBoolean(3));
                    r.put("created_at", rs.getObject(4, OffsetDateTime.class).toString());
                    OffsetDateTime acc = rs.getObject(5, OffsetDateTime.class);
                    if (acc == null) {
                        r.putNull("accepted_at");
                    } else {
                        r.put("accepted_at", acc.toString());
                    }
                }
            }
        }
        ArrayNode cool = out.putArray("cooldowns");
        try (PreparedStatement p = c.prepareStatement(
                "SELECT CASE WHEN from_id = ? THEN to_id ELSE from_id END, from_id = ?, until "
                        + "FROM connections.cooldowns WHERE from_id = ? OR to_id = ? ORDER BY until, from_id, to_id")) {
            p.setObject(1, user);
            p.setObject(2, user);
            p.setObject(3, user);
            p.setObject(4, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    ObjectNode r = cool.addObject();
                    r.put("other_id", rs.getObject(1, UUID.class).toString());
                    r.put("i_am_requester", rs.getBoolean(2));
                    r.put("until", rs.getObject(3, OffsetDateTime.class).toString());
                }
            }
        }
        return out;
    }

    @Override
    public void delete(UUID user, DeleteOptions opts, Connection c) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "DELETE FROM connections.connections WHERE a_id = ? OR b_id = ?")) {
            p.setObject(1, user);
            p.setObject(2, user);
            p.executeUpdate();
        }
        try (PreparedStatement p = c.prepareStatement("SELECT connections.forget(?)")) {
            p.setObject(1, user);
            p.execute();
        }
    }
}
