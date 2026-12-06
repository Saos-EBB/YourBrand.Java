package yb.mod.discover;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.module.Module;

import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec-Tests PR B (Vertrag discover-contract-B): Deck, Grid, Präferenzen, Hinweise, Escaping, no-store, deck.js.
 *
 * <p>Annahmen: Stub-Daten wie in DiscoverSpecTest (profile.cards, profile.near, profile.interests,
 * connections.links, auth.users). Interessen-Ids sind 1-basiert in der Reihenfolge von {@code Interests.SLUGS}
 * (1 = music, 2 = movies, 17 = cooking, 32 = dogs). Texte werden aus {@code texts/discover/{de,en}.properties}
 * gelesen, eine der beiden Sprachen genügt; fehlt der Key, gilt der Key selbst als Erwartung. "Kein Standort" heißt:
 * Karte ohne {@code profile.near}-Zeilen des Viewers. Der leere Zustand entsteht durch einen geskippten Kandidaten
 * (der Viewer hat dann near-Zeilen, aber keinen Kandidaten).
 */
class DiscoverPagesSpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    Kernel kernel;
    HttpClient http;
    DiscoverModule discover;

    @BeforeEach
    void reset() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        discover = new DiscoverModule();
        kernel = TestKernel.startFastJobs(tenant("dev", List.of("auth", "security", "profile", "connections", "discover")),
                secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), new StubSecurity(), new StubProfile(), new StubConnections(), discover));
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
            kernel = null;
        }
        http.close();
    }

    // ---- Stub-Daten ----

    private UUID user(String name, int age, UUID photo, short... interests) throws Exception {
        UUID id = UUID.randomUUID();
        update("INSERT INTO auth.users (id, handle, role) VALUES (?, ?, 'user')", id, "u_" + id.toString().substring(0, 8));
        update("INSERT INTO profile.cards (user_id, display_name, city, age, main_photo_id) VALUES (?, ?, 'Wien', ?, ?)",
                id, name, age, photo);
        for (short i : interests) {
            update("INSERT INTO profile.interests (user_id, interest_id) VALUES (?, ?)", id, i);
        }
        return id;
    }

    private void near(UUID viewer, UUID other, int km) throws Exception {
        update("INSERT INTO profile.near (viewer_id, user_id, distance_km) VALUES (?, ?, ?)", viewer, other, km);
    }

    private UUID viewer(short... interests) throws Exception {
        return user("Viewer", 30, null, interests);
    }

    private UUID cand(UUID viewer, String name, int age, int km, short... interests) throws Exception {
        UUID id = user(name, age, null, interests);
        near(viewer, id, km);
        return id;
    }

    private void prefs(UUID u, int radius, int ageMin, int ageMax) throws Exception {
        update("INSERT INTO discover.preferences (user_id, radius_km, age_min, age_max) VALUES (?, ?, ?, ?)",
                u, radius, ageMin, ageMax);
    }

    private void update(String sql, Object... args) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                p.setObject(i + 1, args[i]);
            }
            p.executeUpdate();
        }
    }

    private int count(String sql, Object... args) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                p.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return Math.toIntExact(rs.getLong(1));
            }
        }
    }

    // ---- HTTP ----

    private HttpResponse<String> get(UUID as, String path, boolean fetch, String accept) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", accept).GET();
        if (fetch) {
            b.header("X-Requested-With", "fetch");
        }
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> page(UUID as, String path) throws Exception {
        return get(as, path, false, "text/html");
    }

    private HttpResponse<String> json(UUID as, String path) throws Exception {
        return get(as, path, false, "application/json");
    }

    private HttpResponse<String> postForm(UUID as, String path, String form, boolean fetch, String accept) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", accept)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Origin", ORIGIN)
                .POST(HttpRequest.BodyPublishers.ofString(form));
        if (fetch) {
            b.header("X-Requested-With", "fetch");
        }
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> formLike(UUID as, UUID target) throws Exception {
        return postForm(as, "/discover/like/" + target, "", false, "text/html");
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String location(HttpResponse<String> r) {
        URI u = URI.create(r.headers().firstValue("Location").orElseThrow());
        return u.getRawPath() + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
    }

    private static void assertCode(HttpResponse<String> r, int status, String code) throws Exception {
        assertEquals(status, r.statusCode(), r.body());
        assertEquals(code, JSON.readTree(r.body()).path("code").asText(), r.body());
    }

    private static void assertNoStore(HttpResponse<String> r) {
        String cc = r.headers().firstValue("Cache-Control").orElse("");
        assertTrue(cc.contains("no-store"), "Cache-Control: " + cc);
    }

    /** Erwartete Texte eines Keys in de und en (beide gelten), sonst der Key. */
    private static List<String> texts(String key) throws Exception {
        List<String> out = new ArrayList<>();
        for (String lang : List.of("de", "en")) {
            try (InputStream in = DiscoverPagesSpecTest.class.getResourceAsStream("/texts/discover/" + lang + ".properties")) {
                if (in == null) {
                    continue;
                }
                Properties p = new Properties();
                p.load(new java.io.InputStreamReader(in, StandardCharsets.UTF_8));
                String v = p.getProperty(key);
                if (v != null) {
                    out.add(v);
                }
            }
        }
        if (out.isEmpty()) {
            out.add(key);
        }
        return out;
    }

    private static boolean containsAny(String body, List<String> options) {
        return options.stream().anyMatch(body::contains);
    }

    private static int occurrences(String body, String needle) {
        int n = 0;
        for (int i = body.indexOf(needle); i >= 0; i = body.indexOf(needle, i + needle.length())) {
            n++;
        }
        return n;
    }

    private static List<String> tileIds(String body) {
        Matcher m = Pattern.compile("data-tile=\"([^\"]*)\"").matcher(body);
        List<String> out = new ArrayList<>();
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    // ---- Deck ----

    @Test
    void deckRendersCardWithAllParts() throws Exception {
        UUID v = viewer((short) 1, (short) 2);
        UUID photo = UUID.randomUUID();
        UUID c = user("Anna", 27, photo, (short) 1, (short) 17);
        near(v, c, 12);
        HttpResponse<String> r = page(v, "/discover");
        assertEquals(200, r.statusCode());
        assertNoStore(r);
        String b = r.body();
        assertTrue(b.contains("data-card=\"" + c + "\""), b);
        assertTrue(b.contains("Anna"));
        assertTrue(b.contains("27"));
        assertTrue(b.contains("~12 km"), b);
        assertTrue(b.contains("data-distance"));
        assertTrue(b.contains("src=\"/media/" + photo + "\""), b);
        assertTrue(b.contains("action=\"/discover/like/" + c + "\""), b);
        assertTrue(b.contains("action=\"/discover/skip/" + c + "\""), b);
        assertTrue(b.contains("data-action=\"like\"") && b.contains("data-action=\"skip\""), b);
        assertTrue(b.toLowerCase().contains("method=\"post\""), b);
        assertTrue(b.contains("/static/discover/deck.js"), b);
        assertFalse(b.contains("data-empty"));
        assertFalse(b.contains("data-no-profile"));
        assertFalse(b.contains("data-match"));
    }

    @Test
    void deckHasNoPhotoElementWithoutPhoto() throws Exception {
        UUID v = viewer();
        cand(v, "Anna", 27, 12);
        String b = page(v, "/discover").body();
        assertTrue(b.contains("data-card="));
        assertFalse(b.contains("/media/"), b);
    }

    @Test
    void deckShowsOnlySharedInterestsWithNames() throws Exception {
        UUID v = viewer((short) 1, (short) 2);                     // music, movies
        cand(v, "Anna", 27, 12, (short) 1, (short) 17);            // music, cooking
        String b = page(v, "/discover").body();
        assertTrue(containsAny(b, texts("discover.interest.music")), "gemeinsames Interesse fehlt: " + b);
        assertFalse(containsAny(b, texts("discover.interest.cooking")), "nicht gemeinsames Interesse sichtbar");
        assertFalse(containsAny(b, texts("discover.interest.movies")), "nur eigenes Interesse sichtbar");
    }

    @Test
    void deckShowsFirstCandidateOfNext() throws Exception {
        UUID v = viewer((short) 1);
        cand(v, "Near", 30, 5, (short) 1);
        cand(v, "Far", 30, 40);
        cand(v, "Mid", 30, 20);
        UUID first = discover.discovery().next(v, 1).get(0).userId();
        String b = page(v, "/discover").body();
        assertEquals(1, occurrences(b, "data-card=\""), b);
        assertTrue(b.contains("data-card=\"" + first + "\""), b);
    }

    @Test
    void deckLeaksNoCoordinatesOrBirthdate() throws Exception {
        UUID v = viewer();
        cand(v, "Anna", 27, 12);
        String b = page(v, "/discover").body().toLowerCase();
        for (String bad : List.of("latitude", "longitude", "birth", "geburt", "lat=", "lng", "\"lon\"")) {
            assertFalse(b.contains(bad), bad);
        }
    }

    @Test
    void deckFetchReturnsFragmentOnly() throws Exception {
        UUID v = viewer();
        UUID c = cand(v, "Anna", 27, 12);
        HttpResponse<String> full = page(v, "/discover");
        HttpResponse<String> frag = get(v, "/discover", true, "text/html");
        assertEquals(200, frag.statusCode());
        assertTrue(frag.body().contains("data-card=\"" + c + "\""), frag.body());
        assertTrue(frag.body().contains("data-deck"), frag.body());
        assertFalse(frag.body().toLowerCase().contains("<html"), frag.body());
        assertTrue(full.body().toLowerCase().contains("<html"));
        assertTrue(frag.body().length() < full.body().length());
    }

    @Test
    void formLikeAndSkipRedirectToDeck() throws Exception {
        UUID v = viewer();
        UUID a = cand(v, "Anna", 27, 12);
        UUID b = cand(v, "Berta", 28, 13);
        HttpResponse<String> like = formLike(v, a);
        assertEquals(303, like.statusCode());
        assertEquals("/discover", location(like));
        HttpResponse<String> skip = postForm(v, "/discover/skip/" + b, "", false, "text/html");
        assertEquals(303, skip.statusCode());
        assertEquals("/discover", location(skip));
        assertEquals(1, count("SELECT count(*) FROM connections.links WHERE requested_by = ?", v));
        assertEquals(1, count("SELECT count(*) FROM discover.skips WHERE viewer_id = ? AND target_id = ?", v, b));
    }

    @Test
    void fetchLikeAndSkipReturnJson() throws Exception {
        UUID v = viewer();
        UUID a = cand(v, "Anna", 27, 12);
        UUID b = cand(v, "Berta", 28, 13);
        HttpResponse<String> like = postForm(v, "/discover/like/" + a, "", true, "application/json");
        assertEquals(200, like.statusCode(), like.body());
        assertEquals("pending", JSON.readTree(like.body()).path("result").asText());
        HttpResponse<String> skip = postForm(v, "/discover/skip/" + b, "", true, "application/json");
        assertEquals(200, skip.statusCode(), skip.body());
        assertEquals("skipped", JSON.readTree(skip.body()).path("result").asText());
    }

    @Test
    void fetchLikeReturnsAcceptedOnMutual() throws Exception {
        UUID v = viewer();
        UUID a = cand(v, "Anna", 27, 12);
        near(a, v, 12);
        assertEquals("pending", JSON.readTree(postForm(a, "/discover/like/" + v, "", true, "application/json").body())
                .path("result").asText());
        HttpResponse<String> r = postForm(v, "/discover/like/" + a, "", true, "application/json");
        assertEquals("accepted", JSON.readTree(r.body()).path("result").asText(), r.body());
    }

    @Test
    void matchHintAfterMutualLike() throws Exception {
        UUID v = viewer();
        UUID a = cand(v, "Anna", 27, 12);
        UUID other = cand(v, "Berta", 28, 13);
        near(a, v, 12);
        assertEquals(303, formLike(a, v).statusCode());          // a -> v: pending
        HttpResponse<String> r = formLike(v, a);                  // v -> a: accepted
        assertEquals(303, r.statusCode());
        assertEquals("/discover?match=" + a, location(r));
        HttpResponse<String> deck = page(v, "/discover?match=" + a);
        assertEquals(200, deck.statusCode());
        assertTrue(deck.body().contains("data-match"), deck.body());
        assertTrue(deck.body().contains("data-card=\"" + other + "\""), "Deck zeigt weiter die nächste Karte");
    }

    @Test
    void pendingLikeRedirectsWithoutMatchParam() throws Exception {
        UUID v = viewer();
        UUID a = cand(v, "Anna", 27, 12);
        cand(v, "Berta", 28, 13);
        HttpResponse<String> r = formLike(v, a);
        assertEquals("/discover", location(r));
        assertFalse(page(v, "/discover").body().contains("data-match"));
    }

    @Test
    void forgedMatchParamShowsNothing() throws Exception {
        UUID v = viewer();
        UUID stranger = cand(v, "Anna", 27, 12);
        UUID pending = cand(v, "Berta", 28, 13);
        formLike(v, pending);                                      // nur pending, kein Match
        cand(v, "Clara", 29, 14);
        for (String m : List.of(stranger.toString(), pending.toString(), UUID.randomUUID().toString(),
                "xyz", "'\"><script>", "")) {
            HttpResponse<String> r = page(v, "/discover?match=" + enc(m));
            assertEquals(200, r.statusCode(), m);
            assertFalse(r.body().contains("data-match"), "match=" + m);
        }
    }

    @Test
    void matchParamOfOtherUsersMatchNotShown() throws Exception {
        UUID v = viewer();
        UUID a = cand(v, "Anna", 27, 12);
        UUID x = cand(v, "Xaver", 31, 9);
        near(a, v, 12);
        formLike(a, v);
        formLike(v, a);                                            // v und a: accepted
        assertFalse(page(x, "/discover?match=" + a).body().contains("data-match"));
        assertFalse(page(x, "/discover?match=" + v).body().contains("data-match"));
    }

    @Test
    void emptyStateWithLinkToPreferences() throws Exception {
        UUID v = viewer();
        UUID c = cand(v, "Anna", 27, 12);
        postForm(v, "/discover/skip/" + c, "", false, "text/html");
        HttpResponse<String> r = page(v, "/discover");
        assertEquals(200, r.statusCode());
        assertNoStore(r);
        String b = r.body();
        assertTrue(b.contains("data-empty"), b);
        assertTrue(b.contains("href=\"/discover/preferences\""), b);
        assertTrue(containsAny(b, texts("discover.empty")), b);
        assertFalse(b.contains("data-card="));
        assertFalse(b.contains("data-no-profile"));
    }

    @Test
    void noProfileHintWithoutCard() throws Exception {
        UUID id = UUID.randomUUID();
        update("INSERT INTO auth.users (id, handle, role) VALUES (?, ?, 'user')", id, "u_" + id.toString().substring(0, 8));
        UUID other = viewer();
        near(id, other, 10);
        HttpResponse<String> r = page(id, "/discover");
        assertEquals(200, r.statusCode());
        assertNoStore(r);
        String b = r.body();
        assertTrue(b.contains("data-no-profile"), b);
        assertTrue(b.contains("href=\"/profile/edit\""), b);
        assertTrue(containsAny(b, texts("discover.no_profile_hint")), b);
        assertFalse(b.contains("data-card="));
        assertFalse(b.contains("data-empty"));
    }

    @Test
    void noProfileHintWithCardButNoLocation() throws Exception {
        UUID v = viewer();                                         // Karte, aber keine near-Zeilen
        user("Anna", 27, null);                                    // Kandidat ohne near-Zeilen
        // Vertrag: unterschieden wird nur über die Karte. Ohne Standort ist nearby leer, kein Port verrät den Grund,
        // also zeigt das Deck den leeren Zustand (Hinweis auf die Präferenzen), nie Kandidaten.
        HttpResponse<String> r = page(v, "/discover");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("data-empty"), r.body());
        assertFalse(r.body().contains("data-no-profile"), r.body());
        assertFalse(r.body().contains("data-card="));
    }

    @Test
    void xssInNameIsEscapedOnDeckAndGrid() throws Exception {
        UUID v = viewer();
        cand(v, "<script>alert(1)</script>", 27, 12);
        for (String path : List.of("/discover", "/discover/grid")) {
            String b = page(v, path).body();
            assertFalse(b.contains("<script>alert(1)</script>"), path + ": " + b);
            assertTrue(b.contains("&lt;script&gt;alert(1)&lt;/script&gt;"), path + ": " + b);
        }
    }

    // ---- Grid ----

    @Test
    void gridRendersTilesWithProfileLinks() throws Exception {
        UUID v = viewer();
        UUID a = cand(v, "Anna", 27, 12);
        UUID b = cand(v, "Berta", 35, 30);
        HttpResponse<String> r = page(v, "/discover/grid");
        assertEquals(200, r.statusCode());
        assertNoStore(r);
        assertEquals(Set.of(a.toString(), b.toString()), Set.copyOf(tileIds(r.body())));
        assertTrue(r.body().contains("href=\"/u/" + a + "\""), r.body());
        assertTrue(r.body().contains("href=\"/u/" + b + "\""), r.body());
        assertTrue(r.body().toLowerCase().contains("method=\"get\""), r.body());
        String lower = r.body().toLowerCase();
        for (String bad : List.of("latitude", "longitude", "birth", "geburt")) {
            assertFalse(lower.contains(bad), bad);
        }
    }

    @Test
    void gridFiltersByAge() throws Exception {
        UUID v = viewer();
        cand(v, "Young", 20, 10);
        UUID mid = cand(v, "Mid", 30, 10);
        cand(v, "Old", 40, 10);
        HttpResponse<String> r = page(v, "/discover/grid?age_min=25&age_max=35");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(List.of(mid.toString()), tileIds(r.body()));
        assertEquals(3, tileIds(page(v, "/discover/grid?age_min=20&age_max=40").body()).size());
    }

    @Test
    void gridFiltersByRadius() throws Exception {
        UUID v = viewer();
        prefs(v, 500, 18, 99);
        UUID close = cand(v, "Close", 30, 10);
        cand(v, "Far", 30, 100);
        assertEquals(2, tileIds(page(v, "/discover/grid").body()).size());
        assertEquals(List.of(close.toString()), tileIds(page(v, "/discover/grid?radius=50").body()));
    }

    @Test
    void gridFiltersByInterest() throws Exception {
        UUID v = viewer();                                          // Viewer ohne Interessen: Filter, nicht "gemeinsam"
        UUID music = cand(v, "Music", 30, 10, (short) 1);
        cand(v, "Dogs", 30, 10, (short) 32);
        cand(v, "None", 30, 10);
        assertEquals(List.of(music.toString()), tileIds(page(v, "/discover/grid?interest=music").body()));
        assertEquals(1, tileIds(page(v, "/discover/grid?interest=dogs").body()).size());
    }

    @Test
    void gridCapsAtSixtyTiles() throws Exception {
        UUID v = viewer();
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "WITH n AS (SELECT gen_random_uuid() AS id, g FROM generate_series(1, 70) g), "
                        + "u AS (INSERT INTO auth.users (id, handle, role) SELECT id, 'bulk_' || g, 'user' FROM n RETURNING id), "
                        + "k AS (INSERT INTO profile.cards (user_id, display_name, city, age) SELECT id, 'Bulk', 'Wien', 30 FROM n RETURNING 1) "
                        + "INSERT INTO profile.near (viewer_id, user_id, distance_km) SELECT ?, id, 10 FROM n")) {
            p.setObject(1, v);
            p.executeUpdate();
        }
        HttpResponse<String> r = page(v, "/discover/grid");
        assertEquals(200, r.statusCode());
        assertEquals(60, tileIds(r.body()).size());
    }

    @Test
    void gridExcludesSkipped() throws Exception {
        UUID v = viewer();
        UUID a = cand(v, "Anna", 27, 12);
        UUID b = cand(v, "Berta", 28, 13);
        postForm(v, "/discover/skip/" + b, "", false, "text/html");
        assertEquals(List.of(a.toString()), tileIds(page(v, "/discover/grid").body()));
    }

    @Test
    void gridInvalidFiltersAre400() throws Exception {
        UUID v = viewer();
        cand(v, "Anna", 27, 12);
        for (String q : List.of("age_min=17", "age_max=100", "age_min=abc", "age_min=40&age_max=30", "radius=4",
                "radius=501", "radius=abc", "interest=nope", "interest=music&interest=zzz", "interest=%27%3B--")) {
            assertCode(json(v, "/discover/grid?" + q), 400, "discover.invalid");
        }
    }

    // ---- Präferenzen ----

    @Test
    void preferencesPageShowsStoredValues() throws Exception {
        UUID v = viewer();
        prefs(v, 77, 23, 44);
        HttpResponse<String> r = page(v, "/discover/preferences");
        assertEquals(200, r.statusCode());
        assertNoStore(r);
        for (String s : List.of("77", "23", "44")) {
            assertTrue(r.body().contains(s), s);
        }
        assertTrue(r.body().toLowerCase().contains("method=\"post\""), r.body());
        assertTrue(r.body().contains("radius_km") && r.body().contains("age_min") && r.body().contains("age_max"));
    }

    @Test
    void preferencesPostSavesAndRedirects() throws Exception {
        UUID v = viewer();
        HttpResponse<String> r = postForm(v, "/discover/preferences",
                "radius_km=77&age_min=23&age_max=44&wants=woman&wants=non_binary", false, "text/html");
        assertEquals(303, r.statusCode(), r.body());
        assertEquals("/discover/preferences", location(r));
        assertEquals(1, count("SELECT count(*) FROM discover.preferences WHERE user_id = ? AND radius_km = 77 "
                + "AND age_min = 23 AND age_max = 44 AND wants = ARRAY['woman','non_binary']::text[]", v));
        assertEquals(303, postForm(v, "/discover/preferences", "radius_km=10&age_min=18&age_max=30", false, "text/html")
                .statusCode());
        assertEquals(1, count("SELECT count(*) FROM discover.preferences WHERE user_id = ?", v));
        assertEquals(1, count("SELECT count(*) FROM discover.preferences WHERE user_id = ? AND radius_km = 10 AND age_max = 30", v));
    }

    @Test
    void preferencesInvalidIs400AndNothingStored() throws Exception {
        UUID v = viewer();
        for (String form : List.of("radius_km=4&age_min=18&age_max=99", "radius_km=501&age_min=18&age_max=99",
                "radius_km=50&age_min=17&age_max=99", "radius_km=50&age_min=40&age_max=30",
                "radius_km=50&age_min=18&age_max=121", "radius_km=abc&age_min=18&age_max=99",
                "radius_km=50&age_min=18&age_max=99&wants=BAD!", "radius_km=50&age_min=18&age_max=99&wants=a&wants=a",
                "radius_km=50&age_min=18&age_max=99&" + "wants=a&".repeat(11) + "wants=b")) {
            assertCode(postForm(v, "/discover/preferences", form, false, "application/json"), 400, "discover.invalid");
        }
        assertEquals(400, postForm(v, "/discover/preferences", "radius_km=4&age_min=18&age_max=99", false, "text/html")
                .statusCode());
        assertEquals(0, count("SELECT count(*) FROM discover.preferences"));
    }

    @Test
    void foreignPreferencesCannotBeChanged() throws Exception {
        UUID v = viewer();
        UUID other = viewer();
        prefs(other, 200, 20, 50);
        HttpResponse<String> r = postForm(v, "/discover/preferences",
                "user_id=" + other + "&radius_km=77&age_min=23&age_max=44", false, "text/html");
        assertEquals(303, r.statusCode(), r.body());
        assertEquals(1, count("SELECT count(*) FROM discover.preferences WHERE user_id = ? AND radius_km = 200 "
                + "AND age_min = 20 AND age_max = 50", other));
        assertEquals(1, count("SELECT count(*) FROM discover.preferences WHERE user_id = ? AND radius_km = 77", v));
        assertEquals(2, count("SELECT count(*) FROM discover.preferences"));
    }

    @Test
    void preferencesPageShowsOnlyOwnValues() throws Exception {
        UUID v = viewer();
        UUID other = viewer();
        prefs(other, 313, 61, 97);
        String b = page(v, "/discover/preferences").body();
        assertFalse(b.contains("313") || b.contains("61\"") || b.contains("97\""), b);
    }

    // ---- Zugriff, Header, Nav, JS ----

    @Test
    void allPagesRequireLogin() throws Exception {
        for (String path : List.of("/discover", "/discover/grid", "/discover/preferences")) {
            assertEquals(401, json(null, path).statusCode(), path);
        }
        HttpResponse<String> r = postForm(null, "/discover/preferences", "radius_km=50&age_min=18&age_max=99", false,
                "application/json");
        assertEquals(401, r.statusCode());
    }

    @Test
    void preferencesPostWithoutOriginIsRejected() throws Exception {
        UUID v = viewer();
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + "/discover/preferences"))
                        .header("Accept", "application/json")
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .header("X-Test-User", v.toString())
                        .POST(HttpRequest.BodyPublishers.ofString("radius_km=50&age_min=18&age_max=99")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(403, r.statusCode());
        assertEquals(0, count("SELECT count(*) FROM discover.preferences"));
    }

    @Test
    void allPagesAreNoStore() throws Exception {
        UUID v = viewer();
        cand(v, "Anna", 27, 12);
        for (String path : List.of("/discover", "/discover/grid", "/discover/preferences", "/discover?match=" + UUID.randomUUID())) {
            assertNoStore(page(v, path));
        }
        assertNoStore(get(v, "/discover", true, "text/html"));
    }

    @Test
    void navEntryOnlyForLoggedIn() throws Exception {
        UUID v = viewer();
        assertTrue(page(v, "/discover/grid").body().contains("href=\"/discover\""));
        assertFalse(page(null, "/").body().contains("href=\"/discover\""));
    }

    @Test
    void deckScriptExistsAndAvoidsInnerHtml() throws Exception {
        Path js = Path.of("src/main/resources/static/discover/deck.js");
        assertTrue(Files.isRegularFile(js), js.toAbsolutePath().toString());
        String src = Files.readString(js);
        assertFalse(src.isBlank());
        assertFalse(src.contains("innerHTML"), "innerHTML in deck.js");
        assertTrue(src.contains("X-Requested-With"));
        assertTrue(src.contains("ArrowLeft") && src.contains("ArrowRight"));
    }

    @Test
    void deckScriptIsServedAsStaticFile() throws Exception {
        UUID v = viewer();
        HttpResponse<String> r = get(v, "/static/discover/deck.js", false, "*/*");
        assertEquals(200, r.statusCode());
        assertFalse(r.body().contains("innerHTML"));
    }

    @Test
    void pagesCarryNoInlineScriptOrStyle() throws Exception {
        UUID v = viewer();
        cand(v, "Anna", 27, 12);
        for (String path : List.of("/discover", "/discover/grid", "/discover/preferences")) {
            String b = page(v, path).body().toLowerCase();
            assertFalse(b.contains(" style=") || b.contains("onclick=") || b.contains("onsubmit="), path);
            Matcher m = Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>").matcher(b);
            assertFalse(m.find(), path + " Inline-Script");
        }
    }
}
