package yb.mod.profile;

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

/**
 * DSGVO-Hook: Export aller eigenen Daten (auch Koordinaten und Art.-9-Angaben, es sind die eigenen), Löschen
 * von Interessen, sensiblen Daten und Profil. Der Kernel setzt {@code app.user_id}, die RLS lässt den Hook also
 * genau die Zeilen des Users sehen. Einwilligungen bleiben in legal als Nachweis.
 */
final class ProfileGdpr implements GdprHook {

    @Override
    public JsonNode export(UUID user, Connection c) throws SQLException {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.putNull("profile");
        out.putNull("sensitive");
        try (PreparedStatement p = c.prepareStatement(
                "SELECT display_name, city, bio, about_me, music, movies, quote, main_photo_id, is_published, updated_at "
                        + "FROM profile.profiles WHERE user_id = ?")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                if (rs.next()) {
                    ObjectNode o = out.putObject("profile");
                    o.put("display_name", rs.getString(1));
                    o.put("city", rs.getString(2));
                    o.put("bio", rs.getString(3));
                    o.put("about_me", rs.getString(4));
                    o.put("music", rs.getString(5));
                    o.put("movies", rs.getString(6));
                    o.put("quote", rs.getString(7));
                    UUID photo = rs.getObject(8, UUID.class);
                    o.put("main_photo_id", photo == null ? null : photo.toString());
                    o.put("is_published", rs.getBoolean(9));
                    o.put("updated_at", rs.getObject(10, OffsetDateTime.class).toString());
                }
            }
        }
        try (PreparedStatement p = c.prepareStatement(
                "SELECT birth_date, lat, lon, location_changed_at, orientation, religion, health "
                        + "FROM profile.sensitive WHERE user_id = ?")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                if (rs.next()) {
                    ObjectNode o = out.putObject("sensitive");
                    Object birth = rs.getObject(1);
                    o.put("birth_date", birth == null ? null : birth.toString());
                    o.put("lat", (Double) rs.getObject(2));
                    o.put("lon", (Double) rs.getObject(3));
                    OffsetDateTime changed = rs.getObject(4, OffsetDateTime.class);
                    o.put("location_changed_at", changed == null ? null : changed.toString());
                    o.put("orientation", rs.getString(5));
                    o.put("religion", rs.getString(6));
                    o.put("health", rs.getString(7));
                }
            }
        }
        ArrayNode interests = out.putArray("interests");
        try (PreparedStatement p = c.prepareStatement(
                "SELECT i.slug FROM profile.user_interests ui JOIN profile.interests i ON i.id = ui.interest_id "
                        + "WHERE ui.user_id = ? ORDER BY i.slug")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    interests.add(rs.getString(1));
                }
            }
        }
        return out;
    }

    @Override
    public void delete(UUID user, DeleteOptions opts, Connection c) throws SQLException {
        for (String sql : new String[] {
                "DELETE FROM profile.user_interests WHERE user_id = ?",
                "DELETE FROM profile.sensitive WHERE user_id = ?",
                "DELETE FROM profile.profiles WHERE user_id = ?"}) {
            try (PreparedStatement p = c.prepareStatement(sql)) {
                p.setObject(1, user);
                p.executeUpdate();
            }
        }
    }
}
