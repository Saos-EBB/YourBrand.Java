package yb.mod.chat;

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
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.ports.security.UserBlocked;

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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Senden, Lesen, Bearbeiten, Löschen, IDOR, AAD, Filter, Rate-Limit, Paginierung, RLS, WebSocket und DSGVO. */
class ChatTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    Kernel kernel;
    HttpClient http;
    UUID alice;
    UUID bob;
    UUID carol;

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

    /** security ohne ContentFilter: der Start von chat muss scheitern. */
    private static final class NoFilterSecurity implements Module {
        @Override
        public String name() {
            return "security";
        }

        @Override
        public Set<String> dbPorts() {
            return Set.of("security.is_blocked(uuid, uuid)", "security.create_case(text, text, text, uuid, uuid, uuid, jsonb)");
        }

        @Override
        public void start(ModuleContext c) {
        }
    }

    Probe probe = new Probe();
    String slug = "dev";

    private void start(String chatJson, boolean security) throws Exception {
        start(chatJson, security, new StubSecurity());
    }

    private void start(String chatJson, boolean security, Module securityModule) throws Exception {
        List<String> names = new ArrayList<>(List.of("auth", "connections", "profile", "media", "chat", "probe"));
        List<Module> mods = new ArrayList<>(List.of(new StubAuth(), new StubConnections(), new StubProfile(),
                new StubMedia(), new ChatModule(), probe));
        if (security) {
            names.add(1, "security");
        }
        mods.add(securityModule);   // der Kernel kennt uses()-Module immer, aktiv nur mit Eintrag in names
        TenantConfig base = tenant(slug, names);
        Map<String, JsonNode> cfg = chatJson == null ? Map.of() : Map.of("chat", JSON.readTree(chatJson));
        TenantConfig t = new TenantConfig(base.slug(), base.name(), base.http(), base.db(), base.jobs(), base.ws(),
                base.texts(), base.modules(), cfg);
        kernel = TestKernel.startFastJobs(t, secrets(), crypto(), null, mods);
        alice = user("alice");
        bob = user("bob");
        carol = user("carol");
        connect(alice, bob);
        for (UUID u : List.of(alice, bob, carol)) {
            exec("INSERT INTO profile.cards (user_id, display_name) VALUES ('" + u + "', 'Name <" + u.toString().substring(0, 4) + ">')");
        }
    }

    private void start() throws Exception {
        start("{\"ratePerMinute\": 1000}", true);
    }

    @Test
    void seedPortIsOfferedOnlyInDevAndSendsThroughTheNormalPath() throws Exception {
        start();
        yb.ports.devseed.SeedChat seed = probe.ctx.optionalPort(yb.ports.devseed.SeedChat.class).orElseThrow();
        seed.send(alice, bob, "Hallo vom Seed");
        assertEquals(1, count("SELECT count(*) FROM chat.messages WHERE sender_id = ?", alice));
        // verschlüsselt, nie Klartext in der Spalte
        assertFalse(one("SELECT encode(body_enc, 'escape') FROM chat.messages").contains("Hallo vom Seed"));
        // ohne angenommene Verbindung: Fehler der tx, keine Nachricht
        assertThrows(yb.kernel.http.ApiError.class, () -> seed.send(alice, carol, "nein"));
        assertEquals(1, count("SELECT count(*) FROM chat.messages"));
        // der Filter gilt auch für den Seed
        assertThrows(yb.kernel.http.ApiError.class, () -> seed.send(alice, bob, "verboten"));
        assertEquals(1, count("SELECT count(*) FROM chat.messages"));
    }

    @Test
    void seedPortIsNotOfferedOutsideDev() throws Exception {
        slug = "acme";
        start();
        assertTrue(probe.ctx.optionalPort(yb.ports.devseed.SeedChat.class).isEmpty());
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

    private void connect(UUID a, UUID b) throws Exception {
        exec("INSERT INTO connections.accepted (a_id, b_id) VALUES ('" + a + "', '" + b + "')");
    }

    private void exec(String sql) throws Exception {
        try (Connection c = superuser(); java.sql.Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private String one(String sql, Object... args) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                p.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private int count(String sql, Object... args) throws Exception {
        return Integer.parseInt(one(sql, args));
    }

    private HttpResponse<String> post(UUID as, String path, String... form) throws Exception {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i + 1 < form.length; i += 2) {
            if (body.length() > 0) {
                body.append('&');
            }
            body.append(URLEncoder.encode(form[i], StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(form[i + 1], StandardCharsets.UTF_8));
        }
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Origin", ORIGIN).header("Accept", "application/problem+json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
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

    private String send(UUID from, UUID to, String text) throws Exception {
        HttpResponse<String> r = post(from, "/chat/" + to + "/send", "text", text);
        assertEquals(303, r.statusCode(), r.body());
        return one("SELECT id FROM chat.messages WHERE sender_id = ? ORDER BY id DESC LIMIT 1", from);
    }

    private static String code(HttpResponse<String> r) throws Exception {
        return JSON.readTree(r.body()).path("code").asText();
    }

    private static int occurrences(String body, String needle) {
        int n = 0;
        for (int i = body.indexOf(needle); i >= 0; i = body.indexOf(needle, i + 1)) {
            n++;
        }
        return n;
    }

    // ---------------------------------------------------------------- Verbindung und Block

    @Test
    void sendRequiresConnection() throws Exception {
        start();
        HttpResponse<String> r = post(carol, "/chat/" + alice + "/send", "text", "hi");
        assertEquals(403, r.statusCode());
        assertEquals("chat.not_connected", code(r));
        assertEquals(0, count("SELECT count(*) FROM chat.messages"));
        assertEquals(0, count("SELECT count(*) FROM chat.conversations"));
    }

    @Test
    void blockedInEitherDirectionCannotSendOrRead() throws Exception {
        start();
        send(alice, bob, "vorher");
        exec("INSERT INTO security.blocks (blocker_id, blocked_id) VALUES ('" + bob + "', '" + alice + "')");
        assertEquals(403, post(alice, "/chat/" + bob + "/send", "text", "x").statusCode());
        assertEquals(403, post(bob, "/chat/" + alice + "/send", "text", "x").statusCode());
        assertEquals(404, get(alice, "/chat/" + bob).statusCode());
        assertEquals(404, get(bob, "/chat/" + alice).statusCode());
        assertFalse(get(alice, "/chat").body().contains("data-conversation"));
        assertEquals(1, count("SELECT count(*) FROM chat.messages"));
    }

    @Test
    void noSelfNoUnknownNoGarbage() throws Exception {
        start();
        assertEquals(404, post(alice, "/chat/" + alice + "/send", "text", "x").statusCode());
        assertEquals(404, post(alice, "/chat/nix/send", "text", "x").statusCode());
        assertEquals(404, get(alice, "/chat/" + alice).statusCode());
        assertEquals(404, get(alice, "/chat/" + UUID.randomUUID()).statusCode());
        assertEquals(401, post(null, "/chat/" + bob + "/send", "text", "x").statusCode());
        assertEquals(401, get(null, "/chat").statusCode());
    }

    // ---------------------------------------------------------------- Senden, Verschlüsselung, XSS

    @Test
    void messageIsStoredEncryptedAndRenderedEscaped() throws Exception {
        start();
        String payload = "<script>alert(1)</script> & \"q\"";
        String id = send(alice, bob, payload);
        String ciphertext = one("SELECT encode(body_enc, 'escape') FROM chat.messages WHERE id = ?::uuid", id);
        assertFalse(ciphertext.contains("alert"), "Klartext in der DB");
        for (UUID u : List.of(alice, bob)) {
            String page = get(u, "/chat/" + (u.equals(alice) ? bob : alice)).body();
            assertTrue(page.contains("&lt;script&gt;alert(1)&lt;/script&gt;"), page);
            assertFalse(page.contains("<script>alert"));
        }
        String list = get(bob, "/chat").body();
        assertTrue(list.contains("&lt;script&gt;"), list);
        assertFalse(list.contains("<script>alert"));
        assertTrue(list.contains("Name &lt;"), "Anzeigename maskiert");
    }

    @Test
    void validationAndOrder() throws Exception {
        start("{\"maxLength\": 10, \"ratePerMinute\": 1000}", true);
        assertEquals(400, post(alice, "/chat/" + bob + "/send", "text", "   ").statusCode());
        assertEquals(400, post(alice, "/chat/" + bob + "/send", "text", "12345678901").statusCode());
        assertEquals(303, post(alice, "/chat/" + bob + "/send", "text", "1234567890").statusCode());
        assertEquals(303, post(alice, "/chat/" + bob + "/send", "text", "ääääääääää").statusCode());   // Code Points
        assertEquals(400, post(alice, "/chat/" + bob + "/send", "text", "a\u0000b").statusCode());
        assertEquals(400, post(alice, "/chat/" + bob + "/send", "text", "a\u001Bb").statusCode());
        assertEquals(303, post(alice, "/chat/" + bob + "/send", "text", "a\nb").statusCode());
        assertEquals(400, post(alice, "/chat/" + bob + "/send").statusCode());
        assertEquals(3, count("SELECT count(*) FROM chat.messages"));
        // Verbindung vor Eingabe: Fremde bekommen auch bei kaputtem Text 403
        assertEquals(403, post(carol, "/chat/" + alice + "/send", "text", "").statusCode());
    }

    @Test
    void fetchGetsJson() throws Exception {
        start();
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + "/chat/" + bob + "/send"))
                .header("Origin", ORIGIN).header("X-Test-User", alice.toString()).header("X-Requested-With", "fetch")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("text=hi")).build();
        HttpResponse<String> resp = http.send(r, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());
        assertEquals(one("SELECT id FROM chat.messages"), JSON.readTree(resp.body()).path("id").asText());
    }

    @Test
    void rateLimitCountsPerUser() throws Exception {
        start("{\"ratePerMinute\": 3}", true);
        for (int i = 0; i < 3; i++) {
            assertEquals(303, post(alice, "/chat/" + bob + "/send", "text", "m" + i).statusCode());
        }
        HttpResponse<String> r = post(alice, "/chat/" + bob + "/send", "text", "m3");
        assertEquals(429, r.statusCode());
        assertEquals("chat.rate_limited", code(r));
        assertEquals(303, post(bob, "/chat/" + alice + "/send", "text", "ich").statusCode());   // anderer User
        assertEquals(4, count("SELECT count(*) FROM chat.messages"));
    }

    // ---------------------------------------------------------------- Wortfilter

    @Test
    void filterBlockStoresNothingAndFlagCreatesCaseWithoutText() throws Exception {
        start();
        HttpResponse<String> r = post(alice, "/chat/" + bob + "/send", "text", "das ist verboten");
        assertEquals(422, r.statusCode());
        assertEquals("chat.blocked_content", code(r));
        assertEquals(0, count("SELECT count(*) FROM chat.messages"));
        assertEquals(0, count("SELECT count(*) FROM chat.conversations"));

        String id = send(alice, bob, "kaufe jetzt werbung hier");
        assertEquals(1, count("SELECT count(*) FROM security.cases"));
        assertEquals("filter_hit", one("SELECT kind FROM security.cases"));
        assertEquals("spam", one("SELECT category FROM security.cases"));
        assertEquals("chat", one("SELECT module FROM security.cases"));
        assertEquals(id, one("SELECT ref_id::text FROM security.cases"));
        assertEquals(alice.toString(), one("SELECT subject_id::text FROM security.cases"));
        assertEquals("chat", one("SELECT source FROM security.cases"));
        assertFalse(one("SELECT details::text FROM security.cases").contains("werbung"));
        assertTrue(one("SELECT details::text FROM security.cases").contains("spam"));
    }

    @Test
    void filterAppliesToEdits() throws Exception {
        start();
        String id = send(alice, bob, "hallo");
        assertEquals(422, post(alice, "/chat/messages/" + id + "/edit", "text", "verboten").statusCode());
        assertTrue(get(bob, "/chat/" + alice).body().contains("hallo"));
        assertEquals(303, post(alice, "/chat/messages/" + id + "/edit", "text", "werbung").statusCode());
        assertEquals(1, count("SELECT count(*) FROM security.cases"));
    }

    @Test
    void worksWithoutSecurity() throws Exception {
        start("{\"ratePerMinute\": 1000}", false);
        send(alice, bob, "das ist verboten");   // kein Filter ohne security
        assertTrue(get(bob, "/chat").body().contains("data-conversation"));
        assertEquals(1, count("SELECT count(*) FROM chat.messages"));
    }

    // ---------------------------------------------------------------- IDOR

    @Test
    void foreignConversationAndMessagesAreInvisible() throws Exception {
        start();
        connect(alice, carol);
        String id = send(alice, bob, "geheim");
        // carol ist mit alice verbunden, aber nicht Teil der Unterhaltung alice/bob
        assertEquals(404, get(carol, "/chat/" + bob).statusCode());
        assertFalse(get(carol, "/chat/" + alice).body().contains("geheim"));
        assertFalse(get(carol, "/chat").body().contains("geheim"));
        assertEquals(404, post(carol, "/chat/messages/" + id + "/edit", "text", "x").statusCode());
        assertEquals(404, post(carol, "/chat/messages/" + id + "/delete", "scope", "all").statusCode());
        assertEquals(404, post(carol, "/chat/messages/" + id + "/delete", "scope", "me").statusCode());
        assertEquals(404, post(carol, "/chat/messages/" + UUID.randomUUID() + "/delete", "scope", "me").statusCode());
        assertEquals(404, post(carol, "/chat/messages/nix/edit", "text", "x").statusCode());
        assertEquals(0, count("SELECT count(*) FROM chat.hidden"));
        assertEquals("geheim", plain(id));
    }

    @Test
    void recipientCannotEditOrDeleteForAll() throws Exception {
        start();
        String id = send(alice, bob, "von alice");
        HttpResponse<String> e = post(bob, "/chat/messages/" + id + "/edit", "text", "gefälscht");
        assertEquals(403, e.statusCode());
        assertEquals("chat.forbidden", code(e));
        assertEquals(403, post(bob, "/chat/messages/" + id + "/delete", "scope", "all").statusCode());
        assertEquals("von alice", plain(id));
        assertNull(one("SELECT deleted_at::text FROM chat.messages WHERE id = ?::uuid", id));
        assertEquals(400, post(bob, "/chat/messages/" + id + "/delete", "scope", "bogus").statusCode());
    }

    /** Entschlüsselt über denselben Weg wie die Seite: ohne AAD-Treffer wäre das eine Ausnahme. */
    private String plain(String id) throws Exception {
        byte[] enc;
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement("SELECT body_enc FROM chat.messages WHERE id = ?::uuid")) {
            p.setString(1, id);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                enc = rs.getBytes(1);
            }
        }
        return new String(crypto().fields().decrypt(enc, ChatRoutes.aad(UUID.fromString(id))), StandardCharsets.UTF_8);
    }

    @Test
    void rlsBlocksForeignRowsEvenWithSqlInjectionInTheModule() throws Exception {
        start();
        connect(alice, carol);
        String id = send(alice, bob, "geheim");
        try (Connection c = module("chat")) {
            c.setAutoCommit(false);
            asUser(c, carol);
            try (PreparedStatement p = c.prepareStatement("SELECT count(*) FROM chat.messages")) {
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    assertEquals(0, rs.getInt(1));
                }
            }
            try (PreparedStatement p = c.prepareStatement("UPDATE chat.messages SET deleted_at = now(), body_enc = NULL")) {
                assertEquals(0, p.executeUpdate());
            }
            // Empfänger darf nicht ändern (nur der Absender)
            asUser(c, bob);
            try (PreparedStatement p = c.prepareStatement("UPDATE chat.messages SET body_enc = '\\x00'::bytea")) {
                assertEquals(0, p.executeUpdate());
            }
            // Ausblenden nur für Nachrichten, die man sieht
            asUser(c, carol);
            try (PreparedStatement p = c.prepareStatement("INSERT INTO chat.hidden (user_id, message_id) VALUES (?, ?::uuid)")) {
                p.setObject(1, carol);
                p.setString(2, id);
                assertEquals("42501", assertThrows(SQLException.class, p::executeUpdate).getSQLState());
            }
        }
        assertEquals("geheim", plain(id));
    }

    private static void asUser(Connection c, UUID user) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', ?, true)")) {
            p.setString(1, user.toString());
            p.execute();
        }
    }

    // ---------------------------------------------------------------- AAD

    @Test
    void ciphertextCopiedToAnotherRowIsUnreadableNotAnError() throws Exception {
        start();
        String first = send(alice, bob, "erste");
        String second = send(alice, bob, "zweite");
        exec("UPDATE chat.messages SET body_enc = (SELECT body_enc FROM chat.messages WHERE id = '" + first
                + "') WHERE id = '" + second + "'");
        HttpResponse<String> r = get(bob, "/chat/" + alice);
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("Nachricht nicht lesbar"), r.body());
        assertTrue(r.body().contains("erste"));
        assertFalse(r.body().contains("zweite"));
        assertEquals(200, get(bob, "/chat").statusCode());
        assertThrows(yb.kernel.crypto.CryptoException.class, () -> plain(second));
    }

    // ---------------------------------------------------------------- Bearbeiten und Löschen

    @Test
    void editKeepsAadAndMarksEdited() throws Exception {
        start();
        String id = send(alice, bob, "alt");
        assertEquals(303, post(alice, "/chat/messages/" + id + "/edit", "text", "neu").statusCode());
        assertEquals("neu", plain(id));
        assertNotNull(one("SELECT edited_at::text FROM chat.messages WHERE id = ?::uuid", id));
        String page = get(bob, "/chat/" + alice).body();
        assertTrue(page.contains("neu") && page.contains("bearbeitet"), page);
        assertEquals(400, post(alice, "/chat/messages/" + id + "/edit", "text", "").statusCode());
    }

    @Test
    void deleteForAllClearsContentForBoth() throws Exception {
        start();
        String id = send(alice, bob, "weg damit");
        assertEquals(303, post(alice, "/chat/messages/" + id + "/delete", "scope", "all").statusCode());
        assertNull(one("SELECT encode(body_enc, 'hex') FROM chat.messages WHERE id = ?::uuid", id));
        assertNull(one("SELECT media_id::text FROM chat.messages WHERE id = ?::uuid", id));
        assertNotNull(one("SELECT deleted_at::text FROM chat.messages WHERE id = ?::uuid", id));
        for (UUID u : List.of(alice, bob)) {
            String page = get(u, "/chat/" + (u.equals(alice) ? bob : alice)).body();
            assertTrue(page.contains("Nachricht gelöscht"));
            assertFalse(page.contains("weg damit"));
        }
        assertEquals(303, post(alice, "/chat/messages/" + id + "/delete", "scope", "all").statusCode());   // idempotent
        assertEquals(403, post(alice, "/chat/messages/" + id + "/edit", "text", "wieder da").statusCode());
    }

    @Test
    void deleteForMeHidesOnlyForMe() throws Exception {
        start();
        String id = send(alice, bob, "nur für mich weg");
        assertEquals(303, post(bob, "/chat/messages/" + id + "/delete", "scope", "me").statusCode());
        assertEquals(303, post(bob, "/chat/messages/" + id + "/delete", "scope", "me").statusCode());   // idempotent
        assertEquals(1, count("SELECT count(*) FROM chat.hidden"));
        assertFalse(get(bob, "/chat/" + alice).body().contains("nur für mich weg"));
        assertTrue(get(alice, "/chat/" + bob).body().contains("nur für mich weg"));
        assertFalse(get(bob, "/chat").body().contains("data-conversation"));
    }

    // ---------------------------------------------------------------- Paginierung, Übersicht

    @Test
    void keysetPagination() throws Exception {
        start();
        for (int i = 0; i < 120; i++) {
            send(alice, bob, "msg-" + String.format("%03d", i));
        }
        HttpResponse<String> p1 = get(bob, "/chat/" + alice);
        assertEquals(50, occurrences(p1.body(), "data-message="));
        assertTrue(p1.body().contains("msg-119") && p1.body().contains("msg-070") && !p1.body().contains("msg-069"));
        assertTrue(p1.body().indexOf("msg-070") < p1.body().indexOf("msg-119"), "aufsteigend angezeigt");
        String before1 = older(p1.body());
        HttpResponse<String> p2 = get(bob, "/chat/" + alice + "?before=" + before1);
        assertEquals(50, occurrences(p2.body(), "data-message="));
        assertTrue(p2.body().contains("msg-069") && p2.body().contains("msg-020") && !p2.body().contains("msg-019"));
        String before2 = older(p2.body());
        HttpResponse<String> p3 = get(bob, "/chat/" + alice + "?before=" + before2);
        assertEquals(20, occurrences(p3.body(), "data-message="));
        assertNull(older(p3.body()));
        assertEquals(400, get(bob, "/chat/" + alice + "?before=x").statusCode());
    }

    private static String older(String body) {
        Matcher m = Pattern.compile("data-older=\"([0-9a-f-]{36})\"").matcher(body);
        return m.find() ? m.group(1) : null;
    }

    @Test
    void messageIdsAreMonotonicUuidV7() {
        UUID prev = null;
        Set<UUID> seen = new HashSet<>();
        for (int i = 0; i < 20_000; i++) {
            UUID id = Uuid7.next();
            assertEquals(7, id.version());
            assertEquals(2, id.variant());
            assertTrue(seen.add(id));
            if (prev != null) {
                assertTrue(compareUnsigned(prev, id) < 0, prev + " < " + id);
            }
            prev = id;
        }
        assertTrue(Math.abs(Uuid7.instant(prev).toEpochMilli() - System.currentTimeMillis()) < 10_000);
    }

    private static int compareUnsigned(UUID a, UUID b) {
        int c = Long.compareUnsigned(a.getMostSignificantBits(), b.getMostSignificantBits());
        return c != 0 ? c : Long.compareUnsigned(a.getLeastSignificantBits(), b.getLeastSignificantBits());
    }

    @Test
    void overviewShowsLastMessageUnreadAndDeletedUser() throws Exception {
        start();
        send(alice, bob, "eins");
        send(alice, bob, "x".repeat(200));
        String page = get(bob, "/chat").body();
        assertTrue(page.contains("data-conversation=\"" + alice + "\""));
        assertTrue(page.contains("data-unread=\"2\""), page);
        assertTrue(page.contains("x".repeat(80)) && !page.contains("x".repeat(81)));
        assertFalse(get(alice, "/chat").body().contains("data-unread"));
        exec("DELETE FROM profile.cards WHERE user_id = '" + alice + "'");
        assertTrue(get(bob, "/chat").body().contains("Gelöschter User"));
        exec("UPDATE chat.conversations SET b_read_upto = (SELECT id FROM chat.messages ORDER BY id DESC LIMIT 1) WHERE b_id = greatest('"
                + alice + "'::uuid, '" + bob + "'::uuid)");
        exec("UPDATE chat.conversations SET a_read_upto = (SELECT id FROM chat.messages ORDER BY id DESC LIMIT 1) WHERE a_id = least('"
                + alice + "'::uuid, '" + bob + "'::uuid)");
        assertFalse(get(bob, "/chat").body().contains("data-unread"));
    }

    // ---------------------------------------------------------------- Medien

    private UUID file(UUID owner, String purpose, String status) throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO media.files (id, owner_id, kind, purpose, status) VALUES ('" + id + "', '" + owner + "', 'photo', '"
                + purpose + "', '" + status + "')");
        return id;
    }

    @Test
    void mediaNeedsOwnApprovedChatFileAndIsSharedWithRecipient() throws Exception {
        start();
        UUID ok = file(alice, "chat", "approved");
        UUID pending = file(alice, "chat", "pending");
        UUID profile = file(alice, "profile", "approved");
        UUID foreign = file(carol, "chat", "approved");
        for (UUID bad : List.of(pending, profile, foreign, UUID.randomUUID())) {
            HttpResponse<String> r = post(alice, "/chat/" + bob + "/send", "text", "bild", "media_id", bad.toString());
            assertEquals(400, r.statusCode(), bad.toString());
            assertEquals("chat.media_invalid", code(r));
        }
        assertEquals(400, post(alice, "/chat/" + bob + "/send", "text", "bild", "media_id", "kaputt").statusCode());
        assertEquals(0, count("SELECT count(*) FROM chat.messages"));
        assertEquals(0, count("SELECT count(*) FROM media.shares"));

        assertEquals(303, post(alice, "/chat/" + bob + "/send", "text", "", "media_id", ok.toString()).statusCode());
        assertEquals(1, count("SELECT count(*) FROM media.shares WHERE file_id = ? AND viewer_id = ?", ok, bob));
        String page = get(bob, "/chat/" + alice).body();
        assertTrue(page.contains("<img src=\"/media/" + ok + "\""), page);
        // Löschen für alle löst die Datei von der Nachricht
        String id = one("SELECT id FROM chat.messages");
        post(alice, "/chat/messages/" + id + "/delete", "scope", "all");
        assertNull(one("SELECT media_id::text FROM chat.messages"));
    }

    // ---------------------------------------------------------------- WebSocket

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

    private static JsonNode next(Frames f) throws Exception {
        String s = f.frames.poll(5, TimeUnit.SECONDS);
        assertNotNull(s, "kein Frame");
        return JSON.readTree(s);
    }

    @Test
    void webSocketEventsReachBothSidesAndNobodyElse() throws Exception {
        start();
        Frames fa = connectWs(alice);
        Frames fb = connectWs(bob);
        Frames fc = connectWs(carol);
        String id = send(alice, bob, "live");
        for (Frames f : List.of(fa, fb)) {
            JsonNode m = next(f);
            assertEquals("chat.message.new", m.path("type").asText());
            assertEquals(id, m.path("data").path("id").asText());
            assertEquals(alice.toString(), m.path("data").path("from").asText());
            assertEquals(bob.toString(), m.path("data").path("to").asText());
            assertEquals("live", m.path("data").path("text").asText());
            assertTrue(m.path("data").path("mediaId").isNull());
            assertFalse(m.path("data").path("at").asText().isEmpty());
        }
        post(alice, "/chat/messages/" + id + "/edit", "text", "live2");
        assertEquals("chat.message.edited", next(fb).path("type").asText());
        assertEquals("chat.message.edited", next(fa).path("type").asText());
        post(alice, "/chat/messages/" + id + "/delete", "scope", "all");
        assertEquals("chat.message.deleted", next(fb).path("type").asText());
        assertEquals("chat.message.deleted", next(fa).path("type").asText());
        post(bob, "/chat/messages/" + id + "/delete", "scope", "me");   // nichts
        Thread.sleep(300);
        assertTrue(fc.frames.isEmpty() && fa.frames.isEmpty() && fb.frames.isEmpty());
    }

    // ---------------------------------------------------------------- Config

    @Test
    void badConfigIsStartupError() throws Exception {
        for (String json : List.of("{\"maxLength\": 0}", "{\"ratePerMinute\": \"x\"}", "{\"nope\": 1}", "{\"maxLength\": 1.5}", "{\"editMinutes\": 0}")) {
            assertThrows(Exception.class, () -> start(json, true), json);
            if (kernel != null) {
                kernel.stop();
                kernel = null;
            }
            resetDb();
        }
    }

    // ---------------------------------------------------------------- DSGVO

    @Test
    void gdprExportAndDeleteBothVariants() throws Exception {
        start();
        String own = send(alice, bob, "meins");
        String foreign = send(bob, alice, "seins");
        exec("INSERT INTO chat.hidden (user_id, message_id) VALUES ('" + alice + "', '" + foreign + "')");
        exec("INSERT INTO chat.settings (user_id) VALUES ('" + alice + "')");
        ChatGdpr hook = new ChatGdpr(crypto().fields());
        try (Connection c = module("chat")) {
            c.setAutoCommit(false);
            asUser(c, alice);
            JsonNode export = hook.export(alice, c);
            assertEquals(1, export.path("messages").size());
            JsonNode m = export.path("messages").get(0);
            assertEquals(own, m.path("id").asText());
            assertEquals("meins", m.path("text").asText());
            assertEquals(bob.toString(), m.path("to").asText());
            assertFalse(export.toString().contains("seins"), "Text der Gegenseite im Export");

            hook.delete(alice, new DeleteOptions(false), c);   // Nachrichten bleiben
            hook.delete(alice, new DeleteOptions(false), c);
            c.commit();
        }
        assertEquals("meins", plain(own));
        assertEquals(0, count("SELECT count(*) FROM chat.hidden"));
        assertEquals(0, count("SELECT count(*) FROM chat.settings"));
        try (Connection c = module("chat")) {
            c.setAutoCommit(false);
            asUser(c, alice);
            hook.delete(alice, new DeleteOptions(true), c);
            hook.delete(alice, new DeleteOptions(true), c);   // idempotent
            c.commit();
        }
        assertNull(one("SELECT encode(body_enc, 'hex') FROM chat.messages WHERE id = ?::uuid", own));
        assertNotNull(one("SELECT deleted_at::text FROM chat.messages WHERE id = ?::uuid", own));
        assertEquals("seins", plain(foreign), "Nachrichten der Gegenseite bleiben");
    }

    // ---------------------------------------------------------------- Review-Fixes

    @Test
    void deleteForAllUnsharesUnlessAnotherMessageStillUsesTheFile() throws Exception {
        start();
        UUID file = file(alice, "chat", "approved");
        assertEquals(303, post(alice, "/chat/" + bob + "/send", "text", "eins", "media_id", file.toString()).statusCode());
        String first = one("SELECT id FROM chat.messages ORDER BY id DESC LIMIT 1");
        assertEquals(303, post(alice, "/chat/" + bob + "/send", "text", "zwei", "media_id", file.toString()).statusCode());
        String second = one("SELECT id FROM chat.messages ORDER BY id DESC LIMIT 1");
        assertEquals(1, count("SELECT count(*) FROM media.shares WHERE viewer_id = ?", bob));
        post(alice, "/chat/messages/" + first + "/delete", "scope", "all");
        assertEquals(1, count("SELECT count(*) FROM media.shares WHERE viewer_id = ?", bob), "zweite Nachricht nutzt die Datei noch");
        post(alice, "/chat/messages/" + second + "/delete", "scope", "all");
        assertEquals(0, count("SELECT count(*) FROM media.shares"));
    }

    private void waitFor(String sql, int expected) throws Exception {
        long end = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < end && count(sql) != expected) {
            Thread.sleep(100);
        }
        assertEquals(expected, count(sql));
    }

    @Test
    void blockUnsharesFilesBothWaysAndForgedEventDoesNothing() throws Exception {
        start();
        UUID fa = file(alice, "chat", "approved");
        UUID fb = file(bob, "chat", "approved");
        assertEquals(303, post(alice, "/chat/" + bob + "/send", "text", "x", "media_id", fa.toString()).statusCode());
        assertEquals(303, post(bob, "/chat/" + alice + "/send", "text", "y", "media_id", fb.toString()).statusCode());
        assertEquals(2, count("SELECT count(*) FROM media.shares"));
        // gefälschtes Event ohne Blockierung in security
        probe.ctx.db().tx(carol, c -> {
            probe.ctx.events().later(new UserBlocked(alice, bob));
            return null;
        });
        waitFor("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'probe.event'", 0);   // Event verarbeitet
        assertEquals(2, count("SELECT count(*) FROM media.shares"));
        exec("INSERT INTO security.blocks (blocker_id, blocked_id) VALUES ('" + bob + "', '" + alice + "')");
        probe.ctx.db().tx(carol, c -> {
            probe.ctx.events().later(new UserBlocked(bob, alice));
            return null;
        });
        waitFor("SELECT count(*) FROM media.shares", 0);
    }

    @Test
    void markReadSetsOwnColumnNeverBackwardsAndOnlyForRealMessages() throws Exception {
        start();
        String m1 = send(alice, bob, "eins");
        String m2 = send(alice, bob, "zwei");
        try (Connection c = module("chat")) {
            c.setAutoCommit(false);
            asUser(c, bob);
            assertTrue(markRead(c, alice, m2));
            assertTrue(markRead(c, alice, m1), "älter: Unterhaltung getroffen, bewegt aber nichts");
            assertFalse(markRead(c, alice, UUID.randomUUID().toString()), "keine Nachricht der Unterhaltung");
            assertFalse(markRead(c, carol, m2), "keine Unterhaltung mit carol");
            assertFalse(markRead(c, bob, m2), "mit sich selbst");
            c.commit();
            asUser(c, bob);
            try (PreparedStatement p = c.prepareStatement("UPDATE chat.conversations SET a_read_upto = NULL, b_read_upto = NULL")) {
                assertEquals("42501", assertThrows(SQLException.class, p::executeUpdate).getSQLState());
            }
        }
        String mine = one("SELECT CASE WHEN b_id = ?::uuid THEN b_read_upto::text ELSE a_read_upto::text END FROM chat.conversations", bob);
        assertEquals(m2, mine, "nie rückwärts");
        String other = one("SELECT CASE WHEN b_id = ?::uuid THEN a_read_upto::text ELSE b_read_upto::text END FROM chat.conversations", bob);
        assertNull(other, "Spalte der Gegenseite unberührt");
    }

    private static boolean markRead(Connection c, UUID other, String upto) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT chat.mark_read(?, ?::uuid)")) {
            p.setObject(1, other);
            p.setString(2, upto);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    @Test
    void roleCannotSetMediaIdExceptToNull() throws Exception {
        start();
        UUID file = file(alice, "chat", "approved");
        UUID foreign = file(carol, "chat", "approved");
        assertEquals(303, post(alice, "/chat/" + bob + "/send", "text", "bild", "media_id", file.toString()).statusCode());
        String id = one("SELECT id FROM chat.messages");
        try (Connection c = module("chat")) {
            c.setAutoCommit(false);
            asUser(c, alice);
            try (PreparedStatement p = c.prepareStatement("UPDATE chat.messages SET media_id = ? WHERE id = ?::uuid")) {
                p.setObject(1, foreign);
                p.setString(2, id);
                assertEquals("YB050", assertThrows(SQLException.class, p::executeUpdate).getSQLState());
            }
        }
        try (Connection c = module("chat")) {
            c.setAutoCommit(false);
            asUser(c, alice);
            try (PreparedStatement p = c.prepareStatement(
                    "UPDATE chat.messages SET media_id = NULL, body_enc = NULL, deleted_at = now() WHERE id = ?::uuid")) {
                p.setString(1, id);
                assertEquals(1, p.executeUpdate());
            }
            c.commit();
        }
    }

    @Test
    void editWindowEndsAndInvisibleCharactersAreStripped() throws Exception {
        start();
        // Nachricht von vor 20 Minuten (uuidv7 mit altem Zeitstempel, gültige AAD)
        long ms = System.currentTimeMillis() - 20 * 60_000L;
        UUID old = new UUID((ms << 16) | 0x7000L | 1, 0x8000000000000001L);
        byte[] enc = crypto().fields().encrypt("alt".getBytes(StandardCharsets.UTF_8), ChatRoutes.aad(old));
        exec("INSERT INTO chat.conversations (a_id, b_id) VALUES (least('" + alice + "'::uuid, '" + bob + "'::uuid), greatest('"
                + alice + "'::uuid, '" + bob + "'::uuid))");
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO chat.messages (id, a_id, b_id, sender_id, body_enc) VALUES (?, least(?::uuid, ?::uuid), "
                        + "greatest(?::uuid, ?::uuid), ?, ?)")) {
            p.setObject(1, old);
            p.setObject(2, alice);
            p.setObject(3, bob);
            p.setObject(4, alice);
            p.setObject(5, bob);
            p.setObject(6, alice);
            p.setBytes(7, enc);
            p.executeUpdate();
        }
        HttpResponse<String> r = post(alice, "/chat/messages/" + old + "/edit", "text", "neu");
        assertEquals(403, r.statusCode());
        assertEquals("chat.edit_expired", code(r));
        assertEquals("alt", plain(old.toString()));
        // frische Nachricht bleibt bearbeitbar; unsichtbare Zeichen verschwinden
        String id = send(alice, bob, "a‮b​c⁦d﻿");
        assertEquals("abcd", plain(id));
        assertEquals(303, post(alice, "/chat/messages/" + id + "/edit", "text", "x‮y").statusCode());
        assertEquals("xy", plain(id));
        assertEquals(400, post(alice, "/chat/" + bob + "/send", "text", "‮​").statusCode());
    }

    @Test
    void startFailsWhenSecurityOffersNoContentFilter() {
        assertThrows(Exception.class, () -> start("{}", true, new NoFilterSecurity()));
    }
}
