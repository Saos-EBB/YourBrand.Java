package yb.mod.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.GdprHook;
import yb.kernel.storage.Storage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** DSGVO-Hook von media (Grundform): Export der Metadaten, Löschen aller eigenen Dateien. */
final class MediaGdpr implements GdprHook {

    private final Storage storage;

    MediaGdpr(Storage storage) {
        this.storage = storage;
    }

    @Override
    public JsonNode export(UUID user, Connection c) throws SQLException {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        ArrayNode files = out.putArray("files");
        try (PreparedStatement p = c.prepareStatement(
                "SELECT id, kind, purpose, status, bytes, created_at FROM media.files WHERE owner_id = ? ORDER BY created_at, id")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    ObjectNode f = files.addObject();
                    f.put("id", rs.getObject(1, UUID.class).toString());
                    f.put("kind", rs.getString(2));
                    f.put("purpose", rs.getString(3));
                    f.put("status", rs.getString(4));
                    f.put("bytes", rs.getLong(5));
                    f.put("created_at", rs.getObject(6, OffsetDateTime.class).toString());
                }
            }
        }
        return out;
    }

    @Override
    public void delete(UUID user, DeleteOptions opts, Connection c) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("DELETE FROM media.chat_daily WHERE owner_id = ?")) {
            p.setObject(1, user);
            p.executeUpdate();
        }
        List<String> keys = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement("DELETE FROM media.files WHERE owner_id = ? RETURNING storage_key")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    keys.add(rs.getString(1));
                }
            }
        }
        // Storage.delete ist für fehlende Dateien ein No-op: ein zweiter Aufruf ändert nichts.
        for (String key : keys) {
            storage.delete(key);
        }
    }
}
