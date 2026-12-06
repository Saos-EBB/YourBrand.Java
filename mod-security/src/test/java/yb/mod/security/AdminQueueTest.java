package yb.mod.security;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Admin-Warteschlange (Vertrag PR C). */
class AdminQueueTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final class Probe implements Module {
        final List<MediaReviewed> seen = new CopyOnWriteArrayList<>();

        @Override
        public String name() {
            return "probe";
        }

        @Override
        public Set<String> uses() {
            return Set.of("security");
        }

        @Override
        public void start(ModuleContext ctx) {
            ctx.events().on(MediaReviewed.class, (e, c) -> seen.add(e));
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
    void setup() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        probe = new Probe();
        security = new SecurityModule();
        kernel = TestKernel.start(tenant("dev", List.of("auth", "security", "probe")), secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), security, probe));
        user = user("alice", "user");
        admin = user("adam", "admin");
        owner = user("olga", "owner");
        bob = user("bob", "user");
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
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

    private HttpResponse<String> get(String path, UUID as) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", "text/html").GET();
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> act(UUID id, UUID as, boolean origin, Map<String, String> form) throws Exception {
        StringBuilder sb = new StringBuilder();
        form.forEach((k, v) -> sb.append(sb.length() == 0 ? "" : "&").append(k).append('=')
                .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
        HttpRequest.Builder b = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + kernel.port() + "/admin/cases/" + id + "/action"))
                .header("Accept", "application/problem+json").header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(sb.toString()));
        if (origin) {
            b.header("Origin", ORIGIN);
        }
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> act(UUID id, String action, String reason) throws Exception {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("action", action);
        if (reason != null) {
            f.put("reason", reason);
        }
        return act(id, admin, true, f);
    }

    private String code(HttpResponse<String> r) throws Exception {
        JsonNode n = JSON.readTree(r.body());
        return n.path("code").asText();
    }

    private UUID report(String note) {
        return security.moderation().createCase("report", "spam", "chat", null, bob, user,
                note == null ? "{}" : "{\"note\":" + JSON.valueToTree(note) + "}");
    }

    private UUID media(UUID file, String details) {
        return security.moderation().createCase("media_review", null, "media", file, bob, null, details);
    }

    @Test
    void accessControl() throws Exception {
        assertEquals(401, get("/admin/cases", null).statusCode());
        assertEquals(403, get("/admin/cases", user).statusCode());
        assertEquals(200, get("/admin/cases", admin).statusCode());
        assertEquals(200, get("/admin/cases", owner).statusCode());
        UUID id = report(null);
        assertEquals(403, get("/admin/cases/" + id, user).statusCode());
        assertEquals(403, act(id, user, true, Map.of("action", "close", "reason", "x")).statusCode());
        assertEquals(401, act(id, null, true, Map.of("action", "close", "reason", "x")).statusCode());
        assertEquals(200, get("/admin/cases/" + id, owner).statusCode());
        assertEquals(303, act(id, owner, true, Map.of("action", "close", "reason", "x")).statusCode());
    }

    @Test
    void csrfWithoutOriginIs403() throws Exception {
        UUID id = report(null);
        assertEquals(403, act(id, admin, false, Map.of("action", "close", "reason", "x")).statusCode());
        assertEquals("open", status(id));
    }

    private String status(UUID id) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement("SELECT status FROM security.cases WHERE id = ?")) {
            p.setObject(1, id);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    @Test
    void listShowsOnlyOpenNewestFirstAndFilters() throws Exception {
        UUID a = report(null);
        UUID m = media(UUID.randomUUID(), "{\"kind\":\"photo\"}");
        UUID closed = report(null);
        update("UPDATE security.cases SET status = 'closed' WHERE id = ?", closed);
        update("UPDATE security.cases SET created_at = now() - interval '1 hour' WHERE id = ?", a);
        String body = get("/admin/cases", admin).body();
        assertTrue(body.contains("data-case=\"" + a + "\""), body);
        assertTrue(body.contains("data-case=\"" + m + "\""), body);
        assertFalse(body.contains(closed.toString()), body);
        assertTrue(body.indexOf(m.toString()) < body.indexOf(a.toString()));
        assertEquals("no-store", get("/admin/cases", admin).headers().firstValue("Cache-Control").orElse(""));
        String filtered = get("/admin/cases?kind=media_review", admin).body();
        assertTrue(filtered.contains(m.toString()));
        assertFalse(filtered.contains("data-case=\"" + a + "\""));
        assertEquals(400, get("/admin/cases?kind=nope", admin).statusCode());
    }

    @Test
    void detailShowsEventsEscapedAndMedia() throws Exception {
        UUID r = report("<script>alert(1)</script>");
        String body = get("/admin/cases/" + r, admin).body();
        assertFalse(body.contains("<script>alert(1)"), body);
        assertTrue(body.contains("&lt;script&gt;"), body);
        assertTrue(body.contains("data-event=\"created\""), body);
        assertEquals(404, get("/admin/cases/" + UUID.randomUUID(), admin).statusCode());
        assertEquals(404, get("/admin/cases/nope", admin).statusCode());

        UUID file = UUID.randomUUID();
        for (String[] k : new String[][] {{"photo", "<img"}, {"audio", "<audio"}, {"video", "<video"}}) {
            UUID id = media(file, "{\"kind\":\"" + k[0] + "\"}");
            String b = get("/admin/cases/" + id, admin).body();
            assertTrue(b.contains(k[1]) && b.contains("src=\"/media/" + file + "\"") && b.contains("data-media=\"" + file + "\""), b);
        }
        UUID odd = media(file, "{\"kind\":\"\\\"><script>x</script>\"}");
        String b = get("/admin/cases/" + odd, admin).body();
        assertFalse(b.contains("<img") || b.contains("<audio") || b.contains("<video") || b.contains("<script>x"), b);
    }

    @Test
    void closeWritesEventAndRejectsSecondAction() throws Exception {
        UUID id = report(null);
        HttpResponse<String> r = act(id, "close", "erledigt");
        assertEquals(303, r.statusCode());
        assertEquals("/admin/cases/" + id, r.headers().firstValue("Location").orElse(""));
        assertEquals("closed", status(id));
        assertEquals(1, count("SELECT count(*) FROM security.case_events WHERE case_id = ? AND action = 'close' "
                + "AND actor_id = ? AND reason = 'erledigt'", id, admin));
        HttpResponse<String> again = act(id, "strike", "nochmal");
        assertEquals(409, again.statusCode());
        assertEquals("security.case_closed", code(again));
        assertEquals(0, count("SELECT count(*) FROM security.strikes"));
    }

    @Test
    void reasonAndActionValidation() throws Exception {
        UUID id = report(null);
        assertEquals(400, act(id, "close", null).statusCode());
        assertEquals(400, act(id, "close", "  ").statusCode());
        assertEquals(400, act(id, "close", "x".repeat(1001)).statusCode());
        assertEquals(400, act(id, "close", "a\u0000b").statusCode());
        assertEquals(400, act(id, "explode", "x").statusCode());
        assertEquals(400, act(id, "approve", "x").statusCode());   // kein media_review
        assertEquals(400, act(id, "ban_temp", "x").statusCode());  // days fehlt
        Map<String, String> f = new LinkedHashMap<>(Map.of("action", "ban_temp", "reason", "x", "days", "3651"));
        assertEquals(400, act(id, admin, true, f).statusCode());
        assertEquals("open", status(id));
        assertEquals(1, count("SELECT count(*) FROM security.case_events WHERE case_id = ?", id));
        assertEquals(404, act(UUID.randomUUID(), "close", "x").statusCode());
    }

    @Test
    void strikeAndBans() throws Exception {
        UUID id = report(null);
        assertEquals(303, act(id, "strike", "r1").statusCode());
        assertEquals(1, count("SELECT count(*) FROM security.strikes WHERE user_id = ? AND case_id = ?", bob, id));
        assertEquals(1, count("SELECT count(*) FROM security.case_events WHERE case_id = ? AND action = 'strike' AND actor_id = ?", id, admin));
        Map<String, String> f = new LinkedHashMap<>(Map.of("action", "ban_temp", "reason", "r2", "days", "5"));
        assertEquals(303, act(id, admin, true, f).statusCode());
        assertEquals(1, count("SELECT count(*) FROM auth.users WHERE id = ? AND banned_until > now() + interval '4 days' "
                + "AND banned_until < now() + interval '6 days'", bob));
        assertEquals(1, count("SELECT count(*) FROM security.case_events WHERE case_id = ? AND action = 'ban' "
                + "AND reason = 'r2' AND actor_id = ?", id, admin));
        assertEquals(303, act(id, "ban_perma", "r3").statusCode());
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ? AND until IS NULL", bob));
        assertEquals(1, count("SELECT count(*) FROM auth.users WHERE id = ? AND banned_until = 'infinity'", bob));
    }

    @Test
    void ownerCannotBeBannedAndSubjectlessCaseIs400() throws Exception {
        UUID id = security.moderation().createCase("report", "spam", "chat", null, owner, user, "{}");
        HttpResponse<String> r = act(id, "ban_perma", "x");
        assertEquals(409, r.statusCode());
        assertEquals("security.owner_protected", code(r));
        assertEquals(409, act(id, "strike", "x").statusCode());
        assertEquals(0, count("SELECT count(*) FROM security.bans"));
        assertEquals(0, count("SELECT count(*) FROM security.strikes"));
        assertEquals(1, count("SELECT count(*) FROM security.case_events WHERE case_id = ?", id));

        UUID orphan = report(null);
        update("UPDATE security.cases SET subject_id = NULL WHERE id = ?", orphan);
        assertEquals(400, act(orphan, "ban_perma", "x").statusCode());
        assertEquals(400, act(orphan, "strike", "x").statusCode());
        assertEquals(303, act(orphan, "close", "x").statusCode());
    }

    @Test
    void approveAndRejectDecideAndEmitMediaReviewed() throws Exception {
        UUID f1 = UUID.randomUUID();
        UUID f2 = UUID.randomUUID();
        UUID c1 = media(f1, "{\"kind\":\"photo\"}");
        UUID c2 = media(f2, "{\"kind\":\"photo\"}");
        assertEquals(303, act(c1, "approve", "ok").statusCode());
        assertEquals(303, act(c2, "reject", "nein").statusCode());
        assertEquals("decided", status(c1));
        assertEquals("decided", status(c2));
        assertEquals(1, count("SELECT count(*) FROM security.case_events WHERE case_id = ? AND action = 'approve' "
                + "AND actor_id = ? AND reason = 'ok'", c1, admin));
        long end = System.currentTimeMillis() + 15000;
        while (probe.seen.size() < 2 && System.currentTimeMillis() < end) {
            Thread.sleep(100);
        }
        assertEquals(2, probe.seen.size(), probe.seen.toString());
        assertTrue(probe.seen.contains(new MediaReviewed(f1, true)));
        assertTrue(probe.seen.contains(new MediaReviewed(f2, false)));
        assertEquals(409, act(c1, "reject", "umdenken").statusCode());
        assertEquals(0, count("SELECT count(*) FROM security.case_events WHERE case_id = ? AND action = 'reject'", c1));
    }

    @Test
    void sanctionWaitsForRowLockAndSeesConcurrentClose() throws Exception {
        UUID id = report(null);
        try (Connection other = superuser()) {
            other.setAutoCommit(false);
            try (PreparedStatement p = other.prepareStatement("SELECT 1 FROM security.cases WHERE id = ? FOR UPDATE")) {
                p.setObject(1, id);
                p.executeQuery();
            }
            java.util.concurrent.CompletableFuture<HttpResponse<String>> f = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    return act(id, "strike", "r");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            // die Aktion hängt an der Zeilensperre, solange die andere tx offen ist
            try {
                f.get(1, java.util.concurrent.TimeUnit.SECONDS);
                org.junit.jupiter.api.Assertions.fail("Aktion lief trotz Zeilensperre");
            } catch (java.util.concurrent.TimeoutException expected) {
                // gewollt
            }
            try (PreparedStatement p = other.prepareStatement("UPDATE security.cases SET status = 'closed' WHERE id = ?")) {
                p.setObject(1, id);
                p.executeUpdate();
            }
            other.commit();
            HttpResponse<String> r = f.get(20, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(409, r.statusCode());
            assertEquals("security.case_closed", code(r));
        }
        assertEquals(0, count("SELECT count(*) FROM security.strikes"));
        assertEquals(1, count("SELECT count(*) FROM security.case_events WHERE case_id = ?", id));
    }

    @Test
    void secondStrikeForSameCaseIs409AndWritesNothing() throws Exception {
        UUID id = report(null);
        assertEquals(303, act(id, "strike", "eins").statusCode());
        HttpResponse<String> r = act(id, "strike", "zwei");
        assertEquals(409, r.statusCode());
        assertEquals("security.already_struck", code(r));
        assertEquals(1, count("SELECT count(*) FROM security.case_events WHERE case_id = ? AND action = 'strike'", id));
    }

    @Test
    void banAfterRejectOnDecidedCaseWorks() throws Exception {
        UUID id = media(UUID.randomUUID(), "{\"kind\":\"photo\"}");
        assertEquals(303, act(id, "reject", "nein").statusCode());
        assertEquals("decided", status(id));
        assertEquals(303, act(id, "ban_perma", "uploader").statusCode());
        assertEquals(1, count("SELECT count(*) FROM security.bans WHERE user_id = ? AND until IS NULL", bob));
        assertEquals(409, act(id, "close", "x").statusCode());
    }

    @Test
    void longNoteIsTruncatedInDetail() throws Exception {
        UUID id = report("a".repeat(1500) + "b".repeat(100));
        update("UPDATE security.cases SET details = jsonb_build_object('note', ?::text) WHERE id = ?", "a".repeat(2000) + "ENDMARK", id);
        String body = get("/admin/cases/" + id, admin).body();
        assertTrue(body.contains("a".repeat(2000)));
        assertFalse(body.contains("ENDMARK"));
    }

    @Test
    void navShowsAdminEntryOnlyForAdmins() throws Exception {
        assertTrue(get("/", admin).body().contains("href=\"/admin/cases\""));
        assertTrue(get("/", owner).body().contains("href=\"/admin/cases\""));
        assertFalse(get("/", user).body().contains("href=\"/admin/cases\""));
    }
}
