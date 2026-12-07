package yb.mod.discover;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.http.ApiError;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleException;

import java.lang.reflect.RecordComponent;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Ranking (Ausschlüsse, Score), RLS, Like und Skip (IDOR, Rate-Limit), Cache, Skip-Aufräumen, DSGVO. */
class DiscoverTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    Kernel kernel;
    HttpClient http;
    DiscoverModule discover;
    UUID alice;
    UUID bob;
    UUID carol;
    UUID dave;

    @BeforeEach
    void setUp() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
    }

    private void start(String discoverJson) throws Exception {
        TenantConfig base = tenant("dev", List.of("auth", "security", "profile", "connections", "discover"));
        Map<String, JsonNode> cfg = discoverJson == null ? Map.of() : Map.of("discover", JSON.readTree(discoverJson));
        TenantConfig t = new TenantConfig(base.slug(), base.name(), base.http(), base.db(), base.jobs(), base.ws(),
                base.texts(), base.modules(), cfg);
        discover = new DiscoverModule();
        kernel = TestKernel.start(t, secrets(), crypto(), null, List.<Module>of(new StubAuth(), new StubSecurity(),
                new StubProfile(), new StubConnections(), discover));
        alice = card("alice", 30);
        bob = card("bob", 30);
        carol = card("carol", 30);
        dave = card("dave", 30);
    }

    /** User in auth.users und Karte in profile.cards. */
    private UUID card(String handle, int age) throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO auth.users (id, handle, role) VALUES (?, ?, 'user')", id, handle);
        exec("INSERT INTO profile.cards (user_id, display_name, age) VALUES (?, ?, ?)", id, handle, age);
        return id;
    }

    private void near(UUID viewer, UUID target, int km) throws Exception {
        exec("INSERT INTO profile.near (viewer_id, user_id, distance_km) VALUES (?, ?, ?)", viewer, target, km);
    }

    private void interests(UUID user, int... ids) throws Exception {
        for (int id : ids) {
            exec("INSERT INTO profile.interests (user_id, interest_id) VALUES (?, ?)", user, (short) id);
        }
    }

    private void block(UUID a, UUID b) throws Exception {
        exec("INSERT INTO security.blocks (blocker_id, blocked_id) VALUES (?, ?)", a, b);
    }

    private void link(UUID from, UUID to, String status) throws Exception {
        exec("INSERT INTO connections.links (a_id, b_id, requested_by, status) VALUES (?, ?, ?, ?)",
                from.compareTo(to) < 0 ? from : to, from.compareTo(to) < 0 ? to : from, from, status);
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

    /** Eine Abfrage als Rolle discover in einer tx mit app.user_id = caller. */
    private <T> T asDiscover(UUID caller, SqlRead<T> fn) throws Exception {
        try (Connection c = module("discover")) {
            c.setAutoCommit(false);
            try (PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', ?, true)")) {
                p.setString(1, caller == null ? "" : caller.toString());
                p.execute();
            }
            try {
                T out = fn.apply(c);
                c.commit();
                return out;
            } finally {
                c.rollback();
            }
        }
    }

    private interface SqlRead<T> {
        T apply(Connection c) throws SQLException;
    }

    private record Row(UUID user, int distance, int age, List<Integer> shared, int score) {
    }

    private List<Row> rank(UUID caller, UUID viewer, int limit, int wi, int wd) throws Exception {
        return asDiscover(caller, c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT * FROM discover.rank(?, ?, ?, ?)")) {
                p.setObject(1, viewer);
                p.setInt(2, limit);
                p.setInt(3, wi);
                p.setInt(4, wd);
                List<Row> out = new ArrayList<>();
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        out.add(new Row(rs.getObject(1, UUID.class), rs.getInt(2), rs.getInt(3),
                                Arrays.stream((Object[]) rs.getArray(4).getArray()).map(o -> ((Number) o).intValue()).toList(),
                                rs.getInt(5)));
                    }
                }
                return out;
            }
        });
    }

    private List<UUID> ranked(UUID viewer) throws Exception {
        return rank(viewer, viewer, 100, 10, 1).stream().map(Row::user).toList();
    }

    private static String sqlState(Throwable t) {
        while (t != null) {
            if (t instanceof SQLException e) {
                return e.getSQLState();
            }
            t = t.getCause();
        }
        return null;
    }

    private HttpResponse<String> post(UUID as, String path, boolean fetch) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Origin", ORIGIN).header("Accept", "application/problem+json")
                .POST(HttpRequest.BodyPublishers.noBody());
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        if (fetch) {
            b.header("X-Requested-With", "fetch");
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    // ---- Ranking ----

    @Test
    void exclusionsApply() throws Exception {
        start(null);
        UUID ok = card("ok", 30);
        UUID skippedNow = card("skippedNow", 30);
        UUID skippedOld = card("skippedOld", 30);
        UUID connected = card("connected", 30);
        UUID outgoing = card("outgoing", 30);
        UUID incoming = card("incoming", 30);
        UUID blockedByMe = card("blockedByMe", 30);
        UUID blockedMe = card("blockedMe", 30);
        UUID tooOld = card("tooOld", 60);
        UUID tooFar = card("tooFar", 30);
        for (UUID u : List.of(alice, ok, skippedNow, skippedOld, connected, outgoing, incoming, blockedByMe, blockedMe, tooOld)) {
            near(alice, u, 10);
        }
        near(alice, tooFar, 80);   // Default-Radius 50
        exec("INSERT INTO discover.preferences (user_id, radius_km, age_min, age_max) VALUES (?, 50, 20, 50)", alice);
        exec("INSERT INTO discover.skips (viewer_id, target_id, skipped_at) VALUES (?, ?, now() - interval '1 day')", alice, skippedNow);
        exec("INSERT INTO discover.skips (viewer_id, target_id, skipped_at) VALUES (?, ?, now() - interval '31 days')", alice, skippedOld);
        link(alice, connected, "accepted");
        link(alice, outgoing, "pending");
        link(incoming, alice, "pending");
        block(alice, blockedByMe);
        block(blockedMe, alice);

        assertEquals(Set.of(ok, skippedOld, incoming), Set.copyOf(ranked(alice)));
        // der Viewer selbst steht in near, kommt aber nie vor
        assertFalse(ranked(alice).contains(alice));
    }

    @Test
    void radiusFollowsNearbyAndPreferences() throws Exception {
        start(null);
        near(alice, bob, 20);
        near(alice, carol, 40);
        near(alice, dave, 100);
        assertEquals(List.of(bob, carol), ranked(alice));      // Default 50 km
        exec("INSERT INTO discover.preferences (user_id, radius_km) VALUES (?, 25)", alice);
        assertEquals(List.of(bob), ranked(alice));
        exec("UPDATE discover.preferences SET radius_km = 500 WHERE user_id = ?", alice);
        assertEquals(3, ranked(alice).size());
    }

    @Test
    void scoreOrderFollowsWeights() throws Exception {
        start(null);
        interests(alice, 1, 2, 3);
        interests(bob, 1, 2, 3);       // 3 gemeinsam, 50 km: 30 - 50 = -20
        interests(carol);              // 0 gemeinsam, 5 km: -5
        interests(dave, 1, 9);         // 1 gemeinsam, 10 km: 10 - 10 = 0
        near(alice, bob, 50);
        near(alice, carol, 5);
        near(alice, dave, 10);
        List<Row> rows = rank(alice, alice, 10, 10, 1);
        assertEquals(List.of(dave, carol, bob), rows.stream().map(Row::user).toList());
        assertEquals(List.of(0, -5, -20), rows.stream().map(Row::score).toList());
        assertEquals(List.of(1), rows.get(0).shared());
        assertEquals(List.of(1, 2, 3), rows.get(2).shared());
        // andere Gewichte: Interessen zählen mehr
        assertEquals(List.of(bob, dave, carol), rank(alice, alice, 10, 100, 1).stream().map(Row::user).toList());
        // Gleichstand: Entfernung, dann Id; Limit schneidet ab
        assertEquals(1, rank(alice, alice, 1, 10, 1).size());
    }

    @Test
    void rankChecksViewerAndParameters() throws Exception {
        start(null);
        near(alice, bob, 10);
        assertEquals("YB040", sqlState(assertThrows(SQLException.class, () -> rank(bob, alice, 10, 10, 1))));
        assertEquals("YB040", sqlState(assertThrows(SQLException.class, () -> rank(null, alice, 10, 10, 1))));
        assertThrows(SQLException.class, () -> rank(alice, alice, 0, 10, 1));
        assertThrows(SQLException.class, () -> rank(alice, alice, 201, 10, 1));
        assertThrows(SQLException.class, () -> rank(alice, alice, 10, -1, 1));
    }

    // ---- RLS ----

    @Test
    void preferencesAndSkipsAreInvisibleToOthers() throws Exception {
        start(null);
        exec("INSERT INTO discover.preferences (user_id, wants) VALUES (?, ARRAY['x'])", bob);
        exec("INSERT INTO discover.skips (viewer_id, target_id) VALUES (?, ?)", bob, carol);
        assertEquals(0, (int) asDiscover(alice, c -> n(c, "SELECT count(*) FROM discover.preferences")));
        assertEquals(0, (int) asDiscover(alice, c -> n(c, "SELECT count(*) FROM discover.skips")));
        assertEquals(1, (int) asDiscover(bob, c -> n(c, "SELECT count(*) FROM discover.preferences")));
        assertEquals(0, (int) asDiscover(null, c -> n(c, "SELECT count(*) FROM discover.preferences")));
        // schreiben und ändern für fremde Zeilen: verboten bzw. wirkungslos
        assertThrows(SQLException.class, () -> asDiscover(alice, c -> {
            try (PreparedStatement p = c.prepareStatement("INSERT INTO discover.preferences (user_id) VALUES (?)")) {
                p.setObject(1, carol);
                return p.executeUpdate();
            }
        }));
        assertEquals(0, (int) asDiscover(alice, c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE discover.preferences SET radius_km = 5 WHERE user_id = ?")) {
                p.setObject(1, bob);
                return p.executeUpdate();
            }
        }));
        assertEquals(0, (int) asDiscover(alice, c -> {
            try (PreparedStatement p = c.prepareStatement("DELETE FROM discover.skips WHERE viewer_id = ?")) {
                p.setObject(1, bob);
                return p.executeUpdate();
            }
        }));
        assertEquals(1, count("SELECT count(*) FROM discover.skips"));
        // die internen Funktionen: forget nur für den User der tx
        assertEquals("YB040", sqlState(assertThrows(SQLException.class, () -> asDiscover(alice, c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT discover.forget(?)")) {
                p.setObject(1, bob);
                p.execute();
                return null;
            }
        }))));
    }

    private static Integer n(Connection c, String sql) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql); ResultSet rs = p.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }

    // ---- Like und Skip ----

    @Test
    void likeThenCounterLikeIsAMatch() throws Exception {
        start(null);
        HttpResponse<String> r = post(alice, "/discover/like/" + bob, true);
        assertEquals(200, r.statusCode());
        assertEquals("pending", JSON.readTree(r.body()).get("result").asText());
        // ohne fetch-Header: 303 auf /discover (bei Match mit ?match=<id>)
        r = post(bob, "/discover/like/" + alice, false);
        assertEquals(303, r.statusCode());
        assertEquals("/discover?match=" + alice, r.headers().firstValue("Location").orElse(null));   // Match: Hinweis auf der Seite
        assertEquals("accepted", status());
        r = post(bob, "/discover/like/" + alice, true);
        assertEquals("accepted", JSON.readTree(r.body()).get("result").asText());
    }

    private static final class Frames implements WebSocket.Listener {
        final BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        private final StringBuilder part = new StringBuilder();

        @Override
        public void onOpen(WebSocket ws) {
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            part.append(data);
            if (last) {
                frames.add(part.toString());
                part.setLength(0);
            }
            ws.request(1);
            return null;
        }
    }

    private Frames connectWs(UUID user) {
        Frames f = new Frames();
        http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
                .header("Origin", ORIGIN).header("X-Test-User", user.toString())
                .buildAsync(URI.create("ws://localhost:" + kernel.port() + "/ws"), f).join();
        return f;
    }

    @Test
    void matchIsPushedOnlyWhenAccepted() throws Exception {
        start(null);
        Frames a = connectWs(alice);
        Frames b = connectWs(bob);
        assertEquals("pending", JSON.readTree(post(alice, "/discover/like/" + bob, true).body()).get("result").asText());
        assertEquals(null, a.frames.poll(500, TimeUnit.MILLISECONDS));
        assertEquals(null, b.frames.poll(500, TimeUnit.MILLISECONDS));
        assertEquals("accepted", JSON.readTree(post(bob, "/discover/like/" + alice, true).body()).get("result").asText());
        for (var entry : Map.of(a, bob, b, alice).entrySet()) {
            String frame = entry.getKey().frames.poll(5, TimeUnit.SECONDS);
            assertNotNull(frame);
            JsonNode n = JSON.readTree(frame);
            assertEquals("discover.match", n.get("type").asText());
            assertEquals(entry.getValue().toString(), n.path("data").get("with").asText());
        }
        // Wiederholte Likes auf ein bestehendes Match schicken nichts (kein Spam-Weg).
        assertEquals("accepted", JSON.readTree(post(bob, "/discover/like/" + alice, true).body()).get("result").asText());
        assertEquals("accepted", JSON.readTree(post(alice, "/discover/like/" + bob, true).body()).get("result").asText());
        assertEquals(null, a.frames.poll(500, TimeUnit.MILLISECONDS));
        assertEquals(null, b.frames.poll(500, TimeUnit.MILLISECONDS));
    }

    private String status() throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement("SELECT status FROM connections.links");
             ResultSet rs = p.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    @Test
    void likeAndSkipAreAccessControlled() throws Exception {
        start(null);
        UUID ghost = UUID.randomUUID();
        UUID noCard = UUID.randomUUID();
        exec("INSERT INTO auth.users (id, handle, role) VALUES (?, 'nocard', 'user')", noCard);
        assertEquals(401, post(null, "/discover/like/" + bob, true).statusCode());
        assertEquals(401, post(null, "/discover/skip/" + bob, true).statusCode());
        assertEquals(404, post(alice, "/discover/like/" + ghost, true).statusCode());
        assertEquals(404, post(alice, "/discover/like/" + noCard, true).statusCode());
        assertEquals(404, post(alice, "/discover/like/not-a-uuid", true).statusCode());
        assertEquals(404, post(alice, "/discover/skip/" + ghost, true).statusCode());
        assertEquals(400, post(alice, "/discover/like/" + alice, true).statusCode());
        assertEquals(400, post(alice, "/discover/skip/" + alice, true).statusCode());
        assertEquals(0, count("SELECT count(*) FROM connections.links"));
        assertEquals(0, count("SELECT count(*) FROM discover.skips"));
    }

    @Test
    void blockedLikeLooksLikeUnknown() throws Exception {
        start(null);
        block(bob, alice);
        HttpResponse<String> blocked = post(alice, "/discover/like/" + bob, true);
        HttpResponse<String> unknown = post(alice, "/discover/like/" + UUID.randomUUID(), true);
        assertEquals(404, blocked.statusCode());
        assertEquals(unknown.statusCode(), blocked.statusCode());
        assertEquals(JSON.readTree(unknown.body()).get("code").asText(), JSON.readTree(blocked.body()).get("code").asText());
        assertEquals(0, count("SELECT count(*) FROM connections.links"));
    }

    @Test
    void connectionLimitsMapTo429() throws Exception {
        start(null);
        exec("INSERT INTO connections.forced (from_id, sqlstate) VALUES (?, 'YB023')", alice);
        exec("INSERT INTO connections.forced (from_id, sqlstate) VALUES (?, 'YB024')", bob);
        assertEquals(429, post(alice, "/discover/like/" + carol, true).statusCode());
        assertEquals(429, post(bob, "/discover/like/" + carol, true).statusCode());
    }

    @Test
    void skipUpsertsAndHidesFor30Days() throws Exception {
        start(null);
        near(alice, bob, 10);
        HttpResponse<String> r = post(alice, "/discover/skip/" + bob, true);
        assertEquals("skipped", JSON.readTree(r.body()).get("result").asText());
        assertEquals(List.of(), ranked(alice));
        exec("UPDATE discover.skips SET skipped_at = now() - interval '29 days'");
        assertEquals(List.of(), ranked(alice));
        exec("UPDATE discover.skips SET skipped_at = now() - interval '31 days'");
        assertEquals(List.of(bob), ranked(alice));
        // Skip aktualisiert den Zeitstempel (Upsert), keine zweite Zeile
        assertEquals(303, post(alice, "/discover/skip/" + bob, false).statusCode());
        assertEquals(1, count("SELECT count(*) FROM discover.skips"));
        assertEquals(0, count("SELECT count(*) FROM discover.skips WHERE skipped_at < now() - interval '1 day'"));
    }

    @Test
    void actionsPerHourAreLimited() throws Exception {
        start("{\"actionsPerHour\": 2}");
        assertEquals(200, post(alice, "/discover/skip/" + bob, true).statusCode());
        assertEquals(200, post(alice, "/discover/skip/" + carol, true).statusCode());
        HttpResponse<String> r = post(alice, "/discover/like/" + dave, true);
        assertEquals(429, r.statusCode());
        assertEquals("discover.rate_limited", JSON.readTree(r.body()).get("code").asText());
        assertEquals(200, post(bob, "/discover/skip/" + carol, true).statusCode());   // pro User
    }

    // ---- Cache ----

    @Test
    void cachedListIsRecheckedOnNext() throws Exception {
        start(null);
        interests(alice, 1, 2);
        interests(bob, 1, 2);
        near(alice, bob, 10);
        near(alice, carol, 20);
        near(alice, dave, 30);
        List<Candidate> first = discover.discovery().next(alice, 10);
        assertEquals(List.of(bob, carol, dave), first.stream().map(Candidate::userId).toList());
        assertEquals("bob", first.get(0).displayName());
        assertEquals(10, first.get(0).distanceKm());
        assertEquals(List.of("music", "movies"), first.get(0).sharedInterestSlugs());
        // Block, Verbindung und Skip nach dem Caching: kein Cache-Ablauf, der Eintrag fehlt trotzdem
        block(carol, alice);
        assertEquals(List.of(bob, dave), discover.discovery().next(alice, 10).stream().map(Candidate::userId).toList());
        link(alice, bob, "pending");
        assertEquals(List.of(dave), discover.discovery().next(alice, 10).stream().map(Candidate::userId).toList());
        exec("INSERT INTO discover.skips (viewer_id, target_id) VALUES (?, ?)", alice, dave);
        assertEquals(List.of(), discover.discovery().next(alice, 10));
        // Karte weg (nicht mehr veröffentlicht): ebenfalls raus
        UUID erin = card("erin", 30);
        near(alice, erin, 10);
        discover.discovery().save(alice, Preferences.DEFAULTS);   // die leere Liste wurde 10 s gemerkt
        assertEquals(List.of(erin), discover.discovery().next(alice, 10).stream().map(Candidate::userId).toList());
        exec("DELETE FROM profile.cards WHERE user_id = ?", erin);
        assertEquals(List.of(), discover.discovery().next(alice, 10));
    }

    @Test
    void nextLimitsCountAndActionsRemoveFromCache() throws Exception {
        start(null);
        near(alice, bob, 10);
        near(alice, carol, 20);
        near(alice, dave, 30);
        assertEquals(2, discover.discovery().next(alice, 2).size());
        assertEquals(List.of(), discover.discovery().next(alice, 0));
        assertEquals(bob, discover.discovery().next(alice, 1).get(0).userId());
        assertEquals(200, post(alice, "/discover/skip/" + bob, true).statusCode());
        assertEquals(carol, discover.discovery().next(alice, 1).get(0).userId());
        assertEquals(200, post(alice, "/discover/like/" + carol, true).statusCode());
        assertEquals(List.of(dave), discover.discovery().next(alice, 5).stream().map(Candidate::userId).toList());
        // fremde tx: next gehört dem Viewer, ein Principal-loser Aufruf ist ein Fehler
        assertThrows(IllegalArgumentException.class, () -> discover.discovery().next(null, 1));
    }

    @Test
    void savingPreferencesValidatesAndResetsTheList() throws Exception {
        start(null);
        near(alice, bob, 30);
        assertEquals(Preferences.DEFAULTS, discover.discovery().get(alice));
        assertEquals(1, discover.discovery().next(alice, 5).size());
        discover.discovery().save(alice, new Preferences(10, 20, 40, List.of("friends")));
        assertEquals(new Preferences(10, 20, 40, List.of("friends")), discover.discovery().get(alice));
        assertEquals(List.of(), discover.discovery().next(alice, 5));          // Radius 10 schließt bob (30) aus
        discover.discovery().save(alice, new Preferences(50, 18, 99, List.of()));
        assertEquals(1, discover.discovery().next(alice, 5).size());
        for (Preferences bad : List.of(new Preferences(4, 18, 99, List.of()), new Preferences(501, 18, 99, List.of()),
                new Preferences(50, 17, 99, List.of()), new Preferences(50, 30, 29, List.of()),
                new Preferences(50, 18, 121, List.of()), new Preferences(50, 18, 99, List.of("A")),
                new Preferences(50, 18, 99, List.of("a", "a")), new Preferences(50, 18, 99, null),
                new Preferences(50, 18, 99, List.of("a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k")))) {
            ApiError e = assertThrows(ApiError.class, () -> discover.discovery().save(alice, bad));
            assertEquals(400, e.status());
            assertEquals("discover.invalid", e.code());
        }
        assertEquals(new Preferences(50, 18, 99, List.of()), discover.discovery().get(alice));
    }

    // ---- Privatsphäre ----

    @Test
    void noCoordinatesAnywhere() throws Exception {
        start(null);
        near(alice, bob, 10);
        HttpResponse<String> like = post(alice, "/discover/like/" + bob, true);
        HttpResponse<String> skip = post(alice, "/discover/skip/" + carol, true);
        for (String body : List.of(like.body(), skip.body())) {
            assertEquals(Set.of("result"), fieldNames(JSON.readTree(body)));
            assertFalse(body.toLowerCase().matches(".*(lat|lon|coord).*"), body);
        }
        // rank liefert genau diese Spalten, die Tabellen und der Vorschlag haben keine Standortfelder
        assertEquals(List.of("user_id", "distance_km", "age", "shared", "score", "interests"), asDiscover(alice, c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT * FROM discover.rank(?, 1, 10, 1)")) {
                p.setObject(1, alice);
                try (ResultSet rs = p.executeQuery()) {
                    List<String> names = new ArrayList<>();
                    for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                        names.add(rs.getMetaData().getColumnName(i));
                    }
                    return names;
                }
            }
        }));
        assertEquals(0, count("SELECT count(*) FROM information_schema.columns WHERE table_schema = 'discover' "
                + "AND column_name ~* '(lat|lon|coord|geo)'"));
        for (RecordComponent rc : Candidate.class.getRecordComponents()) {
            assertFalse(rc.getName().toLowerCase().matches(".*(lat|lon|coord|geo).*"), rc.getName());
        }
    }

    private static Set<String> fieldNames(JsonNode n) {
        Set<String> out = new java.util.HashSet<>();
        n.fieldNames().forEachRemaining(out::add);
        return out;
    }

    // ---- Job, DSGVO, Config ----

    @Test
    void skipCleanupDeletesOnlyExpiredSkips() throws Exception {
        start(null);
        exec("INSERT INTO discover.skips (viewer_id, target_id, skipped_at) VALUES (?, ?, now() - interval '31 days')", alice, bob);
        exec("INSERT INTO discover.skips (viewer_id, target_id, skipped_at) VALUES (?, ?, now() - interval '29 days')", alice, carol);
        exec("INSERT INTO discover.skips (viewer_id, target_id, skipped_at) VALUES (?, ?, now() - interval '90 days')", dave, bob);
        // läuft ohne User, die RLS ließe die Rolle sonst nichts sehen
        assertEquals(2, (int) asDiscover(null, c -> n(c, "SELECT discover.purge_skips()")));
        assertEquals(1, count("SELECT count(*) FROM discover.skips"));
        assertEquals(1, count("SELECT count(*) FROM discover.skips WHERE target_id = ?", carol));
    }

    @Test
    void gdprExportsAndDeletesOwnDataIncludingTargetRows() throws Exception {
        start(null);
        exec("INSERT INTO discover.preferences (user_id, radius_km, age_min, age_max, wants) VALUES (?, 20, 25, 40, ARRAY['friends'])", alice);
        exec("INSERT INTO discover.preferences (user_id) VALUES (?)", bob);
        exec("INSERT INTO discover.skips (viewer_id, target_id) VALUES (?, ?)", alice, bob);      // alice als Viewer
        exec("INSERT INTO discover.skips (viewer_id, target_id) VALUES (?, ?)", bob, alice);      // alice als Ziel
        exec("INSERT INTO discover.skips (viewer_id, target_id) VALUES (?, ?)", carol, alice);    // alice als Ziel
        exec("INSERT INTO discover.skips (viewer_id, target_id) VALUES (?, ?)", bob, carol);      // unbeteiligt

        JsonNode export = asDiscover(alice, c -> new DiscoverGdpr().export(alice, c));
        assertEquals(20, export.get("preferences").get("radius_km").asInt());
        assertEquals("friends", export.get("preferences").get("wants").get(0).asText());
        assertEquals(1, export.get("skips").size());
        assertEquals(bob.toString(), export.get("skips").get(0).get("target_id").asText());
        assertTrue(export.toString().indexOf(carol.toString()) < 0, "Zeilen anderer Viewer gehören nicht in den Export");

        for (int i = 0; i < 2; i++) {   // idempotent
            asDiscover(alice, c -> {
                new DiscoverGdpr().delete(alice, new yb.kernel.gdpr.DeleteOptions(true), c);
                return null;
            });
        }
        assertEquals(0, count("SELECT count(*) FROM discover.preferences WHERE user_id = ?", alice));
        assertEquals(0, count("SELECT count(*) FROM discover.skips WHERE viewer_id = ? OR target_id = ?", alice, alice));
        assertEquals(1, count("SELECT count(*) FROM discover.preferences WHERE user_id = ?", bob));
        assertEquals(1, count("SELECT count(*) FROM discover.skips WHERE viewer_id = ? AND target_id = ?", bob, carol));
    }

    @Test
    void configIsValidated() throws Exception {
        assertEquals(new DiscoverConfig(10, 1, 300), DiscoverConfig.parse(JSON.createObjectNode()));
        assertEquals(new DiscoverConfig(0, 5, 20),
                DiscoverConfig.parse(JSON.readTree("{\"weights\":{\"interest\":0,\"distance\":5},\"actionsPerHour\":20}")));
        for (String bad : List.of("{\"actionsPerHour\":0}", "{\"actionsPerHour\":1.5}", "{\"actionsPerHour\":\"3\"}",
                "{\"weights\":{\"interest\":-1}}", "{\"weights\":{\"distance\":1000001}}", "{\"weights\":{\"x\":1}}",
                "{\"weights\":5}", "{\"bogus\":1}", "[]")) {
            assertThrows(ModuleException.class, () -> DiscoverConfig.parse(JSON.readTree(bad)), bad);
        }
    }

    @Test
    void candidateCarriesNoUnknownSlugs() {
        assertEquals(List.of("music", "cars"), Interests.slugs(new int[] {1, 0, 40, 41}));
        assertNotNull(Interests.slugs(new int[0]));
    }

    @Test
    void skipOnBlockedTargetIsNotFoundAndWritesNothing() throws Exception {
        start(null);
        block(alice, bob);          // alice hat bob blockiert
        block(carol, alice);        // carol hat alice blockiert
        for (UUID t : List.of(bob, carol)) {
            HttpResponse<String> r = post(alice, "/discover/skip/" + t, true);
            assertEquals(404, r.statusCode());
            assertEquals("discover.not_found", JSON.readTree(r.body()).get("code").asText());
        }
        HttpResponse<String> unknown = post(alice, "/discover/skip/" + UUID.randomUUID(), true);
        assertEquals(404, unknown.statusCode());
        assertEquals(0, count("SELECT count(*) FROM discover.skips"));
        assertEquals(200, post(alice, "/discover/skip/" + dave, true).statusCode());
    }

    @Test
    void viewerWithoutCardCannotLikeSkipOrList() throws Exception {
        start(null);
        UUID ghost = UUID.randomUUID();
        exec("INSERT INTO auth.users (id, handle, role) VALUES (?, 'ghost', 'user')", ghost);
        near(ghost, bob, 10);
        for (String path : List.of("/discover/like/" + bob, "/discover/skip/" + bob)) {
            HttpResponse<String> r = post(ghost, path, true);
            assertEquals(409, r.statusCode());
            assertEquals("discover.no_profile", JSON.readTree(r.body()).get("code").asText());
        }
        assertEquals(0, count("SELECT count(*) FROM discover.skips"));
        assertEquals(0, count("SELECT count(*) FROM connections.links"));
        assertEquals(List.of(), discover.discovery().next(ghost, 5));
        // Karte verschwindet nach dem Caching: die Neuprüfung liefert nichts mehr
        near(alice, bob, 10);
        assertEquals(1, discover.discovery().next(alice, 5).size());
        exec("DELETE FROM profile.cards WHERE user_id = ?", alice);
        assertEquals(List.of(), discover.discovery().next(alice, 5));
    }

    @Test
    void emptyListsAreCachedBrieflyAndFullyInvalidatedListsReRank() throws Exception {
        start(null);
        assertEquals(List.of(), discover.discovery().next(alice, 5));
        near(alice, bob, 10);
        assertEquals(List.of(), discover.discovery().next(alice, 5));      // leer wird 10 s gemerkt
        discover.discovery().save(alice, Preferences.DEFAULTS);            // Präferenzen verwerfen das Merken
        assertEquals(List.of(bob), discover.discovery().next(alice, 5).stream().map(Candidate::userId).toList());
        // gecachte Liste wird komplett ungültig, ein neuer Kandidat ist inzwischen da: ein frisches Ranking im selben Aufruf
        block(alice, bob);
        near(alice, carol, 20);
        assertEquals(List.of(carol), discover.discovery().next(alice, 5).stream().map(Candidate::userId).toList());
    }

    @Test
    void interestSlugsMatchProfileSeed() throws Exception {
        java.nio.file.Path sql = java.nio.file.Path.of("..", "mod-profile", "src", "main", "resources", "db", "profile", "001.sql");
        if (!java.nio.file.Files.exists(sql)) {
            sql = java.nio.file.Path.of("mod-profile", "src", "main", "resources", "db", "profile", "001.sql");
        }
        String text = java.nio.file.Files.readString(sql);
        int from = text.indexOf("INSERT INTO interests (slug) VALUES");
        assertTrue(from >= 0, "Seed in profile/001.sql nicht gefunden");
        String stmt = text.substring(from, text.indexOf(';', from));
        List<String> seed = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("'([a-z_]+)'").matcher(stmt);
        while (m.find()) {
            seed.add(m.group(1));
        }
        assertEquals(seed, Interests.SLUGS);
    }
}
