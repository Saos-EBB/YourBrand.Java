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

/** DSGVO-Hook: Export und Löschen der eigenen Blocks. Blocks, mit denen andere den User blockiert haben, bleiben. */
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
