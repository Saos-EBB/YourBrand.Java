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
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.GdprService;
import yb.kernel.http.ApiError;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.io.ByteArrayInputStream;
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
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Fälle, Meldungen, Strikes, Sperren, DSGVO (Vertrag PR B). */
class SecurityCasesSpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CREATE_CASE = "security.create_case(text, text, text, uuid, uuid, uuid, jsonb)";
    private static final String CFG = "{\"categories\":{\"spam\":\"normal\",\"belaestigung\":\"normal\",\"drohung\":\"perma\"}}";

    /** Modul, das den Port create_case über seine eigene Rolle nutzt. */
    static final class Reporter implements Module {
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
        public Set<String> dbUses() {
            return Set.of(CREATE_CASE);
        }

        @Override
        public void start(ModuleContext c) {
            ctx.set(c);
        }
    }

    Kernel kernel;
    HttpClient http;
    Reporter probe;
    SecurityModule security;
    UUID alice;
    UUID bob;
    UUID carol;
    UUID owner;

    @BeforeEach
    void reset() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        probe = new Reporter();
        security = new SecurityModule();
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
        carol = user("carol", "user");
        owner = user("owner", "owner");
    }

    private UUID user(String handle, String role) throws Exception {
        UUID id = UUID.randomUUID();
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO auth.users (id, handle, role) VALUES (?, ?, ?)")) {
            p.setObject(1, id);
            p.setString(2, handle + "_" + id.toString().substring(0, 6));
            p.setString(3, role);
            p.executeUpdate();
        }
        return id;
    }

    private void session(UUID user) throws Exception {
        update("INSERT INTO auth.sessions (token_hash, user_id) VALUES (?, ?)",
                UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8), user);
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
        return Math.toIntExact(scalar(Long.class, sql, args));
    }

    private <T> T scalar(Class<T> type, String sql, Object... args) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                p.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = p.executeQuery()) {
                assertTrue(rs.next(), sql);
                return rs.getObject(1, type);
            }
        }
    }

    private UUID newCase(String category, UUID subject, UUID reporter) throws Exception {
        // 'report' darf nur die Rolle security anlegen (create_case-Härtung), also über Moderation
        return security.moderation().createCase("report", category, "chat", null, subject, reporter, "{}");
    }

    private HttpResponse<String> report(UUID as, Map<String, String> form, boolean origin) throws Exception {
        StringBuilder body = new StringBuilder();
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (body.length() > 0) {
                body.append('&');
            }
            body.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + "/security/report"))
                .header("Accept", "application/problem+json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (origin) {
            b.header("Origin", ORIGIN);
        }
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> report(UUID as, Map<String, String> form) throws Exception {
        return report(as, form, true);
    }

    private static Map<String, String> form(String module, UUID subject, String category) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("module", module);
        m.put("subject_id", subject.toString());
        m.put("category", category);
        return m;
    }

    private HttpResponse<String> getAs(UUID as, String path) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", "application/problem+json");
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void assertError(HttpResponse<String> r, int status, String code) throws Exception {
        assertEquals(status, r.statusCode(), r.body());
        assertEquals(code, JSON.readTree(r.body()).path("code").asText(), r.body());
    }

    private static long secondsBetween(Instant a, Instant b) {
        return Math.abs(Duration.between(a, b).toSeconds());
    }

    // ---- Melden ----

    @Test
    void reportCreatesCaseAndCreatedEvent() throws Exception {
        start(CFG);
        UUID ref = UUID.randomUUID();
        Map<String, String> f = form("chat", bob, "spam");
        f.put("ref_id", ref.toString());
        f.put("note", "nervt");
        HttpResponse<String> r = report(alice, f);
        assertEquals(201, r.statusCode(), r.body());
        UUID id = UUID.fromString(JSON.readTree(r.body()).path("id").asText());

        assertEquals(1, count("SELECT count(*) FROM security.cases"));
        assertEquals("report", scalar(String.class, "SELECT kind FROM security.cases WHERE id = ?", id));
        assertEquals("open", scalar(String.class, "SELECT status FROM security.cases WHERE id = ?", id));
        assertEquals("security", scalar(String.class, "SELECT source FROM security.cases WHERE id = ?", id));
        assertEquals("spam", scalar(String.class, "SELECT category FROM security.cases WHERE id = ?", id));
        assertEquals("chat", scalar(String.class, "SELECT module FROM security.cases WHERE id = ?", id));
        assertEquals(ref, scalar(UUID.class, "SELECT ref_id FROM security.cases WHERE id = ?", id));
        assertEquals(bob, scalar(UUID.class, "SELECT subject_id FROM security.cases WHERE id = ?", id));
        assertEquals(alice, scalar(UUID.class, "SELECT reporter_id FROM security.cases WHERE id = ?", id));
        assertEquals("nervt", scalar(String.class, "SELECT details->>'note' FROM security.cases WHERE id = ?", id));
        assertEquals(1, count("SELECT count(*) FROM security.case_events WHERE case_id = ?", id));
        assertEquals("created", scalar(String.class, "SELECT action FROM security.case_events WHERE case_id = ?", id));
        assertEquals(alice, scalar(UUID.class, "SELECT actor_id FROM security.case_events WHERE case_id = ?", id));
    }

    @Test
    void reportWithoutRefIdAndNoteWorks() throws Exception {
        start(CFG);
        assertEquals(201, report(alice, form("chat", bob, "belaestigung")).statusCode());
        assertEquals(1, count("SELECT count(*) FROM security.cases WHERE ref_id IS NULL"));
    }

    @Test
    void reportValidation() throws Exception {
        start(CFG);
        assertError(report(alice, form("Bad Module", bob, "spam")), 400, "security.bad_request");
        assertError(report(alice, form("x", bob, "spam")), 400, "security.bad_request");
        assertError(report(alice, form("chat", bob, "unbekannt")), 400, "security.bad_request");
        Map<String, String> f = form("chat", bob, "spam");
        f.put("subject_id", "kein-uuid");
        assertError(report(alice, f), 400, "security.bad_request");
        f = form("chat", bob, "spam");
        f.put("ref_id", "kein-uuid");
        assertError(report(alice, f), 400, "security.bad_request");
        f = form("chat", bob, "spam");
        f.remove("subject_id");
        assertError(report(alice, f), 400, "security.bad_request");
        f = form("chat", bob, "spam");
        f.remove("category");
        assertError(report(alice, f), 400, "security.bad_request");
        f = form("chat", bob, "spam");
        f.put("note", "a".repeat(1001));
        assertError(report(alice, f), 400, "security.bad_request");
        assertEquals(0, count("SELECT count(*) FROM security.cases"));
    }

    @Test
    void noteLimitCountsCodePoints() throws Exception {
        start(CFG);
        Map<String, String> f = form("chat", bob, "spam");
        f.put("note", "😀".repeat(1000)); // 1000 Code Points, 2000 UTF-16-Einheiten
        assertEquals(201, report(alice, f).statusCode());
        f.put("note", "😀".repeat(1001));
        assertError(report(alice, f), 400, "security.bad_request");
        Map<String, String> g = form("chat", bob, "spam");
        g.put("note", "a".repeat(1000));
        assertEquals(201, report(alice, g).statusCode());
    }

    @Test
    void reportSelfIs400() throws Exception {
        start(CFG);
        assertError(report(alice, form("chat", alice, "spam")), 400, "security.report_self");
        assertEquals(0, count("SELECT count(*) FROM security.cases"));
    }

    @Test
    void reportUnknownOrDeletedSubjectIs404() throws Exception {
        start(CFG);
        assertError(report(alice, form("chat", UUID.randomUUID(), "spam")), 404, "security.not_found");
        update("UPDATE auth.users SET deleted_at = now() WHERE id = ?", carol);
        assertError(report(alice, form("chat", carol, "spam")), 404, "security.not_found");
        assertEquals(0, count("SELECT count(*) FROM security.cases"));
    }

    @Test
    void eleventhReportWithin24hIs429() throws Exception {
        start(CFG);
        for (int i = 0; i < 10; i++) {
            assertEquals(201, report(alice, form("chat", bob, "spam")).statusCode(), "Meldung " + (i + 1));
        }
        assertError(report(alice, form("chat", bob, "spam")), 429, "security.rate_limited");
        assertEquals(10, count("SELECT count(*) FROM security.cases"));
        // Limit gilt pro User
        assertEquals(201, report(carol, form("chat", bob, "spam")).statusCode());
        // Rate-Limit kommt vor der Feldprüfung
        assertError(report(alice, form("Bad Module", bob, "spam")), 429, "security.rate_limited");
    }

    @Test
    void reportsOlderThan24hDoNotCount() throws Exception {
        start(CFG);
        for (int i = 0; i < 10; i++) {
            assertEquals(201, report(alice, form("chat", bob, "spam")).statusCode());
        }
        update("UPDATE security.cases SET created_at = now() - interval '25 hours' WHERE reporter_id = ?", alice);
        assertEquals(201, report(alice, form("chat", bob, "spam")).statusCode());
    }

    @Test
    void reportWithoutPrincipalIs401() throws Exception {
        start(CFG);
        assertEquals(401, report(null, form("chat", bob, "spam")).statusCode());
        assertEquals(0, count("SELECT count(*) FROM security.cases"));
    }

    @Test
    void reportWithoutOriginIs403Csrf() throws Exception {
        start(CFG);
        assertError(report(alice, form("chat", bob, "spam"), false), 403, "http.csrf");
        assertEquals(0, count("SELECT count(*) FROM security.cases"));
    }

    // ---- Port create_case ----

    @Test
    void createCaseViaSuperuserSetsSourceAndEvent() throws Exception {
        start(CFG);
        UUID id = scalar(UUID.class,
                "SELECT security.create_case('filter_hit', 'spam', 'chat', NULL, ?, NULL, '{\"w\":1}'::jsonb)", bob);
        String su = scalar(String.class, "SELECT session_user");
        assertEquals(su, scalar(String.class, "SELECT source FROM security.cases WHERE id = ?", id));
        assertEquals("filter_hit", scalar(String.class, "SELECT kind FROM security.cases WHERE id = ?", id));
        assertEquals("open", scalar(String.class, "SELECT status FROM security.cases WHERE id = ?", id));
        assertEquals("created", scalar(String.class, "SELECT action FROM security.case_events WHERE case_id = ?", id));
        assertNull(scalar(UUID.class, "SELECT actor_id FROM security.case_events WHERE case_id = ?", id));
    }

    @Test
    void createCaseViaModuleRoleRecordsThatRoleAsSource() throws Exception {
        start(CFG);
        UUID id = probe.ctx.get().db().tx(alice, c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT security.create_case('media_review', 'spam', 'probe', NULL, ?, NULL, '{}'::jsonb)")) {
                p.setObject(1, bob);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    return rs.getObject(1, UUID.class);
                }
            }
        });
        assertEquals("probe", scalar(String.class, "SELECT source FROM security.cases WHERE id = ?", id));
        assertEquals("media_review", scalar(String.class, "SELECT kind FROM security.cases WHERE id = ?", id));
        assertEquals("open", scalar(String.class, "SELECT status FROM security.cases WHERE id = ?", id));
        assertNull(scalar(UUID.class, "SELECT actor_id FROM security.case_events WHERE case_id = ?", id));
    }

    @Test
    void createCaseRejectsInvalidKindAndModule() throws Exception {
        start(CFG);
        assertThrows(SQLException.class, () -> scalar(UUID.class,
                "SELECT security.create_case('bogus', 'spam', 'chat', NULL, ?, NULL, '{}'::jsonb)", bob));
        assertThrows(SQLException.class, () -> scalar(UUID.class,
                "SELECT security.create_case('filter_hit', 'spam', 'Bad Module', NULL, ?, NULL, '{}'::jsonb)", bob));
        assertEquals(0, count("SELECT count(*) FROM security.cases"));
        assertEquals(0, count("SELECT count(*) FROM security.case_events"));
    }

    @Test
    void createCaseNotExecutableForRolesWithoutDbUses() throws Exception {
        start(CFG);
        String fn = "security.create_case(text, text, text, uuid, uuid, uuid, jsonb)";
        assertFalse(scalar(Boolean.class, "SELECT has_function_privilege('auth', '" + fn + "', 'EXECUTE')"));
        assertTrue(scalar(Boolean.class, "SELECT has_function_privilege('probe', '" + fn + "', 'EXECUTE')"));
    }

    // ---- case_events append-only ----

    @Test
    void caseEventsAreAppendOnlyEvenForSuperuser() throws Exception {
        start(CFG);
        UUID id = newCase("spam", bob, alice);
        assertThrows(SQLException.class, () -> update("UPDATE security.case_events SET reason = 'x' WHERE case_id = ?", id));
        assertThrows(SQLException.class, () -> update("DELETE FROM security.case_events WHERE case_id = ?", id));
        assertThrows(SQLException.class, () -> {
            try (Connection c = superuser(); Statement s = c.createStatement()) {
                s.execute("TRUNCATE security.case_events");
            }
        });
        assertEquals(1, count("SELECT count(*) FROM security.case_events WHERE case_id = ?", id));
        assertEquals("created", scalar(String.class, "SELECT action FROM security.case_events WHERE case_id = ?", id));
    }

    // ---- Strikes ----

    @Test
    void threeStrikesInWindowBanForSevenDaysAndKillSession() throws Exception {
        start(CFG);
        Moderation m = security.moderation();
        session(bob);
        UUID c1 = newCase("spam", bob, alice);
        UUID c2 = newCase("spam", bob, carol);
        UUID c3 = newCase("belaestigung", bob, alice);

        assertEquals(Optional.empty(), m.strike(bob, c1, owner, "eins"));
        assertEquals(Optional.empty(), m.strike(bob, c2, owner, "zwei"));
        assertEquals(0, count("SELECT count(*) FROM security.bans"));
        assertNull(scalar(Timestamp.class, "SELECT banned_until FROM auth.users WHERE id = ?", bob));
        assertEquals(1, count("SELECT count(*) FROM auth.sessions WHERE user_id = ?", bob));

        Optional<Instant> until = m.strike(bob, c3, owner, "drei");
        assertTrue(until.isPresent());
        assertTrue(secondsBetween(until.get(), Instant.now().plus(7, ChronoUnit.DAYS)) < 120, "ca. 7 Tage: " + until.get());

        assertEquals(3, count("SELECT count(*) FROM security.strikes WHERE user_id = ?", bob));
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ?", bob));
        Timestamp banned = scalar(Timestamp.class, "SELECT banned_until FROM auth.users WHERE id = ?", bob);
        assertNotNull(banned);
        assertTrue(secondsBetween(banned.toInstant(), until.get()) < 2);
        assertEquals(0, count("SELECT count(*) FROM auth.sessions WHERE user_id = ?", bob));
        assertEquals(1, count("SELECT count(*) FROM security.case_events WHERE case_id = ? AND action = 'strike'", c1));
        assertEquals(1, count("SELECT count(*) FROM security.case_events WHERE case_id = ? AND action = 'ban'", c3));
        // Login weg: Resolver liefert keinen Principal mehr
        assertEquals(401, getAs(bob, "/security/blocks").statusCode());
        assertEquals(0, count("SELECT count(*) FROM security.strikes WHERE user_id = ?", alice));
    }

    @Test
    void strikeTwiceForSameCaseCountsOnce() throws Exception {
        start(CFG);
        Moderation m = security.moderation();
        UUID c1 = newCase("spam", bob, alice);
        UUID c2 = newCase("spam", bob, alice);
        assertEquals(Optional.empty(), m.strike(bob, c1, owner, "a"));
        assertEquals(Optional.empty(), m.strike(bob, c1, owner, "a nochmal"));
        assertEquals(Optional.empty(), m.strike(bob, c1, owner, "a noch einmal"));
        assertEquals(Optional.empty(), m.strike(bob, c2, owner, "b"));
        assertEquals(2, count("SELECT count(*) FROM security.strikes WHERE user_id = ?", bob));
        assertEquals(0, count("SELECT count(*) FROM security.bans"));
        assertNull(scalar(Timestamp.class, "SELECT banned_until FROM auth.users WHERE id = ?", bob));
    }

    @Test
    void strikesOutsideWindowDoNotCount() throws Exception {
        start(CFG);
        Moderation m = security.moderation();
        UUID c1 = newCase("spam", bob, alice);
        UUID c2 = newCase("spam", bob, alice);
        UUID c3 = newCase("spam", bob, alice);
        assertEquals(Optional.empty(), m.strike(bob, c1, owner, "a"));
        assertEquals(Optional.empty(), m.strike(bob, c2, owner, "b"));
        update("UPDATE security.strikes SET at = now() - interval '91 days' WHERE user_id = ?", bob);
        assertEquals(Optional.empty(), m.strike(bob, c3, owner, "c"));
        assertEquals(0, count("SELECT count(*) FROM security.bans"));
    }

    @Test
    void customStrikeConfigIsHonored() throws Exception {
        start("{\"strikes\":{\"count\":2,\"days\":30,\"banDays\":1},\"categories\":{\"spam\":\"normal\"}}");
        Moderation m = security.moderation();
        assertEquals(Optional.empty(), m.strike(bob, newCase("spam", bob, alice), owner, "a"));
        Optional<Instant> until = m.strike(bob, newCase("spam", bob, alice), owner, "b");
        assertTrue(until.isPresent());
        assertTrue(secondsBetween(until.get(), Instant.now().plus(1, ChronoUnit.DAYS)) < 120);
    }

    @Test
    void permaCategoryBansImmediatelyAndPermanently() throws Exception {
        start(CFG);
        Moderation m = security.moderation();
        session(bob);
        UUID c = newCase("drohung", bob, alice);
        Optional<Instant> until = m.strike(bob, c, owner, "drohung");
        assertTrue(until.isPresent());
        assertEquals(1, count("SELECT count(*) FROM security.strikes WHERE user_id = ?", bob));
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ? AND until IS NULL", bob));
        assertEquals(1, count("SELECT count(*) FROM auth.users WHERE id = ? AND banned_until = 'infinity'", bob));
        assertEquals(0, count("SELECT count(*) FROM auth.sessions WHERE user_id = ?", bob));
        assertEquals(401, getAs(bob, "/security/blocks").statusCode());
    }

    // ---- ban ----

    @Test
    void ownerCannotBeBannedAndNothingChanges() throws Exception {
        start(CFG);
        Moderation m = security.moderation();
        session(owner);
        UUID c = newCase("drohung", owner, alice);
        ApiError e = assertThrows(ApiError.class, () -> m.strike(owner, c, alice, "x"));
        assertEquals(409, e.status());
        assertEquals("security.owner_protected", e.code());
        ApiError e2 = assertThrows(ApiError.class, () -> m.ban(owner, c, null, alice, "x"));
        assertEquals(409, e2.status());
        assertEquals("security.owner_protected", e2.code());
        ApiError e3 = assertThrows(ApiError.class,
                () -> m.ban(owner, c, Instant.now().plus(1, ChronoUnit.DAYS), alice, "x"));
        assertEquals("security.owner_protected", e3.code());
        assertEquals(0, count("SELECT count(*) FROM security.bans"));
        assertNull(scalar(Timestamp.class, "SELECT banned_until FROM auth.users WHERE id = ?", owner));
        assertEquals(1, count("SELECT count(*) FROM auth.sessions WHERE user_id = ?", owner));
        assertEquals(0, count("SELECT count(*) FROM security.case_events WHERE action = 'ban'"));
    }

    @Test
    void banUnknownUserIs404() throws Exception {
        start(CFG);
        Moderation m = security.moderation();
        UUID c = newCase("spam", bob, alice);
        ApiError e = assertThrows(ApiError.class, () -> m.ban(UUID.randomUUID(), c, null, alice, "x"));
        assertEquals(404, e.status());
        assertEquals("security.not_found", e.code());
        assertEquals(0, count("SELECT count(*) FROM security.bans"));
    }

    @Test
    void permanentBanWinsOverTemporary() throws Exception {
        start(CFG);
        Moderation m = security.moderation();
        UUID c = newCase("spam", bob, alice);
        m.ban(bob, c, Instant.now().plus(7, ChronoUnit.DAYS), owner, "temp");
        assertNotNull(scalar(Timestamp.class, "SELECT until FROM security.bans WHERE user_id = ?", bob));
        m.ban(bob, c, null, owner, "perma");
        assertNull(scalar(Timestamp.class, "SELECT until FROM security.bans WHERE user_id = ?", bob));
        assertEquals(1, count("SELECT count(*) FROM auth.users WHERE id = ? AND banned_until = 'infinity'", bob));
        m.ban(bob, c, Instant.now().plus(30, ChronoUnit.DAYS), owner, "temp später");
        assertNull(scalar(Timestamp.class, "SELECT until FROM security.bans WHERE user_id = ?", bob));
        assertEquals(1, count("SELECT count(*) FROM auth.users WHERE id = ? AND banned_until = 'infinity'", bob));
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ?", bob));
    }

    @Test
    void laterTemporaryBanExtendsEarlierOne() throws Exception {
        start(CFG);
        Moderation m = security.moderation();
        UUID c = newCase("spam", bob, alice);
        Instant shortUntil = Instant.now().plus(2, ChronoUnit.DAYS);
        Instant longUntil = Instant.now().plus(10, ChronoUnit.DAYS);
        m.ban(bob, c, shortUntil, owner, "kurz");
        m.ban(bob, c, longUntil, owner, "lang");
        Timestamp t = scalar(Timestamp.class, "SELECT until FROM security.bans WHERE user_id = ?", bob);
        assertTrue(secondsBetween(t.toInstant(), longUntil) < 2);
        m.ban(bob, c, shortUntil, owner, "wieder kurz");
        t = scalar(Timestamp.class, "SELECT until FROM security.bans WHERE user_id = ?", bob);
        assertTrue(secondsBetween(t.toInstant(), longUntil) < 2, "das spätere until bleibt");
    }

    // ---- DSGVO ----

    private static String securityJson(byte[] zip) throws Exception {
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                if (e.getName().equals("security.json")) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError("security.json fehlt im Export");
    }

    private void awaitDone(UUID id) throws Exception {
        String status = null;
        long end = System.nanoTime() + 90_000_000_000L;
        while (System.nanoTime() < end) {
            status = scalar(String.class, "SELECT status FROM kernel.gdpr_requests WHERE id = ?", id);
            if ("done".equals(status)) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Löschanfrage nicht 'done', zuletzt: " + status);
    }

    @Test
    void gdprExportHasOwnReportsCasesAgainstWithoutReporterAndOwnBans() throws Exception {
        start(CFG);
        UUID byAlice = UUID.fromString(JSON.readTree(report(alice, form("chat", bob, "spam")).body()).path("id").asText());
        UUID againstAlice = UUID.fromString(
                JSON.readTree(report(carol, form("chat", alice, "belaestigung")).body()).path("id").asText());
        UUID other = newCase("spam", bob, carol);
        security.moderation().ban(alice, againstAlice, null, owner, "perma");

        GdprService gdpr = probe.ctx.get().port(GdprService.class);
        String json = securityJson(gdpr.export(alice));
        assertNotNull(JSON.readTree(json));
        assertTrue(json.contains(byAlice.toString()), "eigene Meldung: " + json);
        assertTrue(json.contains("created_at"), json);
        assertTrue(json.contains(againstAlice.toString()), "Fall gegen mich: " + json);
        assertTrue(json.contains("belaestigung"), json);
        assertFalse(json.contains(carol.toString()), "Reporter des Falls gegen mich bleibt draußen: " + json);
        assertFalse(json.contains(other.toString()), "fremder Fall: " + json);
        assertTrue(json.contains("until"), "eigene Sperre: " + json);
    }

    @Test
    void gdprDeleteKeepsCasesStrikesBansEventsAndRemovesOwnBlocksIdempotently() throws Exception {
        start(CFG);
        UUID byAlice = UUID.fromString(JSON.readTree(report(alice, form("chat", bob, "spam")).body()).path("id").asText());
        UUID againstAlice = newCase("drohung", alice, bob);
        security.moderation().strike(alice, againstAlice, owner, "perma");
        update("INSERT INTO security.blocks (blocker_id, blocked_id) VALUES (?, ?)", alice, bob);
        update("INSERT INTO security.blocks (blocker_id, blocked_id) VALUES (?, ?)", bob, alice);
        int cases = count("SELECT count(*) FROM security.cases");
        int events = count("SELECT count(*) FROM security.case_events");

        GdprService gdpr = probe.ctx.get().port(GdprService.class);
        awaitDone(gdpr.requestDelete(alice, DeleteOptions.defaults()));

        assertEquals(0, count("SELECT count(*) FROM security.blocks WHERE blocker_id = ?", alice));
        assertEquals(1, count("SELECT count(*) FROM security.blocks WHERE blocker_id = ?", bob));
        assertEquals(cases, count("SELECT count(*) FROM security.cases"));
        assertEquals(events, count("SELECT count(*) FROM security.case_events"));
        assertEquals(1, count("SELECT count(*) FROM security.cases WHERE id = ?", byAlice));
        assertEquals(1, count("SELECT count(*) FROM security.strikes WHERE user_id = ?", alice));
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ?", alice));

        awaitDone(gdpr.requestDelete(alice, DeleteOptions.defaults()));
        assertEquals(cases, count("SELECT count(*) FROM security.cases"));
        assertEquals(1, count("SELECT count(*) FROM security.strikes WHERE user_id = ?", alice));
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ?", alice));
    }

    // ---- Config ----

    @Test
    void badCaseConfigsFailStart() throws Exception {
        List<String> bad = new ArrayList<>(List.of(
                "{\"categories\":{\"Bad Name\":\"normal\"}}",
                "{\"categories\":{\"a\":\"normal\"}}",
                "{\"categories\":{\"1abc\":\"normal\"}}",
                "{\"categories\":{\"" + "a".repeat(32) + "\":\"normal\"}}",
                "{\"categories\":{\"spam\":\"hart\"}}",
                "{\"categories\":{\"spam\":\"\"}}",
                "{\"categories\":{\"spam\":5}}",
                "{\"strikes\":{\"count\":0,\"days\":90,\"banDays\":7}}",
                "{\"strikes\":{\"count\":-1,\"days\":90,\"banDays\":7}}",
                "{\"strikes\":{\"count\":3,\"days\":0,\"banDays\":7}}",
                "{\"strikes\":{\"count\":3,\"days\":90,\"banDays\":0}}",
                "{\"strikes\":{\"count\":3,\"days\":90,\"banDays\":-7}}"));
        for (String json : bad) {
            assertThrows(RuntimeException.class, () -> start(json), json);
            assertNull(kernel, "kein laufender Kernel nach Startfehler: " + json);
            resetDb();
            security = new SecurityModule();
            probe = new Reporter();
        }
    }

    @Test
    void defaultConfigAllowsSpamCategoryAndThreeStrikes() throws Exception {
        start(null);
        assertEquals(201, report(alice, form("chat", bob, "spam")).statusCode());
        assertError(report(alice, form("chat", bob, "drohung")), 400, "security.bad_request");
        Moderation m = security.moderation();
        assertEquals(Optional.empty(), m.strike(bob, newCase("spam", bob, alice), owner, "1"));
        assertEquals(Optional.empty(), m.strike(bob, newCase("spam", bob, alice), owner, "2"));
        assertTrue(m.strike(bob, newCase("spam", bob, alice), owner, "3").isPresent());
    }
}
