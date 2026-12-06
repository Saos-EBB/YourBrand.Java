package yb.mod.connections;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.GdprService;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.ports.security.UserBlocked;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Spec-Tests PR A (Vertrag connections): DB-Ports, HTTP, WebSocket, Block-Event, DSGVO. */
class ConnectionsSpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Testmodul: hält ctx, bietet ws-Echo (zum Synchronisieren der WS-Registrierung) und löst Events aus. */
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
            c.ws("probe.echo", call -> call.reply("probe.echo", call.data()));
        }
    }

    /** WebSocket-Client, sammelt Text-Frames. */
    static final class Ws implements WebSocket.Listener {
        final BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        private final StringBuilder partial = new StringBuilder();
        WebSocket socket;

        @Override
        public CompletableFuture<?> onText(WebSocket ws, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                frames.add(partial.toString());
                partial.setLength(0);
            }
            ws.request(1);
            return null;
        }

        JsonNode next() throws Exception {
            String f = frames.poll(10, TimeUnit.SECONDS);
            assertNotNull(f, "kein Frame innerhalb von 10 s");
            return JSON.readTree(f);
        }

        void close() {
            socket.abort();
        }
    }

    Kernel kernel;
    HttpClient http;
    Probe probe;
    final List<Ws> sockets = new ArrayList<>();

    @BeforeEach
    void reset() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        probe = new Probe();
        kernel = TestKernel.startFastJobs(
                tenant("dev", List.of("auth", "security", "profile", "connections", "probe")),
                secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), new StubSecurity(), new StubProfile(), new ConnectionsModule(), probe));
    }

    @AfterEach
    void stop() {
        sockets.forEach(Ws::close);
        sockets.clear();
        if (kernel != null) {
            kernel.stop();
            kernel = null;
        }
        http.close();
    }

    // ---- Helfer: Daten ----

    private UUID user() throws Exception {
        return user(true);
    }

    private UUID user(boolean withCard) throws Exception {
        UUID id = UUID.randomUUID();
        update("INSERT INTO auth.users (id, handle, role) VALUES (?, ?, 'user')", id, "u_" + id.toString().substring(0, 8));
        if (withCard) {
            update("INSERT INTO profile.cards (user_id, display_name, city, age, main_photo_id) VALUES (?, ?, 'Wien', 30, NULL)",
                    id, "Name " + id.toString().substring(0, 4));
        }
        return id;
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

    private int rows(UUID x, UUID y) throws Exception {
        return count("SELECT count(*) FROM connections.connections WHERE a_id = ? AND b_id = ?", lo(x, y), hi(x, y));
    }

    private String status(UUID x, UUID y) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "SELECT status FROM connections.connections WHERE a_id = ? AND b_id = ?")) {
            p.setObject(1, lo(x, y));
            p.setObject(2, hi(x, y));
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private UUID requestedBy(UUID x, UUID y) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "SELECT requested_by FROM connections.connections WHERE a_id = ? AND b_id = ?")) {
            p.setObject(1, lo(x, y));
            p.setObject(2, hi(x, y));
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? rs.getObject(1, UUID.class) : null;
            }
        }
    }

    private void block(UUID blocker, UUID blocked) throws Exception {
        update("INSERT INTO security.blocks (blocker_id, blocked_id) VALUES (?, ?)", blocker, blocked);
    }

    // ---- Helfer: DB-Ports als Rolle connections ----

    private static void asUser(Connection c, UUID user) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', ?, false)")) {
            p.setString(1, user == null ? "" : user.toString());
            p.execute();
        }
    }

    private static String callRequest(Connection c, UUID from, UUID to) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT connections.request(?, ?)")) {
            p.setObject(1, from);
            p.setObject(2, to);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    /** Eigene Verbindung als Rolle connections mit app.user_id = caller, ein Aufruf. */
    private String request(UUID caller, UUID from, UUID to) throws Exception {
        try (Connection c = module("connections")) {
            asUser(c, caller);
            return callRequest(c, from, to);
        }
    }

    private String request(UUID from, UUID to) throws Exception {
        return request(from, from, to);
    }

    private boolean isAccepted(UUID x, UUID y) throws Exception {
        try (Connection c = module("connections"); PreparedStatement p = c.prepareStatement("SELECT connections.is_accepted(?, ?)")) {
            p.setObject(1, x);
            p.setObject(2, y);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    private boolean remove(UUID caller, UUID x, UUID y) throws Exception {
        try (Connection c = module("connections"); PreparedStatement p = c.prepareStatement("SELECT connections.remove(?, ?)")) {
            asUser(c, caller);
            p.setObject(1, x);
            p.setObject(2, y);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    private void assertSqlState(String state, org.junit.jupiter.api.function.Executable e) {
        SQLException ex = assertThrows(SQLException.class, e);
        assertEquals(state, ex.getSQLState(), ex.getMessage());
    }

    // ---- Helfer: HTTP ----

    private HttpResponse<String> post(UUID as, String path, boolean origin) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", "application/problem+json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(""));
        if (origin) {
            b.header("Origin", ORIGIN);
        }
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> act(UUID as, String action, Object target) throws Exception {
        return post(as, "/connections/" + URLEncoder.encode(String.valueOf(target), StandardCharsets.UTF_8) + "/" + action, true);
    }

    private void assertSeeOther(HttpResponse<String> r) {
        assertEquals(303, r.statusCode(), r.body());
        assertEquals("/connections", r.headers().firstValue("Location").orElse(null));
    }

    private void assertError(HttpResponse<String> r, int status, String code) throws Exception {
        assertEquals(status, r.statusCode(), r.body());
        assertEquals(code, JSON.readTree(r.body()).path("code").asText(), r.body());
    }

    private HttpResponse<String> page(UUID as) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + "/connections"))
                .header("Accept", "text/html");
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    // ---- Helfer: WS ----

    private Ws connect(UUID user) throws Exception {
        Ws w = new Ws();
        w.socket = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
                .header("Origin", ORIGIN).header("X-Test-User", user.toString())
                .buildAsync(URI.create("ws://localhost:" + kernel.port() + "/ws"), w).join();
        sockets.add(w);
        sync(w);
        return w;
    }

    /** Echo: danach ist die Verbindung beim Hub eingetragen, und alle früheren Frames liegen davor. */
    private void sync(Ws w) throws Exception {
        w.socket.sendText("{\"type\":\"probe.echo\",\"data\":{\"s\":1}}", true).join();
        JsonNode f = w.next();
        assertEquals("probe.echo", f.path("type").asText(), f.toString());
    }

    // ---- DB-Ports ----

    @Test
    void requestCreatesPending() throws Exception {
        UUID a = user();
        UUID b = user();
        assertEquals("pending", request(a, b));
        assertEquals(1, rows(a, b));
        assertEquals("pending", status(a, b));
        assertEquals(a, requestedBy(a, b));
        assertEquals(1, count("SELECT count(*) FROM connections.connections WHERE a_id = ? AND b_id = ? AND accepted_at IS NULL",
                lo(a, b), hi(a, b)));
        assertFalse(isAccepted(a, b));
    }

    @Test
    void counterRequestAcceptsWithSingleRow() throws Exception {
        UUID a = user();
        UUID b = user();
        assertEquals("pending", request(a, b));
        assertEquals("accepted", request(b, a));
        assertEquals(1, count("SELECT count(*) FROM connections.connections WHERE a_id IN (?, ?) AND b_id IN (?, ?)", a, b, a, b));
        assertEquals("accepted", status(a, b));
        assertEquals(1, count("SELECT count(*) FROM connections.connections WHERE accepted_at IS NOT NULL AND a_id = ? AND b_id = ?",
                lo(a, b), hi(a, b)));
        assertTrue(isAccepted(a, b));
        assertTrue(isAccepted(b, a));
    }

    @Test
    void repeatedRequestsAreIdempotent() throws Exception {
        UUID a = user();
        UUID b = user();
        assertEquals("pending", request(a, b));
        assertEquals("pending", request(a, b));
        assertEquals(1, rows(a, b));
        assertEquals(a, requestedBy(a, b));
        assertEquals("accepted", request(b, a));
        assertEquals("accepted", request(b, a));
        assertEquals("accepted", request(a, b));
        assertEquals(1, rows(a, b));
        assertEquals("accepted", status(a, b));
    }

    @Test
    void parallelMutualLikeYieldsExactlyOneAcceptedRow() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 20; i++) {
                UUID a = user();
                UUID b = user();
                try (Connection ca = module("connections"); Connection cb = module("connections")) {
                    asUser(ca, a);
                    asUser(cb, b);
                    CyclicBarrier barrier = new CyclicBarrier(2);
                    Future<String> fa = pool.submit(() -> {
                        barrier.await(10, TimeUnit.SECONDS);
                        return callRequest(ca, a, b);
                    });
                    Future<String> fb = pool.submit(() -> {
                        barrier.await(10, TimeUnit.SECONDS);
                        return callRequest(cb, b, a);
                    });
                    String ra = fa.get(30, TimeUnit.SECONDS);
                    String rb = fb.get(30, TimeUnit.SECONDS);
                    String msg = "Durchlauf " + i + ": " + ra + "/" + rb;
                    assertTrue(Set.of("pending", "accepted").contains(ra), msg);
                    assertTrue(Set.of("pending", "accepted").contains(rb), msg);
                    assertTrue("accepted".equals(ra) || "accepted".equals(rb), msg);
                    assertEquals(1, rows(a, b), msg);
                    assertEquals("accepted", status(a, b), msg);
                    assertEquals(1, count("SELECT count(*) FROM connections.connections WHERE accepted_at IS NOT NULL AND a_id = ? AND b_id = ?",
                            lo(a, b), hi(a, b)), msg);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void blockedPairGivesBlockedAndNoRow() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        UUID d = user();
        block(b, a);                     // b hat a blockiert
        assertEquals("blocked", request(a, b));
        assertEquals(0, rows(a, b));
        block(c, d);                     // c hat d blockiert, beide Richtungen
        assertEquals("blocked", request(c, d));
        assertEquals("blocked", request(d, c));
        assertEquals(0, rows(c, d));
        assertEquals(0, count("SELECT count(*) FROM connections.connections"));
    }

    @Test
    void blockedRequestDeletesExistingRow() throws Exception {
        UUID a = user();
        UUID b = user();
        assertEquals("pending", request(a, b));
        assertEquals("accepted", request(b, a));
        assertEquals(1, rows(a, b));
        block(a, b);
        assertEquals("blocked", request(b, a));
        assertEquals(0, rows(a, b));

        UUID c = user();
        UUID d = user();
        assertEquals("pending", request(c, d));
        block(d, c);
        assertEquals("blocked", request(c, d));
        assertEquals(0, rows(c, d));
    }

    @Test
    void fromMustBeCaller() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID evil = user();
        assertSqlState("YB020", () -> request(evil, a, b));
        assertEquals(0, rows(a, b));
        try (Connection c = module("connections")) {
            asUser(c, null);
            assertSqlState("YB020", () -> callRequest(c, a, b));
        }
        assertEquals(0, count("SELECT count(*) FROM connections.connections"));
    }

    @Test
    void selfAndNullAreInvalid() throws Exception {
        UUID a = user();
        assertSqlState("YB021", () -> request(a, a));
        assertSqlState("YB021", () -> request(a, a, null));
        assertEquals(0, count("SELECT count(*) FROM connections.connections"));
    }

    @Test
    void unknownTargetIsYB022() throws Exception {
        UUID a = user();
        assertSqlState("YB022", () -> request(a, UUID.randomUUID()));
        assertEquals(0, count("SELECT count(*) FROM connections.connections"));
    }

    @Test
    void twoHundredOpenOutgoingRequestsAreAllowedThe201stFails() throws Exception {
        UUID me = user();
        List<UUID> targets = new ArrayList<>();
        for (int i = 0; i < 201; i++) {
            targets.add(user());
        }
        try (Connection c = module("connections")) {
            asUser(c, me);
            for (int i = 0; i < 200; i++) {
                assertEquals("pending", callRequest(c, me, targets.get(i)), "Anfrage " + i);
            }
            // Wiederholung einer bestehenden Anfrage zählt nicht neu
            assertEquals("pending", callRequest(c, me, targets.get(0)));
            assertSqlState("YB023", () -> callRequest(c, me, targets.get(200)));
        }
        assertEquals(200, count("SELECT count(*) FROM connections.connections WHERE requested_by = ? AND status = 'pending'", me));
        assertEquals(0, rows(me, targets.get(200)));
    }

    @Test
    void isAcceptedBehavior() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        assertEquals("pending", request(a, b));
        assertFalse(isAccepted(a, b));
        assertFalse(isAccepted(b, a));
        assertEquals("accepted", request(b, a));
        assertTrue(isAccepted(a, b));
        assertTrue(isAccepted(b, a));
        assertFalse(isAccepted(a, c));
        assertFalse(isAccepted(a, a));
        try (Connection conn = module("connections"); PreparedStatement p = conn.prepareStatement(
                "SELECT connections.is_accepted(?::uuid, ?::uuid), connections.is_accepted(?::uuid, ?::uuid)")) {
            p.setObject(1, a);
            p.setObject(2, null);
            p.setObject(3, null);
            p.setObject(4, b);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                assertFalse(rs.getBoolean(1));
                assertFalse(rs.getBoolean(2));
            }
        }
    }

    @Test
    void removePortAuthorizesAndDeletes() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        request(a, b);
        request(b, a);
        assertSqlState("YB020", () -> remove(c, a, b));
        assertEquals(1, rows(a, b));
        assertTrue(remove(b, a, b));
        assertEquals(0, rows(a, b));
        assertFalse(remove(a, a, b));

        request(a, c);                      // pending bleibt (nur decline/withdraw, mit Abkühlzeit)
        assertFalse(remove(c, c, a));
        assertEquals(1, rows(a, c));
    }

    // ---- HTTP ----

    @Test
    void httpRequestCreatesPendingAndCounterAccepts() throws Exception {
        UUID a = user();
        UUID b = user();
        assertSeeOther(act(a, "request", b));
        assertEquals("pending", status(a, b));
        assertEquals(a, requestedBy(a, b));
        assertSeeOther(act(a, "request", b));       // idempotent
        assertEquals(1, rows(a, b));
        assertSeeOther(act(b, "request", a));
        assertEquals("accepted", status(a, b));
        assertEquals(1, count("SELECT count(*) FROM connections.connections"));
    }

    @Test
    void httpRequestValidation() throws Exception {
        UUID a = user();
        UUID b = user();
        assertError(act(a, "request", a), 400, "connections.self");
        assertError(act(a, "request", "keine-uuid"), 404, "connections.not_found");
        assertError(act(a, "request", UUID.randomUUID()), 404, "connections.not_found");
        assertEquals(401, act(null, "request", b).statusCode());
        assertEquals(403, post(a, "/connections/" + b + "/request", false).statusCode());
        assertEquals(0, count("SELECT count(*) FROM connections.connections"));
    }

    @Test
    void httpRequestToBlockedLooksLikeNotFound() throws Exception {
        UUID a = user();
        UUID b = user();
        block(b, a);
        HttpResponse<String> blocked = act(a, "request", b);
        assertError(blocked, 404, "connections.not_found");
        assertEquals(0, rows(a, b));
        HttpResponse<String> unknown = act(a, "request", UUID.randomUUID());
        assertEquals(unknown.statusCode(), blocked.statusCode());
        assertEquals(JSON.readTree(unknown.body()).path("code"), JSON.readTree(blocked.body()).path("code"));
    }

    @Test
    void httpRequestNeedsProfileCardWhenProfileActive() throws Exception {
        UUID a = user();
        UUID nocard = user(false);
        assertError(act(a, "request", nocard), 404, "connections.not_found");
        assertEquals(0, rows(a, nocard));
    }

    @Test
    void httpAcceptOfForeignRequestIsNotFoundAndLeavesRowUntouched() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        assertEquals("pending", request(a, b));
        assertError(act(c, "accept", a), 404, "connections.not_found");    // C nimmt A->B an
        assertError(act(c, "accept", b), 404, "connections.not_found");
        assertError(act(a, "accept", b), 404, "connections.not_found");    // eigene Anfrage annehmen
        assertEquals("pending", status(a, b));
        assertEquals(a, requestedBy(a, b));
        assertEquals(0, rows(a, c));
        assertEquals(0, rows(b, c));
        assertError(act(b, "accept", UUID.randomUUID()), 404, "connections.not_found");
        assertError(act(b, "accept", "x"), 404, "connections.not_found");
        // Der Berechtigte kann
        assertSeeOther(act(b, "accept", a));
        assertEquals("accepted", status(a, b));
        assertEquals(1, rows(a, b));
        // angenommen: nichts mehr offen
        assertError(act(b, "accept", a), 404, "connections.not_found");
    }

    @Test
    void httpDeclineOnlyIncomingDirection() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        assertEquals("pending", request(a, b));
        assertError(act(a, "decline", b), 404, "connections.not_found");   // eigene Anfrage
        assertError(act(c, "decline", a), 404, "connections.not_found");   // Fremder
        assertEquals("pending", status(a, b));
        assertSeeOther(act(b, "decline", a));
        assertEquals(0, rows(a, b));
        assertError(act(b, "decline", a), 404, "connections.not_found");

        request(a, c);
        request(c, a);
        assertError(act(c, "decline", a), 404, "connections.not_found");   // accepted
        assertEquals("accepted", status(a, c));
    }

    @Test
    void httpWithdrawOnlyOwnDirection() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        assertEquals("pending", request(a, b));
        assertError(act(b, "withdraw", a), 404, "connections.not_found");
        assertError(act(c, "withdraw", a), 404, "connections.not_found");
        assertError(act(c, "withdraw", b), 404, "connections.not_found");
        assertEquals("pending", status(a, b));
        assertSeeOther(act(a, "withdraw", b));
        assertEquals(0, rows(a, b));
        assertError(act(a, "withdraw", b), 404, "connections.not_found");

        request(a, c);
        request(c, a);
        assertError(act(a, "withdraw", c), 404, "connections.not_found");   // accepted
        assertError(act(c, "withdraw", a), 404, "connections.not_found");
        assertEquals("accepted", status(a, c));
    }

    @Test
    void httpRemoveOnlyForParticipants() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        request(a, b);
        request(b, a);
        assertError(act(c, "remove", a), 404, "connections.not_found");
        assertError(act(c, "remove", b), 404, "connections.not_found");
        assertEquals("accepted", status(a, b));
        assertSeeOther(act(a, "remove", b));
        assertEquals(0, rows(a, b));
        assertError(act(a, "remove", b), 404, "connections.not_found");
        assertError(act(a, "remove", "x"), 404, "connections.not_found");
    }

    @Test
    void httpTooManyOutgoingIs429() throws Exception {
        UUID me = user();
        List<UUID> targets = new ArrayList<>();
        for (int i = 0; i < 201; i++) {
            targets.add(user());
        }
        try (Connection c = module("connections")) {
            asUser(c, me);
            for (int i = 0; i < 200; i++) {
                callRequest(c, me, targets.get(i));
            }
        }
        assertError(act(me, "request", targets.get(200)), 429, "connections.too_many");
        assertEquals(0, rows(me, targets.get(200)));
        assertEquals(200, count("SELECT count(*) FROM connections.connections WHERE requested_by = ?", me));
    }

    @Test
    void pageListsThreeSectionsAndIsNoStore() throws Exception {
        UUID me = user();
        UUID in = user();
        UUID out = user();
        UUID friend = user();
        UUID stranger = user();
        request(in, me);
        request(me, out);
        request(me, friend);
        request(friend, me);
        assertEquals(401, page(null).statusCode());
        HttpResponse<String> r = page(me);
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.headers().firstValue("Cache-Control").orElse("").contains("no-store"), r.headers().toString());
        String body = r.body();
        assertTrue(body.contains("data-incoming=\"" + in + "\""), body);
        assertTrue(body.contains("data-outgoing=\"" + out + "\""), body);
        assertTrue(body.contains("data-connected=\"" + friend + "\""), body);
        assertFalse(body.contains(stranger.toString()), body);
        assertFalse(body.contains("data-incoming=\"" + out + "\""), body);
        assertTrue(body.contains("/u/" + friend), body);
        assertTrue(body.contains("/chat/" + friend), body);
    }

    // ---- Block-Event ----

    // later() plant den Job <auslösendes Modul>.event, hier also probe.event
    private void awaitNoEventJobs() throws Exception {
        long end = System.nanoTime() + 20_000_000_000L;
        while (System.nanoTime() < end
                && count("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'probe.event'") > 0) {
            Thread.sleep(100);
        }
        assertEquals(0, count("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'probe.event'"));
    }

    private void emitBlocked(UUID blocker, UUID blocked) {
        probe.ctx.get().db().tx(blocker, c -> {
            probe.ctx.get().events().later(new UserBlocked(blocker, blocked));
            return null;
        });
    }

    @Test
    void blockEventRemovesConnectionIdempotently() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        request(a, b);
        request(b, a);
        request(a, c);
        assertEquals(1, rows(a, b));
        block(a, b);   // das Abo löst nur bei echter Blockierung in security
        emitBlocked(a, b);
        awaitNoEventJobs();
        assertEquals(0, rows(a, b));
        assertEquals(1, rows(a, c), "fremdes Paar bleibt");
        emitBlocked(a, b);
        awaitNoEventJobs();
        assertEquals(0, rows(a, b));
        assertEquals(1, rows(a, c));
    }

    @Test
    void blockEventRemovesPendingConnectionBothDirections() throws Exception {
        UUID a = user();
        UUID b = user();
        request(a, b);
        block(b, a);
        emitBlocked(b, a);          // der Angefragte blockiert den Anfragenden
        awaitNoEventJobs();
        assertEquals(0, rows(a, b));
    }

    // ---- WebSocket ----

    @Test
    void wsRequestNotifiesTargetOnlyForNewRequest() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID other = user();
        Ws wb = connect(b);
        Ws wo = connect(other);
        assertSeeOther(act(a, "request", b));
        JsonNode f = wb.next();
        assertEquals("connections.request", f.path("type").asText(), f.toString());
        assertEquals(a.toString(), f.path("data").path("from").asText(), f.toString());
        // Wiederholung: nichts Neues (sync scheitert, wenn vor dem Echo noch ein anderer Frame kommt)
        assertSeeOther(act(a, "request", b));
        sync(wb);
        sync(wo);
    }

    @Test
    void wsMatchNotifiesBothOnce() throws Exception {
        UUID a = user();
        UUID b = user();
        Ws wa = connect(a);
        Ws wb = connect(b);
        assertSeeOther(act(a, "request", b));
        JsonNode req = wb.next();
        assertEquals("connections.request", req.path("type").asText(), req.toString());
        assertSeeOther(act(b, "request", a));
        JsonNode ma = wa.next();
        JsonNode mb = wb.next();
        assertEquals("connections.match", ma.path("type").asText(), ma.toString());
        assertEquals(b.toString(), ma.path("data").path("with").asText(), ma.toString());
        assertEquals("connections.match", mb.path("type").asText(), mb.toString());
        assertEquals(a.toString(), mb.path("data").path("with").asText(), mb.toString());
        assertSeeOther(act(b, "request", a));
        assertSeeOther(act(a, "request", b));
        sync(wa);
        sync(wb);
    }

    @Test
    void wsAcceptViaHttpAlsoSendsMatch() throws Exception {
        UUID a = user();
        UUID b = user();
        Ws wa = connect(a);
        Ws wb = connect(b);
        assertSeeOther(act(a, "request", b));
        assertEquals("connections.request", wb.next().path("type").asText());
        assertSeeOther(act(b, "accept", a));
        JsonNode ma = wa.next();
        JsonNode mb = wb.next();
        assertEquals("connections.match", ma.path("type").asText(), ma.toString());
        assertEquals(b.toString(), ma.path("data").path("with").asText());
        assertEquals("connections.match", mb.path("type").asText(), mb.toString());
        assertEquals(a.toString(), mb.path("data").path("with").asText());
    }

    @Test
    void wsNothingForBlockedRequest() throws Exception {
        UUID a = user();
        UUID b = user();
        block(b, a);
        Ws wb = connect(b);
        assertError(act(a, "request", b), 404, "connections.not_found");
        sync(wb);
    }

    // ---- DSGVO ----

    private JsonNode exportOf(UUID user) throws Exception {
        byte[] zip = probe.ctx.get().port(GdprService.class).export(user);
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                if (e.getName().equals("connections.json")) {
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
    void gdprExportContainsOwnConnectionsOnly() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        UUID d = user();
        UUID e = user();
        request(a, b);              // pending ausgehend
        request(c, a);              // pending eingehend
        request(a, d);
        request(d, a);              // accepted
        request(c, e);              // fremd
        JsonNode json = exportOf(a);
        assertNotNull(json, "connections.json fehlt im Export");
        String s = json.toString();
        assertTrue(s.contains(b.toString()), s);
        assertTrue(s.contains(c.toString()), s);
        assertTrue(s.contains(d.toString()), s);
        assertFalse(s.contains(e.toString()), "fremde Zeile im Export: " + s);
        assertTrue(s.contains("pending"), s);
        assertTrue(s.contains("accepted"), s);
        JsonNode eJson = exportOf(e);
        assertNotNull(eJson);
        assertFalse(eJson.toString().contains(a.toString()), eJson.toString());
    }

    @Test
    void gdprDeleteRemovesAllRowsOfUserIdempotently() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        UUID d = user();
        UUID e = user();
        request(a, b);
        request(c, a);
        request(a, d);
        request(d, a);
        request(c, e);
        request(e, c);
        GdprService gdpr = probe.ctx.get().port(GdprService.class);
        awaitDone(gdpr.requestDelete(a, DeleteOptions.defaults()));
        assertEquals(0, count("SELECT count(*) FROM connections.connections WHERE a_id = ? OR b_id = ?", a, a));
        assertEquals(1, rows(c, e), "fremde Zeile bleibt");
        assertEquals("accepted", status(c, e));
        awaitDone(gdpr.requestDelete(a, DeleteOptions.defaults()));
        assertEquals(0, count("SELECT count(*) FROM connections.connections WHERE a_id = ? OR b_id = ?", a, a));
        assertEquals(1, rows(c, e));
    }
}
