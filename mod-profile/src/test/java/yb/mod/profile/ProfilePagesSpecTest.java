package yb.mod.profile;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.http.ApiError;
import yb.kernel.http.Principal;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Seiten /profile/edit und /u/{id} des Moduls profile (Vertrag PR B, Handoff 15), nur gegen die Spezifikation. */
class ProfilePagesSpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final double VLAT = 48.0;
    private static final double VLON = 16.0;
    private static final double OLAT = 48.123456;
    private static final double OLON = 16.654321;

    /** Eigener Principal-Resolver (Header X-Test-User), unabhängig von StubAuth. */
    static final class PagesAuth implements Module {
        @Override public String name() { return "auth"; }

        @Override
        public void start(ModuleContext ctx) {
            ctx.principalResolver(c -> {
                String raw = c.header("X-Test-User");
                if (raw == null) {
                    return Optional.<Principal>empty();
                }
                UUID id = UUID.fromString(raw);
                return ctx.db().tx(null, conn -> {
                    try (PreparedStatement p = conn.prepareStatement(
                            "SELECT role FROM auth.users WHERE id = ? AND deleted_at IS NULL "
                                    + "AND (banned_until IS NULL OR banned_until <= now())")) {
                        p.setObject(1, id);
                        try (ResultSet rs = p.executeQuery()) {
                            return rs.next() ? Optional.of(new Principal(id, Set.of(rs.getString(1))))
                                    : Optional.<Principal>empty();
                        }
                    }
                });
            });
        }
    }

    Kernel kernel;
    ProfileModule profile;
    Profiles profiles;
    HttpClient http;

    @BeforeEach
    void setUp() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        profile = new ProfileModule();
        TenantConfig t = tenant("dev", List.of("auth", "media", "legal", "security", "profile"));
        kernel = TestKernel.start(t, secrets(), crypto(), null,
                List.<Module>of(new PagesAuth(), new StubMedia(), new StubLegal(), new StubSecurity(), profile));
        profiles = profile.profiles();
        assertNotNull(profiles);
    }

    @AfterEach
    void tearDown() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
    }

    // ---- DB-Helfer (Superuser) ----

    private static void exec(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String one(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            if (!rs.next()) {
                return null;
            }
            Object o = rs.getObject(1);
            return o == null ? null : o.toString();
        }
    }

    private static String q(String s) {
        return s == null ? "NULL" : "'" + s.replace("'", "''") + "'";
    }

    private static UUID user() throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO auth.users (id, handle) VALUES ('" + id + "', 'u" + id.toString().substring(0, 8) + "')");
        return id;
    }

    /** Profil + sensitive per Superuser ohne Trigger (Altbestände möglich). */
    private static UUID seed(String name, String city, String bio, boolean published, LocalDate birth, Double lat,
                             Double lon) throws Exception {
        UUID u = user();
        try (Connection c = superuser(); Statement st = c.createStatement()) {
            st.execute("SET session_replication_role = replica");
            st.execute("INSERT INTO profile.profiles (user_id, display_name, city, bio, is_published) VALUES ('" + u
                    + "', " + q(name) + ", " + q(city) + ", " + q(bio) + ", " + published + ")");
            st.execute("INSERT INTO profile.sensitive (user_id, birth_date, lat, lon) VALUES ('" + u + "', "
                    + (birth == null ? "NULL" : "'" + birth + "'") + ", " + (lat == null ? "NULL" : lat) + ", "
                    + (lon == null ? "NULL" : lon) + ")");
        }
        return u;
    }

    private static LocalDate birthOf(int years) {
        return LocalDate.now().minusYears(years).minusDays(17);
    }

    private static UUID file(UUID owner, String kind, String status) throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO media.files (id, owner_id, purpose, status, kind) VALUES ('" + id + "', '" + owner
                + "', 'profile', '" + status + "', '" + kind + "')");
        return id;
    }

    private static void block(UUID blocker, UUID blocked) throws Exception {
        exec("INSERT INTO security.blocks (blocker_id, blocked_id) VALUES ('" + blocker + "', '" + blocked + "')");
    }

    private static String col(String column, String table, UUID u) throws Exception {
        return one("SELECT " + column + " FROM profile." + table + " WHERE user_id = '" + u + "'");
    }

    // ---- HTTP-Helfer ----

    private HttpResponse<String> get(String path, UUID as, String accept) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", accept);
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> page(String path, UUID as) throws Exception {
        return get(path, as, "text/html");
    }

    private HttpResponse<String> post(String path, UUID as, String... kv) throws Exception {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < kv.length; i += 2) {
            if (body.length() > 0) {
                body.append('&');
            }
            body.append(URLEncoder.encode(kv[i], StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(kv[i + 1], StandardCharsets.UTF_8));
        }
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Origin", ORIGIN).header("Accept", "application/problem+json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String cacheControl(HttpResponse<?> r) {
        return r.headers().firstValue("Cache-Control").orElse("");
    }

    private static String location(HttpResponse<?> r) {
        return r.headers().firstValue("Location").orElse("");
    }

    private void assertNotFound(String path, UUID as) throws Exception {
        HttpResponse<String> r = get(path, as, "application/problem+json");
        assertEquals(404, r.statusCode(), path);
        assertEquals("profile.not_found", JSON.readTree(r.body()).path("code").asText(), path);
        assertEquals(404, page(path, as).statusCode(), path);
    }

    private static void assertApi(int status, String code, org.junit.jupiter.api.function.Executable r) {
        ApiError e = assertThrows(ApiError.class, r);
        assertEquals(status, e.status());
        assertEquals(code, e.code());
    }

    private static void allowArt9() throws Exception {
        String t = one("""
                SELECT c.table_name FROM information_schema.columns c
                WHERE c.table_schema = 'legal' AND c.column_name = 'kind'
                  AND NOT EXISTS (SELECT 1 FROM information_schema.columns u WHERE u.table_schema = 'legal'
                      AND u.table_name = c.table_name AND u.column_name LIKE '%user%')
                  AND c.table_name IN (SELECT table_name FROM information_schema.tables WHERE table_schema = 'legal'
                      AND table_type = 'BASE TABLE')
                ORDER BY c.table_name LIMIT 1""");
        assertNotNull(t);
        exec("DELETE FROM legal." + t + " WHERE kind LIKE 'art9\\_%'");
        for (String k : List.of("art9_orientation", "art9_religion", "art9_health")) {
            exec("INSERT INTO legal." + t + " (kind) VALUES ('" + k + "')");
        }
    }

    // ---- /profile/edit ----

    @Test
    void editPageRendersOnlyOwnData() throws Exception {
        UUID a = seed("Alice Eigen", "Wien", "meine bio", true, birthOf(30), VLAT, VLON);
        UUID b = seed("Bernd Fremd", "Graz", "fremde bio", true, birthOf(40), 47.0, 15.0);
        HttpResponse<String> r = page("/profile/edit", a);
        assertEquals(200, r.statusCode());
        assertTrue(cacheControl(r).contains("no-store"), cacheControl(r));
        String h = r.body();
        assertTrue(h.contains("Alice Eigen"));
        assertTrue(h.contains("meine bio"));
        assertFalse(h.contains("Bernd Fremd"));
        assertFalse(h.contains("fremde bio"));
        assertFalse(h.contains(b.toString()));
        for (String action : List.of("/profile/edit", "/profile/birth", "/profile/location", "/profile/sensitive",
                "/profile/interests", "/profile/media")) {
            assertTrue(h.contains("action=\"" + action + "\""), "Formular " + action);
        }
        Matcher m = Pattern.compile("<form[^>]*>", Pattern.CASE_INSENSITIVE).matcher(h);
        int forms = 0;
        while (m.find()) {
            String tag = m.group();
            if (tag.contains("action=\"/profile/")) {
                forms++;
                assertTrue(tag.toLowerCase().contains("method=\"post\""), tag);
            }
        }
        assertTrue(forms >= 6, "Formulare: " + forms);
        assertTrue(h.contains("name=\"lat\"") && h.contains("name=\"lon\""));
        assertTrue(h.contains("data-geo"));
        assertTrue(h.contains("name=\"consent\""));
        assertTrue(h.contains("name=\"interest\""));
        assertTrue(h.contains("data-upload=\"photo\"") && h.contains("data-upload=\"audio\"")
                && h.contains("data-upload=\"video\""));
        assertTrue(h.contains("data-budget"));
        assertTrue(h.contains("/static/profile/upload.js") && h.contains("/static/profile/geo.js"));
        assertFalse(h.contains("style=\""));
        assertFalse(h.toLowerCase().contains("onclick"));
        assertTrue(h.contains("href=\"/profile/edit\""), "Nav");
    }

    @Test
    void editPageNeedsLogin() throws Exception {
        assertEquals(401, get("/profile/edit", null, "application/problem+json").statusCode());
    }

    @Test
    void editPageShowsOwnMediaPlayers() throws Exception {
        UUID a = seed("Alice", "Wien", "x", true, birthOf(30), null, null);
        UUID photo = file(a, "photo", "approved");
        UUID audio = file(a, "audio", "pending");
        UUID video = file(a, "video", "approved");
        exec("UPDATE profile.profiles SET main_photo_id = '" + photo + "', audio_id = '" + audio + "', video_id = '"
                + video + "' WHERE user_id = '" + a + "'");
        String h = page("/profile/edit", a).body();
        assertTrue(h.contains("<img") && h.contains("src=\"/media/" + photo + "\""));
        assertTrue(h.contains("<audio controls") && h.contains("src=\"/media/" + audio + "\""));
        assertTrue(h.contains("<video controls") && h.contains("src=\"/media/" + video + "\""));
    }

    // ---- POST-Routen: nur das eigene Profil ----

    @Test
    void postsNeedLogin() throws Exception {
        for (String p : List.of("/profile/edit", "/profile/birth", "/profile/location", "/profile/sensitive",
                "/profile/interests", "/profile/media")) {
            assertEquals(401, post(p, null, "x", "y").statusCode(), p);
        }
    }

    @Test
    void textsPostChangesOnlyOwnProfile() throws Exception {
        UUID a = seed("Alice", "Wien", "alt", true, birthOf(30), null, null);
        UUID b = seed("Bernd", "Graz", "bleibt", true, birthOf(40), null, null);
        HttpResponse<String> r = post("/profile/edit", a,
                "user_id", b.toString(), "userId", b.toString(), "user", b.toString(),
                "displayName", "NeuA", "display_name", "NeuA", "city", "Linz", "bio", "neue bio", "published", "on");
        assertEquals(303, r.statusCode());
        assertEquals("/profile/edit", location(r));
        assertEquals("Linz", col("city", "profiles", a));
        assertEquals("neue bio", col("bio", "profiles", a));
        assertEquals("Bernd", col("display_name", "profiles", b));
        assertEquals("Graz", col("city", "profiles", b));
        assertEquals("bleibt", col("bio", "profiles", b));
    }

    @Test
    void birthPostChangesOnlyOwn() throws Exception {
        UUID a = seed("A", null, null, false, null, null, null);
        UUID b = seed("B", null, null, false, birthOf(40), null, null);
        String before = col("birth_date", "sensitive", b);
        String date = birthOf(25).toString();
        HttpResponse<String> r = post("/profile/birth", a, "user_id", b.toString(), "userId", b.toString(),
                "birth_date", date, "birthDate", date, "birth", date);
        assertEquals(303, r.statusCode());
        assertEquals("/profile/edit", location(r));
        assertEquals(date, col("birth_date", "sensitive", a));
        assertEquals(before, col("birth_date", "sensitive", b));
    }

    @Test
    void birthPostInvalidIs400() throws Exception {
        UUID a = seed("A", null, null, false, null, null, null);
        assertEquals(400, post("/profile/birth", a, "birth_date", "kein-datum", "birthDate", "kein-datum").statusCode());
        String young = LocalDate.now().minusYears(10).toString();
        assertEquals(400, post("/profile/birth", a, "birth_date", young, "birthDate", young).statusCode());
        assertNull(col("birth_date", "sensitive", a));
    }

    @Test
    void locationPostChangesOnlyOwnAndIsRateLimited() throws Exception {
        UUID a = seed("A", null, null, false, null, null, null);
        UUID b = seed("B", null, null, false, null, 47.0, 15.0);
        HttpResponse<String> r = post("/profile/location", a, "user_id", b.toString(), "userId", b.toString(),
                "lat", "48.5", "lon", "16.5");
        assertEquals(303, r.statusCode());
        assertEquals("/profile/edit", location(r));
        assertEquals("48.5", col("lat", "sensitive", a));
        assertEquals("47.0", col("lat", "sensitive", b));
        assertEquals("15.0", col("lon", "sensitive", b));
        assertEquals(429, post("/profile/location", a, "lat", "49.0", "lon", "17.0").statusCode());
        assertEquals("48.5", col("lat", "sensitive", a));
    }

    @Test
    void locationPostInvalidNumbersAre400() throws Exception {
        UUID a = seed("A", null, null, false, null, null, null);
        assertEquals(400, post("/profile/location", a, "lat", "abc", "lon", "16").statusCode());
        assertEquals(400, post("/profile/location", a, "lat", "91", "lon", "16").statusCode());
        assertEquals(400, post("/profile/location", a, "lat", "48", "lon", "181").statusCode());
        assertEquals(400, post("/profile/location", a, "lat", "48").statusCode());
        assertNull(col("lat", "sensitive", a));
    }

    @Test
    void sensitivePostChangesOnlyOwnAndValidates() throws Exception {
        allowArt9();
        UUID a = seed("A", null, null, false, null, null, null);
        UUID b = seed("B", null, null, false, null, null, null);
        HttpResponse<String> r = post("/profile/sensitive", a, "user_id", b.toString(), "userId", b.toString(),
                "field", "orientation", "value", "geheim-a", "consent", "on");
        assertEquals(303, r.statusCode());
        assertEquals("/profile/edit", location(r));
        assertEquals("true", col("orientation IS NOT NULL", "sensitive", a));
        assertEquals("false", col("orientation IS NOT NULL", "sensitive", b));
        assertEquals(400, post("/profile/sensitive", a, "field", "lat", "value", "1", "consent", "on").statusCode());
        assertEquals(400, post("/profile/sensitive", a, "field", "nonsense", "value", "1", "consent", "on").statusCode());
        HttpResponse<String> noConsent = post("/profile/sensitive", a, "field", "religion", "value", "x");
        // Vertrag: consent = false leert das Feld und speichert nichts (kein Fehler)
        assertEquals(303, noConsent.statusCode());
        assertEquals("false", col("religion IS NOT NULL", "sensitive", a));
    }

    @Test
    void interestsPostChangesOnlyOwn() throws Exception {
        UUID a = seed("A", null, null, false, null, null, null);
        UUID b = seed("B", null, null, false, null, null, null);
        exec("INSERT INTO profile.user_interests (user_id, interest_id) SELECT '" + b
                + "', id FROM profile.interests WHERE slug = 'dogs'");
        HttpResponse<String> r = post("/profile/interests", a, "user_id", b.toString(), "userId", b.toString(),
                "interest", "music", "interest", "hiking");
        assertEquals(303, r.statusCode());
        assertEquals("/profile/edit", location(r));
        assertEquals("2", one("SELECT count(*) FROM profile.user_interests WHERE user_id = '" + a + "'"));
        assertEquals("1", one("SELECT count(*) FROM profile.user_interests WHERE user_id = '" + b + "'"));
        assertEquals("dogs", one("SELECT i.slug FROM profile.user_interests ui JOIN profile.interests i "
                + "ON i.id = ui.interest_id WHERE ui.user_id = '" + b + "'"));
        assertEquals(400, post("/profile/interests", a, "interest", "gibt_es_nicht").statusCode());
        assertEquals("2", one("SELECT count(*) FROM profile.user_interests WHERE user_id = '" + a + "'"));
    }

    @Test
    void mediaPostChangesOnlyOwnProfile() throws Exception {
        UUID a = seed("A", null, null, false, null, null, null);
        UUID b = seed("B", null, null, false, null, null, null);
        UUID fa = file(a, "photo", "approved");
        UUID fb = file(b, "photo", "approved");
        exec("UPDATE profile.profiles SET main_photo_id = '" + fb + "' WHERE user_id = '" + b + "'");
        HttpResponse<String> r = post("/profile/media", a, "user_id", b.toString(), "userId", b.toString(),
                "kind", "photo", "file_id", fa.toString());
        assertEquals(303, r.statusCode());
        assertEquals("/profile/edit", location(r));
        assertEquals(fa.toString(), col("main_photo_id", "profiles", a));
        assertEquals(fb.toString(), col("main_photo_id", "profiles", b));
        // fremde Datei als eigenes Foto: nicht erlaubt
        assertEquals(400, post("/profile/media", a, "kind", "photo", "file_id", fb.toString()).statusCode());
        assertEquals(fa.toString(), col("main_photo_id", "profiles", a));
        // leer = entfernen, nur das eigene
        assertEquals(303, post("/profile/media", a, "kind", "photo", "file_id", "", "user_id", b.toString()).statusCode());
        assertNull(col("main_photo_id", "profiles", a));
        assertEquals(fb.toString(), col("main_photo_id", "profiles", b));
        assertEquals(400, post("/profile/media", a, "kind", "gif", "file_id", fa.toString()).statusCode());
    }

    @Test
    void mainPhotoWithAudioFileIs400() throws Exception {
        UUID a = seed("A", null, null, false, null, null, null);
        UUID audio = file(a, "audio", "approved");
        UUID photo = file(a, "photo", "approved");
        assertApi(400, "profile.photo_invalid", () -> profiles.setMainPhoto(a, audio));
        HttpResponse<String> r = post("/profile/media", a, "kind", "photo", "file_id", audio.toString());
        assertEquals(400, r.statusCode());
        assertEquals("profile.photo_invalid", JSON.readTree(r.body()).path("code").asText());
        assertNull(col("main_photo_id", "profiles", a));
        profiles.setMainPhoto(a, photo);
        assertEquals(photo.toString(), col("main_photo_id", "profiles", a));
    }

    @Test
    void audioAndVideoNeedMatchingKind() throws Exception {
        UUID a = seed("A", null, null, false, null, null, null);
        UUID photo = file(a, "photo", "approved");
        UUID audio = file(a, "audio", "approved");
        UUID video = file(a, "video", "approved");
        HttpResponse<String> r = post("/profile/media", a, "kind", "audio", "file_id", photo.toString());
        assertEquals(400, r.statusCode());
        assertEquals("profile.media_invalid", JSON.readTree(r.body()).path("code").asText());
        assertEquals(400, post("/profile/media", a, "kind", "video", "file_id", audio.toString()).statusCode());
        assertNull(col("audio_id", "profiles", a));
        assertEquals(303, post("/profile/media", a, "kind", "audio", "file_id", audio.toString()).statusCode());
        assertEquals(303, post("/profile/media", a, "kind", "video", "file_id", video.toString()).statusCode());
        assertEquals(audio.toString(), col("audio_id", "profiles", a));
        assertEquals(video.toString(), col("video_id", "profiles", a));
        assertEquals(303, post("/profile/media", a, "kind", "audio", "file_id", "").statusCode());
        assertNull(col("audio_id", "profiles", a));
        assertEquals(video.toString(), col("video_id", "profiles", a));
    }

    // ---- /u/{id}: Sichtbarkeit ----

    @Test
    void publishedProfileIsShown() throws Exception {
        UUID viewer = seed("Betrachter", null, null, true, birthOf(30), VLAT, VLON);
        UUID o = seed("Olga Sicht", "Salzburg", "Hallo Welt Bio", true, birthOf(34), OLAT, OLON);
        exec("INSERT INTO profile.user_interests (user_id, interest_id) SELECT '" + o
                + "', id FROM profile.interests WHERE slug = 'music'");
        HttpResponse<String> r = page("/u/" + o, viewer);
        assertEquals(200, r.statusCode());
        String h = r.body();
        assertTrue(h.contains("Olga Sicht"));
        assertTrue(h.contains("Salzburg"));
        assertTrue(h.contains("Hallo Welt Bio"));
        assertTrue(h.contains("34"), "Alter");
        assertTrue(h.contains("Musik"), "Interesse über Text-Key");
        assertFalse(h.contains("profile.interest.music"));
    }

    @Test
    void ownPublishedProfileIsShownOwnUnpublishedIs404() throws Exception {
        UUID a = seed("Selbst", "Wien", "bio", true, birthOf(30), null, null);
        assertEquals(200, page("/u/" + a, a).statusCode());
        UUID b = seed("Unveroeffentlicht", "Wien", "bio", false, birthOf(30), null, null);
        assertNotFound("/u/" + b, b);
    }

    @Test
    void invisibleProfilesAre404WithSameCode() throws Exception {
        UUID viewer = seed("V", null, null, true, birthOf(30), null, null);
        UUID unpublished = seed("U1", null, null, false, birthOf(30), null, null);
        UUID minor = seed("Minor", null, null, true, LocalDate.now().minusYears(16), null, null);
        UUID noBirth = seed("NoBirth", null, null, true, null, null, null);
        UUID banned = seed("Banned", null, null, true, birthOf(30), null, null);
        exec("UPDATE auth.users SET banned_until = now() + interval '7 days' WHERE id = '" + banned + "'");
        UUID deleted = seed("Deleted", null, null, true, birthOf(30), null, null);
        exec("UPDATE auth.users SET deleted_at = now() WHERE id = '" + deleted + "'");
        for (UUID id : List.of(unpublished, minor, noBirth, banned, deleted, UUID.randomUUID())) {
            assertNotFound("/u/" + id, viewer);
        }
        assertNotFound("/u/nicht-eine-uuid", viewer);
        // unveröffentlicht und unbekannt sind nicht unterscheidbar
        assertEquals(JSON.readTree(get("/u/" + unpublished, viewer, "application/problem+json").body()).path("title"),
                JSON.readTree(get("/u/" + UUID.randomUUID(), viewer, "application/problem+json").body()).path("title"));
    }

    @Test
    void profilePageNeedsLogin() throws Exception {
        UUID o = seed("O", null, null, true, birthOf(30), null, null);
        assertEquals(401, get("/u/" + o, null, "application/problem+json").statusCode());
    }

    @Test
    void blockedInEitherDirectionIs404() throws Exception {
        UUID a = seed("A", null, null, true, birthOf(30), null, null);
        UUID b = seed("B", null, null, true, birthOf(30), null, null);
        UUID c = seed("C", null, null, true, birthOf(30), null, null);
        assertEquals(200, page("/u/" + b, a).statusCode());
        block(a, b);
        assertNotFound("/u/" + b, a);
        assertNotFound("/u/" + a, b);
        assertEquals(200, page("/u/" + c, a).statusCode());
        assertEquals(200, page("/u/" + c, b).statusCode());
        assertEquals(200, page("/u/" + a, c).statusCode());
    }

    // ---- /u/{id}: Inhalt ----

    @Test
    void xssIsEscapedEverywhere() throws Exception {
        String xss = "<script>alert(1)</script>";
        UUID viewer = seed("V", null, null, true, birthOf(30), null, null);
        UUID o = seed(xss, xss, xss, true, birthOf(30), null, null);
        String h = page("/u/" + o, viewer).body();
        assertFalse(h.contains("<script>alert(1)"), "unmaskiert");
        assertTrue(h.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
        String e = page("/profile/edit", o).body();
        assertFalse(e.contains("<script>alert(1)"));
        assertTrue(e.contains("&lt;script&gt;"));
        for (String col : List.of("display_name", "city", "bio")) {
            UUID p = seed("n", "c", "b", true, birthOf(30), null, null);
            exec("UPDATE profile.profiles SET " + col + " = " + q("x" + xss + "y") + " WHERE user_id = '" + p + "'");
            String ph = page("/u/" + p, viewer).body();
            assertFalse(ph.contains("<script>alert(1)"), col);
            assertTrue(ph.contains("x&lt;script&gt;alert(1)&lt;/script&gt;y"), col);
        }
    }

    @Test
    void noCoordinatesNoBirthDateOnPublicPage() throws Exception {
        UUID viewer = seed("V", "Wien", "b", true, birthOf(30), VLAT, VLON);
        LocalDate birth = birthOf(34);
        UUID o = seed("Olga", "Salzburg", "b", true, birth, OLAT, OLON);
        String h = page("/u/" + o, viewer).body();
        for (String s : List.of("48.123456", "16.654321", "48.123", "16.654", "48.12", "16.65", "123456", "654321",
                "48.125", "16.6")) {
            assertFalse(h.contains(s), "Koordinate " + s);
        }
        assertFalse(h.contains(birth.toString()), "ISO-Geburtsdatum");
        assertFalse(h.contains(String.format("%02d.%02d.%d", birth.getDayOfMonth(), birth.getMonthValue(),
                birth.getYear())));
        assertFalse(h.contains("lat=") || h.contains("lon="));
    }

    @Test
    void distanceIsShownAsRoundedStep() throws Exception {
        UUID viewer = seed("V", null, null, true, birthOf(30), VLAT, VLON);
        UUID o = seed("Olga", null, null, true, birthOf(34), OLAT, OLON);
        String h = page("/u/" + o, viewer).body();
        Matcher m = Pattern.compile("ca\\.\\s*(\\d+)\\s*km").matcher(h);
        assertTrue(m.find(), "ca. N km fehlt");
        int shown = Integer.parseInt(m.group(1));
        assertTrue(shown >= 5 && shown % 5 == 0, "Stufe: " + shown);
        int expected;
        try (Connection c = module("profile");
             PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', ?, false)")) {
            p.setString(1, viewer.toString());
            p.execute();
            try (PreparedStatement d = c.prepareStatement("SELECT profile.distance_between(?::uuid, ?::uuid)")) {
                d.setObject(1, viewer);
                d.setObject(2, o);
                try (ResultSet rs = d.executeQuery()) {
                    rs.next();
                    expected = rs.getInt(1);
                    assertFalse(rs.wasNull());
                }
            }
        }
        assertEquals(expected, shown);
        assertTrue(shown >= 35 && shown <= 65, "grob rund 50 km: " + shown);
    }

    @Test
    void noDistanceWithoutLocation() throws Exception {
        UUID noLoc = seed("V", null, null, true, birthOf(30), null, null);
        UUID withLoc = seed("Olga", null, null, true, birthOf(34), OLAT, OLON);
        UUID otherNoLoc = seed("Otto", null, null, true, birthOf(34), null, null);
        UUID viewer = seed("V2", null, null, true, birthOf(30), VLAT, VLON);
        assertEquals(200, page("/u/" + withLoc, noLoc).statusCode());
        assertFalse(page("/u/" + withLoc, noLoc).body().contains(" km"));
        assertEquals(200, page("/u/" + otherNoLoc, viewer).statusCode());
        assertFalse(page("/u/" + otherNoLoc, viewer).body().contains(" km"));
    }

    @Test
    void sensitiveValuesNeverOnPublicPage() throws Exception {
        allowArt9();
        UUID viewer = seed("V", null, null, true, birthOf(30), null, null);
        UUID o = seed("Olga", null, null, true, birthOf(34), null, null);
        profiles.saveSensitive(o, "orientation", "GEHEIMORIENT", true);
        profiles.saveSensitive(o, "religion", "GEHEIMRELIGION", true);
        profiles.saveSensitive(o, "health", "GEHEIMGESUND", true);
        HttpResponse<String> r = page("/u/" + o, viewer);
        assertEquals(200, r.statusCode());
        for (String s : List.of("GEHEIMORIENT", "GEHEIMRELIGION", "GEHEIMGESUND")) {
            assertFalse(r.body().contains(s), s);
        }
        assertFalse(page("/profile/edit", viewer).body().contains("GEHEIM"));
    }

    @Test
    void mediaShownOnlyWhenApproved() throws Exception {
        UUID viewer = seed("V", null, null, true, birthOf(30), null, null);
        UUID o = seed("Olga", null, null, true, birthOf(34), null, null);
        UUID photo = file(o, "photo", "pending");
        UUID audio = file(o, "audio", "approved");
        UUID video = file(o, "video", "rejected");
        exec("UPDATE profile.profiles SET main_photo_id = '" + photo + "', audio_id = '" + audio + "', video_id = '"
                + video + "' WHERE user_id = '" + o + "'");
        String h = page("/u/" + o, viewer).body();
        assertFalse(h.contains(photo.toString()), "pending Foto");
        assertFalse(h.contains(video.toString()), "rejected Video");
        assertTrue(h.contains("src=\"/media/" + audio + "\""));
        assertTrue(h.contains("<audio controls"));
        exec("UPDATE media.files SET status = 'approved' WHERE id = '" + photo + "'");
        String h2 = page("/u/" + o, viewer).body();
        assertTrue(h2.contains("<img") && h2.contains("src=\"/media/" + photo + "\""));
        assertFalse(h2.contains(video.toString()));
    }

    @Test
    void reportAndBlockFormsOnForeignProfileOnly() throws Exception {
        UUID viewer = seed("V", null, null, true, birthOf(30), null, null);
        UUID o = seed("Olga", null, null, true, birthOf(34), null, null);
        String h = page("/u/" + o, viewer).body();
        assertTrue(h.contains("action=\"/security/block/" + o + "\""));
        assertTrue(h.contains("action=\"/security/report\""));
        assertTrue(h.contains("name=\"module\"") && h.contains("value=\"profile\""));
        assertTrue(h.contains("name=\"subject_id\"") && h.contains("value=\"" + o + "\""));
        assertTrue(h.contains("name=\"category\"") && h.contains("spam"));
        assertTrue(h.contains("name=\"note\""));
        Matcher m = Pattern.compile("<form[^>]*action=\"/security/[^>]*>", Pattern.CASE_INSENSITIVE).matcher(h);
        int n = 0;
        while (m.find()) {
            n++;
            assertTrue(m.group().toLowerCase().contains("method=\"post\""), m.group());
        }
        assertEquals(2, n);
        assertFalse(page("/u/" + viewer, viewer).body().contains("/security/"));
    }
}
