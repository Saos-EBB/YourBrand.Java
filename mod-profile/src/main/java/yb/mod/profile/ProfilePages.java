package yb.mod.profile;

import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import yb.kernel.crypto.FieldCrypto;
import yb.kernel.http.Access;
import yb.kernel.http.ApiError;
import yb.kernel.http.Http;
import yb.kernel.http.RouteClass;
import yb.kernel.module.ModuleContext;
import yb.kernel.web.Web;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Seiten und Routen des Moduls. Die User-Id kommt immer aus dem Principal, nie aus der Anfrage (mitgeschickte
 * {@code user_id}-Felder werden nicht gelesen). Fremde Profile liest nur {@code GET /u/{id}} und nur über den Port
 * {@code profile.card}. Alle Seiten sind {@code no-store}.
 */
final class ProfilePages {

    private static final Pattern UUID_FORM = Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final String EDIT = "/profile/edit";

    private final ModuleContext ctx;
    private final Profiles profiles;
    private final FieldCrypto crypto;
    private final boolean securityActive;

    ProfilePages(ModuleContext ctx, Profiles profiles, FieldCrypto crypto) {
        this.ctx = ctx;
        this.profiles = profiles;
        this.crypto = crypto;
        this.securityActive = ctx.tenant().isModuleActive("security");
    }

    void register() {
        ctx.nav("profile.nav.edit", EDIT, Access.USER, 300);
        ctx.route(HandlerType.GET, EDIT, RouteClass.NORMAL, Access.USER, this::editPage);
        ctx.route(HandlerType.POST, EDIT, RouteClass.NORMAL, Access.USER, this::saveTexts);
        ctx.route(HandlerType.POST, "/profile/birth", RouteClass.NORMAL, Access.USER, this::saveBirth);
        ctx.route(HandlerType.POST, "/profile/location", RouteClass.NORMAL, Access.USER, this::saveLocation);
        ctx.route(HandlerType.POST, "/profile/sensitive", RouteClass.NORMAL, Access.USER, this::saveSensitive);
        ctx.route(HandlerType.POST, "/profile/interests", RouteClass.NORMAL, Access.USER, this::saveInterests);
        ctx.route(HandlerType.POST, "/profile/media", RouteClass.NORMAL, Access.USER, this::saveMedia);
        ctx.route(HandlerType.GET, "/u/{userId}", RouteClass.NORMAL, Access.USER, this::publicPage);
    }

    private static UUID me(Context c) {
        return Http.requirePrincipal(c).userId();
    }

    private static ApiError invalid() {
        return new ApiError(400, "profile.invalid");
    }

    private static void done(Context c) {
        c.status(303).header("Location", EDIT);
    }

    // ---- POST ----

    private void saveTexts(Context c) {
        profiles.save(me(c), new ProfileInput(c.formParam("display_name"), c.formParam("city"), c.formParam("bio"),
                c.formParam("about_me"), c.formParam("music"), c.formParam("movies"), c.formParam("quote"),
                checked(c.formParam("published"))));
        done(c);
    }

    private static boolean checked(String v) {
        return v != null && (v.equals("on") || v.equals("true") || v.equals("1"));
    }

    private void saveBirth(Context c) {
        String raw = c.formParam("birth_date");
        LocalDate d;
        try {
            d = raw == null ? null : LocalDate.parse(raw.strip());
        } catch (DateTimeParseException e) {
            throw invalid();
        }
        if (d == null) {
            throw invalid();
        }
        profiles.saveBirthDate(me(c), d);
        done(c);
    }

    private void saveLocation(Context c) {
        profiles.saveLocation(me(c), number(c.formParam("lat")), number(c.formParam("lon")));
        done(c);
    }

