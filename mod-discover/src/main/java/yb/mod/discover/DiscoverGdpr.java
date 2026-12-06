package yb.mod.discover;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.GdprHook;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * DSGVO-Hook: Export der eigenen Präferenzen und eigenen Skips (nicht, von wem man selbst geskippt wurde).
 * Löschen: Präferenzen, Skips als Viewer und als Ziel (die Zeilen anderer Viewer löscht {@code discover.forget},
 * weil die RLS der Rolle sie nicht zeigt). Idempotent.
 */
final class DiscoverGdpr implements GdprHook {

    @Override
    public JsonNode export(UUID user, Connection c) throws SQLException {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.putNull("preferences");
        try (PreparedStatement p = c.prepareStatement(
                "SELECT radius_km, age_min, age_max, wants FROM discover.preferences WHERE user_id = ?")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                if (rs.next()) {
                    ObjectNode o = out.putObject("preferences");
                    o.put("radius_km", rs.getInt(1));
                    o.put("age_min", rs.getInt(2));
                    o.put("age_max", rs.getInt(3));
                    ArrayNode wants = o.putArray("wants");
                    Array w = rs.getArray(4);
                    if (w != null) {
                        for (Object s : (Object[]) w.getArray()) {
                            wants.add(String.valueOf(s));
                        }
                    }
                }
            }
        }
        ArrayNode skips = out.putArray("skips");
        try (PreparedStatement p = c.prepareStatement(
                "SELECT target_id, skipped_at FROM discover.skips WHERE viewer_id = ? ORDER BY skipped_at, target_id")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    ObjectNode o = skips.addObject();
                    o.put("target_id", rs.getObject(1, UUID.class).toString());
                    o.put("skipped_at", rs.getObject(2, OffsetDateTime.class).toString());
                }
            }
        }
        return out;
    }

    @Override
    public void delete(UUID user, DeleteOptions opts, Connection c) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("DELETE FROM discover.preferences WHERE user_id = ?")) {
            p.setObject(1, user);
            p.executeUpdate();
        }
        try (PreparedStatement p = c.prepareStatement("SELECT discover.forget(?)")) {
            p.setObject(1, user);
            p.execute();
        }
    }
}
