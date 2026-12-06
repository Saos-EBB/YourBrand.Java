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
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.GdprService;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec-Tests PR A (Vertrag discover): Ausschlüsse, Score, RLS, Like/Skip, Cache, Rate-Limit, Cleanup, DSGVO.
 *
 * <p>Annahmen über die Attrappen des Builders (alles in den Helfern unter "Stub-Daten" anpassbar):
 * {@code profile.cards(user_id, display_name, city, age, main_photo_id)} und
 * {@code profile.cards}, {@code profile.near(viewer_id, user_id, distance_km)}, {@code profile.interests(user_id, interest_id)} (Attrappe des Builders)
 * (Entfernung pro Kandidat, unabhängig vom Viewer; der Viewer braucht ebenfalls eine Zeile),
 * {@code connections.links(a_id < b_id, requested_by, status)},
 * {@code security.blocks(blocker_id, blocked_id)}, {@code auth.users(id, handle, role)}.
 * Java-Annahmen: {@code DiscoverModule.discovery()} und {@code Candidate} (userId, displayName, age,
 * distanceKm, sharedInterestSlugs).
 */
class DiscoverSpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    static final class Probe implements Module {
        final AtomicReference<ModuleContext> ctx = new AtomicReference<>();

        @Override
        public String name() {
            return "probe";
        }

        @Override
        public Set<String> uses() {
            return Set.of("security");
        }