    private static double number(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 32) {
            throw invalid();
        }
        try {
            return Double.parseDouble(raw.strip());
        } catch (NumberFormatException e) {
            throw invalid();
        }
    }

    private void saveSensitive(Context c) {
        profiles.saveSensitive(me(c), c.formParam("field"), c.formParam("value"), checked(c.formParam("consent")));
        done(c);
    }

    private void saveInterests(Context c) {
        Set<String> slugs = new LinkedHashSet<>(c.formParams("interest"));
        profiles.setInterests(me(c), slugs);
        done(c);
    }

    private void saveMedia(Context c) {
        String kind = c.formParam("kind");
        String raw = c.formParam("file_id");
        UUID file = null;
        if (raw != null && !raw.isBlank()) {
            if (!UUID_FORM.matcher(raw.strip()).matches()) {
                throw invalid();
            }
            file = UUID.fromString(raw.strip());
        }
        profiles.setMedia(me(c), kind, file);
        done(c);
    }

    // ---- GET /profile/edit ----

    private void editPage(Context c) {
        UUID me = me(c);
        ProfileViews.Edit view = ctx.db().tx(me, conn -> loadOwn(conn, me));
        Web.render(c, "profile/edit.jte", view);
        c.header("Cache-Control", "no-store");
    }

    private ProfileViews.Edit loadOwn(Connection conn, UUID me) throws SQLException {
        String name = null, city = null, bio = null, about = null, music = null, movies = null, quote = null;
        boolean published = false;
        UUID photo = null, audio = null, video = null;
        try (PreparedStatement p = conn.prepareStatement(
                "SELECT display_name, city, bio, about_me, music, movies, quote, is_published, main_photo_id, audio_id, video_id "
                        + "FROM profile.profiles WHERE user_id = ?")) {
            p.setObject(1, me);
            try (ResultSet rs = p.executeQuery()) {
                if (rs.next()) {
                    name = rs.getString(1);
                    city = rs.getString(2);
                    bio = rs.getString(3);
                    about = rs.getString(4);
                    music = rs.getString(5);
                    movies = rs.getString(6);
                    quote = rs.getString(7);
                    published = rs.getBoolean(8);
                    photo = rs.getObject(9, UUID.class);
                    audio = rs.getObject(10, UUID.class);
                    video = rs.getObject(11, UUID.class);
                }
            }
        }
        String birth = null, orientation = null, religion = null, health = null;
        boolean hasLocation = false;
        try (PreparedStatement p = conn.prepareStatement(
                "SELECT birth_date, lat IS NOT NULL, orientation, religion, health FROM profile.sensitive WHERE user_id = ?")) {
            p.setObject(1, me);
            try (ResultSet rs = p.executeQuery()) {
                if (rs.next()) {
                    Object b = rs.getObject(1);
                    birth = b == null ? null : b.toString();
                    hasLocation = rs.getBoolean(2);
                    orientation = plain(rs.getBytes(3), "orientation", me);
                    religion = plain(rs.getBytes(4), "religion", me);
                    health = plain(rs.getBytes(5), "health", me);
                }
            }
        }
        Set<String> selected = new LinkedHashSet<>();
        try (PreparedStatement p = conn.prepareStatement(
                "SELECT i.slug FROM profile.user_interests ui JOIN profile.interests i ON i.id = ui.interest_id "
                        + "WHERE ui.user_id = ?")) {
            p.setObject(1, me);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    selected.add(rs.getString(1));
                }
            }
        }
        return new ProfileViews.Edit(name, city, bio, about, music, movies, quote, published, birth, hasLocation,
                orientation, religion, health, selected, allInterests(conn),
                media(conn, photo), media(conn, audio), media(conn, video));
    }

    private String plain(byte[] data, String field, UUID user) {
        return data == null ? null : new String(crypto.decrypt(data, Profiles.aad(field, user)), StandardCharsets.UTF_8);
    }

    private static List<String> allInterests(Connection conn) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement p = conn.prepareStatement("SELECT slug FROM profile.interests ORDER BY id");
             ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    /** Die eigene Datei mit ihrem Status (nur für die eigene Seite). */
    private static ProfileViews.Media media(Connection conn, UUID id) throws SQLException {
        if (id == null) {
            return new ProfileViews.Media(null, null);
        }
        try (PreparedStatement p = conn.prepareStatement("SELECT status FROM media.file_info(?)")) {
            p.setObject(1, id);
            try (ResultSet rs = p.executeQuery()) {
                return new ProfileViews.Media(id.toString(), rs.next() ? rs.getString(1) : null);
            }
        }
    }

    // ---- GET /u/{userId} ----

    private void publicPage(Context c) {
        UUID me = me(c);
        String raw = c.pathParam("userId");
        if (!UUID_FORM.matcher(raw).matches()) {
            throw notFound();
        }
        UUID other = UUID.fromString(raw);
        ProfileViews.Public view = ctx.db().tx(me, conn -> loadPublic(conn, me, other));
        if (view == null) {
            throw notFound();
        }
        Web.render(c, "profile/public.jte", view);
        c.header("Cache-Control", "no-store");
    }

    private static ApiError notFound() {
        return new ApiError(404, "profile.not_found");
    }

    /** {@code null}: nicht sichtbar (unbekannt, nicht veröffentlicht, unter 18, gelöscht, gesperrt oder blockiert), immer gleich. */
    private ProfileViews.Public loadPublic(Connection conn, UUID me, UUID other) throws SQLException {
        boolean self = me.equals(other);
        if (securityActive && !self && blocked(conn, me, other)) {
            return null;
        }
        String name, city, bio, about, music, movies, quote;
        int age;
        UUID photo, audio, video;
        try (PreparedStatement p = conn.prepareStatement(
                "SELECT d.display_name, d.city, d.age, p.bio, p.about_me, p.music, p.movies, p.quote, "
                        + "d.main_photo_id, p.audio_id, p.video_id "
                        + "FROM profile.card d JOIN profile.profiles p USING (user_id) WHERE d.user_id = ?")) {
            p.setObject(1, other);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                name = rs.getString(1);
                city = rs.getString(2);
                age = rs.getInt(3);
                bio = rs.getString(4);
                about = rs.getString(5);
                music = rs.getString(6);
                movies = rs.getString(7);
                quote = rs.getString(8);
                photo = rs.getObject(9, UUID.class);
                audio = rs.getObject(10, UUID.class);
                video = rs.getObject(11, UUID.class);
            }
        }
        // Fremde Interessen verbirgt die RLS auf user_interests: nur der Port interests_of liefert sie (Ids), dann Slugs.
        List<String> interests = new ArrayList<>();
        try (PreparedStatement p = conn.prepareStatement(
                "SELECT slug FROM profile.interests WHERE id = ANY (profile.interests_of(?)) ORDER BY id")) {
            p.setObject(1, other);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    interests.add(rs.getString(1));
                }
            }
        }
        Integer km = null;
        if (!self) {
            try (PreparedStatement p = conn.prepareStatement("SELECT profile.distance_between(?, ?)")) {
                p.setObject(1, me);
                p.setObject(2, other);
                try (ResultSet rs = p.executeQuery()) {
                    if (rs.next() && rs.getObject(1) != null) {
                        km = rs.getInt(1);
                    }
                }
            }
        }
        return new ProfileViews.Public(other.toString(), name, age, city, bio, about, music, movies, quote, interests,
                approved(conn, photo, "photo"), approved(conn, audio, "audio"), approved(conn, video, "video"),
                km, self, "spam", securityActive);
    }

    /** Die Id nur, wenn media die Datei als freigegeben der erwarteten Art meldet, sonst null (nichts anzeigen). */
    private static String approved(Connection conn, UUID id, String kind) throws SQLException {
        if (id == null) {
            return null;
        }
        try (PreparedStatement p = conn.prepareStatement("SELECT status, kind, purpose, expires_at FROM media.file_info(?)")) {
            p.setObject(1, id);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() && "approved".equals(rs.getString(1)) && kind.equals(rs.getString(2))
                        && "profile".equals(rs.getString(3)) && rs.getObject(4) == null ? id.toString() : null;
            }
        }
    }

    private static boolean blocked(Connection conn, UUID a, UUID b) throws SQLException {
        try (PreparedStatement p = conn.prepareStatement("SELECT security.is_blocked(?, ?)")) {
            p.setObject(1, a);
            p.setObject(2, b);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }
}
