package yb.mod.profile;

import yb.kernel.db.ModuleDb;
import yb.kernel.http.ApiError;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.Period;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Schreibender Zugriff auf das eigene Profil. Jede Methode läuft in einer eigenen {@code ctx.db().tx(user, …)}, der
 * User ist immer der übergebene (die Seiten nehmen ihn aus dem Principal, nie aus der Anfrage). Eingaben werden hier
 * geprüft, die CHECKs und die RLS in der DB sind die zweite Absicherung.
 */
final class Profiles {

    static final int MAX_INTERESTS = 20;
    static final int MAX_SENSITIVE = 100;
    /** Mindestabstand zwischen zwei Standortänderungen (gegen Trilateration fremder Positionen). */
    static final int LOCATION_MINUTES = 10;
    private static final Pattern SLUG = Pattern.compile("^[a-z_]{2,30}$");
    /** Erlaubte Felder und ihre Spalte: nie einen Spaltennamen aus der Eingabe bauen. */
    private static final Map<String, String> SENSITIVE_COLUMNS =
            Map.of("orientation", "orientation", "religion", "religion", "health", "health");

    private final ModuleDb db;

    Profiles(ModuleDb db) {
        this.db = db;
    }

    // ---- Texte ----

    /** Zeilenenden auf LF, strippen, leer wird null. Steuerzeichen (außer LF, in {@code multiline}) und zu lang: 400. */
    private static String text(String raw, int max, boolean multiline) {
        if (raw == null) {
            return null;
        }
        String s = raw.replace("\r\n", "\n").strip();
        if (s.isEmpty()) {
            return null;
        }
        if (s.codePointCount(0, s.length()) > max) {
            throw invalid();
        }
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            boolean lineBreak = cp == '\n';
            if (cp == 0x2028 || cp == 0x2029 || (Character.isISOControl(cp) && !(lineBreak && multiline))) {
                throw invalid();
            }
            i += Character.charCount(cp);
        }
        return s;
    }

    private static ApiError invalid() {
        return new ApiError(400, "profile.invalid");
    }

    // ---- Öffentliche API ----

    void save(UUID user, ProfileInput in) {
        if (user == null || in == null) {
            throw invalid();
        }
        String name = text(in.displayName(), 50, false);
        if (name == null) {
            throw invalid();
        }
        String city = text(in.city(), 100, false);
        String bio = text(in.bio(), 2000, true);
        String about = text(in.aboutMe(), 2000, true);
        String music = text(in.music(), 500, true);
        String movies = text(in.movies(), 500, true);
        String quote = text(in.quote(), 300, false);
        db.tx(user, c -> {
            if (in.published() && !hasAdultBirthDate(c, user)) {
                throw new ApiError(400, "profile.birth_date_required");
            }
            try (PreparedStatement p = c.prepareStatement("""
                    INSERT INTO profile.profiles (user_id, display_name, city, bio, about_me, music, movies, quote, is_published)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (user_id) DO UPDATE SET display_name = EXCLUDED.display_name, city = EXCLUDED.city,
                        bio = EXCLUDED.bio, about_me = EXCLUDED.about_me, music = EXCLUDED.music,
                        movies = EXCLUDED.movies, quote = EXCLUDED.quote, is_published = EXCLUDED.is_published,
                        updated_at = now()""")) {
                p.setObject(1, user);
                p.setString(2, name);
                p.setString(3, city);
                p.setString(4, bio);
                p.setString(5, about);
                p.setString(6, music);
                p.setString(7, movies);
                p.setString(8, quote);
                p.setBoolean(9, in.published());
                p.executeUpdate();
            }
            return null;
        });
    }

    void saveBirthDate(UUID user, LocalDate date) {
        if (user == null || date == null) {
            throw invalid();
        }
        db.tx(user, c -> {
            requireProfile(c, user);
            LocalDate today = today(c);
            if (date.isAfter(today) || date.getYear() <= 1900) {
                throw invalid();
            }
            if (Period.between(date, today).getYears() < 18) {
                throw new ApiError(400, "profile.too_young");
            }
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO profile.sensitive (user_id, birth_date) VALUES (?, ?) "
                            + "ON CONFLICT (user_id) DO UPDATE SET birth_date = EXCLUDED.birth_date")) {
                p.setObject(1, user);
                p.setObject(2, date);
                p.executeUpdate();
            }
            return null;
        });
    }

    /**
     * Speichert den genauen Standort (ungerundet, gerundet wird erst bei der Ausgabe in {@code nearby}). Eine
     * Änderung höchstens alle {@value #LOCATION_MINUTES} Minuten: das Prüfen und Schreiben ist ein Statement, zwei
     * parallele Aufrufe können das Limit also nicht umgehen.
     */
    void saveLocation(UUID user, double lat, double lon) {
        if (user == null || !Double.isFinite(lat) || !Double.isFinite(lon)
                || lat < -90 || lat > 90 || lon < -180 || lon > 180) {
            throw invalid();
        }
        db.tx(user, c -> {
            requireProfile(c, user);
            int changed;
            try (PreparedStatement p = c.prepareStatement("""
                    INSERT INTO profile.sensitive (user_id, lat, lon, location_changed_at) VALUES (?, ?, ?, now())
                    ON CONFLICT (user_id) DO UPDATE SET lat = EXCLUDED.lat, lon = EXCLUDED.lon, location_changed_at = now()
                    WHERE profile.sensitive.location_changed_at IS NULL
                       OR profile.sensitive.location_changed_at <= now() - make_interval(mins => ?)""")) {
                p.setObject(1, user);
                p.setDouble(2, lat);
                p.setDouble(3, lon);
                p.setInt(4, LOCATION_MINUTES);
                changed = p.executeUpdate();
            }
            if (changed == 0) {
                throw new ApiError(429, "profile.location_rate_limited");
            }
            return null;
        });
    }

    /**
     * Art.-9-Feld ({@code orientation}, {@code religion}, {@code health}). Nur mit {@code consent = true} wird
     * gespeichert, und nur wenn {@code legal.record_consent} die Einwilligung für {@code art9_<field>} in derselben
     * tx aufgezeichnet hat. Ohne Einwilligung (oder mit leerem Wert) wird das Feld geleert.
     */
    void saveSensitive(UUID user, String field, String value, boolean consent) {
        String column = field == null ? null : SENSITIVE_COLUMNS.get(field);
        if (user == null || column == null) {
            throw invalid();
        }
        String clean = text(value, MAX_SENSITIVE, false);
        db.tx(user, c -> {
            requireProfile(c, user);
            if (!consent || clean == null) {
                // Spalte kommt aus der festen Map, nie aus der Eingabe.
                try (PreparedStatement p = c.prepareStatement(
                        "UPDATE profile.sensitive SET " + column + " = NULL WHERE user_id = ?")) {
                    p.setObject(1, user);
                    p.executeUpdate();
                }
                return null;
            }
            try (PreparedStatement p = c.prepareStatement("SELECT legal.record_consent(?, ?)")) {
                p.setObject(1, user);
                p.setArray(2, c.createArrayOf("text", new String[] {"art9_" + field}));
                p.execute();
            } catch (SQLException e) {
                // P0001 = RAISE EXCEPTION der Funktion: für diese Art gibt es kein Dokument. Alles andere ist ein Fehler.
                if ("P0001".equals(e.getSQLState())) {
                    throw new ApiError(400, "profile.consent_unavailable");
                }
                throw e;
            }
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO profile.sensitive (user_id, " + column + ") VALUES (?, ?) "
                            + "ON CONFLICT (user_id) DO UPDATE SET " + column + " = EXCLUDED." + column)) {
                p.setObject(1, user);
                p.setString(2, clean);
                p.executeUpdate();
            }
            return null;
        });
    }

    void setInterests(UUID user, Set<String> slugs) {
        if (user == null || slugs == null || slugs.size() > MAX_INTERESTS) {
            throw invalid();
        }
        for (String s : slugs) {
            if (s == null || !SLUG.matcher(s).matches()) {
                throw invalid();
            }
        }
        db.tx(user, c -> {
            requireProfile(c, user);
            List<Short> ids = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT id FROM profile.interests WHERE slug = ANY (?)")) {
                p.setArray(1, c.createArrayOf("text", slugs.toArray(new String[0])));
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        ids.add(rs.getShort(1));
                    }
                }
            }
            if (ids.size() != new HashSet<>(slugs).size()) {
                throw invalid();
            }
            try (PreparedStatement p = c.prepareStatement("DELETE FROM profile.user_interests WHERE user_id = ?")) {
                p.setObject(1, user);
                p.executeUpdate();
            }
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO profile.user_interests (user_id, interest_id) VALUES (?, ?)")) {
                for (short id : ids) {
                    p.setObject(1, user);
                    p.setShort(2, id);
                    p.addBatch();
                }
                p.executeBatch();
            }
            return null;
        });
    }

    /** {@code fileId} muss dem User gehören und für {@code profile} benutzbar sein ({@code media.claim}), null entfernt das Foto. */
    void setMainPhoto(UUID user, UUID fileId) {
        if (user == null) {
            throw invalid();
        }
        db.tx(user, c -> {
            requireProfile(c, user);
            if (fileId != null) {
                boolean ok;
                try (PreparedStatement p = c.prepareStatement("SELECT media.claim(?, ?, 'profile')")) {
                    p.setObject(1, fileId);
                    p.setObject(2, user);
                    try (ResultSet rs = p.executeQuery()) {
                        ok = rs.next() && rs.getBoolean(1);
                    }
                }
                if (!ok) {
                    throw new ApiError(400, "profile.photo_invalid");
                }
            }
            try (PreparedStatement p = c.prepareStatement(
                    "UPDATE profile.profiles SET main_photo_id = ?, updated_at = now() WHERE user_id = ?")) {
                p.setObject(1, fileId);
                p.setObject(2, user);
                p.executeUpdate();
            }
            return null;
        });
    }

    // ---- Helfer in der tx ----

    private static void requireProfile(Connection c, UUID user) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT 1 FROM profile.profiles WHERE user_id = ?")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    throw new ApiError(409, "profile.no_profile");
                }
            }
        }
    }

    /** Das Datum der DB, damit Java und der Trigger {@code check_publishable} denselben Tag meinen. */
    private static LocalDate today(Connection c) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT current_date");
             ResultSet rs = p.executeQuery()) {
            rs.next();
            return rs.getObject(1, LocalDate.class);
        }
    }

    private static boolean hasAdultBirthDate(Connection c, UUID user) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT birth_date FROM profile.sensitive WHERE user_id = ?")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next() || rs.getObject(1) == null) {
                    return false;
                }
                return Period.between(rs.getObject(1, LocalDate.class), today(c)).getYears() >= 18;
            }
        }
    }
}
