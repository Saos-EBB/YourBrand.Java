package yb.mod.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import yb.kernel.crypto.CryptoException;
import yb.kernel.crypto.FieldCrypto;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.GdprHook;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * DSGVO-Hook: Export der eigenen Nachrichten im Klartext (nur der eigene Text, nie der der Gegenseite). Löschen:
 * mit {@code deleteOwnContent} werden die eigenen Nachrichten wie "für alle löschen" geleert, sonst bleiben sie
 * stehen. Immer weg: die eigenen {@code hidden}- und {@code settings}-Zeilen. Idempotent.
 */
final class ChatGdpr implements GdprHook {

    private final FieldCrypto crypto;

    ChatGdpr(FieldCrypto crypto) {
        this.crypto = crypto;
    }

    @Override
    public JsonNode export(UUID user, Connection c) throws SQLException {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        ArrayNode rows = out.putArray("messages");
        try (PreparedStatement p = c.prepareStatement(
                "SELECT id, CASE WHEN a_id = ? THEN b_id ELSE a_id END, body_enc, media_id, edited_at, deleted_at "
                        + "FROM chat.messages WHERE sender_id = ? ORDER BY id")) {
            p.setObject(1, user);
            p.setObject(2, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    UUID id = rs.getObject(1, UUID.class);
                    ObjectNode r = rows.addObject();
                    r.put("id", id.toString());
                    r.put("to", rs.getObject(2, UUID.class).toString());
                    r.put("at", Uuid7.instant(id).toString());
                    byte[] enc = rs.getBytes(3);
                    if (enc == null) {
                        r.putNull("text");
                    } else {
                        try {
                            r.put("text", new String(crypto.decrypt(enc, ChatRoutes.aad(id)), StandardCharsets.UTF_8));
                        } catch (CryptoException e) {
                            r.putNull("text");
                            r.put("unreadable", true);
                        }
                    }
                    UUID media = rs.getObject(4, UUID.class);
                    r.put("media_id", media == null ? null : media.toString());
                    OffsetDateTime edited = rs.getObject(5, OffsetDateTime.class);
                    r.put("edited_at", edited == null ? null : edited.toString());
                    OffsetDateTime deleted = rs.getObject(6, OffsetDateTime.class);
                    r.put("deleted_at", deleted == null ? null : deleted.toString());
                }
            }
        }
        try (PreparedStatement p = c.prepareStatement(
                "SELECT read_receipts, typing, online FROM chat.settings WHERE user_id = ?")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                if (rs.next()) {
                    ObjectNode st = out.putObject("settings");
                    st.put("read_receipts", rs.getBoolean(1));
                    st.put("typing", rs.getBoolean(2));
                    st.put("online", rs.getBoolean(3));
                }
            }
        }
        return out;
    }

    @Override
    public void delete(UUID user, DeleteOptions opts, Connection c) throws SQLException {
        if (opts.deleteOwnContent()) {
            try (PreparedStatement p = c.prepareStatement(
                    "UPDATE chat.messages SET body_enc = NULL, media_id = NULL, deleted_at = now() "
                            + "WHERE sender_id = ? AND deleted_at IS NULL")) {
                p.setObject(1, user);
                p.executeUpdate();
            }
        }
        try (PreparedStatement p = c.prepareStatement("DELETE FROM chat.hidden WHERE user_id = ?")) {
            p.setObject(1, user);
            p.executeUpdate();
        }
        try (PreparedStatement p = c.prepareStatement("DELETE FROM chat.settings WHERE user_id = ?")) {
            p.setObject(1, user);
            p.executeUpdate();
        }
    }
}
