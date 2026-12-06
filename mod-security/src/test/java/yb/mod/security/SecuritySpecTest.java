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
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.ports.security.ContentFilter;
import yb.ports.security.UserBlocked;
import yb.ports.security.Verdict;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Blocks, Wortfilter, Config, DSGVO-Hook (Vertrag PR A, Handoff 13). */
class SecuritySpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PROBLEM = "application/problem+json";

    private static final String FILTERS = """
            {"filters": [
              {"name": "drohung", "mode": "block", "words": ["umbringen", "abstechen"]},
              {"name": "schimpf", "mode": "block", "words": ["ass", "abstechen", "messer"]},
              {"name": "spam", "mode": "flag", "words": ["Gratis Coins", "umbringen"]}
            ]}""";

    /** Testmodul: abonniert UserBlocked, hält ctx und Filter. */
    static final class Probe implements Module {
        final List<UserBlocked> events = new CopyOnWriteArrayList<>();
        final AtomicReference<ModuleContext> ctx = new AtomicReference<>();
        final AtomicReference<ContentFilter> filter = new AtomicReference<>();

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
            filter.set(c.port(ContentFilter.class));
            c.events().on(UserBlocked.class, (e, conn) -> events.add(e));
        }
    }

    Kernel kernel;
    HttpClient http;
    Probe probe;

    @BeforeEach
    void reset() throws Exception {
        resetDb();
        http = HttpClient.newHttpClient();
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
            kernel = null;
        }
        http.close();
    }

    private void start(String securityJson) throws Exception {
        TenantConfig base = tenant("dev", List.of("auth", "security", "probe"));
        Map<String, JsonNode> cfg = new LinkedHashMap<>();
        if (securityJson != null) {
            cfg.put("security", JSON.readTree(securityJson));
        }
        TenantConfig t = new TenantConfig(base.slug(), base.name(), base.http(), base.db(), base.jobs(), base.ws(),
                base.texts(), base.modules(), cfg);
        probe = new Probe();
        kernel = TestKernel.start(t, secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), new SecurityModule(), probe));
    }

    // ---- Helfer ----

    private static UUID user() throws Exception {
        UUID id = UUID.randomUUID();
        try (Connection c = superuser(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO auth.users (id, handle, role) VALUES (?, ?, 'user')")) {
            ps.setObject(1, id);
            ps.setString(2, "u" + id.toString().substring(0, 8));
            ps.executeUpdate();
        }
        return id;
    }

    private HttpResponse<String> get(String path, UUID as, String accept) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", accept);
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, UUID as, boolean origin) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", PROBLEM + ", text/html;q=0.1")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(""));
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        if (origin) {
            b.header("Origin", ORIGIN);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> block(UUID me, String target) throws Exception {
        return post("/security/block/" + target, me, true);
    }

    private HttpResponse<String> unblock(UUID me, String target) throws Exception {
        return post("/security/unblock/" + target, me, true);
    }

    private static String code(HttpResponse<String> r) throws Exception {
        return JSON.readTree(r.body()).path("code").asText();
    }

    private static int count(String sql, Object... args) throws Exception {
        try (Connection c = superuser(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static int blockRows(UUID blocker, UUID blocked) throws Exception {
        return count("SELECT count(*) FROM security.blocks WHERE blocker_id = ? AND blocked_id = ?", blocker, blocked);
    }

    private static boolean isBlocked(UUID a, UUID b) throws Exception {
        try (Connection c = superuser(); PreparedStatement ps = c.prepareStatement(
                "SELECT security.is_blocked(?, ?)")) {
            ps.setObject(1, a);
            ps.setObject(2, b);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    private void awaitEvents(int n) throws Exception {
        long end = System.nanoTime() + 15_000_000_000L;
        while (System.nanoTime() < end && probe.events.size() < n) {
            Thread.sleep(100);
        }
        assertEquals(n, probe.events.size(), "UserBlocked-Events: " + probe.events);
    }

    /** Wartet, bis kein Job security.event mehr geplant ist; danach kann kein weiteres Event mehr kommen. */
    private void awaitNoPendingEvents() throws Exception {
        long end = System.nanoTime() + 15_000_000_000L;
        while (System.nanoTime() < end
                && count("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'security.event'") > 0) {
            Thread.sleep(100);
        }
        assertEquals(0, count("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'security.event'"));
    }

    private Verdict check(String text) {
        return probe.filter.get().check(text);
    }

    private void assertVerdict(Verdict.Kind kind, String list, String text) {
        Verdict v = check(text);
        assertEquals(kind, v.kind(), "Text: " + text);
        assertEquals(list, v.list(), "Text: " + text);
    }

    // ---- Blocks ----

    @Test
    void blockCreatesRowAndIsBlockedBothDirections() throws Exception {
        start(null);
        UUID a = user();
        UUID b = user();
        assertFalse(isBlocked(a, b));

        HttpResponse<String> r = block(a, b.toString());
        assertEquals(303, r.statusCode());
        assertEquals("/security/blocks", r.headers().firstValue("Location").orElse(null));
        assertEquals(1, blockRows(a, b));
        assertEquals(0, blockRows(b, a));
        assertTrue(isBlocked(a, b));
        assertTrue(isBlocked(b, a));
        assertFalse(isBlocked(a, user()));
    }

    @Test
    void unblockRemovesRowAndIsIdempotent() throws Exception {
        start(null);
        UUID a = user();
        UUID b = user();
        assertEquals(303, block(a, b.toString()).statusCode());

        HttpResponse<String> r = unblock(a, b.toString());
        assertEquals(303, r.statusCode());
        assertEquals("/security/blocks", r.headers().firstValue("Location").orElse(null));
        assertEquals(0, blockRows(a, b));
        assertFalse(isBlocked(a, b));
        assertFalse(isBlocked(b, a));

        assertEquals(303, unblock(a, b.toString()).statusCode());
        assertEquals(0, blockRows(a, b));
        // Entblocken eines nie blockierten Users
        assertEquals(303, unblock(a, user().toString()).statusCode());
    }

    @Test
    void blockTwiceIsIdempotentAndEmitsOneEvent() throws Exception {
        start(null);
        UUID a = user();
        UUID b = user();
        assertEquals(303, block(a, b.toString()).statusCode());
        awaitEvents(1);
        assertEquals(303, block(a, b.toString()).statusCode());
        awaitNoPendingEvents();
        assertEquals(1, count("SELECT count(*) FROM security.blocks WHERE blocker_id = ?", a));
        assertEquals(1, probe.events.size(), "zweites Blockieren löst kein neues Event aus: " + probe.events);
    }

    @Test
    void blockEventCarriesBlockerAndBlockedExactlyOnce() throws Exception {
        start(null);
        UUID a = user();
        UUID b = user();
        assertEquals(303, block(a, b.toString()).statusCode());
        awaitEvents(1);
        awaitNoPendingEvents();
        assertEquals(1, probe.events.size());
        assertEquals(a, probe.events.get(0).blocker());
        assertEquals(b, probe.events.get(0).blocked());
    }

    @Test
    void blockSelfIs400() throws Exception {
        start(null);
        UUID a = user();
        HttpResponse<String> r = block(a, a.toString());
        assertEquals(400, r.statusCode());
        assertEquals("security.block_self", code(r));
        assertEquals(0, count("SELECT count(*) FROM security.blocks"));
    }

    @Test
    void blockUnknownDeletedOrMalformedTargetIs404() throws Exception {
        start(null);
        UUID a = user();
        UUID gone = user();
        try (Connection c = superuser(); PreparedStatement ps = c.prepareStatement(
                "UPDATE auth.users SET deleted_at = now() WHERE id = ?")) {
            ps.setObject(1, gone);
            ps.executeUpdate();
        }
        for (String target : List.of(UUID.randomUUID().toString(), gone.toString(), "nicht-eine-uuid", "123")) {
            HttpResponse<String> r = block(a, target);
            assertEquals(404, r.statusCode(), target);
            assertEquals("security.not_found", code(r), target);
        }
        assertEquals(0, count("SELECT count(*) FROM security.blocks"));
        assertEquals(0, probe.events.size());
    }

    @Test
    void unblockMalformedTargetIs404() throws Exception {
        start(null);
        UUID a = user();
        HttpResponse<String> r = unblock(a, "kaputt");
        assertEquals(404, r.statusCode());
        assertEquals("security.not_found", code(r));
    }

    @Test
    void blocksListShowsOnlyOwnEntriesAndIsNoStore() throws Exception {
        start(null);
        UUID a = user();
        UUID b = user();
        UUID c = user();
        UUID d = user();
        assertEquals(303, block(a, b.toString()).statusCode());
        assertEquals(303, block(a, c.toString()).statusCode());
        assertEquals(303, block(d, b.toString()).statusCode());
        assertEquals(303, block(b, a.toString()).statusCode());

        HttpResponse<String> r = get("/security/blocks", a, "text/html");
        assertEquals(200, r.statusCode());
        assertTrue(r.headers().firstValue("Cache-Control").orElse("").contains("no-store"),
                r.headers().firstValue("Cache-Control").orElse(null));
        String body = r.body();
        assertTrue(body.contains("data-blocked=\"" + b + "\""), body);
        assertTrue(body.contains("data-blocked=\"" + c + "\""), body);
        assertTrue(body.contains("/security/unblock/" + b), body);
        assertFalse(body.contains("data-blocked=\"" + a + "\""), "nicht der, der mich blockiert hat");
        assertFalse(body.contains("data-blocked=\"" + d + "\""), body);
        assertFalse(body.contains(d.toString()), "fremde Blocks bleiben unsichtbar");

        HttpResponse<String> other = get("/security/blocks", d, "text/html");
        assertTrue(other.body().contains("data-blocked=\"" + b + "\""));
        assertFalse(other.body().contains("data-blocked=\"" + c + "\""));
    }

    @Test
    void withoutPrincipalIs401() throws Exception {
        start(null);
        UUID b = user();
        assertEquals(401, get("/security/blocks", null, PROBLEM).statusCode());
        assertEquals(401, post("/security/block/" + b, null, true).statusCode());
        assertEquals(401, post("/security/unblock/" + b, null, true).statusCode());
        assertEquals(0, count("SELECT count(*) FROM security.blocks"));
    }

    @Test
    void postWithoutOriginIs403Csrf() throws Exception {
        start(null);
        UUID a = user();
        UUID b = user();
        HttpResponse<String> r = post("/security/block/" + b, a, false);
        assertEquals(403, r.statusCode());
        assertEquals("http.csrf", code(r));
        assertEquals(0, count("SELECT count(*) FROM security.blocks"));
        assertEquals(403, post("/security/unblock/" + b, a, false).statusCode());
    }

    // ---- Filter ----

    @Test
    void filterOkForPlainTextNullAndEmpty() throws Exception {
        start(FILTERS);
        assertEquals(Verdict.OK, check("Hallo, wie geht es dir?"));
        assertEquals(Verdict.OK, check(null));
        assertEquals(Verdict.OK, check(""));
        assertEquals(Verdict.OK, check("   "));
        assertEquals(Verdict.Kind.OK, Verdict.OK.kind());
        assertNull(Verdict.OK.list());
    }

    @Test
    void filterBlockAndFlag() throws Exception {
        start(FILTERS);
        assertVerdict(Verdict.Kind.BLOCK, "drohung", "ich werde dich umbringen");
        assertVerdict(Verdict.Kind.FLAG, "spam", "Hol dir gratis coins jetzt");
        assertVerdict(Verdict.Kind.OK, null, "nur gratis");
        assertVerdict(Verdict.Kind.OK, null, "coins");
    }

    @Test
    void filterBlockWinsOverFlagAndFirstBlockListWins() throws Exception {
        start(FILTERS);
        // "umbringen" steht in block (drohung) und flag (spam): Block gewinnt
        assertVerdict(Verdict.Kind.BLOCK, "drohung", "gratis coins und umbringen");
        // "abstechen" in zwei Block-Listen: erste in Config-Reihenfolge
        assertVerdict(Verdict.Kind.BLOCK, "drohung", "abstechen");
        assertVerdict(Verdict.Kind.BLOCK, "schimpf", "ein messer");
        // Flag-Treffer plus Block-Treffer einer späteren Block-Liste
        assertVerdict(Verdict.Kind.BLOCK, "schimpf", "Gratis Coins, ein Messer");
    }

    @Test
    void filterNormalizesLeetspeakCaseAndNfkc() throws Exception {
        start(FILTERS);
        assertVerdict(Verdict.Kind.BLOCK, "drohung", "umbr1ng3n");
        assertVerdict(Verdict.Kind.BLOCK, "drohung", "UMBRINGEN");
        assertVerdict(Verdict.Kind.BLOCK, "drohung", "UmBr1nG3N");
        assertVerdict(Verdict.Kind.BLOCK, "drohung", "ＵＭＢＲＩＮＧＥＮ"); // fullwidth
        assertVerdict(Verdict.Kind.BLOCK, "drohung", "4bst3ch3n");
        assertVerdict(Verdict.Kind.BLOCK, "schimpf", "@55"); // @->a, 5->s, 5->s
        assertVerdict(Verdict.Kind.FLAG, "spam", "GR4T15 C0IN5");
    }

    @Test
    void filterMatchesAcrossPunctuationBoundaries() throws Exception {
        start(FILTERS);
        assertVerdict(Verdict.Kind.BLOCK, "drohung", "UMBRINGEN!");
        assertVerdict(Verdict.Kind.BLOCK, "drohung", "(abstechen)");
        assertVerdict(Verdict.Kind.BLOCK, "drohung", "\"umbringen\", sagte er.");
        assertVerdict(Verdict.Kind.BLOCK, "drohung", "x,umbringen;y");
        assertVerdict(Verdict.Kind.FLAG, "spam", "Gratis   Coins!!!");
        assertVerdict(Verdict.Kind.FLAG, "spam", "gratis\ncoins");
    }

    @Test
    void filterMatchesWholeTokensOnly() throws Exception {
        start(FILTERS);
        assertVerdict(Verdict.Kind.OK, null, "class");
        assertVerdict(Verdict.Kind.OK, null, "Das ist eine Klasse und ein Passagier, Bassin, Assistent");
        assertVerdict(Verdict.Kind.OK, null, "umbringens");
        assertVerdict(Verdict.Kind.OK, null, "erumbringen");
        assertVerdict(Verdict.Kind.OK, null, "um-bringen");
        assertVerdict(Verdict.Kind.OK, null, "um bringen");
        assertVerdict(Verdict.Kind.BLOCK, "schimpf", "du ass");
        assertVerdict(Verdict.Kind.OK, null, "gratis x coins");
        assertVerdict(Verdict.Kind.OK, null, "coins gratis");
    }

    // ---- Config-Fehler ----

    @Test
    void badFilterConfigsFailStart() throws Exception {
        List<String> bad = new ArrayList<>(List.of(
                "{\"filters\":[{\"name\":\"Bad Name\",\"mode\":\"block\",\"words\":[\"x\"]}]}",
                "{\"filters\":[{\"name\":\"a\",\"mode\":\"block\",\"words\":[\"x\"]}]}",
                "{\"filters\":[{\"name\":\"1abc\",\"mode\":\"block\",\"words\":[\"x\"]}]}",
                "{\"filters\":[{\"name\":\"" + "a".repeat(32) + "\",\"mode\":\"block\",\"words\":[\"x\"]}]}",
                "{\"filters\":[{\"name\":\"okay\",\"mode\":\"delete\",\"words\":[\"x\"]}]}",
                "{\"filters\":[{\"name\":\"okay\",\"words\":[\"x\"]}]}",
                "{\"filters\":[{\"name\":\"okay\",\"mode\":\"block\",\"words\":[]}]}",
                "{\"filters\":[{\"name\":\"okay\",\"mode\":\"block\"}]}",
                "{\"filters\":[{\"name\":\"okay\",\"mode\":\"block\",\"words\":[\"\"]}]}",
                "{\"filters\":[{\"name\":\"okay\",\"mode\":\"block\",\"words\":[\"ok\",\"\"]}]}",
                "{\"filters\":[{\"name\":\"okay\",\"mode\":\"block\",\"words\":[\"x\"]},"
                        + "{\"name\":\"okay\",\"mode\":\"flag\",\"words\":[\"y\"]}]}"));
        for (String json : bad) {
            assertThrows(RuntimeException.class, () -> start(json), json);
            assertNull(kernel, "kein laufender Kernel nach Startfehler: " + json);
            resetDb();
        }
    }

    @Test
    void missingOrEmptyFiltersConfigStartsAndIsAlwaysOk() throws Exception {
        start(null);
        assertEquals(Verdict.OK, check("umbringen"));
        kernel.stop();
        kernel = null;
        resetDb();
        start("{}");
        assertEquals(Verdict.OK, check("umbringen"));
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
            try (Connection c = superuser(); PreparedStatement ps = c.prepareStatement(
                    "SELECT status FROM kernel.gdpr_requests WHERE id = ?")) {
                ps.setObject(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    status = rs.next() ? rs.getString(1) : null;
                }
            }
            if ("done".equals(status)) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Löschanfrage nicht 'done', zuletzt: " + status);
    }

    @Test
    void gdprExportContainsOwnBlocksOnly() throws Exception {
        start(null);
        UUID a = user();
        UUID b = user();
        UUID c = user();
        UUID d = user();
        assertEquals(303, block(a, b.toString()).statusCode());
        assertEquals(303, block(a, c.toString()).statusCode());
        assertEquals(303, block(d, a.toString()).statusCode());
        assertEquals(303, block(c, d.toString()).statusCode());

        GdprService gdpr = probe.ctx.get().port(GdprService.class);
        String json = securityJson(gdpr.export(a));
        assertNotNull(JSON.readTree(json));
        assertTrue(json.contains(b.toString()), json);
        assertTrue(json.contains(c.toString()), json);
        assertTrue(json.contains("created_at"), json);
        assertFalse(json.contains(d.toString()), "wer mich blockiert hat, gehört nicht in meinen Export: " + json);
    }

    @Test
    void gdprDeleteRemovesOwnBlocksKeepsBlocksAgainstUserAndIsIdempotent() throws Exception {
        start(null);
        UUID a = user();
        UUID b = user();
        UUID c = user();
        assertEquals(303, block(a, b.toString()).statusCode());
        assertEquals(303, block(a, c.toString()).statusCode());
        assertEquals(303, block(c, a.toString()).statusCode());
        assertEquals(303, block(b, c.toString()).statusCode());

        GdprService gdpr = probe.ctx.get().port(GdprService.class);
        awaitDone(gdpr.requestDelete(a, DeleteOptions.defaults()));

        assertEquals(0, count("SELECT count(*) FROM security.blocks WHERE blocker_id = ?", a));
        assertEquals(1, blockRows(c, a), "Block gegen den gelöschten User bleibt");
        assertEquals(1, blockRows(b, c), "fremde Blocks unberührt");

        awaitDone(gdpr.requestDelete(a, DeleteOptions.defaults()));
        assertEquals(1, blockRows(c, a));
        assertEquals(1, blockRows(b, c));
    }
}
