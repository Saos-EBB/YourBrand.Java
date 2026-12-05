package yb.mod.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import yb.kernel.crypto.Crypto;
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
 * DSGVO-Hook von auth. Export: Handle, E-Mail (entschlüsselt), Rolle, Zeitpunkte. Löschen: Grabstein. Die Zeile
 * bleibt, weil andere Module den User per UUID referenzieren, trägt aber keine personenbezogenen Daten mehr.
 */
final class AuthGdpr implements GdprHook {

    private final Crypto crypto;

    AuthGdpr(Crypto crypto) {
        this.crypto = crypto;
    }

    @Override
    public JsonNode export(UUID user, Connection c) throws SQLException {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        try (PreparedStatement p = c.prepareStatement(
                "SELECT handle, email_enc, role, created_at, verified_at FROM auth.users WHERE id = ?")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    return out;
                }
                out.put("handle", rs.getString(1));
                byte[] enc = rs.getBytes(2);
                if (enc == null) {
                    out.putNull("email");
                } else {
                    out.put("email", new String(crypto.fields().decrypt(enc, "auth.users.email_enc:" + user),
                            StandardCharsets.UTF_8));
                }
                out.put("role", rs.getString(3));
                out.put("created_at", rs.getObject(4, OffsetDateTime.class).toString());
                OffsetDateTime verified = rs.getObject(5, OffsetDateTime.class);
                if (verified == null) {
                    out.putNull("verified_at");
                } else {
                    out.put("verified_at", verified.toString());
                }
            }
        }
        // Geräte: Bezeichnung und Zeiten, nie Token-Hashes.
        ArrayNode devices = out.putArray("devices");
        try (PreparedStatement p = c.prepareStatement(
                "SELECT label, created_at, last_seen_at, confirmed_at FROM auth.devices WHERE user_id = ? ORDER BY created_at, id")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    ObjectNode d = devices.addObject();
                    d.put("label", rs.getString(1));
                    d.put("created_at", rs.getObject(2, OffsetDateTime.class).toString());
                    d.put("last_seen_at", rs.getObject(3, OffsetDateTime.class).toString());
                    OffsetDateTime confirmed = rs.getObject(4, OffsetDateTime.class);
                    if (confirmed == null) {
                        d.putNull("confirmed_at");
                    } else {
                        d.put("confirmed_at", confirmed.toString());
                    }
                }
            }
        }
        return out;
    }

    @Override
    public void delete(UUID user, DeleteOptions opts, Connection c) throws SQLException {
        // Die uuidv7 beginnt mit einem Zeitstempel (gleich für ~65 s), die letzten Hex-Zeichen sind zufällig.
        // Handles sind eindeutig: bei Kollision (praktisch nie) die ganze UUID nehmen.
        String hex = user.toString().replace("-", "");
        String handle = Handles.TOMBSTONE_PREFIX + hex.substring(hex.length() - 8);
        try (PreparedStatement p = c.prepareStatement("SELECT 1 FROM auth.users WHERE lower(handle) = ? AND id <> ?")) {
            p.setString(1, handle);
            p.setObject(2, user);
            try (ResultSet rs = p.executeQuery()) {
                if (rs.next()) {
                    handle = Handles.TOMBSTONE_PREFIX + hex;
                }
            }
        }
        // deleted_at IS NULL: ein zweiter Aufruf ändert nichts.
        try (PreparedStatement p = c.prepareStatement(
                "UPDATE auth.users SET handle = ?, email_enc = NULL, email_hash = NULL, deleted_at = now() "
                        + "WHERE id = ? AND deleted_at IS NULL")) {
            p.setString(1, handle);
            p.setObject(2, user);
            p.executeUpdate();
        }
        for (String table : new String[]{"auth.sessions", "auth.devices", "auth.credentials", "auth.tokens"}) {
            try (PreparedStatement p = c.prepareStatement("DELETE FROM " + table + " WHERE user_id = ?")) {
                p.setObject(1, user);
                p.executeUpdate();
            }
        }
    }
}
