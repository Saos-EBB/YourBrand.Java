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

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(MediaGdpr.class);

    private final Storage storage;

    MediaGdpr(Storage storage) {
        this.storage = storage;
    }

    @Override
    public JsonNode export(UUID user, Connection c) throws SQLException {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        ArrayNode files = out.putArray("files");
        try (PreparedStatement p = c.prepareStatement(
                "SELECT id, kind, purpose, status, mime, bytes, duration_ms, width, height, created_at, expires_at FROM media.files WHERE owner_id = ? ORDER BY created_at, id")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    ObjectNode f = files.addObject();
                    f.put("id", rs.getObject(1, UUID.class).toString());
                    f.put("kind", rs.getString(2));
                    f.put("purpose", rs.getString(3));
                    f.put("status", rs.getString(4));
                    f.put("mime", rs.getString(5));
                    f.put("bytes", rs.getLong(6));
                    putInt(f, "duration_ms", rs, 7);
                    putInt(f, "width", rs, 8);
                    putInt(f, "height", rs, 9);
                    f.put("created_at", rs.getObject(10, OffsetDateTime.class).toString());
                    OffsetDateTime exp = rs.getObject(11, OffsetDateTime.class);
                    f.put("expires_at", exp == null ? null : exp.toString());
                }
            }
        }
        return out;
    }

    private static void putInt(ObjectNode f, String name, ResultSet rs, int col) throws SQLException {
        int v = rs.getInt(col);
        if (rs.wasNull()) {
            f.putNull(name);
        } else {
            f.put(name, v);
        }
    }

    @Override
    public void delete(UUID user, DeleteOptions opts, Connection c) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("DELETE FROM media.chat_daily WHERE owner_id = ?")) {
            p.setObject(1, user);
            p.executeUpdate();
        }
        // Freigaben der eigenen Dateien gehen per Cascade mit den Zeilen, hier die als Betrachter.
        try (PreparedStatement p = c.prepareStatement("DELETE FROM media.shares WHERE viewer_id = ?")) {
            p.setObject(1, user);
            p.executeUpdate();
        }
        List<String> keys = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement("DELETE FROM media.files WHERE owner_id = ? RETURNING storage_key")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    if (rs.getString(1) != null) {
                        keys.add(rs.getString(1));
                    }
                }
            }
        }
        // Die Zeilen sind weg (Commit mit der Hook-tx). Jeder Schlüssel geht erst ins Journal und verlässt es nur nach
        // erfolgreichem Löschen: Was scheitert, räumt media.cleanup später weg. Storage.delete ist für fehlende
        // Dateien ein No-op, ein zweiter Aufruf ändert nichts.
        for (String key : keys) {
            MediaJournal.addIn(c, key);
            try {
                storage.delete(key);
                MediaJournal.removeIn(c, key);
            } catch (RuntimeException e) {
                LOG.warn("media: Datei bei DSGVO-Löschung nicht entfernt ({})", e.getClass().getSimpleName());
            }
        }
    }
}
