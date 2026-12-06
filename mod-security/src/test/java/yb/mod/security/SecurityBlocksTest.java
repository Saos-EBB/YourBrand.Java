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
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;
import yb.ports.security.ContentFilter;
import yb.ports.security.UserBlocked;
import yb.ports.security.Verdict;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Blockieren, Entblocken, Port is_blocked, Liste, Event, DSGVO-Hook (Vertrag PR A). */
class SecurityBlocksTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Test-Modul: zählt UserBlocked und gibt den ContentFilter-Port heraus. */
    private static final class Probe implements Module {
        final List<UserBlocked> seen = new CopyOnWriteArrayList<>();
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
        public void start(ModuleContext ctx) {
            ctx.events().on(UserBlocked.class, (e, c) -> seen.add(e));
            filter.set(ctx.port(ContentFilter.class));
        }
    }

    Kernel kernel;
    HttpClient http;
    Probe probe;
    UUID alice;
    UUID bob;
    UUID carol;

    @BeforeEach
    void reset() throws Exception {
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

    private void start(String securityJson) throws Exception {
        TenantConfig b = tenant("dev", List.of("auth", "security", "probe"));
        Map<String, JsonNode> cfg = securityJson == null ? Map.of() : Map.of("security", JSON.readTree(securityJson));
        TenantConfig t = new TenantConfig(b.slug(), b.name(), b.http(), b.db(), b.jobs(), b.ws(), b.texts(), b.modules(), cfg);
        kernel = TestKernel.start(t, secrets(), crypto(), null, List.<Module>of(new StubAuth(), new SecurityModule(), probe));
        alice = user("alice", "user");
        bob = user("bob", "user");
        carol = user("carol", "user");
    }

    private UUID user(String handle, String role) throws Exception {
        UUID id = UUID.randomUUID();
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO auth.users (id, handle, role) VALUES (?, ?, ?)")) {
            p.setObject(1, id);
            p.setString(2, handle);
            p.setString(3, role);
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

    private boolean isBlocked(UUID a, UUID b) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement("SELECT security.is_blocked(?, ?)")) {
            p.setObject(1, a);
            p.setObject(2, b);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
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

    private void awaitEvents(int n) throws Exception {
        long end = System.currentTimeMillis() + 15_000;
        while (probe.seen.size() < n && System.currentTimeMillis() < end) {
            Thread.sleep(100);
        }
        assertEquals(n, probe.seen.size());
    }

    @Test
    void blockCreatesRowRedirectsAndIsBlockedWorksBothWays() throws Exception {
        start(null);
        assertFalse(isBlocked(alice, bob));
        HttpResponse<String> r = post(alice, "/security/block/" + bob);
        assertEquals(303, r.statusCode());
        assertEquals("/security/blocks", r.headers().firstValue("Location").orElse(null));
        assertTrue(isBlocked(alice, bob));
        assertTrue(isBlocked(bob, alice));
        assertFalse(isBlocked(alice, carol));
        assertFalse(isBlocked(bob, carol));
    }

    @Test
    void unblockRemovesAndIsIdempotent() throws Exception {
        start(null);
        post(alice, "/security/block/" + bob);
        HttpResponse<String> r = post(alice, "/security/unblock/" + bob);
        assertEquals(303, r.statusCode());
        assertEquals("/security/blocks", r.headers().firstValue("Location").orElse(null));
        assertFalse(isBlocked(alice, bob));
        assertEquals(303, post(alice, "/security/unblock/" + bob).statusCode());
        assertEquals(303, post(alice, "/security/unblock/" + carol).statusCode());
        assertFalse(isBlocked(alice, bob));
    }

    @Test
    void unblockOnlyRemovesOwnBlock() throws Exception {
        start(null);
        post(alice, "/security/block/" + bob);
        // Bob entblockt "alice" für sich: sein eigener (nicht vorhandener) Block, Alices bleibt.
        assertEquals(303, post(bob, "/security/unblock/" + alice).statusCode());
        assertTrue(isBlocked(alice, bob));
    }

    @Test
    void blockSelfIs400() throws Exception {
        start(null);
        HttpResponse<String> r = post(alice, "/security/block/" + alice);
        assertEquals(400, r.statusCode());
        assertEquals("security.block_self", JSON.readTree(r.body()).path("code").asText());
        assertEquals(0, count("SELECT count(*) FROM security.blocks"));
    }

    @Test
    void unknownOrDeletedTargetIs404() throws Exception {
        start(null);
        HttpResponse<String> r = post(alice, "/security/block/" + UUID.randomUUID());
        assertEquals(404, r.statusCode());
        assertEquals("security.not_found", JSON.readTree(r.body()).path("code").asText());
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "UPDATE auth.users SET deleted_at = now() WHERE id = ?")) {
            p.setObject(1, carol);
            p.executeUpdate();
        }
        assertEquals(404, post(alice, "/security/block/" + carol).statusCode());
        assertEquals(0, count("SELECT count(*) FROM security.blocks"));
    }

    @Test
    void nonUuidIs404() throws Exception {
        start(null);
        for (String bad : new String[]{"abc", "1", "1-1-1-1-1", "00000000-0000-0000-0000-00000000000g", "%20"}) {
            HttpResponse<String> b = post(alice, "/security/block/" + bad);
            assertEquals(404, b.statusCode(), bad);
            assertEquals(404, post(alice, "/security/unblock/" + bad).statusCode(), bad);
        }
        assertEquals("security.not_found",
                JSON.readTree(post(alice, "/security/block/abc").body()).path("code").asText());
    }

    @Test
    void withoutLoginIs401() throws Exception {
        start(null);
        assertEquals(401, post(null, "/security/block/" + bob).statusCode());
        assertEquals(401, post(null, "/security/unblock/" + bob).statusCode());
        assertEquals(401, get(null, "/security/blocks").statusCode());
        assertEquals(0, count("SELECT count(*) FROM security.blocks"));
    }

    @Test
    void duplicateBlockKeepsTimestampAndFiresEventOnlyOnce() throws Exception {
        start(null);
        post(alice, "/security/block/" + bob);
        awaitEvents(1);
        java.time.OffsetDateTime first;
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "SELECT created_at FROM security.blocks WHERE blocker_id = ?")) {
            p.setObject(1, alice);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                first = rs.getObject(1, java.time.OffsetDateTime.class);
            }
        }
        assertEquals(303, post(alice, "/security/block/" + bob).statusCode());
        assertEquals(1, count("SELECT count(*) FROM security.blocks"));
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "SELECT created_at FROM security.blocks WHERE blocker_id = ?")) {
            p.setObject(1, alice);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                assertEquals(first, rs.getObject(1, java.time.OffsetDateTime.class));
            }
        }
        // Ein weiterer, echter Block löst ein zweites Event aus; das beweist, dass der erste Doppelaufruf keins geplant hat.
        post(alice, "/security/block/" + carol);
        awaitEvents(2);
        assertEquals(2, probe.seen.size());
        assertEquals(new UserBlocked(alice, bob), probe.seen.get(0));
        assertEquals(new UserBlocked(alice, carol), probe.seen.get(1));
    }

    @Test
    void listShowsOnlyOwnBlocksNewestFirst() throws Exception {
        start(null);
        post(alice, "/security/block/" + bob);
        post(alice, "/security/block/" + carol);
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "UPDATE security.blocks SET created_at = now() - interval '1 minute' WHERE blocker_id = ? AND blocked_id = ?")) {
            p.setObject(1, alice);
            p.setObject(2, bob);
            assertEquals(1, p.executeUpdate());
        }
        post(bob, "/security/block/" + carol);
        post(carol, "/security/block/" + alice);

        HttpResponse<String> r = get(alice, "/security/blocks");
        assertEquals(200, r.statusCode());
        assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(null));
        String body = r.body();
        assertTrue(body.contains("data-blocked=\"" + bob + "\""));
        assertTrue(body.contains("data-blocked=\"" + carol + "\""));
        assertFalse(body.contains(alice.toString()), "die eigene Id steht nie als Eintrag da");
        assertTrue(body.indexOf(carol.toString()) < body.indexOf(bob.toString()), "neueste zuerst");
        assertTrue(body.contains("action=\"/security/unblock/" + bob + "\""));
        assertTrue(body.contains("method=\"post\""));

        // IDOR: Bob sieht nur seine eigene Liste, nicht Alices Einträge.
        String bobs = get(bob, "/security/blocks").body();
        assertTrue(bobs.contains("data-blocked=\"" + carol + "\""));
        assertFalse(bobs.contains("data-blocked=\"" + bob + "\""));
        assertEquals(1, bobs.split("data-blocked=", -1).length - 1);
        // Wer nur blockiert wurde (Dave-Fall), sieht den Blocker nicht.
        String carols = get(carol, "/security/blocks").body();
        assertEquals(1, carols.split("data-blocked=", -1).length - 1);
        assertTrue(carols.contains("data-blocked=\"" + alice + "\""));
        assertFalse(carols.contains("data-blocked=\"" + bob + "\""));
    }

    @Test
    void emptyListAndNav() throws Exception {
        start(null);
        HttpResponse<String> r = get(alice, "/security/blocks");
        assertEquals(200, r.statusCode());
        assertFalse(r.body().contains("data-blocked"));
        assertTrue(r.body().contains("href=\"/security/blocks\""), "Nav-Eintrag für eingeloggte User");
        assertFalse(get(null, "/").body().contains("/security/blocks"), "Gast sieht den Eintrag nicht");
    }

    @Test
    void checkConstraintAndRolePrivileges() throws Exception {
        start(null);
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO security.blocks (blocker_id, blocked_id) VALUES (?, ?)")) {
            p.setObject(1, alice);
            p.setObject(2, alice);
            assertThrows(java.sql.SQLException.class, p::executeUpdate);
        }
        try (Connection c = module("security"); PreparedStatement p = c.prepareStatement(
                "UPDATE security.blocks SET created_at = now()")) {
            assertThrows(java.sql.SQLException.class, p::executeUpdate);
        }
    }

    @Test
    void gdprExportAndDelete() throws Exception {
        start(null);
        post(alice, "/security/block/" + bob);
        post(alice, "/security/block/" + carol);
        post(bob, "/security/block/" + alice);
        SecurityGdpr hook = new SecurityGdpr();
        try (Connection c = module("security")) {
            JsonNode ex = hook.export(alice, c);
            assertEquals(2, ex.path("blocks").size());
            Set<String> ids = Set.of(ex.path("blocks").get(0).path("blocked_id").asText(),
                    ex.path("blocks").get(1).path("blocked_id").asText());
            assertEquals(Set.of(bob.toString(), carol.toString()), ids);
            assertFalse(ex.path("blocks").get(0).path("created_at").asText().isEmpty());
            assertEquals(1, hook.export(bob, c).path("blocks").size());

            hook.delete(alice, new yb.kernel.gdpr.DeleteOptions(true), c);
            hook.delete(alice, new yb.kernel.gdpr.DeleteOptions(true), c);
        }
        assertEquals(0, count("SELECT count(*) FROM security.blocks WHERE blocker_id = ?", alice));
        // Bob hat Alice blockiert: bleibt stehen.
        assertEquals(1, count("SELECT count(*) FROM security.blocks WHERE blocker_id = ?", bob));
        assertTrue(isBlocked(alice, bob));
        assertFalse(isBlocked(alice, carol));
    }

    @Test
    void blocksCascadeWhenUserRowIsRemoved() throws Exception {
        start(null);
        post(alice, "/security/block/" + bob);
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement("DELETE FROM auth.users WHERE id = ?")) {
            p.setObject(1, bob);
            p.executeUpdate();
        }
        assertEquals(0, count("SELECT count(*) FROM security.blocks"));
    }

    @Test
    void filterPortIsProvidedFromConfig() throws Exception {
        start("{\"filters\":[{\"name\":\"drohung\",\"mode\":\"block\",\"words\":[\"umbringen\"]}]}");
        assertEquals(new Verdict(Verdict.Kind.BLOCK, "drohung"), probe.filter.get().check("Ich werde dich UMBR1NGEN!"));
        assertEquals(Verdict.OK, probe.filter.get().check("hallo"));
    }

    @Test
    void badFilterConfigFailsStart() throws Exception {
        TenantConfig b = tenant("dev", List.of("auth", "security"));
        for (String bad : new String[]{
                "{\"filters\":[{\"name\":\"Bad\",\"mode\":\"block\",\"words\":[\"x\"]}]}",
                "{\"filters\":[{\"name\":\"ok\",\"mode\":\"other\",\"words\":[\"x\"]}]}",
                "{\"filters\":[{\"name\":\"ok\",\"mode\":\"block\",\"words\":[]}]}"}) {
            TenantConfig t = new TenantConfig(b.slug(), b.name(), b.http(), b.db(), b.jobs(), b.ws(), b.texts(),
                    b.modules(), Map.of("security", JSON.readTree(bad)));
            assertThrows(ModuleException.class,
                    () -> TestKernel.start(t, secrets(), crypto(), null, List.<Module>of(new StubAuth(), new SecurityModule())), bad);
            resetDb();
        }
    }

    @Test
    void blockLimitPerUser() throws Exception {
        start(null);
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement("""
                WITH u AS (INSERT INTO auth.users (id, handle, role)
                           SELECT gen_random_uuid(), 'many' || g, 'user' FROM generate_series(1, ?) g RETURNING id)
                INSERT INTO security.blocks (blocker_id, blocked_id) SELECT ?, id FROM u""")) {
            p.setInt(1, SecurityModule.MAX_BLOCKS);
            p.setObject(2, alice);
            p.executeUpdate();
        }
        HttpResponse<String> r = post(alice, "/security/block/" + bob);
        assertEquals(409, r.statusCode());
        assertEquals("security.too_many_blocks", JSON.readTree(r.body()).path("code").asText());
        assertEquals(SecurityModule.MAX_BLOCKS, count("SELECT count(*) FROM security.blocks WHERE blocker_id = ?", alice));
        // Ein schon bestehender Block bleibt idempotent, auch an der Grenze
        UUID existing;
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "SELECT blocked_id FROM security.blocks WHERE blocker_id = ? LIMIT 1")) {
            p.setObject(1, alice);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                existing = rs.getObject(1, UUID.class);
            }
        }
        assertEquals(303, post(alice, "/security/block/" + existing).statusCode());
    }
}
