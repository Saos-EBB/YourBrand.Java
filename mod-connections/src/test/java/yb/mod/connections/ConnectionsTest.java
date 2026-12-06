package yb.mod.connections;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.ports.security.UserBlocked;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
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
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Ports request, is_accepted, remove, Routen (IDOR), Block-Event, WebSocket und DSGVO-Hook. */
class ConnectionsTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Löst UserBlocked per later aus (security ist nur eine Attrappe). */
    private static final class Probe implements Module {
        ModuleContext ctx;

        @Override
        public String name() {
            return "probe";
        }

        @Override
        public void start(ModuleContext c) {
            this.ctx = c;
        }
    }

    Kernel kernel;
    HttpClient http;
    Probe probe;
    UUID alice;
    UUID bob;
    UUID carol;

    @BeforeEach
    void setUp() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        probe = new Probe();
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
    }

    private void start(boolean profile) throws Exception {
        List<String> names = new ArrayList<>(List.of("auth", "security", "connections", "probe"));
        List<Module> mods = new ArrayList<>(List.of(new StubAuth(), new StubSecurity(), new ConnectionsModule(), probe,
                new StubProfile()));
        if (profile) {
            names.add("profile");
        }
        kernel = TestKernel.startFastJobs(tenant("dev", names), secrets(), crypto(), null, mods);
        alice = user("alice");
        bob = user("bob");
        carol = user("carol");
    }

    private UUID user(String handle) throws Exception {
        UUID id = UUID.randomUUID();
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO auth.users (id, handle, role) VALUES (?, ?, 'user')")) {
            p.setObject(1, id);
            p.setString(2, handle);
            p.executeUpdate();
        }
        return id;
    }

    private HttpResponse<String> post(UUID as, String path) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Origin", ORIGIN).header("Accept", "application/problem+json")
                .POST(HttpRequest.BodyPublishers.noBody());
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(UUID as, String path) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", "text/html");
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Ruft den Port als Rolle connections in einer tx mit app.user_id = caller auf. */
    private String request(UUID caller, UUID from, UUID to) throws SQLException {
        try (Connection c = module("connections")) {
            c.setAutoCommit(false);
            as(c, caller);
            try (PreparedStatement p = c.prepareStatement("SELECT connections.request(?, ?)")) {
                p.setObject(1, from);
                p.setObject(2, to);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    String r = rs.getString(1);
                    c.commit();
                    return r;
                }
            }
        }
    }

    private static void as(Connection c, UUID user) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', ?, true)")) {
            p.setString(1, user == null ? "" : user.toString());
            p.execute();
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

    private int rows() throws Exception {
        return count("SELECT count(*) FROM connections.connections");
    }

    private String status() throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "SELECT status FROM connections.connections");
             ResultSet rs = p.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private void block(UUID a, UUID b) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO security.blocks (blocker_id, blocked_id) VALUES (?, ?)")) {
            p.setObject(1, a);
            p.setObject(2, b);
            p.executeUpdate();
        }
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

    @Test
    void requestThenCounterRequestIsAccepted() throws Exception {
        start(false);
        assertEquals("pending", request(alice, alice, bob));
        assertEquals("pending", request(alice, alice, bob));   // idempotent
        assertEquals(1, rows());
        assertEquals("accepted", request(bob, bob, alice));
        assertEquals(1, rows());
        assertEquals("accepted", status());
        assertEquals("accepted", request(alice, alice, bob));
        assertTrue(isAccepted(alice, bob));
        assertTrue(isAccepted(bob, alice));
        assertFalse(isAccepted(alice, carol));
        assertFalse(isAccepted(alice, alice));
    }

    private boolean isAccepted(UUID a, UUID b) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement("SELECT connections.is_accepted(?, ?)")) {
            p.setObject(1, a);
            p.setObject(2, b);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    @Test
    void parallelMutualLikeGivesOneAcceptedRow() throws Exception {
        start(false);
        for (int round = 0; round < 10; round++) {
            UUID x = user("x" + round);
            UUID y = user("y" + round);
            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<String> f1 = pool.submit(() -> { barrier.await(); return request(x, x, y); });
                Future<String> f2 = pool.submit(() -> { barrier.await(); return request(y, y, x); });
                String r1 = f1.get(20, TimeUnit.SECONDS);
                String r2 = f2.get(20, TimeUnit.SECONDS);
                assertTrue(Set.of("pending", "accepted").contains(r1) && Set.of("pending", "accepted").contains(r2));
                assertTrue(r1.equals("accepted") || r2.equals("accepted"), r1 + "/" + r2);
            } finally {
                pool.shutdownNow();
            }
            assertEquals(1, count("SELECT count(*) FROM connections.connections WHERE status = 'accepted' "
                    + "AND (a_id IN (?, ?) AND b_id IN (?, ?))", x, y, x, y));
            assertEquals(1, count("SELECT count(*) FROM connections.connections WHERE a_id IN (?, ?) AND b_id IN (?, ?)",
                    x, y, x, y));
        }
    }

    @Test
    void blockedGivesNoRowAndDeletesExisting() throws Exception {
        start(false);
        assertEquals("pending", request(alice, alice, bob));
        block(carol, alice);
        assertEquals("blocked", request(alice, alice, carol));
        assertEquals("blocked", request(carol, carol, alice));
        assertEquals(1, rows());
        block(bob, alice);
        assertEquals("blocked", request(alice, alice, bob));
        assertEquals(0, rows());
    }

    @Test
    void fromMustBeCallerAndInputsAreChecked() throws Exception {
        start(false);
        assertEquals("YB020", sqlState(assertThrows(SQLException.class, () -> request(carol, alice, bob))));
        assertEquals("YB020", sqlState(assertThrows(SQLException.class, () -> request(null, alice, bob))));
        assertEquals("YB021", sqlState(assertThrows(SQLException.class, () -> request(alice, alice, alice))));
        assertEquals("YB021", sqlState(assertThrows(SQLException.class, () -> request(alice, alice, null))));
        assertEquals("YB022", sqlState(assertThrows(SQLException.class, () -> request(alice, alice, UUID.randomUUID()))));
        assertEquals(0, rows());
        // remove: nur wer zum Paar gehört
        request(alice, alice, bob);
        try (Connection c = module("connections")) {
            c.setAutoCommit(false);
            as(c, carol);
            try (PreparedStatement p = c.prepareStatement("SELECT connections.remove(?, ?)")) {
                p.setObject(1, alice);
                p.setObject(2, bob);
                assertEquals("YB020", assertThrows(SQLException.class, p::executeQuery).getSQLState());
            }
        }
        assertEquals(1, rows());
    }

    @Test
    void roleCannotWriteDirectlyOrSeeForeignRows() throws Exception {
        start(false);
        request(alice, alice, bob);
        try (Connection c = module("connections")) {
            c.setAutoCommit(false);
            as(c, carol);
            try (PreparedStatement p = c.prepareStatement("SELECT count(*) FROM connections.connections");
                 ResultSet rs = p.executeQuery()) {
                rs.next();
                assertEquals(0, rs.getInt(1));   // RLS
            }
            try (PreparedStatement p = c.prepareStatement("DELETE FROM connections.connections")) {
                assertEquals(0, p.executeUpdate());
            }
            c.rollback();
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO connections.connections (a_id, b_id, requested_by) VALUES (?, ?, ?)")) {
                UUID lo = alice.compareTo(carol) < 0 ? alice : carol;
                UUID hi = alice.compareTo(carol) < 0 ? carol : alice;
                p.setObject(1, lo);
                p.setObject(2, hi);
                p.setObject(3, carol);
                assertEquals("42501", assertThrows(SQLException.class, p::executeUpdate).getSQLState());
            }
        }
        assertEquals(1, rows());
    }

    @Test
    void httpFlowAndIdor() throws Exception {
        start(false);
        HttpResponse<String> r = post(alice, "/connections/" + bob + "/request");
        assertEquals(303, r.statusCode());
        assertEquals("/connections", r.headers().firstValue("Location").orElse(null));
        // Carol nimmt Alices Anfrage an Bob an: 404, Zeile unverändert
        assertEquals(404, post(carol, "/connections/" + alice + "/accept").statusCode());
        assertEquals(404, post(carol, "/connections/" + bob + "/accept").statusCode());
        // Alice kann ihre eigene Anfrage nicht annehmen, Bob kann sie nicht zurückziehen, Alice nicht ablehnen
        assertEquals(404, post(alice, "/connections/" + bob + "/accept").statusCode());
        assertEquals(404, post(bob, "/connections/" + alice + "/withdraw").statusCode());
        assertEquals(404, post(alice, "/connections/" + bob + "/decline").statusCode());
        assertEquals(404, post(carol, "/connections/" + alice + "/decline").statusCode());
        assertEquals(404, post(carol, "/connections/" + alice + "/remove").statusCode());
        assertEquals("pending", status());
        // Seiten
        String page = get(bob, "/connections").body();
        assertTrue(page.contains("data-incoming=\"" + alice + "\""));
        assertFalse(page.contains("data-outgoing"));
        assertTrue(get(alice, "/connections").body().contains("data-outgoing=\"" + bob + "\""));
        assertFalse(get(carol, "/connections").body().contains(alice.toString()));
        assertEquals("no-store", get(bob, "/connections").headers().firstValue("Cache-Control").orElse(null));
        // Annehmen
        assertEquals(303, post(bob, "/connections/" + alice + "/accept").statusCode());
        assertEquals("accepted", status());
        assertTrue(get(alice, "/connections").body().contains("data-connected=\"" + bob + "\""));
        assertTrue(get(alice, "/connections").body().contains("/chat/" + bob));
        // Lösen
        assertEquals(404, post(carol, "/connections/" + bob + "/remove").statusCode());
        assertEquals(303, post(alice, "/connections/" + bob + "/remove").statusCode());
        assertEquals(0, rows());
        assertEquals(404, post(alice, "/connections/" + bob + "/remove").statusCode());
    }

    @Test
    void declineAndWithdrawOwnDirectionOnly() throws Exception {
        start(false);
        post(alice, "/connections/" + bob + "/request");
        assertEquals(303, post(bob, "/connections/" + alice + "/decline").statusCode());
        assertEquals(0, rows());
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement("DELETE FROM connections.cooldowns")) {
            p.executeUpdate();   // Abkühlzeit nach dem Ablehnen: hier nicht Thema
        }
        post(alice, "/connections/" + bob + "/request");
        assertEquals(303, post(alice, "/connections/" + bob + "/withdraw").statusCode());
        assertEquals(0, rows());
    }

    @Test
    void invalidTargetsAndLimits() throws Exception {
        start(false);
        assertEquals(404, post(alice, "/connections/not-a-uuid/request").statusCode());
        assertEquals(400, post(alice, "/connections/" + alice + "/request").statusCode());
        assertEquals(404, post(alice, "/connections/" + UUID.randomUUID() + "/request").statusCode());
        assertEquals(401, post(null, "/connections/" + bob + "/request").statusCode());
        // blockiert: 404, keine Zeile
        block(bob, alice);
        assertEquals(404, post(alice, "/connections/" + bob + "/request").statusCode());
        assertEquals(0, rows());
        // Limit: 200 offene ausgehende Anfragen
        UUID heavy = user("heavy");
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO auth.users (id, handle) SELECT gen_random_uuid(), 'bulk' || g FROM generate_series(1, 201) g")) {
            p.executeUpdate();
        }
        List<UUID> targets = new ArrayList<>();
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "SELECT id FROM auth.users WHERE handle LIKE 'bulk%'");
             ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                targets.add(rs.getObject(1, UUID.class));
            }
        }
        for (int i = 0; i < 200; i++) {
            assertEquals("pending", request(heavy, heavy, targets.get(i)));
        }
        assertEquals(429, post(heavy, "/connections/" + targets.get(200) + "/request").statusCode());
        assertEquals("pending", request(heavy, heavy, targets.get(0)));   // bestehende bleibt idempotent
    }

    @Test
    void profileCardRequiredForRequestWhenProfileActive() throws Exception {
        start(true);
        assertEquals(404, post(alice, "/connections/" + bob + "/request").statusCode());
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO profile.cards (user_id, display_name, city, age) VALUES (?, 'Bobby <b>', 'Wien', 30)")) {
            p.setObject(1, bob);
            p.executeUpdate();
        }
        assertEquals(303, post(alice, "/connections/" + bob + "/request").statusCode());
        String page = get(alice, "/connections").body();
        assertTrue(page.contains("Bobby &lt;b&gt;"), page);
        // Bob hat keine Karte: sein Gegenanfrage-Annehmen (accept) braucht keine, Alice zeigt Kurz-ID
        String bobPage = get(bob, "/connections").body();
        assertTrue(bobPage.contains(alice.toString().substring(0, 8)));
        assertEquals(303, post(bob, "/connections/" + alice + "/accept").statusCode());
        assertEquals("accepted", status());
    }

    @Test
    void blockEventRemovesConnectionIdempotently() throws Exception {
        start(false);
        request(alice, alice, bob);
        request(bob, bob, alice);
        assertEquals("accepted", status());
        // gefälschtes Event ohne Blockierung: nichts passiert
        emitBlocked(alice, bob);
        awaitNoEvents();
        assertEquals(1, rows());
        block(alice, bob);
        for (int i = 0; i < 2; i++) {
            probe.ctx.db().tx(alice, c -> {
                probe.ctx.events().later(new UserBlocked(alice, bob));
                return null;
            });
        }
        awaitNoEvents();
        assertEquals(0, rows());
    }

    private void emitBlocked(UUID blocker, UUID blocked) {
        probe.ctx.db().tx(blocker, c -> {
            probe.ctx.events().later(new UserBlocked(blocker, blocked));
            return null;
        });
    }

    private void awaitNoEvents() throws Exception {
        long end = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < end
                && count("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'probe.event'") > 0) {
            Thread.sleep(100);
        }
        assertEquals(0, count("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'probe.event'"));
    }

    @Test
    void openRequestLimitHoldsUnderParallelRequests() throws Exception {
        start(false);
        UUID heavy = user("heavy");
        List<UUID> targets = new ArrayList<>();
        for (int i = 0; i < 210; i++) {
            targets.add(user("t" + i));
        }
        for (int i = 0; i < 198; i++) {
            assertEquals("pending", request(heavy, heavy, targets.get(i)));
        }
        CyclicBarrier barrier = new CyclicBarrier(5);
        ExecutorService pool = Executors.newFixedThreadPool(5);
        List<Future<String>> fs = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            UUID t = targets.get(198 + i);
            fs.add(pool.submit(() -> {
                barrier.await();
                try {
                    return request(heavy, heavy, t);
                } catch (SQLException e) {
                    return e.getSQLState();
                }
            }));
        }
        int ok = 0;
        for (Future<String> f : fs) {
            String r = f.get(30, TimeUnit.SECONDS);
            if ("pending".equals(r)) {
                ok++;
            } else {
                assertEquals("YB023", r);
            }
        }
        pool.shutdownNow();
        assertEquals(2, ok);
        assertEquals(200, count("SELECT count(*) FROM connections.connections WHERE requested_by = ? AND status = 'pending'",
                heavy));
    }

    @Test
    void declineAndWithdrawStartCooldowns() throws Exception {
        start(false);
        // Ablehnen: der Anfragende darf 7 Tage nicht erneut
        post(alice, "/connections/" + bob + "/request");
        assertEquals(303, post(bob, "/connections/" + alice + "/decline").statusCode());
        HttpResponse<String> r = post(alice, "/connections/" + bob + "/request");
        assertEquals(429, r.statusCode());
        assertEquals("connections.cooldown", JSON.readTree(r.body()).path("code").asText());
        assertEquals(0, rows());
        assertEquals("YB024", sqlState(assertThrows(SQLException.class, () -> request(alice, alice, bob))));
        // Bob darf Alice weiter anfragen, und Alice kann dann annehmen (Abkühlzeit gilt nur für neue Anfragen)
        assertEquals(303, post(bob, "/connections/" + alice + "/request").statusCode());
        assertEquals(303, post(alice, "/connections/" + bob + "/accept").statusCode());
        assertEquals("accepted", status());
        // abgelaufen: wieder möglich
        post(alice, "/connections/" + bob + "/remove");
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "UPDATE connections.cooldowns SET until = now() - interval '1 second'")) {
            p.executeUpdate();
        }
        assertEquals("pending", request(alice, alice, bob));
        // Zurückziehen: 24 h für den Zurückziehenden
        assertEquals(303, post(alice, "/connections/" + bob + "/withdraw").statusCode());
        assertEquals(429, post(alice, "/connections/" + bob + "/request").statusCode());
        assertEquals(1, count("SELECT count(*) FROM connections.cooldowns WHERE from_id = ? AND to_id = ? "
                + "AND until > now() + interval '23 hours' AND until < now() + interval '25 hours'", alice, bob));
        // andere Paare sind nicht betroffen
        assertEquals(303, post(alice, "/connections/" + carol + "/request").statusCode());
    }

    @Test
    void removeOnPendingRequestIs404AndKeepsRow() throws Exception {
        start(false);
        post(alice, "/connections/" + bob + "/request");
        assertEquals(404, post(alice, "/connections/" + bob + "/remove").statusCode());
        assertEquals(404, post(bob, "/connections/" + alice + "/remove").statusCode());
        assertEquals("pending", status());
        try (Connection c = module("connections")) {
            c.setAutoCommit(false);
            as(c, alice);
            try (PreparedStatement p = c.prepareStatement("SELECT connections.remove(?, ?)")) {
                p.setObject(1, alice);
                p.setObject(2, bob);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    assertFalse(rs.getBoolean(1));
                }
            }
        }
        assertEquals("pending", status());
        assertEquals(0, count("SELECT count(*) FROM connections.cooldowns"));
    }

    @Test
    void roleCannotWriteCooldownsAndInternalFunctionsCheckCaller() throws Exception {
        start(false);
        request(alice, alice, bob);
        try (Connection c = module("connections")) {
            c.setAutoCommit(false);
            as(c, alice);
            for (String sql : List.of(
                    "INSERT INTO connections.cooldowns (from_id, to_id, until) VALUES ('" + alice + "', '" + bob
                            + "', now() + interval '1 day')",
                    "DELETE FROM connections.cooldowns",
                    "UPDATE connections.cooldowns SET until = now()")) {
                try (PreparedStatement p = c.prepareStatement(sql)) {
                    assertEquals("42501", assertThrows(SQLException.class, p::execute).getSQLState());
                }
                c.rollback();
                as(c, alice);
            }
            // withdraw/decline im Namen anderer: YB020
            try (PreparedStatement p = c.prepareStatement("SELECT connections.withdraw(?, ?)")) {
                p.setObject(1, bob);
                p.setObject(2, alice);
                assertEquals("YB020", assertThrows(SQLException.class, p::executeQuery).getSQLState());
            }
            c.rollback();
            as(c, alice);
            try (PreparedStatement p = c.prepareStatement("SELECT connections.forget(?)")) {
                p.setObject(1, bob);
                assertEquals("YB020", assertThrows(SQLException.class, p::executeQuery).getSQLState());
            }
        }
        assertEquals("pending", status());
    }

    @Test
    void purgeCooldownsFunctionRemovesOnlyExpired() throws Exception {
        start(false);
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO connections.cooldowns (from_id, to_id, until) VALUES (?, ?, now() - interval '1 day'), "
                        + "(?, ?, now() + interval '1 day')")) {
            p.setObject(1, alice);
            p.setObject(2, bob);
            p.setObject(3, bob);
            p.setObject(4, carol);
            p.executeUpdate();
        }
        try (Connection c = module("connections"); PreparedStatement p = c.prepareStatement(
                "SELECT connections.purge_cooldowns()"); ResultSet rs = p.executeQuery()) {
            rs.next();
            assertEquals(1, rs.getInt(1));
        }
        assertEquals(1, count("SELECT count(*) FROM connections.cooldowns"));
    }

    /** Sammelt Text-Frames eines WebSockets. */
    private static final class Frames implements WebSocket.Listener {
        final BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        private final StringBuilder part = new StringBuilder();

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

    private Frames connect(UUID user) {
        Frames f = new Frames();
        http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
                .header("Origin", ORIGIN).header("X-Test-User", user.toString())
                .buildAsync(URI.create("ws://localhost:" + kernel.port() + "/ws"), f).join();
        return f;
    }

    private static JsonNode next(Frames f) throws Exception {
        String s = f.frames.poll(5, TimeUnit.SECONDS);
        assertNotNull(s, "kein Frame");
        return JSON.readTree(s);
    }

    @Test
    void webSocketNotifiesRequestAndMatchOnce() throws Exception {
        start(false);
        Frames fb = connect(bob);
        Frames fa = connect(alice);
        post(alice, "/connections/" + bob + "/request");
        JsonNode m = next(fb);
        assertEquals("connections.request", m.path("type").asText());
        assertEquals(alice.toString(), m.path("data").path("from").asText());
        post(alice, "/connections/" + bob + "/request");   // idempotent: nichts
        post(bob, "/connections/" + alice + "/accept");
        JsonNode mb = next(fb);
        JsonNode ma = next(fa);
        assertEquals("connections.match", mb.path("type").asText());
        assertEquals(alice.toString(), mb.path("data").path("with").asText());
        assertEquals("connections.match", ma.path("type").asText());
        assertEquals(bob.toString(), ma.path("data").path("with").asText());
        Thread.sleep(300);
        assertTrue(fb.frames.isEmpty() && fa.frames.isEmpty());
    }

    @Test
    void gdprExportAndDeleteAreIdempotent() throws Exception {
        start(false);
        request(alice, alice, bob);
        request(carol, carol, alice);
        request(alice, alice, carol);
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO connections.cooldowns (from_id, to_id, until) VALUES (?, ?, now() + interval '1 day')")) {
            p.setObject(1, bob);
            p.setObject(2, alice);
            p.executeUpdate();
        }
        ConnectionsGdpr hook = new ConnectionsGdpr();
        try (Connection c = module("connections")) {
            c.setAutoCommit(false);
            as(c, alice);
            JsonNode export = hook.export(alice, c);
            assertEquals(2, export.path("connections").size());
            assertEquals(1, export.path("cooldowns").size());
            assertTrue(export.path("cooldowns").get(0).path("until").asText().length() > 10);
            hook.delete(alice, null, c);
            hook.delete(alice, null, c);
            c.commit();
        }
        assertEquals(0, rows());
        assertEquals(0, count("SELECT count(*) FROM connections.connections WHERE a_id = ? OR b_id = ?", alice, alice));
        assertEquals(0, count("SELECT count(*) FROM connections.cooldowns"));
    }

    /** related_ids als Rolle connections mit app.user_id = caller: alle Ids des Users, die discover ausschließen soll. */
    private List<UUID> relatedIds(UUID caller, UUID of) throws SQLException {
        try (Connection c = module("connections")) {
            c.setAutoCommit(false);
            as(c, caller);
            try (PreparedStatement p = c.prepareStatement("SELECT connections.related_ids(?) ORDER BY 1")) {
                p.setObject(1, of);
                List<UUID> out = new ArrayList<>();
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getObject(1, UUID.class));
                    }
                }
                c.commit();
                return out;
            }
        }
    }

    @Test
    void relatedIdsListsAcceptedAndOwnOutgoingOnlyForTheCaller() throws Exception {
        start(false);
        UUID dave = user("dave");
        UUID erin = user("erin");
        request(alice, alice, bob);
        request(bob, bob, alice);              // alice-bob: accepted
        request(alice, alice, carol);          // alice -> carol: ausgehend, offen
        request(dave, dave, alice);            // dave -> alice: eingehend, offen (zählt nicht)
        request(erin, erin, bob);              // erin -> bob: fremd
        assertEquals(Set.of(bob, carol), Set.copyOf(relatedIds(alice, alice)));
        assertEquals(List.of(alice), relatedIds(bob, bob));   // erin -> bob ist für bob eingehend
        assertEquals(List.of(), relatedIds(erin, alice));    // fremder User der tx: leer
        assertEquals(List.of(), relatedIds(alice, bob));
        assertEquals(List.of(), relatedIds(null, alice));    // ohne User der tx: leer
        assertEquals(List.of(bob), relatedIds(erin, erin));
    }
}
