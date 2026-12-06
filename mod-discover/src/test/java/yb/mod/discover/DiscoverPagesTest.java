package yb.mod.discover;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.Module;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Seiten von discover: Deck, Match-Hinweis, leer, ohne Profil, Grid, Präferenzen, XSS, no-store, deck.js. */
class DiscoverPagesTest extends PostgresTest {

    Kernel kernel;
    HttpClient http;
    UUID alice;
    UUID bob;
    UUID carol;

    @BeforeEach
    void setUp() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        TenantConfig t = tenant("dev", List.of("auth", "security", "profile", "connections", "discover"));
        kernel = TestKernel.start(t, secrets(), crypto(), null, List.<Module>of(new StubAuth(), new StubSecurity(),
                new StubProfile(), new StubConnections(), new DiscoverModule()));
        alice = card("alice", 30);
        bob = card("bob", 25);
        carol = card("carol", 40);
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
    }

    private UUID card(String name, int age) throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO auth.users (id, handle, role) VALUES (?, ?, 'user')", id, name + id.toString().substring(0, 4));
        exec("INSERT INTO profile.cards (user_id, display_name, age) VALUES (?, ?, ?)", id, name, age);
        return id;
    }

    private void near(UUID viewer, UUID target, int km) throws Exception {
        exec("INSERT INTO profile.near (viewer_id, user_id, distance_km) VALUES (?, ?, ?)", viewer, target, km);
    }

    private void exec(String sql, Object... args) throws Exception {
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
                return rs.getInt(1);
            }
        }
    }

    private HttpResponse<String> get(UUID as, String path, boolean fetch) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", "text/html").GET();
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        if (fetch) {
            b.header("X-Requested-With", "fetch");
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(UUID as, String path, String form, boolean fetch) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Origin", ORIGIN).header("Accept", "text/html")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8));
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        if (fetch) {
            b.header("X-Requested-With", "fetch").header("Accept", "application/json");
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    // ---- Deck ----

    @Test
    void deckShowsCardWithoutCoordinates() throws Exception {
        near(alice, bob, 10);
        exec("INSERT INTO profile.interests (user_id, interest_id) VALUES (?, 1), (?, 1)", alice, bob);
        HttpResponse<String> r = get(alice, "/discover", false);
        assertEquals(200, r.statusCode());
        assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(""));
        String body = r.body();
        assertTrue(body.contains("data-card=\"" + bob + "\""), body);
        assertTrue(body.contains(">bob<"), body);
        assertTrue(body.contains("~10 km"), body);
        assertTrue(body.contains("data-interest=\"music\""), body);
        assertTrue(body.contains("action=\"/discover/like/" + bob + "\""), body);
        assertTrue(body.contains("action=\"/discover/skip/" + bob + "\""), body);
        assertFalse(body.contains("lat"), "keine Koordinaten");
        assertFalse(body.contains("birth"), "kein Geburtsdatum");
    }

    @Test
    void fetchGetsOnlyFragment() throws Exception {
        near(alice, bob, 10);
        String body = get(alice, "/discover", true).body();
        assertTrue(body.contains("data-deck"));
        assertFalse(body.contains("<html"), body);
    }

    @Test
    void likeAndSkipWithAndWithoutJs() throws Exception {
        near(alice, bob, 10);
        near(alice, carol, 20);
        HttpResponse<String> skip = post(alice, "/discover/skip/" + bob, "", false);
        assertEquals(303, skip.statusCode());
        assertEquals("/discover", skip.headers().firstValue("Location").orElse(""));
        HttpResponse<String> like = post(alice, "/discover/like/" + carol, "", true);
        assertEquals(200, like.statusCode());
        assertTrue(like.body().contains("\"pending\""), like.body());
        assertEquals(1, count("SELECT count(*) FROM discover.skips WHERE viewer_id = ?", alice));
        assertTrue(get(alice, "/discover", false).body().contains("data-empty"));
    }

    @Test
    void matchHintOnlyForRealMatch() throws Exception {
        near(alice, bob, 10);
        near(alice, carol, 20);
        near(bob, alice, 10);
        assertEquals(200, post(bob, "/discover/like/" + alice, "", true).statusCode());
        HttpResponse<String> like = post(alice, "/discover/like/" + bob, "", false);
        assertEquals(303, like.statusCode());
        assertEquals("/discover?match=" + bob, like.headers().firstValue("Location").orElse(""));
        String page = get(alice, "/discover?match=" + bob, false).body();
        assertTrue(page.contains("data-match=\"" + bob + "\""), page);
        assertTrue(page.contains("Match!"), page);
        // Gefälscht: carol hat nicht gematcht (auch nicht offen angefragt).
        assertFalse(get(alice, "/discover?match=" + carol, false).body().contains("data-match"));
        // Offene Anfrage zählt nicht.
        post(alice, "/discover/like/" + carol, "", true);
        assertFalse(get(alice, "/discover?match=" + carol, false).body().contains("data-match"));
        assertFalse(get(alice, "/discover?match=kaputt", false).body().contains("data-match"));
    }

    @Test
    void emptyState() throws Exception {
        String body = get(alice, "/discover", false).body();
        assertTrue(body.contains("data-empty"), body);
        assertTrue(body.contains("href=\"/discover/preferences\""), body);
    }

    @Test
    void noProfileHint() throws Exception {
        UUID ghost = UUID.randomUUID();
        exec("INSERT INTO auth.users (id, handle, role) VALUES (?, 'ghost', 'user')", ghost);
        HttpResponse<String> r = get(ghost, "/discover", false);
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("data-no-profile"), r.body());
        assertTrue(r.body().contains("href=\"/profile/edit\""), r.body());
        assertTrue(get(ghost, "/discover/grid", false).body().contains("data-no-profile"));
    }

    @Test
    void anonymousIsRejected() throws Exception {
        assertEquals(401, get(null, "/discover", false).statusCode());
        assertEquals(401, get(null, "/discover/grid", false).statusCode());
        assertEquals(401, get(null, "/discover/preferences", false).statusCode());
    }

    @Test
    void xssInNameIsEscaped() throws Exception {
        UUID evil = card("<script>alert(1)</script>", 30);
        near(alice, evil, 10);
        String deck = get(alice, "/discover", false).body();
        assertFalse(deck.contains("<script>alert(1)"), deck);
        assertTrue(deck.contains("&lt;script&gt;"), deck);
        String grid = get(alice, "/discover/grid", false).body();
        assertFalse(grid.contains("<script>alert(1)"), grid);
    }

    // ---- Grid ----

    @Test
    void gridFilters() throws Exception {
        near(alice, bob, 10);      // 25 Jahre
        near(alice, carol, 40);    // 40 Jahre
        exec("INSERT INTO profile.interests (user_id, interest_id) VALUES (?, 1), (?, 1), (?, 2), (?, 2)", alice, bob, alice, carol);
        HttpResponse<String> all = get(alice, "/discover/grid", false);
        assertEquals(200, all.statusCode());
        assertEquals("no-store", all.headers().firstValue("Cache-Control").orElse(""));
        assertTrue(all.body().contains("data-tile=\"" + bob + "\""));
        assertTrue(all.body().contains("data-tile=\"" + carol + "\""));
        assertTrue(all.body().contains("href=\"/u/" + bob + "\""));
        String young = get(alice, "/discover/grid?age_min=18&age_max=30", false).body();
        assertTrue(young.contains("data-tile=\"" + bob + "\"") && !young.contains("data-tile=\"" + carol + "\""));
        String near = get(alice, "/discover/grid?radius=20", false).body();
        assertTrue(near.contains("data-tile=\"" + bob + "\"") && !near.contains("data-tile=\"" + carol + "\""));
        String movies = get(alice, "/discover/grid?interest=movies", false).body();
        assertTrue(movies.contains("data-tile=\"" + carol + "\"") && !movies.contains("data-tile=\"" + bob + "\""));
    }

    @Test
    void gridInvalidFilters() throws Exception {
        for (String q : List.of("age_min=17", "age_min=abc", "age_max=100", "age_min=50&age_max=20", "radius=4",
                "radius=501", "interest=nope", "age_min=-1")) {
            assertEquals(400, get(alice, "/discover/grid?" + q, false).statusCode(), q);
        }
    }

    // ---- Präferenzen ----

    @Test
    void preferencesSaveAndShow() throws Exception {
        HttpResponse<String> save = post(alice, "/discover/preferences",
                "radius_km=80&age_min=20&age_max=45&wants=a&wants=b_c&wants=", false);
        assertEquals(303, save.statusCode());
        assertEquals("/discover/preferences", save.headers().firstValue("Location").orElse(""));
        String page = get(alice, "/discover/preferences", false).body();
        assertTrue(page.contains("value=\"80\"") && page.contains("value=\"20\"") && page.contains("value=\"45\""), page);
        assertTrue(page.contains("value=\"b_c\""), page);
        assertEquals("no-store", get(alice, "/discover/preferences", false).headers().firstValue("Cache-Control").orElse(""));
    }

    @Test
    void preferencesInvalidAndForeignRowsUntouched() throws Exception {
        for (String f : List.of("radius_km=4&age_min=20&age_max=45", "radius_km=50&age_min=17&age_max=45",
                "radius_km=50&age_min=30&age_max=20", "radius_km=x&age_min=20&age_max=45", "age_min=20&age_max=45",
                "radius_km=50&age_min=20&age_max=45&wants=BAD!")) {
            assertEquals(400, post(alice, "/discover/preferences", f, false).statusCode(), f);
        }
        assertEquals(0, count("SELECT count(*) FROM discover.preferences"));
        post(alice, "/discover/preferences", "radius_km=80&age_min=20&age_max=45&user_id=" + bob, false);
        assertEquals(1, count("SELECT count(*) FROM discover.preferences WHERE user_id = ?", alice));
        assertEquals(0, count("SELECT count(*) FROM discover.preferences WHERE user_id = ?", bob));
    }

    // ---- Statisch ----

    @Test
    void deckJsHasNoInnerHtml() throws Exception {
        Path js = Path.of("src/main/resources/static/discover/deck.js");
        assertTrue(Files.exists(js));
        assertFalse(Files.readString(js).contains("innerHTML"));
        assertEquals(200, get(null, "/static/discover/deck.js", false).statusCode());
    }

    @Test
    void matchMarkerIsConsumedOnce() throws Exception {
        near(alice, bob, 10);
        near(bob, alice, 10);
        post(bob, "/discover/like/" + alice, "", true);
        post(alice, "/discover/like/" + bob, "", true);
        assertTrue(get(alice, "/discover?match=" + bob, false).body().contains("data-match"));
        assertFalse(get(alice, "/discover?match=" + bob, false).body().contains("data-match"));
        // der andere Beteiligte hat keinen Marker (er hat nicht zuletzt geliked)
        assertFalse(get(bob, "/discover?match=" + alice, false).body().contains("data-match"));
    }

    @Test
    void rankIsExecutableOnlyByDiscover() throws Exception {
        String sig = "discover.rank(uuid, integer, integer, integer)";
        assertEquals("f", one("SELECT has_function_privilege('public', '" + sig + "', 'EXECUTE')"));
        assertEquals("f", one("SELECT has_function_privilege('profile', '" + sig + "', 'EXECUTE')"));
        assertEquals("t", one("SELECT has_function_privilege('discover', '" + sig + "', 'EXECUTE')"));
    }

    private static String one(String sql) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(sql); ResultSet rs = p.executeQuery()) {
            rs.next();
            return rs.getString(1);
        }
    }
}