        @Override
        public void start(ModuleContext c) {
            ctx.set(c);
        }
    }

    record Row(UUID userId, int distanceKm, int age, List<Short> shared, int score) {
    }

    Kernel kernel;
    HttpClient http;
    Probe probe;
    DiscoverModule discover;

    @BeforeEach
    void reset() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        start(Map.of());
    }

    private void start(Map<String, JsonNode> config) {
        probe = new Probe();
        discover = new DiscoverModule();
        TenantConfig b = tenant("dev", List.of("auth", "security", "profile", "connections", "discover", "probe"));
        TenantConfig cfg = new TenantConfig(b.slug(), b.name(), b.http(), b.db(), b.jobs(), b.ws(), b.texts(),
                b.modules(), config);
        kernel = TestKernel.startFastJobs(cfg, secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), new StubSecurity(), new StubProfile(), new StubConnections(),
                        discover, probe));
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
            kernel = null;
        }
        http.close();
    }

    // ---- Stub-Daten (hier anpassen, falls die Attrappen anders heißen) ----

    // Die Attrappe profile kennt Entfernungen pro (viewer, user) in profile.near. Der Test gibt jedem Profil eine
    // feste Entfernung "vom Rest" und trägt sie für alle schon vorhandenen Profile in beide Richtungen ein.
    private final java.util.Map<UUID, Integer> distances = new java.util.LinkedHashMap<>();

    private UUID addProfile(int age, int distanceKm, short... interests) throws Exception {
        UUID id = UUID.randomUUID();
        update("INSERT INTO auth.users (id, handle, role) VALUES (?, ?, 'user')", id, "u_" + id.toString().substring(0, 8));
        update("INSERT INTO profile.cards (user_id, display_name, city, age, main_photo_id) VALUES (?, ?, 'Wien', ?, NULL)",
                id, "Name " + id.toString().substring(0, 4), age);
        for (short i : interests) {
            update("INSERT INTO profile.interests (user_id, interest_id) VALUES (?, ?)", id, i);
        }
        for (var e : distances.entrySet()) {
            update("INSERT INTO profile.near (viewer_id, user_id, distance_km) VALUES (?, ?, ?)", e.getKey(), id, distanceKm);
            update("INSERT INTO profile.near (viewer_id, user_id, distance_km) VALUES (?, ?, ?)", id, e.getKey(), e.getValue());
        }
        distances.put(id, distanceKm);
        return id;
    }

    private UUID viewer(short... interests) throws Exception {
        return addProfile(30, 5, interests);
    }

    private void connect(UUID x, UUID y, String status, UUID requestedBy) throws Exception {
        update("INSERT INTO connections.links (a_id, b_id, requested_by, status) VALUES (?, ?, ?, ?)",
                lo(x, y), hi(x, y), requestedBy, status);
    }

    private void block(UUID blocker, UUID blocked) throws Exception {
        update("INSERT INTO security.blocks (blocker_id, blocked_id) VALUES (?, ?)", blocker, blocked);
    }

    private String connStatus(UUID x, UUID y) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "SELECT status FROM connections.links WHERE a_id = ? AND b_id = ?")) {
            p.setObject(1, lo(x, y));
            p.setObject(2, hi(x, y));
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    // ---- Daten des Moduls selbst (Vertrag: preferences, skips) ----

    private void prefs(UUID user, int radiusKm, int ageMin, int ageMax) throws Exception {
        update("INSERT INTO discover.preferences (user_id, radius_km, age_min, age_max) VALUES (?, ?, ?, ?)",
                user, radiusKm, ageMin, ageMax);
    }

    private void skip(UUID viewer, UUID target, int daysAgo) throws Exception {
        update("INSERT INTO discover.skips (viewer_id, target_id, skipped_at) VALUES (?, ?, now() - make_interval(days => ?))",
                viewer, target, daysAgo);
    }

    // ---- Helfer ----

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
                assertTrue(rs.next());
                return Math.toIntExact(rs.getLong(1));
            }
        }
    }

    // Postgres ordnet uuid byteweise (= Hex-Text), Javas UUID.compareTo vorzeichenbehaftet
    private static UUID lo(UUID x, UUID y) {
        return x.toString().compareTo(y.toString()) < 0 ? x : y;
    }

    private static UUID hi(UUID x, UUID y) {
        return x.toString().compareTo(y.toString()) < 0 ? y : x;
    }

    private static void asUser(Connection c, UUID user) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', ?, false)")) {
            p.setString(1, user == null ? "" : user.toString());
            p.execute();
        }
    }

    private static int countOn(Connection c, String sql) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql); ResultSet rs = p.executeQuery()) {
            rs.next();
            return Math.toIntExact(rs.getLong(1));
        }
    }

    private List<Row> rank(UUID caller, UUID viewer, int limit, int wInterest, int wDistance) throws Exception {
        try (Connection c = module("discover")) {
            asUser(c, caller);
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT user_id, distance_km, age, shared, score FROM discover.rank(?, ?, ?, ?)")) {
                p.setObject(1, viewer);
                p.setInt(2, limit);
                p.setInt(3, wInterest);
                p.setInt(4, wDistance);
                List<Row> out = new ArrayList<>();
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        Short[] sh = (Short[]) rs.getArray(4).getArray();
                        out.add(new Row(rs.getObject(1, UUID.class), rs.getInt(2), rs.getInt(3), List.of(sh), rs.getInt(5)));
                    }
                }
                return out;
            }
        }
    }

    private List<Row> rank(UUID viewer) throws Exception {
        return rank(viewer, viewer, 100, 10, 1);
    }

    private static List<UUID> ids(List<Row> rows) {
        return rows.stream().map(Row::userId).toList();
    }

    private List<UUID> nextIds(UUID viewer, int n) {
        return discover.discovery().next(viewer, n).stream().map(Candidate::userId).toList();
    }

    private HttpResponse<String> post(UUID as, String path, boolean fetch, boolean origin) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", fetch ? "application/json" : "text/html")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(""));
        if (fetch) {
            b.header("X-Requested-With", "fetch");
        }
        if (origin) {
            b.header("Origin", ORIGIN);
        }
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> like(UUID as, Object target) throws Exception {
        return post(as, "/discover/like/" + target, true, true);
    }

    private HttpResponse<String> skipPost(UUID as, Object target) throws Exception {
        return post(as, "/discover/skip/" + target, true, true);
    }

    private static void assertError(HttpResponse<String> r, int status, String code) throws Exception {
        assertEquals(status, r.statusCode(), r.body());
        assertEquals(code, JSON.readTree(r.body()).path("code").asText(), r.body());
    }

    private static void assertSqlState(String state, org.junit.jupiter.api.function.Executable e) {
        SQLException ex = assertThrows(SQLException.class, e);
        assertEquals(state, ex.getSQLState(), ex.getMessage());
    }

    // ---- Ausschlüsse ----

    @Test
    void excludesViewerItself() throws Exception {
        UUID v = viewer();
        UUID c = addProfile(30, 10);
        assertEquals(List.of(c), ids(rank(v)));
    }

    @Test
    void skipYoungerThan30DaysExcludedOlderIncluded() throws Exception {
        UUID v = viewer();
        UUID fresh = addProfile(30, 10);
        UUID old = addProfile(30, 10);
        UUID edge = addProfile(30, 10);
        skip(v, fresh, 1);
        skip(v, old, 31);
        skip(v, edge, 29);
        assertEquals(List.of(old), ids(rank(v)));
    }

    @Test
    void skipOfOtherViewerDoesNotExclude() throws Exception {
        UUID v = viewer();
        UUID other = viewer();
        UUID c = addProfile(30, 10);
        skip(other, c, 1);
        assertTrue(ids(rank(v)).contains(c));
    }

    @Test
    void connectedAndOutgoingPendingExcludedIncomingPendingKept() throws Exception {
        UUID v = viewer();
        UUID accepted = addProfile(30, 10);
        UUID outgoing = addProfile(30, 10);
        UUID incoming = addProfile(30, 10);
        UUID free = addProfile(30, 10);
        connect(v, accepted, "accepted", accepted);
        connect(v, outgoing, "pending", v);
        connect(v, incoming, "pending", incoming);
        List<UUID> r = ids(rank(v));
        assertEquals(2, r.size());
        assertEquals(Set.of(incoming, free), Set.copyOf(r));
    }

    @Test
    void blockedInBothDirectionsExcluded() throws Exception {
        UUID v = viewer();
        UUID iBlocked = addProfile(30, 10);
        UUID blockedMe = addProfile(30, 10);
        UUID free = addProfile(30, 10);
        block(v, iBlocked);
        block(blockedMe, v);
        assertEquals(List.of(free), ids(rank(v)));
    }

    @Test
    void ageOutsidePreferenceExcluded() throws Exception {
        UUID v = viewer();
        addProfile(22, 10);
        UUID mid = addProfile(30, 10);
        UUID midMin = addProfile(25, 10);
        UUID midMax = addProfile(35, 10);
        addProfile(50, 10);
        prefs(v, 50, 25, 35);
        List<UUID> r = ids(rank(v));
        assertEquals(3, r.size());
        assertEquals(Set.of(mid, midMin, midMax), Set.copyOf(r));
    }

    @Test
    void radiusFromPreferenceViaNearby() throws Exception {
        UUID v = viewer();
        UUID near = addProfile(30, 15);
        UUID far = addProfile(30, 100);
        prefs(v, 20, 18, 99);
        assertEquals(List.of(near), ids(rank(v)));
        update("UPDATE discover.preferences SET radius_km = 200 WHERE user_id = ?", v);
        assertEquals(Set.of(near, far), Set.copyOf(ids(rank(v))));
    }

    @Test
    void withoutPreferenceRowDefaultsApply() throws Exception {
        UUID v = viewer();
        UUID near = addProfile(30, 20);
        UUID farBeyondDefault = addProfile(30, 400);
        List<UUID> r = ids(rank(v));
        assertTrue(r.contains(near), "Kandidat innerhalb des Default-Radius 50");
        assertFalse(r.contains(farBeyondDefault), "Kandidat ausserhalb des Default-Radius 50");
    }

    @Test
    void preferencesConstraintsAndDefaultRadius() throws Exception {
        UUID v = viewer();
        assertSqlState("23514", () -> prefs(v, 4, 18, 99));
        assertSqlState("23514", () -> prefs(v, 501, 18, 99));
        prefs(v, 5, 18, 99);
        UUID w = viewer();
        prefs(w, 500, 18, 99);
        UUID x = viewer();
        update("INSERT INTO discover.preferences (user_id) VALUES (?)", x);
        assertEquals(50, count("SELECT radius_km FROM discover.preferences WHERE user_id = ?", x));
    }

    // ---- Score ----

    @Test
    void scoreAndOrderWithWeights() throws Exception {
        UUID v = viewer((short) 1, (short) 2, (short) 3);
        UUID twoShared = addProfile(30, 40, (short) 1, (short) 2);                           // 20 - 40 = -20
        UUID oneShared = addProfile(31, 5, (short) 3);                                       // 10 - 5 = 5
        UUID noneNear = addProfile(30, 10);                                                  // -10
        UUID threeShared = addProfile(30, 30, (short) 1, (short) 2, (short) 3, (short) 9);   // 30 - 30 = 0
        List<Row> r = rank(v, v, 50, 10, 1);
        assertEquals(List.of(oneShared, threeShared, noneNear, twoShared), ids(r));
        assertEquals(List.of(5, 0, -10, -20), r.stream().map(Row::score).toList());
        assertEquals(List.of((short) 3), r.get(0).shared());
        assertEquals(List.of((short) 1, (short) 2, (short) 3), r.get(1).shared());
        assertEquals(List.of(), r.get(2).shared());
        assertEquals(5, r.get(0).distanceKm());
        assertEquals(31, r.get(0).age());
    }

    @Test
    void weightsChangeOrder() throws Exception {
        UUID v = viewer((short) 1);
        UUID shared = addProfile(30, 100, (short) 1);
        UUID near = addProfile(30, 5);
        prefs(v, 200, 18, 99);
        assertEquals(List.of(shared, near), ids(rank(v, v, 50, 10, 0)));
        assertEquals(List.of(near, shared), ids(rank(v, v, 50, 0, 1)));
        assertEquals(List.of(near, shared), ids(rank(v, v, 50, 10, 1)));   // 10-100 = -90 < -5
    }

    @Test
    void tieBreakByDistanceThenUserId() throws Exception {
        UUID v = viewer((short) 1);
        UUID a = addProfile(30, 20);
        UUID b = addProfile(30, 20);
        UUID c = addProfile(30, 10);
        List<UUID> tied = new ArrayList<>(List.of(a, b));
        tied.sort(Comparator.comparing(UUID::toString));
        List<UUID> r = ids(rank(v, v, 50, 0, 0));     // alle Score 0
        assertEquals(c, r.get(0), "kleinere Distanz zuerst");
        assertEquals(tied, r.subList(1, 3), "dann user_id (bytewise)");
    }

    @Test
    void limitIsApplied() throws Exception {
        UUID v = viewer();
        for (int i = 0; i < 5; i++) {
            addProfile(30, 10 + i);
        }
        assertEquals(3, rank(v, v, 3, 10, 1).size());
        assertEquals(1, rank(v, v, 1, 10, 1).size());
        assertEquals(5, rank(v, v, 200, 10, 1).size());
    }

    @Test
    void limitOutOfRangeRejected() throws Exception {
        UUID v = viewer();
        assertThrows(SQLException.class, () -> rank(v, v, 0, 10, 1));
        assertThrows(SQLException.class, () -> rank(v, v, 201, 10, 1));
    }

    @Test
    void rankWithForeignViewerThrows() throws Exception {
        UUID v = viewer();
        UUID other = viewer();
        addProfile(30, 10);
        assertThrows(SQLException.class, () -> rank(other, v, 10, 10, 1));
        assertThrows(SQLException.class, () -> rank(null, v, 10, 10, 1));
    }

    // ---- RLS ----

    @Test
    void preferencesAndSkipsInvisibleToOtherUsersViaRls() throws Exception {
        UUID a = viewer();
        UUID b = viewer();
        UUID t = addProfile(30, 10);
        prefs(a, 30, 20, 40);
        skip(a, t, 1);
        try (Connection c = module("discover")) {
            asUser(c, b);
            assertEquals(0, countOn(c, "SELECT count(*) FROM discover.preferences"));
            assertEquals(0, countOn(c, "SELECT count(*) FROM discover.skips"));
            try (PreparedStatement p = c.prepareStatement("UPDATE discover.preferences SET radius_km = 500")) {
                assertEquals(0, p.executeUpdate());
            }
            try (PreparedStatement p = c.prepareStatement("DELETE FROM discover.skips")) {
                assertEquals(0, p.executeUpdate());
            }
            asUser(c, a);
            assertEquals(1, countOn(c, "SELECT count(*) FROM discover.preferences"));
            assertEquals(1, countOn(c, "SELECT count(*) FROM discover.skips"));
        }
        assertEquals(30, count("SELECT radius_km FROM discover.preferences WHERE user_id = ?", a));
        assertEquals(1, count("SELECT count(*) FROM discover.skips"));
    }

    @Test
    void rlsRejectsForeignInserts() throws Exception {
        UUID a = viewer();
        UUID b = viewer();
        UUID t = addProfile(30, 10);
        try (Connection c = module("discover")) {
            asUser(c, b);
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO discover.skips (viewer_id, target_id) VALUES (?, ?)")) {
                p.setObject(1, a);
                p.setObject(2, t);
                assertSqlState("42501", p::executeUpdate);
            }
        }
    }

    @Test
    void rlsEnabledAndForcedOnBothTables() throws Exception {
        for (String t : List.of("preferences", "skips")) {
            assertEquals(1, count("SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                    + "WHERE n.nspname = 'discover' AND c.relname = ? AND c.relrowsecurity AND c.relforcerowsecurity", t), t);
        }
    }

    // ---- Port connections.related_ids ----

    @Test
    void relatedIdsReturnsOtherSideOnlyForOwnCaller() throws Exception {
        UUID v = viewer();
        UUID acc = addProfile(30, 10);
        UUID out = addProfile(30, 10);
        UUID in = addProfile(30, 10);
        connect(v, acc, "accepted", acc);
        connect(v, out, "pending", v);
        connect(v, in, "pending", in);
        try (Connection c = module("discover")) {
            asUser(c, v);
            assertEquals(Set.of(acc, out), relatedIds(c, v));
            asUser(c, in);
            assertEquals(Set.of(), relatedIds(c, v), "fremder Aufrufer: leer");
        }
    }

    private static Set<UUID> relatedIds(Connection c, UUID user) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT connections.related_ids(?)")) {
            p.setObject(1, user);
            Set<UUID> out = new HashSet<>();
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getObject(1, UUID.class));
                }
            }
            return out;
        }
    }

    // ---- Like / Skip ----

    @Test
    void actionsRequireLoginAndOrigin() throws Exception {
        UUID v = viewer();
        UUID t = addProfile(30, 10);
        assertEquals(401, post(null, "/discover/like/" + t, true, true).statusCode());
        assertEquals(403, post(v, "/discover/like/" + t, true, false).statusCode());
        assertEquals(401, post(null, "/discover/skip/" + t, true, true).statusCode());
        assertEquals(403, post(v, "/discover/skip/" + t, true, false).statusCode());
        assertEquals(0, count("SELECT count(*) FROM connections.links"));
        assertEquals(0, count("SELECT count(*) FROM discover.skips"));
    }

    @Test
    void likeCreatesPendingThenCounterLikeAccepts() throws Exception {
        UUID a = viewer();
        UUID b = addProfile(30, 10);
        HttpResponse<String> r1 = like(a, b);
        assertEquals(200, r1.statusCode(), r1.body());
        assertEquals("pending", JSON.readTree(r1.body()).path("result").asText());
        assertEquals("pending", connStatus(a, b));
        HttpResponse<String> r2 = like(b, a);
        assertEquals(200, r2.statusCode(), r2.body());
        assertEquals("accepted", JSON.readTree(r2.body()).path("result").asText());
        assertEquals("accepted", connStatus(a, b));
        assertEquals("accepted", JSON.readTree(like(a, b).body()).path("result").asText());
    }

    @Test
    void likeWithoutFetchHeaderRedirectsToDiscover() throws Exception {
        UUID a = viewer();
        UUID b = addProfile(30, 10);
        HttpResponse<String> r = post(a, "/discover/like/" + b, false, true);
        assertEquals(303, r.statusCode(), r.body());
        assertEquals("/discover", r.headers().firstValue("Location").orElse(null));
        assertEquals("pending", connStatus(a, b));
    }

    @Test
    void skipWithoutFetchHeaderRedirectsToDiscover() throws Exception {
        UUID a = viewer();
        UUID b = addProfile(30, 10);
        HttpResponse<String> r = post(a, "/discover/skip/" + b, false, true);
        assertEquals(303, r.statusCode(), r.body());
        assertEquals("/discover", r.headers().firstValue("Location").orElse(null));
        assertEquals(1, count("SELECT count(*) FROM discover.skips WHERE viewer_id = ? AND target_id = ?", a, b));
    }

    @Test
    void likeTargetErrors() throws Exception {
        UUID a = viewer();
        UUID noCard = UUID.randomUUID();
        update("INSERT INTO auth.users (id, handle, role) VALUES (?, 'nocard', 'user')", noCard);
        assertError(like(a, UUID.randomUUID()), 404, "discover.not_found");
        assertError(like(a, noCard), 404, "discover.not_found");
        assertError(like(a, "not-a-uuid"), 404, "discover.not_found");
        HttpResponse<String> self = like(a, a);
        assertTrue(self.statusCode() == 400 || self.statusCode() == 404, self.body());
        assertEquals(0, count("SELECT count(*) FROM connections.links"));
    }

    @Test
    void likeOfBlockedIsNotFoundSameAsUnknown() throws Exception {
        UUID a = viewer();
        UUID b = addProfile(30, 10);
        UUID c = addProfile(30, 10);
        block(b, a);
        block(a, c);
        HttpResponse<String> r = like(a, b);
        assertError(r, 404, "discover.not_found");
        assertError(like(a, c), 404, "discover.not_found");
        HttpResponse<String> unknown = like(a, UUID.randomUUID());
        assertEquals(JSON.readTree(unknown.body()).path("title").asText(), JSON.readTree(r.body()).path("title").asText());
        assertEquals(0, count("SELECT count(*) FROM connections.links"));
    }

    @Test
    void skipUpsertRefreshesTimestamp() throws Exception {
        UUID a = viewer();
        UUID b = addProfile(30, 10);
        skip(a, b, 20);
        HttpResponse<String> r = skipPost(a, b);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("skipped", JSON.readTree(r.body()).path("result").asText());
        assertEquals(1, count("SELECT count(*) FROM discover.skips WHERE viewer_id = ? AND target_id = ?", a, b));
        assertEquals(1, count("SELECT count(*) FROM discover.skips WHERE viewer_id = ? AND target_id = ? "
                + "AND skipped_at > now() - interval '1 minute'", a, b));
        assertEquals(200, skipPost(a, b).statusCode());
        assertEquals(1, count("SELECT count(*) FROM discover.skips WHERE viewer_id = ? AND target_id = ?", a, b));
    }

    @Test
    void skippedAndLikedNoLongerRanked() throws Exception {
        UUID a = viewer();
        UUID s = addProfile(30, 10);
        UUID l = addProfile(30, 10);
        UUID f = addProfile(30, 10);
        assertEquals(200, skipPost(a, s).statusCode());
        assertEquals(200, like(a, l).statusCode());
        assertEquals(List.of(f), ids(rank(a)));
    }

    // ---- Cache ----

    @Test
    void nextReturnsCandidateFields() throws Exception {
        UUID v = viewer((short) 1);
        UUID c = addProfile(33, 15, (short) 1);
        List<Candidate> r = discover.discovery().next(v, 5);
        assertEquals(1, r.size());
        Candidate cand = r.get(0);
        assertEquals(c, cand.userId());
        assertEquals(33, cand.age());
        assertEquals(15, cand.distanceKm());
        assertNotNull(cand.displayName());
        assertTrue(cand.displayName().startsWith("Name "));
        assertEquals(1, cand.sharedInterestSlugs().size());
    }

    @Test
    void nextRespectsN() throws Exception {
        UUID v = viewer();
        for (int i = 0; i < 4; i++) {
            addProfile(30, 10 + i);
        }
        assertEquals(2, nextIds(v, 2).size());
    }

    @Test
    void cachedEntryNotDeliveredAfterBlock() throws Exception {
        UUID v = viewer();
        UUID a = addProfile(30, 10);
        UUID b = addProfile(30, 20);
        assertEquals(Set.of(a, b), Set.copyOf(nextIds(v, 10)));     // füllt den Cache
        block(a, v);                                                  // ohne Cache-Ablauf
        assertEquals(List.of(b), nextIds(v, 10));
        block(v, b);
        assertEquals(List.of(), nextIds(v, 10));
    }

    @Test
    void cachedEntryNotDeliveredAfterSkipOrConnection() throws Exception {
        UUID v = viewer();
        UUID a = addProfile(30, 10);
        UUID b = addProfile(30, 20);
        UUID c = addProfile(30, 30);
        assertEquals(3, nextIds(v, 10).size());
        skip(v, a, 0);
        connect(v, b, "pending", v);
        assertEquals(List.of(c), nextIds(v, 10));
    }

    @Test
    void cachedEntryNotDeliveredWhenCardGone() throws Exception {
        UUID v = viewer();
        UUID a = addProfile(30, 10);
        UUID b = addProfile(30, 20);
        assertEquals(2, nextIds(v, 10).size());
        update("DELETE FROM profile.cards WHERE user_id = ?", a);
        assertEquals(List.of(b), nextIds(v, 10));
    }

    @Test
    void likeAndSkipRemoveEntryFromCache() throws Exception {
        UUID v = viewer();
        UUID a = addProfile(30, 10);
        UUID b = addProfile(30, 20);
        UUID c = addProfile(30, 30);
        assertEquals(3, nextIds(v, 10).size());
        assertEquals(200, like(v, a).statusCode());
        assertEquals(200, skipPost(v, b).statusCode());
        assertEquals(List.of(c), nextIds(v, 10));
    }

    @Test
    void cacheIsPerViewer() throws Exception {
        UUID v1 = viewer();
        UUID v2 = viewer();
        UUID c = addProfile(30, 10);
        skip(v1, c, 0);
        // v2 ist selbst ein Kandidat von v1; geprüft wird, dass c bei v1 fehlt und bei v2 da ist
        assertFalse(nextIds(v1, 10).contains(c));
        assertTrue(nextIds(v2, 10).contains(c));
    }

    // ---- Keine Koordinaten ----

    @Test
    void noCoordinatesInResponsesOrSchema() throws Exception {
        UUID a = viewer();
        UUID b = addProfile(30, 10);
        List<HttpResponse<String>> all = List.of(like(a, b), like(b, a), skipPost(a, b),
                like(a, UUID.randomUUID()), post(a, "/discover/like/x", false, true));
        for (HttpResponse<String> r : all) {
            String s = r.body().toLowerCase();
            assertFalse(s.contains("\"lat\"") || s.contains("\"lon\"") || s.contains("\"lng\"")
                    || s.contains("latitude") || s.contains("longitude") || s.contains("coord"), s);
        }
        assertEquals(0, count("SELECT count(*) FROM information_schema.columns WHERE table_schema = 'discover' "
                + "AND column_name ~* '(^|_)(lat|lon|lng|latitude|longitude|coord)'"));
    }

    // ---- Rate-Limit ----

    @Test
    void rateLimitActionsPerHour() throws Exception {
        kernel.stop();
        start(Map.of("discover", JSON.readTree("{\"actionsPerHour\": 3}")));
        UUID a = viewer();
        UUID b = addProfile(30, 10);
        for (int i = 0; i < 3; i++) {
            assertEquals(200, skipPost(a, b).statusCode(), "Aktion " + i);
        }
        assertError(skipPost(a, b), 429, "discover.rate_limited");
        assertError(like(a, b), 429, "discover.rate_limited");
        UUID other = viewer();
        assertEquals(200, skipPost(other, b).statusCode(), "Limit gilt pro User");
    }

    @Test
    void rateLimitDefault300CountsLikesAndSkipsTogether() throws Exception {
        UUID a = viewer();
        UUID b = addProfile(30, 10);
        for (int i = 0; i < 150; i++) {
            assertEquals(200, skipPost(a, b).statusCode(), "Skip " + i);
        }
        for (int i = 0; i < 150; i++) {
            assertEquals(200, like(a, b).statusCode(), "Like " + i);
        }
        assertError(skipPost(a, b), 429, "discover.rate_limited");
    }

    // ---- Config ----

    @Test
    void unknownConfigKeyIsStartError() throws Exception {
        kernel.stop();
        kernel = null;
        assertThrows(RuntimeException.class, () -> start(Map.of("discover", JSON.readTree("{\"bogus\": 1}"))));
    }

    @Test
    void invalidConfigValuesAreStartErrors() throws Exception {
        kernel.stop();
        kernel = null;
        assertThrows(RuntimeException.class,
                () -> start(Map.of("discover", JSON.readTree("{\"actionsPerHour\": 0}"))));
        assertThrows(RuntimeException.class,
                () -> start(Map.of("discover", JSON.readTree("{\"weights\": {\"interest\": -1}}"))));
        assertThrows(RuntimeException.class,
                () -> start(Map.of("discover", JSON.readTree("{\"weights\": {\"bogus\": 1}}"))));
    }

    @Test
    void configWeightsApplyToDiscovery() throws Exception {
        kernel.stop();
        start(Map.of("discover", JSON.readTree("{\"weights\": {\"interest\": 0, \"distance\": 1}}")));
        UUID v = viewer((short) 1);
        UUID shared = addProfile(30, 40, (short) 1);
        UUID near = addProfile(30, 5);
        assertEquals(List.of(near, shared), nextIds(v, 10));
    }

    // ---- Job skip_cleanup ----

    @Test
    void purgeSkipsDeletesOnlyOldSkipsOfAllUsers() throws Exception {
        UUID a = viewer();
        UUID b = viewer();
        UUID t = addProfile(30, 10);
        UUID t2 = addProfile(30, 10);
        skip(a, t, 31);
        skip(b, t, 40);
        skip(a, t2, 5);
        skip(b, t2, 29);
        try (Connection c = module("discover")) {
            asUser(c, a);
            try (PreparedStatement p = c.prepareStatement("SELECT discover.purge_skips()")) {
                p.execute();
            }
        }
        assertEquals(2, count("SELECT count(*) FROM discover.skips"));
        assertEquals(0, count("SELECT count(*) FROM discover.skips WHERE skipped_at < now() - interval '30 days'"));
    }

    @Test
    void skipCleanupJobIsScheduled() throws Exception {
        long end = System.nanoTime() + 20_000_000_000L;
        int n = 0;
        while (System.nanoTime() < end) {
            n = count("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'discover.skip_cleanup'");
            if (n > 0) {
                break;
            }
            Thread.sleep(200);
        }
        assertEquals(1, n);
    }

    // ---- DSGVO ----

    private JsonNode exportOf(UUID user) throws Exception {
        byte[] zip = probe.ctx.get().port(GdprService.class).export(user);
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                if (e.getName().equals("discover.json")) {
                    return JSON.readTree(z.readAllBytes());
                }
            }
        }
        return null;
    }

    private void awaitDone(UUID requestId) throws Exception {
        long end = System.nanoTime() + 90_000_000_000L;
        String status = null;
        while (System.nanoTime() < end) {
            try (Connection c = superuser(); PreparedStatement ps = c.prepareStatement(
                    "SELECT status FROM kernel.gdpr_requests WHERE id = ?")) {
                ps.setObject(1, requestId);
                try (ResultSet rs = ps.executeQuery()) {
                    status = rs.next() ? rs.getString(1) : null;
                }
            }
            if ("done".equals(status)) {
                return;
            }
            Thread.sleep(100);
        }
        assertEquals("done", status);
    }

    @Test
    void gdprExportContainsOwnPreferencesAndSkipsOnly() throws Exception {
        UUID a = viewer();
        UUID b = viewer();
        UUID t1 = addProfile(30, 10);
        UUID t2 = addProfile(30, 10);
        UUID t3 = addProfile(30, 10);
        prefs(a, 77, 21, 44);
        prefs(b, 88, 22, 55);
        skip(a, t1, 1);
        skip(a, t2, 2);
        skip(b, t3, 1);
        skip(b, a, 1);                       // a als Target eines anderen
        JsonNode json = exportOf(a);
        assertNotNull(json, "discover.json fehlt im Export");
        String s = json.toString();
        assertTrue(s.contains("77"), s);
        assertTrue(s.contains(t1.toString()), s);
        assertTrue(s.contains(t2.toString()), s);
        assertFalse(s.contains(t3.toString()), "fremder Skip im Export: " + s);
        // genau die eigene Präferenz (ein Substring "88" kann auch in einer UUID stehen)
        assertEquals(77, json.path("preferences").path("radius_km").asInt(), s);
        assertFalse(s.contains("\"radius_km\":88"), "fremde Praeferenz im Export: " + s);
        assertFalse(s.contains(b.toString()), "fremder Viewer im Export: " + s);
    }

    @Test
    void gdprDeleteRemovesViewerAndTargetRowsIdempotently() throws Exception {
        UUID a = viewer();
        UUID b = viewer();
        UUID c = viewer();
        UUID t = addProfile(30, 10);
        prefs(a, 60, 20, 40);
        prefs(b, 60, 20, 40);
        skip(a, t, 1);          // a als Viewer
        skip(b, a, 1);          // a als Target
        skip(c, a, 2);          // a als Target
        skip(b, t, 1);          // fremd
        skip(b, c, 1);          // fremd
        GdprService gdpr = probe.ctx.get().port(GdprService.class);
        awaitDone(gdpr.requestDelete(a, DeleteOptions.defaults()));
        assertEquals(0, count("SELECT count(*) FROM discover.preferences WHERE user_id = ?", a));
        assertEquals(0, count("SELECT count(*) FROM discover.skips WHERE viewer_id = ? OR target_id = ?", a, a));
        assertEquals(1, count("SELECT count(*) FROM discover.preferences WHERE user_id = ?", b), "fremde Praeferenz bleibt");
        assertEquals(2, count("SELECT count(*) FROM discover.skips"), "fremde Skips bleiben");
        awaitDone(gdpr.requestDelete(a, DeleteOptions.defaults()));
        assertEquals(0, count("SELECT count(*) FROM discover.skips WHERE viewer_id = ? OR target_id = ?", a, a));
        assertEquals(2, count("SELECT count(*) FROM discover.skips"));
    }

    @Test
    void forgetRequiresOwnUser() throws Exception {
        UUID a = viewer();
        UUID b = viewer();
        UUID other = viewer();
        skip(b, a, 1);
        try (Connection c = module("discover")) {
            asUser(c, other);
            try (PreparedStatement p = c.prepareStatement("SELECT discover.forget(?)")) {
                p.setObject(1, a);
                assertThrows(SQLException.class, p::execute);
            }
        }
        assertEquals(1, count("SELECT count(*) FROM discover.skips WHERE target_id = ?", a));
    }
}
