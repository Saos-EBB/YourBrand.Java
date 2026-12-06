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
import yb.kernel.module.Module;
import yb.ports.security.MediaReviewed;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Admin-Queue (Vertrag PR C): Liste, Detail, Aktionen, Zugriff. */
class AdminQueueSpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CFG = "{\"categories\":{\"spam\":\"normal\",\"drohung\":\"perma\"}}";

    /** Probe-Modul: abonniert MediaReviewed. */
    static final class Probe implements Module {
        final List<MediaReviewed> seen = new CopyOnWriteArrayList<>();

        @Override
        public String name() {
            return "probe";
        }

        @Override
        public void start(yb.kernel.module.ModuleContext c) {
            c.events().on(MediaReviewed.class, (e, conn) -> seen.add(e));
        }
    }

    Kernel kernel;
    HttpClient http;
    Probe probe;
    SecurityModule security;
    UUID user;
    UUID admin;
    UUID owner;
    UUID bob;

    @BeforeEach
    void reset() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        probe = new Probe();
        security = new SecurityModule();
        TenantConfig b = tenant("dev", List.of("auth", "security", "probe"));
        Map<String, JsonNode> cfg = Map.of("security", JSON.readTree(CFG));
        TenantConfig t = new TenantConfig(b.slug(), b.name(), b.http(), b.db(), b.jobs(), b.ws(), b.texts(), b.modules(), cfg);
        kernel = TestKernel.start(t, secrets(), crypto(), null, List.<Module>of(new StubAuth(), security, probe));
        user = mkUser("user", "user");
        admin = mkUser("admin", "admin");
        owner = mkUser("owner", "owner");
        bob = mkUser("bob", "user");
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
    }

    // ---- Helfer ----

    private UUID mkUser(String handle, String role) throws Exception {
        UUID id = UUID.randomUUID();
        update("INSERT INTO auth.users (id, handle, role) VALUES (?, ?, ?)", id, handle + "_" + id.toString().substring(0, 6), role);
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

    private UUID report(UUID subject, String category, String note) throws Exception {
        String d = note == null ? "{}" : JSON.writeValueAsString(Map.of("note", note));
        return security.moderation().createCase("report", category, "chat", null, subject, user, d);
    }

    private UUID media(UUID ref, String detailsJson) {
        return security.moderation().createCase("media_review", null, "media", ref, bob, null, detailsJson);
    }

    private HttpResponse<String> get(UUID as, String path, String accept) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", accept);
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> getHtml(UUID as, String path) throws Exception {
        return get(as, path, "text/html");
    }

    private HttpResponse<String> getJson(UUID as, String path) throws Exception {
        return get(as, path, "application/problem+json");
    }

    private HttpResponse<String> act(UUID as, UUID caseId, Map<String, String> form, boolean origin) throws Exception {
        StringBuilder body = new StringBuilder();
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (body.length() > 0) {
                body.append('&');
            }
            body.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + kernel.port() + "/admin/cases/" + caseId + "/action"))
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

    private HttpResponse<String> act(UUID as, UUID caseId, String action, String reason) throws Exception {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("action", action);
        if (reason != null) {
            f.put("reason", reason);
        }
        return act(as, caseId, f, true);
    }

    private HttpResponse<String> tempBan(UUID as, UUID caseId, String days) throws Exception {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("action", "ban_temp");
        f.put("reason", "r");
        if (days != null) {
            f.put("days", days);
        }
        return act(as, caseId, f, true);
    }

    private void assertError(HttpResponse<String> r, int status, String code) throws Exception {
        assertEquals(status, r.statusCode(), r.body());
        assertEquals(code, JSON.readTree(r.body()).path("code").asText(), r.body());
    }

    private void assertSeeOther(HttpResponse<String> r, UUID caseId) {
        assertEquals(303, r.statusCode(), r.body());
        String loc = r.headers().firstValue("Location").orElse("");
        assertTrue(loc.endsWith("/admin/cases/" + caseId), loc);
    }

    private int events(UUID caseId) throws Exception {
        return count("SELECT count(*) FROM security.case_events WHERE case_id = ?", caseId);
    }

    private int events(UUID caseId, String action) throws Exception {
        return count("SELECT count(*) FROM security.case_events WHERE case_id = ? AND action = ?", caseId, action);
    }

    private UUID eventActor(UUID caseId, String action) throws Exception {
        return scalar(UUID.class, "SELECT actor_id FROM security.case_events WHERE case_id = ? AND action = ?", caseId, action);
    }

    private String eventReason(UUID caseId, String action) throws Exception {
        return scalar(String.class, "SELECT reason FROM security.case_events WHERE case_id = ? AND action = ?", caseId, action);
    }

    private String status(UUID caseId) throws Exception {
        return scalar(String.class, "SELECT status FROM security.cases WHERE id = ?", caseId);
    }

    private static List<String> caseIds(String html) {
        List<String> ids = new ArrayList<>();
        Matcher m = Pattern.compile("data-case=\"([0-9a-f-]{36})\"").matcher(html);
        while (m.find()) {
            ids.add(m.group(1));
        }
        return ids;
    }

    /** Sentinel: wartet, bis kein Job security.event mehr ansteht, danach ist ein ausgebliebenes Event endgültig. */
    private void awaitNoPendingEvents() throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (count("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'security.event'") > 0) {
            if (System.nanoTime() > end) {
                fail("security.event-Job steht noch an");
            }
            Thread.sleep(25);
        }
    }

    private void awaitSeen(int n) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (probe.seen.size() < n) {
            if (System.nanoTime() > end) {
                fail("MediaReviewed nicht angekommen: " + probe.seen);
            }
            Thread.sleep(25);
        }
    }

    // ---- Zugriff ----

    @Test
    void accessControl() throws Exception {
        UUID c = report(bob, "spam", null);
        for (String path : List.of("/admin/cases", "/admin/cases/" + c)) {
            assertError(getJson(null, path), 401, "http.unauthorized");
            assertError(getJson(user, path), 403, "http.forbidden");
            assertEquals(200, getHtml(admin, path).statusCode());
            assertEquals(200, getHtml(owner, path).statusCode(), "Owner ist implizit Admin");
        }
        assertEquals(401, act(null, c, "close", "x").statusCode());
        assertEquals(403, act(user, c, "close", "x").statusCode());
        assertEquals("open", status(c));
        assertEquals(1, events(c));
    }

    @Test
    void ownerMayActAsAdmin() throws Exception {
        UUID c = report(bob, "spam", null);
        assertSeeOther(act(owner, c, "close", "owner darf"), c);
        assertEquals("closed", status(c));
        assertEquals(owner, eventActor(c, "close"));
    }

    @Test
    void navEntryForAdminAndOwnerOnly() throws Exception {
        String link = "href=\"/admin/cases\"";
        assertTrue(getHtml(admin, "/").body().contains(link));
        assertTrue(getHtml(owner, "/").body().contains(link));
        assertFalse(getHtml(user, "/").body().contains(link));
        assertFalse(getHtml(null, "/").body().contains(link));
    }

    @Test
    void csrfWithoutOriginIs403() throws Exception {
        UUID c = report(bob, "spam", null);
        Map<String, String> f = new LinkedHashMap<>();
        f.put("action", "close");
        f.put("reason", "x");
        assertError(act(admin, c, f, false), 403, "http.csrf");
        assertEquals("open", status(c));
        assertEquals(1, events(c));
    }

    @Test
    void pagesAreNoStore() throws Exception {
        UUID c = report(bob, "spam", null);
        for (String path : List.of("/admin/cases", "/admin/cases/" + c)) {
            HttpResponse<String> r = getHtml(admin, path);
            assertEquals(200, r.statusCode());
            String cc = r.headers().firstValue("Cache-Control").orElse("");
            assertTrue(cc.contains("no-store"), path + ": " + cc);
        }
    }

    // ---- Liste ----

    @Test
    void listShowsOnlyOpenNewestFirstWithFields() throws Exception {
        UUID a = report(bob, "spam", null);
        UUID b = report(bob, "drohung", null);
        UUID c = report(bob, "spam", null);
        UUID closed = report(bob, "spam", null);
        UUID decided = report(bob, "spam", null);
        update("UPDATE security.cases SET created_at = now() - interval '3 hours' WHERE id = ?", a);
        update("UPDATE security.cases SET created_at = now() - interval '2 hours' WHERE id = ?", b);
        update("UPDATE security.cases SET created_at = now() - interval '1 hours' WHERE id = ?", c);
        update("UPDATE security.cases SET status = 'closed' WHERE id = ?", closed);
        update("UPDATE security.cases SET status = 'decided' WHERE id = ?", decided);

        HttpResponse<String> r = getHtml(admin, "/admin/cases");
        assertEquals(200, r.statusCode());
        assertEquals(List.of(c.toString(), b.toString(), a.toString()), caseIds(r.body()));
        assertTrue(r.body().contains("/admin/cases/" + c));
        assertTrue(r.body().contains("drohung"));
        assertTrue(r.body().contains("chat"));
        assertTrue(r.body().contains("report"));
    }

    @Test
    void listIsLimitedTo100() throws Exception {
        update("INSERT INTO security.cases (kind, category, module, source) "
                + "SELECT 'report', 'spam', 'chat', 'security' FROM generate_series(1, 105)");
        assertEquals(100, caseIds(getHtml(admin, "/admin/cases").body()).size());
    }

    @Test
    void listFilterByKind() throws Exception {
        UUID r1 = report(bob, "spam", null);
        UUID m1 = media(UUID.randomUUID(), "{\"kind\":\"photo\"}");
        UUID f1 = security.moderation().createCase("filter_hit", "x", "chat", null, bob, null, "{}");
        assertEquals(List.of(m1.toString()), caseIds(getHtml(admin, "/admin/cases?kind=media_review").body()));
        assertEquals(List.of(r1.toString()), caseIds(getHtml(admin, "/admin/cases?kind=report").body()));
        assertEquals(List.of(f1.toString()), caseIds(getHtml(admin, "/admin/cases?kind=filter_hit").body()));
        assertEquals(3, caseIds(getHtml(admin, "/admin/cases").body()).size());
        assertError(getJson(admin, "/admin/cases?kind=bogus"), 400, "security.bad_request");
    }

    // ---- Detail ----

    @Test
    void detailShowsCaseFieldsAndEventsOldestFirst() throws Exception {
        UUID ref = UUID.randomUUID();
        UUID c = security.moderation().createCase("report", "spam", "chat", ref, bob, user, "{\"note\":\"nervt sehr\"}");
        assertSeeOther(act(admin, c, "strike", "erster-grund-AAA"), c);
        HttpResponse<String> r = getHtml(admin, "/admin/cases/" + c);
        assertEquals(200, r.statusCode());
        String body = r.body();
        for (String s : List.of("report", "spam", "chat", ref.toString(), bob.toString(), user.toString(), "open",
                "nervt sehr", "erster-grund-AAA", admin.toString())) {
            assertTrue(body.contains(s), s);
        }
        Matcher m = Pattern.compile("data-event").matcher(body);
        int n = 0;
        while (m.find()) {
            n++;
        }
        assertEquals(2, n, "created + strike");
        assertTrue(body.indexOf("created") < body.indexOf("erster-grund-AAA"));
    }

    @Test
    void detailUnknownOrInvalidId404() throws Exception {
        assertError(getJson(admin, "/admin/cases/" + UUID.randomUUID()), 404, "security.not_found");
        assertError(getJson(admin, "/admin/cases/kein-uuid"), 404, "security.not_found");
    }

    @Test
    void mediaDetailRendersByKind() throws Exception {
        UUID p = UUID.randomUUID();
        UUID v = UUID.randomUUID();
        UUID a = UUID.randomUUID();
        UUID x = UUID.randomUUID();
        String photo = getHtml(admin, "/admin/cases/" + media(p, "{\"kind\":\"photo\"}")).body();
        assertTrue(photo.contains("data-media=\"" + p + "\""), photo);
        assertTrue(photo.contains("<img"));
        assertTrue(photo.contains("/media/" + p));
        assertFalse(photo.contains("<video"));
        assertFalse(photo.contains("<audio"));

        String video = getHtml(admin, "/admin/cases/" + media(v, "{\"kind\":\"video\"}")).body();
        assertTrue(video.contains("data-media=\"" + v + "\""), video);
        assertTrue(video.contains("<video"));
        assertTrue(video.contains("controls"));
        assertTrue(video.contains("/media/" + v));
        assertFalse(video.contains("<img"));

        String audio = getHtml(admin, "/admin/cases/" + media(a, "{\"kind\":\"audio\"}")).body();
        assertTrue(audio.contains("data-media=\"" + a + "\""), audio);
        assertTrue(audio.contains("<audio"));
        assertTrue(audio.contains("controls"));
        assertFalse(audio.contains("<img"));

        String other = getHtml(admin, "/admin/cases/" + media(x, "{\"kind\":\"pdf\"}")).body();
        assertFalse(other.contains("<img") || other.contains("<video") || other.contains("<audio"));
        assertFalse(other.contains("data-media"));
        assertTrue(other.contains(x.toString()));

        String none = getHtml(admin, "/admin/cases/" + media(UUID.randomUUID(), "{}")).body();
        assertFalse(none.contains("<img") || none.contains("<video") || none.contains("<audio"));
    }

    @Test
    void reportDetailHasNoMediaElement() throws Exception {
        UUID ref = UUID.randomUUID();
        UUID c = security.moderation().createCase("report", "spam", "chat", ref, bob, user, "{\"kind\":\"photo\"}");
        String body = getHtml(admin, "/admin/cases/" + c).body();
        assertFalse(body.contains("data-media"));
        assertFalse(body.contains("<img"));
        assertTrue(body.contains(ref.toString()));
        assertTrue(body.contains("chat"));
    }

    @Test
    void htmlIsEscaped() throws Exception {
        String evil = "<script>alert(1)</script>";
        UUID c = report(bob, evil, evil);
        assertSeeOther(act(admin, c, "strike", evil), c);
        for (String path : List.of("/admin/cases", "/admin/cases/" + c)) {
            String body = getHtml(admin, path).body();
            assertFalse(body.contains("<script>alert(1)"), path);
            assertTrue(body.contains("&lt;script&gt;"), path);
        }
    }

    // ---- Aktionen ----

    @Test
    void strikeCreatesStrikeAndOneEvent() throws Exception {
        UUID c = report(bob, "spam", null);
        assertSeeOther(act(admin, c, "strike", "grund strike"), c);
        assertEquals(1, count("SELECT count(*) FROM security.strikes WHERE user_id = ? AND case_id = ?", bob, c));
        assertEquals(2, events(c));
        assertEquals(1, events(c, "strike"));
        assertEquals(admin, eventActor(c, "strike"));
        assertEquals("grund strike", eventReason(c, "strike"));
    }

    @Test
    void banTempSetsBanForDays() throws Exception {
        UUID c = report(bob, "spam", null);
        assertSeeOther(tempBan(admin, c, "7"), c);
        Instant until = scalar(Timestamp.class, "SELECT until FROM security.bans WHERE user_id = ?", bob).toInstant();
        long secs = Duration.between(Instant.now(), until).getSeconds();
        assertTrue(secs > 7 * 86400 - 300 && secs <= 7 * 86400 + 5, "until in " + secs + "s");
        assertNotNull(scalar(Timestamp.class, "SELECT banned_until FROM auth.users WHERE id = ?", bob));
        assertEquals(1, events(c, "ban"));
        assertEquals(2, events(c));
        assertEquals(admin, eventActor(c, "ban"));
        assertEquals("r", eventReason(c, "ban"));
    }

    @Test
    void banTempDaysBounds() throws Exception {
        UUID c = report(bob, "spam", null);
        for (String days : new String[] {"0", "3651", "-1", "abc", "", null}) {
            assertError(tempBan(admin, c, days), 400, "security.bad_request");
        }
        assertEquals(0, count("SELECT count(*) FROM security.bans"));
        assertEquals(1, events(c));
        assertSeeOther(tempBan(admin, c, "3650"), c);
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ?", bob));
    }

    @Test
    void banTempMinimumOneDayAccepted() throws Exception {
        UUID c = report(bob, "spam", null);
        assertSeeOther(tempBan(admin, c, "1"), c);
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ? AND until IS NOT NULL", bob));
    }

    @Test
    void banPermaHasNoEnd() throws Exception {
        UUID c = report(bob, "spam", null);
        assertSeeOther(act(admin, c, "ban_perma", "dauerhaft"), c);
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ? AND until IS NULL AND case_id = ?", bob, c));
        assertNotNull(scalar(Timestamp.class, "SELECT banned_until FROM auth.users WHERE id = ?", bob));
        assertEquals(1, events(c, "ban"));
        assertEquals(2, events(c));
        assertEquals("dauerhaft", eventReason(c, "ban"));
        assertEquals(admin, eventActor(c, "ban"));
    }

    @Test
    void closeWritesEventAndStatus() throws Exception {
        UUID c = report(bob, "spam", null);
        assertSeeOther(act(admin, c, "close", "erledigt"), c);
        assertEquals("closed", status(c));
        assertEquals(2, events(c));
        assertEquals(1, events(c, "close"));
        assertEquals(admin, eventActor(c, "close"));
        assertEquals("erledigt", eventReason(c, "close"));
        assertEquals(0, count("SELECT count(*) FROM security.strikes"));
        assertEquals(0, count("SELECT count(*) FROM security.bans"));
    }

    @Test
    void approveSchedulesMediaReviewedAndDecides() throws Exception {
        UUID ref = UUID.randomUUID();
        UUID c = media(ref, "{\"kind\":\"photo\"}");
        assertSeeOther(act(admin, c, "approve", "sieht gut aus"), c);
        assertEquals("decided", status(c));
        assertEquals(1, events(c, "approve"));
        assertEquals(2, events(c));
        assertEquals(admin, eventActor(c, "approve"));
        assertEquals("sieht gut aus", eventReason(c, "approve"));
        awaitSeen(1);
        assertEquals(new MediaReviewed(ref, true), probe.seen.get(0));
        awaitNoPendingEvents();
        assertEquals(1, probe.seen.size(), "genau ein Event");
    }

    @Test
    void rejectSchedulesMediaReviewedFalse() throws Exception {
        UUID ref = UUID.randomUUID();
        UUID c = media(ref, "{\"kind\":\"video\"}");
        assertSeeOther(act(admin, c, "reject", "nein"), c);
        assertEquals("decided", status(c));
        assertEquals(1, events(c, "reject"));
        assertEquals(2, events(c));
        assertEquals(admin, eventActor(c, "reject"));
        awaitSeen(1);
        assertEquals(new MediaReviewed(ref, false), probe.seen.get(0));
    }

    @Test
    void approveRejectOnlyForMediaReviewWithRef() throws Exception {
        UUID rep = report(bob, "spam", null);
        UUID noRef = security.moderation().createCase("media_review", null, "media", null, bob, null, "{}");
        for (String action : List.of("approve", "reject")) {
            assertError(act(admin, rep, action, "r"), 400, "security.bad_request");
            assertError(act(admin, noRef, action, "r"), 400, "security.bad_request");
        }
        assertEquals("open", status(rep));
        assertEquals("open", status(noRef));
        assertEquals(1, events(rep));
        assertEquals(1, events(noRef));
        awaitNoPendingEvents();
        assertTrue(probe.seen.isEmpty());
    }

    @Test
    void failedActionSchedulesNoEvent() throws Exception {
        UUID c = media(UUID.randomUUID(), "{\"kind\":\"photo\"}");
        assertError(act(admin, c, "approve", null), 400, "security.bad_request");
        assertEquals("open", status(c));
        awaitNoPendingEvents();
        assertTrue(probe.seen.isEmpty());
    }

    // ---- Validierung ----

    @Test
    void reasonRequiredAndBounded() throws Exception {
        UUID c = report(bob, "spam", null);
        assertError(act(admin, c, "close", null), 400, "security.bad_request");
        assertError(act(admin, c, "close", ""), 400, "security.bad_request");
        assertError(act(admin, c, "close", "x".repeat(1001)), 400, "security.bad_request");
        assertError(act(admin, c, "close", "😀".repeat(1001)), 400, "security.bad_request");
        assertError(act(admin, c, "close", "a\u0007b"), 400, "security.bad_request");
        assertEquals("open", status(c));
        assertEquals(1, events(c));
        // Grenze zählt Code Points
        assertSeeOther(act(admin, c, "close", "😀".repeat(1000)), c);
        assertEquals(1, events(c, "close"));
    }

    @Test
    void reasonAllowsNewlineAndExactly1000() throws Exception {
        UUID c1 = report(bob, "spam", null);
        assertSeeOther(act(admin, c1, "close", "zeile1\nzeile2"), c1);
        assertEquals("zeile1\nzeile2", eventReason(c1, "close"));
        UUID c2 = report(bob, "spam", null);
        assertSeeOther(act(admin, c2, "close", "a".repeat(1000)), c2);
    }

    @Test
    void unknownOrMissingActionIs400() throws Exception {
        UUID c = report(bob, "spam", null);
        assertError(act(admin, c, "delete", "r"), 400, "security.bad_request");
        assertError(act(admin, c, "", "r"), 400, "security.bad_request");
        assertError(act(admin, c, Map.of("reason", "r"), true), 400, "security.bad_request");
        assertEquals("open", status(c));
        assertEquals(1, events(c));
    }

    @Test
    void actionOnUnknownCaseIs404() throws Exception {
        assertError(act(admin, UUID.randomUUID(), "close", "r"), 404, "security.not_found");
    }

    @Test
    void closedCaseIs409ForEveryAction() throws Exception {
        UUID closed = media(UUID.randomUUID(), "{\"kind\":\"photo\"}");
        update("UPDATE security.cases SET status = 'closed' WHERE id = ?", closed);
        for (String action : List.of("strike", "ban_perma", "approve", "reject", "close")) {
            assertError(act(admin, closed, action, "r"), 409, "security.case_closed");
        }
        assertError(tempBan(admin, closed, "3"), 409, "security.case_closed");
        assertEquals(1, events(closed));
        assertEquals("closed", status(closed));
        assertEquals(0, count("SELECT count(*) FROM security.strikes"));
        assertEquals(0, count("SELECT count(*) FROM security.bans"));
        awaitNoPendingEvents();
        assertTrue(probe.seen.isEmpty());
    }

    /** Absichtlich geändert (Review): auf decided sind Strike und Sperre erlaubt, nur approve/reject/close brauchen open. */
    @Test
    void decidedCaseOnlyAllowsSanctions() throws Exception {
        UUID decided = media(UUID.randomUUID(), "{\"kind\":\"photo\"}");
        update("UPDATE security.cases SET status = 'decided' WHERE id = ?", decided);
        for (String action : List.of("approve", "reject", "close")) {
            assertError(act(admin, decided, action, "r"), 409, "security.case_closed");
        }
        assertEquals(1, events(decided));
        assertEquals(0, count("SELECT count(*) FROM security.strikes"));
        assertSeeOther(act(admin, decided, "strike", "r"), decided);
        assertSeeOther(act(admin, decided, "ban_perma", "r"), decided);
        assertEquals(1, count("SELECT count(*) FROM security.strikes WHERE user_id = ?", bob));
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ?", bob));
        assertEquals("decided", status(decided));
        awaitNoPendingEvents();
        assertTrue(probe.seen.isEmpty());
    }

    @Test
    void secondActionAfterCloseIs409() throws Exception {
        UUID c = report(bob, "spam", null);
        assertSeeOther(act(admin, c, "close", "r"), c);
        assertError(act(admin, c, "close", "nochmal"), 409, "security.case_closed");
        assertEquals(2, events(c));
    }

    @Test
    void caseWithoutSubjectRejectsStrikeAndBan() throws Exception {
        UUID c = security.moderation().createCase("report", "spam", "chat", null, null, user, "{}");
        assertError(act(admin, c, "strike", "r"), 400, "security.bad_request");
        assertError(act(admin, c, "ban_perma", "r"), 400, "security.bad_request");
        assertError(tempBan(admin, c, "2"), 400, "security.bad_request");
        assertEquals("open", status(c));
        assertEquals(1, events(c));
        assertSeeOther(act(admin, c, "close", "r"), c);
        assertEquals("closed", status(c));
    }

    @Test
    void adminCannotBanOwner() throws Exception {
        UUID c = security.moderation().createCase("report", "drohung", "chat", null, owner, user, "{}");
        assertError(act(admin, c, "ban_perma", "r"), 409, "security.owner_protected");
        assertError(tempBan(admin, c, "5"), 409, "security.owner_protected");
        assertEquals(0, count("SELECT count(*) FROM security.bans"));
        assertNull(scalar(Timestamp.class, "SELECT banned_until FROM auth.users WHERE id = ?", owner));
        assertEquals("open", status(c));
        assertEquals(1, events(c));
    }
}
