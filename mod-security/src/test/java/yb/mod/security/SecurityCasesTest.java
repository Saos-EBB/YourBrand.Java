package yb.mod.security;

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
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Fälle, Meldungen, Strikes, Sperren, Owner-Schutz, Append-only (Vertrag PR B). */
class SecurityCasesTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CFG = "{\"categories\":{\"spam\":\"normal\",\"drohung\":\"perma\"},"
            + "\"strikes\":{\"count\":3,\"days\":90,\"banDays\":7}}";

    /** Fremdes Modul mit Eintrag für create_case in dbUses. */
    static final class Probe implements Module {
        final java.util.concurrent.atomic.AtomicReference<ModuleContext> ctx = new java.util.concurrent.atomic.AtomicReference<>();

        @Override
        public String name() {
            return "probe";
        }

        @Override
        public java.util.Set<String> uses() {
            return java.util.Set.of("security");
        }

        @Override
        public java.util.Set<String> dbUses() {
            return java.util.Set.of("security.create_case(text, text, text, uuid, uuid, uuid, jsonb)");
        }

        @Override
        public void start(ModuleContext c) {
            ctx.set(c);
        }
    }

    Kernel kernel;
    HttpClient http;
    Probe probe = new Probe();
    SecurityModule security;
    UUID alice;
    UUID bob;
    UUID owner;

    @BeforeEach
    void reset() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        security = new SecurityModule();
        probe = new Probe();
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
    }

    private void start(String securityJson) throws Exception {
        TenantConfig b = tenant("dev", List.of("auth", "security", "probe"));
        Map<String, JsonNode> cfg = securityJson == null ? Map.of() : Map.of("security", JSON.readTree(securityJson));
        TenantConfig t = new TenantConfig(b.slug(), b.name(), b.http(), b.db(), b.jobs(), b.ws(), b.texts(), b.modules(), cfg);
        kernel = TestKernel.start(t, secrets(), crypto(), null, List.<Module>of(new StubAuth(), security, probe));
        alice = user("alice", "user");
        bob = user("bob", "user");
        owner = user("owner", "owner");
    }

    private UUID user(String handle, String role) throws Exception {
        UUID id = UUID.randomUUID();
        update("INSERT INTO auth.users (id, handle, role) VALUES (?, ?, ?)", id, handle, role);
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
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private HttpResponse<String> report(UUID as, Map<String, String> form) throws Exception {
        StringBuilder sb = new StringBuilder();
        form.forEach((k, v) -> sb.append(sb.length() == 0 ? "" : "&").append(k).append('=')
                .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + "/security/report"))
                .header("Origin", ORIGIN).header("Accept", "application/problem+json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(sb.toString()));
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> whoami(UUID as) throws Exception {
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + "/security/blocks"))
                .header("Accept", "text/html").header("X-Test-User", as.toString()).GET().build();
        return http.send(r, HttpResponse.BodyHandlers.ofString());
    }

    private Map<String, String> form(UUID subject, String category) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("module", "chat");
        m.put("subject_id", subject.toString());
        m.put("category", category);
        return m;
    }

    private UUID newCase(UUID subject, String category) {
        return security.moderation().createCase("report", category, "chat", null, subject, alice, "{}");
    }

    @Test
    void reportCreatesCase() throws Exception {
        start(CFG);
        Map<String, String> f = form(bob, "spam");
        f.put("ref_id", UUID.randomUUID().toString());
        f.put("note", "nervig");
        HttpResponse<String> r = report(alice, f);
        assertEquals(201, r.statusCode());
        UUID id = UUID.fromString(JSON.readTree(r.body()).path("id").asText());
        assertEquals(1, count("SELECT count(*) FROM security.cases WHERE id = ? AND kind = 'report' AND category = 'spam' "
                + "AND module = 'chat' AND source = 'security' AND status = 'open' AND subject_id = ? AND reporter_id = ? "
                + "AND details->>'note' = 'nervig'", id, bob, alice));
        assertEquals(1, count("SELECT count(*) FROM security.case_events WHERE case_id = ? AND action = 'created' AND actor_id = ?",
                id, alice));
    }

    @Test
    void reportValidation() throws Exception {
        start(CFG);
        assertEquals(401, report(null, form(bob, "spam")).statusCode());
        assertEquals(400, report(alice, form(bob, "unknown")).statusCode());
        Map<String, String> badModule = form(bob, "spam");
        badModule.put("module", "Chat!");
        assertEquals(400, report(alice, badModule).statusCode());
        Map<String, String> badSubject = form(bob, "spam");
        badSubject.put("subject_id", "nope");
        assertEquals(400, report(alice, badSubject).statusCode());
        Map<String, String> longNote = form(bob, "spam");
        longNote.put("note", "x".repeat(1001));
        assertEquals(400, report(alice, longNote).statusCode());
        HttpResponse<String> self = report(alice, form(alice, "spam"));
        assertEquals(400, self.statusCode());
        assertEquals("security.report_self", JSON.readTree(self.body()).path("code").asText());
        HttpResponse<String> nf = report(alice, form(UUID.randomUUID(), "spam"));
        assertEquals(404, nf.statusCode());
        assertEquals("security.not_found", JSON.readTree(nf.body()).path("code").asText());
        assertEquals(0, count("SELECT count(*) FROM security.cases"));
    }

    @Test
    void reportRateLimitTenPerDay() throws Exception {
        start(CFG);
        for (int i = 0; i < 10; i++) {
            assertEquals(201, report(alice, form(bob, "spam")).statusCode());
        }
        HttpResponse<String> r = report(alice, form(bob, "spam"));
        assertEquals(429, r.statusCode());
        assertEquals("security.rate_limited", JSON.readTree(r.body()).path("code").asText());
        assertEquals(201, report(bob, form(alice, "spam")).statusCode());   // pro User
        update("UPDATE security.cases SET created_at = now() - interval '25 hours' WHERE reporter_id = ?", alice);
        assertEquals(201, report(alice, form(bob, "spam")).statusCode());
    }

    @Test
    void threeStrikesGiveTempBanAndKillSessions() throws Exception {
        start(CFG);
        update("INSERT INTO auth.sessions (token_hash, user_id) VALUES ('\\x01', ?)", bob);
        assertEquals(200, whoami(bob).statusCode());
        assertTrue(security.moderation().strike(bob, newCase(bob, "spam"), owner, "r1").isEmpty());
        assertTrue(security.moderation().strike(bob, newCase(bob, "spam"), owner, "r2").isEmpty());
        assertEquals(0, count("SELECT count(*) FROM security.bans"));
        Optional<Instant> until = security.moderation().strike(bob, newCase(bob, "spam"), owner, "r3");
        assertTrue(until.isPresent());
        assertTrue(until.get().isAfter(Instant.now().plusSeconds(6 * 86400)));
        assertTrue(until.get().isBefore(Instant.now().plusSeconds(8 * 86400)));
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ? AND until IS NOT NULL", bob));
        assertEquals(1, count("SELECT count(*) FROM auth.users WHERE id = ? AND banned_until > now()", bob));
        assertEquals(0, count("SELECT count(*) FROM auth.sessions WHERE user_id = ?", bob));
        assertEquals(401, whoami(bob).statusCode());
    }

    @Test
    void strikesOutsideWindowDoNotCountAndSameCaseOnce() throws Exception {
        start(CFG);
        UUID c1 = newCase(bob, "spam");
        security.moderation().strike(bob, c1, owner, "r");
        security.moderation().strike(bob, c1, owner, "again");
        assertEquals(1, count("SELECT count(*) FROM security.strikes WHERE user_id = ?", bob));
        assertEquals(1, count("SELECT count(*) FROM security.case_events WHERE case_id = ? AND action = 'strike'", c1));
        security.moderation().strike(bob, newCase(bob, "spam"), owner, "r");
        update("UPDATE security.strikes SET at = now() - interval '100 days' WHERE user_id = ?", bob);
        assertTrue(security.moderation().strike(bob, newCase(bob, "spam"), owner, "r").isEmpty());
        assertEquals(0, count("SELECT count(*) FROM security.bans"));
    }

    @Test
    void permaCategoryBansImmediately() throws Exception {
        start(CFG);
        update("INSERT INTO auth.sessions (token_hash, user_id) VALUES ('\\x02', ?)", bob);
        Optional<Instant> until = security.moderation().strike(bob, newCase(bob, "drohung"), owner, "drohung");
        assertEquals(Optional.of(Instant.MAX), until);
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ? AND until IS NULL", bob));
        assertEquals(1, count("SELECT count(*) FROM auth.users WHERE id = ? AND banned_until = 'infinity'", bob));
        assertEquals(0, count("SELECT count(*) FROM auth.sessions WHERE user_id = ?", bob));
        assertEquals(401, whoami(bob).statusCode());
    }

    @Test
    void permanentWinsOverTempAndShorterNeverShortens() throws Exception {
        start(CFG);
        UUID c = newCase(bob, "spam");
        security.moderation().ban(bob, c, Instant.now().plusSeconds(10 * 86400), owner, "long");
        security.moderation().ban(bob, c, Instant.now().plusSeconds(86400), owner, "short");
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE until > now() + interval '9 days'"));
        assertEquals(1, count("SELECT count(*) FROM auth.users WHERE id = ? AND banned_until > now() + interval '9 days'", bob));
        security.moderation().ban(bob, c, null, owner, "perma");
        security.moderation().ban(bob, c, Instant.now().plusSeconds(86400), owner, "temp");
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ? AND until IS NULL", bob));
        assertEquals(5, count("SELECT count(*) FROM security.case_events WHERE case_id = ?", c));
    }

    @Test
    void ownerCannotBeBannedOrStruckAndNothingIsWritten() throws Exception {
        start(CFG);
        UUID c = newCase(owner, "drohung");
        ApiError e = assertThrows(ApiError.class, () -> security.moderation().ban(owner, c, null, alice, "x"));
        assertEquals(409, e.status());
        ApiError e2 = assertThrows(ApiError.class, () -> security.moderation().strike(owner, c, alice, "x"));
        assertEquals(409, e2.status());
        assertEquals(0, count("SELECT count(*) FROM security.bans"));
        assertEquals(0, count("SELECT count(*) FROM security.strikes"));
        assertEquals(1, count("SELECT count(*) FROM auth.users WHERE id = ? AND banned_until IS NULL", owner));
        assertEquals(1, count("SELECT count(*) FROM security.case_events WHERE case_id = ?", c));
    }

    @Test
    void unknownUserIs404() throws Exception {
        start(CFG);
        UUID c = newCase(bob, "spam");
        ApiError e = assertThrows(ApiError.class, () -> security.moderation().ban(UUID.randomUUID(), c, null, alice, "x"));
        assertEquals(404, e.status());
        ApiError e2 = assertThrows(ApiError.class, () -> security.moderation().strike(UUID.randomUUID(), c, alice, "x"));
        assertEquals(404, e2.status());
    }

    @Test
    void caseEventsAreAppendOnly() throws Exception {
        start(CFG);
        newCase(bob, "spam");
        for (String sql : new String[] {"UPDATE security.case_events SET reason = 'x'", "DELETE FROM security.case_events",
                "TRUNCATE security.case_events"}) {
            SQLException ex = assertThrows(SQLException.class, () -> update(sql), sql);
            assertEquals("YB014", ex.getSQLState());
        }
        assertEquals(1, count("SELECT count(*) FROM security.case_events"));
    }

    @Test
    void createCaseValidatesAndSourceIsSessionUser() throws Exception {
        start(CFG);
        for (String[] bad : new String[][] {{"nope", "chat"}, {"report", "Chat"}, {"report", "x"}}) {
            assertThrows(RuntimeException.class,
                    () -> security.moderation().createCase(bad[0], "spam", bad[1], null, bob, alice, "{}"), bad[0] + bad[1]);
        }
        assertEquals(0, count("SELECT count(*) FROM security.cases"));
        newCase(bob, "spam");
        assertEquals(1, count("SELECT count(*) FROM security.cases WHERE source = 'security'"));
    }

    @Test
    void gdprDeleteKeepsCasesAndExportHidesReporter() throws Exception {
        start(CFG);
        UUID c = security.moderation().createCase("report", "spam", "chat", null, bob, alice, "{\"note\":\"geheim\"}");
        security.moderation().strike(bob, c, owner, "r");
        try (Connection conn = superuser()) {
            JsonNode exp = new SecurityGdpr().export(bob, conn);
            assertEquals(1, exp.path("cases_against").size());
            assertFalse(exp.toString().contains(alice.toString()));
            assertFalse(exp.toString().contains("geheim"));
            JsonNode mine = new SecurityGdpr().export(alice, conn);
            assertEquals(1, mine.path("reports").size());
            assertEquals(c.toString(), mine.path("reports").get(0).path("case_id").asText());
            assertEquals("geheim", mine.path("reports").get(0).path("note").asText());
            assertEquals(1, exp.path("strikes").size());
            assertEquals(c.toString(), exp.path("strikes").get(0).path("case_id").asText());
            assertNotNull(exp.path("strikes").get(0).path("at").asText());
            assertFalse(exp.path("strikes").toString().contains(alice.toString()));
        }
        new SecurityGdpr().delete(bob, new yb.kernel.gdpr.DeleteOptions(true), superuserConn());
        assertEquals(1, count("SELECT count(*) FROM security.cases"));
        assertEquals(1, count("SELECT count(*) FROM security.strikes"));
    }

    private Connection superuserConn() throws Exception {
        Connection c = superuser();
        c.setAutoCommit(true);
        return c;
    }

    @Test
    void badConfigIsStartError() throws Exception {
        for (String bad : new String[] {"{\"categories\":{\"Spam\":\"normal\"}}", "{\"categories\":{\"spam\":\"hard\"}}",
                "{\"strikes\":{\"count\":0}}", "{\"strikes\":{\"days\":-1}}", "{\"strikes\":{\"banDays\":\"x\"}}", "{\"strikes\":{\"cnt\":3}}", "{\"stikes\":{}}"}) {
            resetDb();
            assertThrows(ModuleException.class, () -> start(bad), bad);
            kernel = null;
        }
    }


    private Connection openAsSuperuser() throws Exception {
        Connection c = superuser();
        c.setAutoCommit(true);
        return c;
    }

    private UUID probeCase(String kind, UUID subject, UUID reporter) {
        return probe.ctx.get().db().tx(null, c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT security.create_case(?, 'spam', 'probe', NULL, ?::uuid, ?::uuid, '{}'::jsonb)")) {
                p.setString(1, kind);
                p.setObject(2, subject);
                p.setObject(3, reporter);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    return rs.getObject(1, UUID.class);
                }
            }
        });
    }

    @Test
    void foreignModuleMayOnlyCreateMediaReviewAndFilterHitWithoutReporter() throws Exception {
        start(CFG);
        for (String kind : new String[] {"report", "admin_action"}) {
            assertThrows(RuntimeException.class, () -> probeCase(kind, bob, null), kind);
        }
        assertThrows(RuntimeException.class, () -> probeCase("media_review", bob, alice));
        assertThrows(RuntimeException.class, () -> probeCase("filter_hit", bob, alice));
        assertEquals(0, count("SELECT count(*) FROM security.cases"));
        UUID id = probeCase("media_review", bob, null);
        assertEquals(1, count("SELECT count(*) FROM security.cases WHERE id = ? AND source = 'probe' AND reporter_id IS NULL", id));
        assertNotNull(probeCase("filter_hit", bob, null));
        // der Port prüft den User: unbekannter Betroffener ergibt YB011
        RuntimeException e = assertThrows(RuntimeException.class, () -> probeCase("media_review", UUID.randomUUID(), null));
        assertTrue(e.getCause() instanceof SQLException s && "YB011".equals(s.getSQLState()), String.valueOf(e.getCause()));
    }

    @Test
    void createCaseChecksSubjectAndReporterExist() throws Exception {
        start(CFG);
        ApiError e = assertThrows(ApiError.class, () -> security.moderation()
                .createCase("report", "spam", "chat", null, UUID.randomUUID(), alice, "{}"));
        assertEquals(404, e.status());
        // Melder unbekannt: tx-User ist egal, der Port prüft reporter_id
        ApiError e2 = assertThrows(ApiError.class, () -> security.moderation()
                .createCase("report", "spam", "chat", null, bob, UUID.randomUUID(), "{}"));
        assertEquals(404, e2.status());
        ApiError e3 = assertThrows(ApiError.class, () -> security.moderation()
                .createCase("bogus", "spam", "chat", null, bob, alice, "{}"));
        assertEquals(400, e3.status());
        assertEquals(0, count("SELECT count(*) FROM security.cases"));
    }

    @Test
    void parallelStrikesCannotSlipUnderTheThreshold() throws Exception {
        start(CFG);
        security.moderation().strike(bob, newCase(bob, "spam"), owner, "vorher");
        UUID c1 = newCase(bob, "spam");
        UUID c2 = newCase(bob, "spam");
        java.util.concurrent.CyclicBarrier go = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            List<java.util.concurrent.Future<Optional<Instant>>> fs = new java.util.ArrayList<>();
            for (UUID c : List.of(c1, c2)) {
                fs.add(pool.submit(() -> {
                    go.await();
                    return security.moderation().strike(bob, c, owner, "parallel");
                }));
            }
            int bans = 0;
            for (var f : fs) {
                if (f.get(30, java.util.concurrent.TimeUnit.SECONDS).isPresent()) {
                    bans++;
                }
            }
            assertTrue(bans >= 1, "mindestens einer der beiden Strikes löst die Sperre aus");
        } finally {
            pool.shutdownNow();
        }
        assertEquals(3, count("SELECT count(*) FROM security.strikes WHERE user_id = ?", bob));
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ? AND until IS NOT NULL", bob));
    }

    @Test
    void strikeMustMatchCaseSubject() throws Exception {
        start(CFG);
        UUID againstBob = newCase(bob, "spam");
        ApiError e = assertThrows(ApiError.class, () -> security.moderation().strike(alice, againstBob, owner, "x"));
        assertEquals(400, e.status());
        assertEquals("security.case_mismatch", e.code());
        assertEquals(0, count("SELECT count(*) FROM security.strikes"));
        try (Connection c = openAsSuperuser(); PreparedStatement p = c.prepareStatement(
                "SELECT security.add_strike(?, NULL::uuid, NULL::uuid, 'x', false, 3, 90, 7)")) {
            p.setObject(1, bob);
            SQLException ex = assertThrows(SQLException.class, p::executeQuery);
            assertEquals("YB012", ex.getSQLState());
        }
        // Fall ohne Betroffenen passt zu keinem User
        UUID noSubject = probe.ctx.get().db().tx(null, c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT security.create_case('filter_hit', 'spam', 'probe', NULL, NULL, NULL, '{}'::jsonb)");
                 ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        });
        assertEquals("security.case_mismatch",
                assertThrows(ApiError.class, () -> security.moderation().strike(bob, noSubject, owner, "x")).code());
    }

    @Test
    void banNeedsCaseAndFutureUntil() throws Exception {
        start(CFG);
        UUID c = newCase(bob, "spam");
        ApiError noCase = assertThrows(ApiError.class, () -> security.moderation().ban(bob, null, null, owner, "x"));
        assertEquals(400, noCase.status());
        assertEquals("security.bad_request", noCase.code());
        ApiError past = assertThrows(ApiError.class,
                () -> security.moderation().ban(bob, c, Instant.now().minusSeconds(60), owner, "x"));
        assertEquals("security.bad_request", past.code());
        UUID other = newCase(alice, "spam");
        ApiError mismatch = assertThrows(ApiError.class,
                () -> security.moderation().ban(bob, other, Instant.now().plusSeconds(3600), owner, "x"));
        assertEquals(400, mismatch.status());
        assertEquals("security.case_mismatch", mismatch.code());
        assertEquals(0, count("SELECT count(*) FROM security.bans"));
        assertEquals(1, count("SELECT count(*) FROM auth.users WHERE id = ? AND banned_until IS NULL", bob));
        security.moderation().ban(bob, c, Instant.now().plusSeconds(3600), owner, "ok");
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ?", bob));
    }

    /** Test-Client: merkt sich den Close-Code. */
    private static final class Sock implements java.net.http.WebSocket.Listener {
        final java.util.concurrent.CompletableFuture<Integer> closed = new java.util.concurrent.CompletableFuture<>();
        final java.util.concurrent.CompletableFuture<Void> open = new java.util.concurrent.CompletableFuture<>();
        java.net.http.WebSocket socket;

        @Override
        public void onOpen(java.net.http.WebSocket ws) {
            open.complete(null);
            ws.request(1);
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onClose(java.net.http.WebSocket ws, int code, String reason) {
            closed.complete(code);
            return null;
        }
    }

    private Sock connect(UUID user) {
        Sock s = new Sock();
        s.socket = http.newWebSocketBuilder().header("Origin", ORIGIN).header("X-Test-User", user.toString())
                .buildAsync(URI.create("ws://localhost:" + kernel.port() + "/ws"), s).join();
        return s;
    }

    @Test
    void banClosesWebSocketsButFailedBanDoesNot() throws Exception {
        start(CFG);
        Sock victim = connect(bob);
        Sock protectedOwner = connect(owner);
        victim.open.get(5, java.util.concurrent.TimeUnit.SECONDS);
        protectedOwner.open.get(5, java.util.concurrent.TimeUnit.SECONDS);
        UUID ownerCase = newCase(owner, "drohung");
        assertThrows(ApiError.class, () -> security.moderation().ban(owner, ownerCase, null, alice, "x"));
        assertThrows(java.util.concurrent.TimeoutException.class, () -> protectedOwner.closed.get(1, java.util.concurrent.TimeUnit.SECONDS));
        security.moderation().ban(bob, newCase(bob, "spam"), null, owner, "perma");
        assertEquals(1000, victim.closed.get(5, java.util.concurrent.TimeUnit.SECONDS));
        assertFalse(protectedOwner.closed.isDone());
        protectedOwner.socket.abort();
    }

    @Test
    void defaultsApply() throws Exception {
        start(null);
        assertEquals(201, report(alice, form(bob, "spam")).statusCode());
        assertEquals(400, report(alice, form(bob, "drohung")).statusCode());
        assertNotNull(security.moderation());
    }
}
