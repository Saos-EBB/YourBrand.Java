package yb.mod.profile;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.Module;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Seiten des Moduls profile (PR B): Bearbeiten, öffentliche Ansicht, XSS, Standort-Leak, Blockieren, IDOR. */
class ProfilePagesTest extends PostgresTest {

    Kernel kernel;
    HttpClient http;
    UUID alice;
    UUID bob;

    @BeforeEach
    void setUp() throws Exception {
        resetDb();
        http = HttpClient.newHttpClient();
        TenantConfig t = tenant("dev", List.of("auth", "media", "legal", "security", "profile"));
        kernel = TestKernel.start(t, secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), new StubMedia(), new StubLegal(), new StubSecurity(), new ProfileModule()));
        alice = user();
        bob = user();
    }

    @AfterEach
    void tearDown() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
    }

    // ---- Helfer ----

    private static void exec(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String one(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() && rs.getObject(1) != null ? rs.getObject(1).toString() : null;
        }
    }

    private static UUID user() throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO auth.users (id, handle) VALUES ('" + id + "', 'u" + id.toString().substring(0, 8) + "')");
        return id;
    }

    private static String q(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    /** Profil und sensitive per Superuser, ohne Trigger (auch Altbestände). */
    private static void seed(UUID u, String name, boolean published, LocalDate birth, Double lat, Double lon, String bio)
            throws Exception {
        try (Connection c = superuser(); Statement st = c.createStatement()) {
            st.execute("SET session_replication_role = replica");
            st.execute("INSERT INTO profile.profiles (user_id, display_name, city, bio, is_published) VALUES ('" + u + "', "
                    + q(name) + ", " + q("Wien") + ", " + (bio == null ? "NULL" : q(bio)) + ", " + published + ")");
            st.execute("INSERT INTO profile.sensitive (user_id, birth_date, lat, lon) VALUES ('" + u + "', "
                    + (birth == null ? "NULL" : "'" + birth + "'") + ", " + (lat == null ? "NULL" : lat) + ", "
                    + (lon == null ? "NULL" : lon) + ")");
        }
    }

    private static LocalDate adult() {
        return LocalDate.now().minusYears(30);
    }

    private HttpResponse<String> get(UUID as, String path) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", "text/html");
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(UUID as, String path, Map<String, String> form) throws Exception {
        String body = form.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Origin", ORIGIN).header("Accept", "text/html")
                .header("Content-Type", "application/x-www-form-urlencoded");
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Map<String, String> form(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    private String file(UUID owner, String kind, String status) throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO media.files (id, owner_id, purpose, status, kind) VALUES ('" + id + "', '" + owner
                + "', 'profile', '" + status + "', '" + kind + "')");
        return id.toString();
    }

    // ---- Bearbeiten ----

    @Test
    void editPageRendersOnlyOwnData() throws Exception {
        seed(alice, "Alice", false, adult(), 48.0, 16.0, "alice bio");
        seed(bob, "Bobby", true, adult(), 48.1, 16.1, "bobs geheime bio");
        HttpResponse<String> r = get(alice, "/profile/edit");
        assertEquals(200, r.statusCode());
        assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(""));
        String html = r.body();
        assertTrue(html.contains("alice bio"));
        for (String action : new String[] {"/profile/edit", "/profile/birth", "/profile/location", "/profile/sensitive",
                "/profile/interests"}) {
            assertTrue(html.contains("action=\"" + action + "\""), action);
        }
        assertTrue(html.contains("data-geo"));
        assertTrue(html.contains("data-upload=\"photo\""));
        assertTrue(html.contains("data-budget"));
        assertFalse(html.contains("bobs geheime bio"));
        assertFalse(html.contains("Bobby"));
        assertFalse(html.contains("48.0"), "Koordinaten werden nicht vorbelegt");
        assertEquals(401, get(null, "/profile/edit").statusCode());
    }

    @Test
    void postsChangeOnlyOwnProfile() throws Exception {
        seed(bob, "Bobby", true, adult(), 48.1, 16.1, "bob bio");
        // Alice hat noch kein Profil: Anlegen mit fremder user_id im Formular
        HttpResponse<String> r = post(alice, "/profile/edit", form("display_name", "Alice", "bio", "hallo",
                "user_id", bob.toString(), "userId", bob.toString()));
        assertEquals(303, r.statusCode());
        assertEquals("/profile/edit", r.headers().firstValue("Location").orElse(""));
        assertEquals("Alice", one("SELECT display_name FROM profile.profiles WHERE user_id = '" + alice + "'"));
        assertEquals("Bobby", one("SELECT display_name FROM profile.profiles WHERE user_id = '" + bob + "'"));
        assertEquals("bob bio", one("SELECT bio FROM profile.profiles WHERE user_id = '" + bob + "'"));

        String d = adult().toString();
        assertEquals(303, post(alice, "/profile/birth", form("birth_date", d, "user_id", bob.toString())).statusCode());
        assertEquals(d, one("SELECT birth_date FROM profile.sensitive WHERE user_id = '" + alice + "'"));
        assertEquals(adult().toString(), one("SELECT birth_date FROM profile.sensitive WHERE user_id = '" + bob + "'"));

        assertEquals(303, post(alice, "/profile/location", form("lat", "47.5", "lon", "15.5", "user_id", bob.toString())).statusCode());
        assertEquals("47.5", one("SELECT lat FROM profile.sensitive WHERE user_id = '" + alice + "'"));
        assertEquals("48.1", one("SELECT lat FROM profile.sensitive WHERE user_id = '" + bob + "'"));

        assertEquals(303, post(alice, "/profile/interests", form("interest", "music", "user_id", bob.toString())).statusCode());
        assertEquals("1", one("SELECT count(*) FROM profile.user_interests WHERE user_id = '" + alice + "'"));
        assertEquals("0", one("SELECT count(*) FROM profile.user_interests WHERE user_id = '" + bob + "'"));
    }

    @Test
    void invalidInputsAreRejected() throws Exception {
        seed(alice, "Alice", false, adult(), null, null, null);
        assertEquals(400, post(alice, "/profile/birth", form("birth_date", "kein-datum")).statusCode());
        assertEquals(400, post(alice, "/profile/birth", form("birth_date", LocalDate.now().minusYears(10).toString())).statusCode());
        assertEquals(400, post(alice, "/profile/location", form("lat", "abc", "lon", "1")).statusCode());
        assertEquals(400, post(alice, "/profile/location", form("lat", "NaN", "lon", "1")).statusCode());
        assertEquals(400, post(alice, "/profile/location", form("lat", "91", "lon", "1")).statusCode());
        assertEquals(400, post(alice, "/profile/sensitive", form("field", "bogus", "value", "x", "consent", "on")).statusCode());
        assertEquals(400, post(alice, "/profile/interests", form("interest", "nope")).statusCode());
        assertEquals(400, post(alice, "/profile/media", form("kind", "photo", "file_id", "keine-uuid")).statusCode());
        assertEquals(303, post(alice, "/profile/location", form("lat", "47", "lon", "15")).statusCode());
        assertEquals(429, post(alice, "/profile/location", form("lat", "47.1", "lon", "15")).statusCode());
    }

    @Test
    void sensitiveValueStoredOnlyWithConsent() throws Exception {
        seed(alice, "Alice", false, adult(), null, null, null);
        exec("INSERT INTO legal.documents (kind) VALUES ('art9_religion')");
        assertEquals(303, post(alice, "/profile/sensitive", form("field", "religion", "value", "geheim")).statusCode());
        assertEquals("0", one("SELECT count(*) FROM legal.consents"));
        assertEquals(null, one("SELECT religion FROM profile.sensitive WHERE user_id = '" + alice + "'"));
        assertEquals(303, post(alice, "/profile/sensitive", form("field", "religion", "value", "geheim", "consent", "on")).statusCode());
        assertEquals("1", one("SELECT count(*) FROM legal.consents WHERE user_id = '" + alice + "'"));
        assertTrue(get(alice, "/profile/edit").body().contains("geheim"), "eigene Angabe steht auf der eigenen Seite");
    }

    // ---- Öffentliche Ansicht ----

    @Test
    void publicProfileShowsOnlyAllowedData() throws Exception {
        seed(alice, "Alice", true, adult(), 48.0, 16.0, "alice bio");
        seed(bob, "Bobby", true, LocalDate.of(1990, 7, 3), 48.1234567, 16.7654321, "bob bio");
        exec("UPDATE profile.sensitive SET religion = decode('0102', 'hex') WHERE user_id = '" + bob + "'");
        HttpResponse<String> r = get(alice, "/u/" + bob);
        assertEquals(200, r.statusCode());
        assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(""));
        String html = r.body();
        assertTrue(html.contains("Bobby"));
        assertTrue(html.contains("bob bio"));
        assertFalse(html.contains("48.12"));
        assertFalse(html.contains("16.76"));
        assertFalse(html.contains("1990"));
        assertFalse(html.contains("07-03"));
        Matcher m = Pattern.compile("ca\\. (\\d+) km").matcher(html);
        assertTrue(m.find(), "Entfernung als Stufe");
        assertEquals(0, Integer.parseInt(m.group(1)) % 5);
        assertTrue(html.contains("action=\"/security/block/" + bob + "\""));
        assertTrue(html.contains("action=\"/security/report\""));
        assertTrue(html.contains("name=\"module\" value=\"profile\""));
        assertTrue(html.contains("name=\"subject_id\" value=\"" + bob + "\""));
        // eigenes Profil: angezeigt, ohne Block/Melden/Entfernung
        String own = get(alice, "/u/" + alice).body();
        assertTrue(own.contains("Alice"));
        assertFalse(own.contains("/security/block/"));
        assertFalse(own.contains("/security/report"));
        assertFalse(own.contains("data-distance"));
        assertEquals(401, get(null, "/u/" + bob).statusCode());
    }

    @Test
    void notVisibleProfilesAreAllTheSame404() throws Exception {
        seed(alice, "Alice", true, adult(), 48.0, 16.0, null);
        UUID unpublished = user();
        seed(unpublished, "U", false, adult(), 48.0, 16.0, null);
        UUID minor = user();
        seed(minor, "M", true, LocalDate.now().minusYears(15), 48.0, 16.0, null);   // Altbestand
        UUID banned = user();
        seed(banned, "B", true, adult(), 48.0, 16.0, null);
        exec("UPDATE auth.users SET banned_until = now() + interval '1 day' WHERE id = '" + banned + "'");
        UUID deleted = user();
        seed(deleted, "D", true, adult(), 48.0, 16.0, null);
        exec("UPDATE auth.users SET deleted_at = now() WHERE id = '" + deleted + "'");
        UUID blockedByMe = user();
        seed(blockedByMe, "X", true, adult(), 48.0, 16.0, null);
        exec("INSERT INTO security.blocks (blocker_id, blocked_id) VALUES ('" + alice + "', '" + blockedByMe + "')");
        UUID blocker = user();
        seed(blocker, "Y", true, adult(), 48.0, 16.0, null);
        exec("INSERT INTO security.blocks (blocker_id, blocked_id) VALUES ('" + blocker + "', '" + alice + "')");

        String first = null;
        for (String id : new String[] {unpublished.toString(), minor.toString(), banned.toString(), deleted.toString(),
                blockedByMe.toString(), blocker.toString(), UUID.randomUUID().toString(), "keine-uuid"}) {
            HttpResponse<String> r = get(alice, "/u/" + id);
            assertEquals(404, r.statusCode(), id);
            String body = r.body().replace(id, "ID");
            if (first == null) {
                first = body;
            }
            assertEquals(first, body, "gleiche Antwort: " + id);
        }
        // Ohne Block wieder sichtbar
        exec("DELETE FROM security.blocks");
        assertEquals(200, get(alice, "/u/" + blockedByMe).statusCode());
        assertEquals(200, get(alice, "/u/" + blocker).statusCode());
    }

    @Test
    void ownUnpublishedProfileIs404() throws Exception {
        seed(alice, "Alice", false, adult(), 48.0, 16.0, null);
        assertEquals(404, get(alice, "/u/" + alice).statusCode());
    }

    @Test
    void userTextIsEscaped() throws Exception {
        String evil = "<script>alert(1)</script>";
        seed(alice, "Alice", true, adult(), 48.0, 16.0, null);
        seed(bob, evil, true, adult(), 48.1, 16.1, evil);
        exec("UPDATE profile.profiles SET city = " + q(evil) + ", about_me = " + q(evil) + ", quote = " + q(evil)
                + " WHERE user_id = '" + bob + "'");
        String html = get(alice, "/u/" + bob).body();
        assertFalse(html.contains("<script>alert(1)"), html);
        assertTrue(html.contains("&lt;script&gt;alert(1)"));
        // auch auf der eigenen Bearbeitungsseite
        String own = get(bob, "/profile/edit").body();
        assertFalse(own.contains("<script>alert(1)"));
        assertTrue(own.contains("&lt;script&gt;"));
    }

    @Test
    void art9ValuesNeverOnPublicPage() throws Exception {
        seed(alice, "Alice", true, adult(), 48.0, 16.0, null);
        seed(bob, "Bobby", true, adult(), 48.1, 16.1, null);
        exec("INSERT INTO legal.documents (kind) VALUES ('art9_health')");
        assertEquals(303, post(bob, "/profile/sensitive", form("field", "health", "value", "geheimwert42", "consent", "on")).statusCode());
        assertFalse(get(alice, "/u/" + bob).body().contains("geheimwert42"));
        assertTrue(get(bob, "/u/" + bob).statusCode() == 200 && !get(bob, "/u/" + bob).body().contains("geheimwert42"));
    }

    // ---- Medien ----

    @Test
    void mainPhotoMustBeAPhotoOfTheUser() throws Exception {
        seed(alice, "Alice", true, adult(), 48.0, 16.0, null);
        seed(bob, "Bobby", true, adult(), 48.1, 16.1, null);
        String audio = file(alice, "audio", "approved");
        String photo = file(alice, "photo", "approved");
        String foreign = file(bob, "photo", "approved");
        assertEquals(400, post(alice, "/profile/media", form("kind", "photo", "file_id", audio)).statusCode());
        assertEquals(400, post(alice, "/profile/media", form("kind", "photo", "file_id", foreign)).statusCode());
        assertEquals(400, post(alice, "/profile/media", form("kind", "audio", "file_id", photo)).statusCode());
        assertEquals(400, post(alice, "/profile/media", form("kind", "video", "file_id", audio)).statusCode());
        assertEquals(null, one("SELECT main_photo_id FROM profile.profiles WHERE user_id = '" + alice + "'"));
        assertEquals(303, post(alice, "/profile/media", form("kind", "photo", "file_id", photo)).statusCode());
        assertEquals(303, post(alice, "/profile/media", form("kind", "audio", "file_id", audio)).statusCode());
        assertEquals(photo, one("SELECT main_photo_id FROM profile.profiles WHERE user_id = '" + alice + "'"));
        assertEquals(audio, one("SELECT audio_id FROM profile.profiles WHERE user_id = '" + alice + "'"));
        assertEquals(303, post(alice, "/profile/media", form("kind", "audio", "file_id", "")).statusCode());
        assertEquals(null, one("SELECT audio_id FROM profile.profiles WHERE user_id = '" + alice + "'"));
    }

    @Test
    void onlyApprovedMediaShownToOthers() throws Exception {
        seed(alice, "Alice", true, adult(), 48.0, 16.0, null);
        seed(bob, "Bobby", true, adult(), 48.1, 16.1, null);
        String photo = file(bob, "photo", "pending");
        String audio = file(bob, "audio", "approved");
        assertEquals(303, post(bob, "/profile/media", form("kind", "photo", "file_id", photo)).statusCode());
        assertEquals(303, post(bob, "/profile/media", form("kind", "audio", "file_id", audio)).statusCode());
        String html = get(alice, "/u/" + bob).body();
        assertFalse(html.contains("/media/" + photo), "pending nicht für andere");
        assertTrue(html.contains("<audio controls src=\"/media/" + audio + "\""));
        assertTrue(get(bob, "/profile/edit").body().contains("/media/" + photo), "der Besitzer sieht sein eigenes");
        exec("UPDATE media.files SET status = 'approved' WHERE id = '" + photo + "'");
        assertTrue(get(alice, "/u/" + bob).body().contains("/media/" + photo));
        exec("UPDATE media.files SET status = 'rejected' WHERE id = '" + photo + "'");
        assertFalse(get(alice, "/u/" + bob).body().contains("/media/" + photo));
    }

    @Test
    void distanceUsesRasterStepsAndNeverForOthersQueries() throws Exception {
        seed(alice, "Alice", true, adult(), 48.0, 16.0, null);
        seed(bob, "Bobby", true, adult(), 48.0 + 12.0 / 111.32, 16.0, null);
        String d = one("SELECT profile.distance_between('" + alice + "'::uuid, '" + bob + "'::uuid)");
        assertTrue(d == null, "als Superuser ohne app.user_id: NULL (viewer ist nicht der Aufrufer)");
        String html = get(alice, "/u/" + bob).body();
        Matcher m = Pattern.compile("ca\\. (\\d+) km").matcher(html);
        assertTrue(m.find());
        int km = Integer.parseInt(m.group(1));
        assertTrue(km >= 10 && km <= 20, "ca. 12 km: " + km);
        // ohne Standort keine Entfernung
        exec("UPDATE profile.sensitive SET lat = NULL, lon = NULL WHERE user_id = '" + bob + "'");
        assertFalse(get(alice, "/u/" + bob).body().contains("data-distance"));
    }

    @Test
    void foreignInterestsAreShownViaPort() throws Exception {
        seed(alice, "Alice", true, adult(), 48.0, 16.0, null);
        seed(bob, "Bobby", true, adult(), 48.1, 16.1, null);
        assertEquals(303, post(bob, "/profile/interests", form("interest", "music")).statusCode());
        String html = get(alice, "/u/" + bob).body();
        assertTrue(html.contains("data-interest=\"music\"") && html.contains("Musik"), html);
    }

    @Test
    void mediaFormsAndRemoveFormsArePresent() throws Exception {
        seed(alice, "Alice", true, adult(), 48.0, 16.0, null);
        String photo = file(alice, "photo", "approved");
        assertEquals(303, post(alice, "/profile/media", form("kind", "photo", "file_id", photo)).statusCode());
        String html = get(alice, "/profile/edit").body();
        assertTrue(html.contains("data-upload-form"));
        assertTrue(html.contains("data-remove=\"" + photo + "\""), "Entfernen-Formular kennt die Datei (JS löscht sie bei media)");
    }

    @Test
    void blockAndReportFormsHiddenWithoutSecurity() throws Exception {
        kernel.stop();
        TenantConfig t = tenant("dev", List.of("auth", "media", "legal", "profile"));
        kernel = TestKernel.start(t, secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), new StubMedia(), new StubLegal(), new StubSecurity(), new ProfileModule()));
        seed(alice, "Alice", true, adult(), 48.0, 16.0, null);
        seed(bob, "Bobby", true, adult(), 48.1, 16.1, null);
        String html = get(alice, "/u/" + bob).body();
        assertTrue(html.contains("Bobby"));
        assertFalse(html.contains("/security/block/"));
        assertFalse(html.contains("/security/report"));
    }
}
