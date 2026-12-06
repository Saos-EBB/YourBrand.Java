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

/** Einstellungen, Gelesen-Marken, Tippen, Online (WebSocket), data-read-upto und DSGVO-Export der Einstellungen. */
class ChatPresenceTest extends PostgresTest {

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
    ChatModule chat = new ChatModule();

    private void start(String chatJson, boolean security) throws Exception {
        start(chatJson, security, new StubSecurity());
    }

    private void start(String chatJson, boolean security, Module securityModule) throws Exception {
        List<String> names = new ArrayList<>(List.of("auth", "connections", "profile", "media", "chat", "probe"));
        List<Module> mods = new ArrayList<>(List.of(new StubAuth(), new StubConnections(), new StubProfile(),
                new StubMedia(), chat, probe));
        if (security) {
            names.add(1, "security");
        }
        mods.add(securityModule);   // der Kernel kennt uses()-Module immer, aktiv nur mit Eintrag in names
        TenantConfig base = tenant("dev", names);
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

    private void settings(UUID u, boolean rr, boolean typing, boolean online) throws Exception {
        exec("INSERT INTO chat.settings (user_id, read_receipts, typing, online) VALUES ('" + u + "', " + rr + ", " + typing
                + ", " + online + ") ON CONFLICT (user_id) DO UPDATE SET read_receipts = " + rr + ", typing = " + typing
                + ", online = " + online);
    }

    private static final class Frames implements WebSocket.Listener {
        final BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        private final StringBuilder part = new StringBuilder();
        WebSocket ws;

        @Override
        public void onOpen(WebSocket w) {
            ws = w;
            w.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
            part.append(data);
            if (last) {
                frames.add(part.toString());
                part.setLength(0);
            }
            w.request(1);
            return null;
        }

        void send(String type, String data) {
            ws.sendText("{\"type\":\"" + type + "\",\"data\":" + data + "}", true).join();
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

    private static void silent(Frames f) throws Exception {
        assertNull(f.frames.poll(700, TimeUnit.MILLISECONDS), "unerwarteter Frame");
    }

    private static void asUser(Connection c, UUID user) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', ?, true)")) {
            p.setString(1, user.toString());
            p.execute();
        }
    }

    private static int occurrences(String body, String needle) {
        int n = 0;
        for (int i = body.indexOf(needle); i >= 0; i = body.indexOf(needle, i + 1)) {
            n++;
        }
        return n;
    }

    // ---------------------------------------------------------------- Einstellungen

    @Test
    void settingsPageAndSave() throws Exception {
        start();
        String page = get(alice, "/chat/settings").body();
        assertEquals(3, occurrences(page, " checked"), page);
        assertTrue(page.contains("action=\"/chat/settings\""));
        HttpResponse<String> r = post(alice, "/chat/settings", "typing", "on", "user_id", bob.toString());
        assertEquals(303, r.statusCode());
        assertEquals("/chat/settings", r.headers().firstValue("Location").orElse(""));
        assertEquals("false|true|false",
                one("SELECT read_receipts || '|' || typing || '|' || online FROM chat.settings WHERE user_id = ?", alice));
        assertEquals(0, count("SELECT count(*) FROM chat.settings WHERE user_id = ?", bob));
        page = get(alice, "/chat/settings").body();
        assertEquals(1, occurrences(page, " checked"), page);
        assertTrue(get(alice, "/chat").body().contains("href=\"/chat/settings\""));
        HttpRequest noOrigin = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + "/chat/settings"))
                .header("X-Test-User", alice.toString()).header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/problem+json").POST(HttpRequest.BodyPublishers.ofString("typing=on")).build();
        assertEquals(403, http.send(noOrigin, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(401, get(null, "/chat/settings").statusCode());
    }

    @Test
    void peerFlagsWithoutConversationAndRlsHidesForeignSettings() throws Exception {
        start();
        settings(bob, false, true, false);
        settings(carol, false, false, false);
        try (Connection c = module("chat")) {
            c.setAutoCommit(false);
            asUser(c, alice);
            try (PreparedStatement p = c.prepareStatement("SELECT count(*) FROM chat.peer_flags(?)")) {
                p.setObject(1, bob);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    assertEquals(1, rs.getInt(1), "auch ohne Unterhaltung: Schutz liegt bei connected()");
                }
            }
            c.commit();
        }
        send(alice, bob, "hi");
        try (Connection c = module("chat")) {
            c.setAutoCommit(false);
            asUser(c, alice);
            try (PreparedStatement p = c.prepareStatement("SELECT read_receipts, typing, online FROM chat.peer_flags(?)")) {
                p.setObject(1, bob);
                try (ResultSet rs = p.executeQuery()) {
                    assertTrue(rs.next());
                    assertFalse(rs.getBoolean(1));
                    assertTrue(rs.getBoolean(2));
                    assertFalse(rs.getBoolean(3));
                }
                p.setObject(1, carol);
                try (ResultSet rs = p.executeQuery()) {
                    assertTrue(rs.next());
                    assertFalse(rs.getBoolean(1), "carol: Flags auch ohne Unterhaltung");
                }
            }
            try (PreparedStatement p = c.prepareStatement("SELECT count(*) FROM chat.settings");
                 ResultSet rs = p.executeQuery()) {
                rs.next();
                assertEquals(0, rs.getInt(1), "fremde settings direkt unlesbar");
            }
            c.commit();
        }
        // ohne Zeile: alles an
        try (Connection c = module("chat")) {
            c.setAutoCommit(false);
            asUser(c, bob);
            try (PreparedStatement p = c.prepareStatement("SELECT read_receipts AND typing AND online FROM chat.peer_flags(?)")) {
                p.setObject(1, alice);
                try (ResultSet rs = p.executeQuery()) {
                    assertTrue(rs.next());
                    assertTrue(rs.getBoolean(1));
                }
            }
            c.commit();
        }
    }

    // ---------------------------------------------------------------- Gelesen

    @Test
    void readMarkAndFrameOnlyWhenBothOn() throws Exception {
        start();
        Frames fa = connectWs(alice);
        Frames fb = connectWs(bob);
        String m1 = send(alice, bob, "eins");
        String m2 = send(alice, bob, "zwei");
        next(fa);
        next(fa);
        next(fb);
        next(fb);
        fb.send("chat.read", "{\"other\":\"" + alice + "\",\"upto\":\"" + m2 + "\"}");
        JsonNode f = next(fa);
        assertEquals("chat.read", f.path("type").asText());
        assertEquals(bob.toString(), f.path("data").path("by").asText());
        assertEquals(m2, f.path("data").path("upto").asText());
        silent(fb);
        // zurück: keine Wirkung, kein Frame
        fb.send("chat.read", "{\"other\":\"" + alice + "\",\"upto\":\"" + m1 + "\"}");
        silent(fa);
        assertEquals(m2, one("SELECT greatest(a_read_upto, b_read_upto) FROM chat.conversations"));
        // gleiche Marke nochmal: kein Frame
        fb.send("chat.read", "{\"other\":\"" + alice + "\",\"upto\":\"" + m2 + "\"}");
        silent(fa);
        // Absender der Nachricht hat es aus: Marke gesetzt, kein Frame
        settings(alice, false, true, true);
        String m3 = send(alice, bob, "drei");
        next(fa);
        next(fb);
        fb.send("chat.read", "{\"other\":\"" + alice + "\",\"upto\":\"" + m3 + "\"}");
        silent(fa);
        assertEquals(m3, one("SELECT greatest(a_read_upto, b_read_upto) FROM chat.conversations"));
        // der Leser hat es aus: Marke gesetzt, kein Frame
        settings(alice, true, true, true);
        settings(bob, false, true, true);
        String m4 = send(alice, bob, "vier");
        next(fa);
        next(fb);
        fb.send("chat.read", "{\"other\":\"" + alice + "\",\"upto\":\"" + m4 + "\"}");
        silent(fa);
        assertEquals(m4, one("SELECT greatest(a_read_upto, b_read_upto) FROM chat.conversations"));
    }

    @Test
    void readRejectsForeignMessageNotConnectedAndBadInput() throws Exception {
        start();
        connect(bob, carol);
        send(carol, bob, "privat");
        String bc = one("SELECT id FROM chat.messages WHERE sender_id = ?", carol);
        String ab = send(alice, bob, "hallo");
        Frames fb = connectWs(bob);
        // Nachricht aus einer anderen Unterhaltung als upto: keine Wirkung
        fb.send("chat.read", "{\"other\":\"" + alice + "\",\"upto\":\"" + bc + "\"}");
        silent(fb);
        assertNull(one("SELECT greatest(a_read_upto, b_read_upto) FROM chat.conversations WHERE a_id = least(?::uuid, ?::uuid) "
                + "AND b_id = greatest(?::uuid, ?::uuid)", alice.toString(), bob.toString(), alice.toString(), bob.toString()));
        // nicht verbunden
        fb.send("chat.read", "{\"other\":\"" + UUID.randomUUID() + "\",\"upto\":\"" + ab + "\"}");
        JsonNode e = next(fb);
        assertEquals("error", e.path("type").asText());
        assertEquals("chat.not_connected", e.path("code").asText());
        // blockiert
        exec("INSERT INTO security.blocks (blocker_id, blocked_id) VALUES ('" + alice + "', '" + bob + "')");
        fb.send("chat.read", "{\"other\":\"" + alice + "\",\"upto\":\"" + ab + "\"}");
        assertEquals("chat.not_connected", next(fb).path("code").asText());
        exec("DELETE FROM security.blocks");
        // upto keine UUID
        fb.send("chat.read", "{\"other\":\"" + alice + "\",\"upto\":\"x\"}");
        assertEquals("chat.invalid", next(fb).path("code").asText());
        fb.send("chat.read", "{\"other\":\"" + alice + "\"}");
        assertEquals("chat.invalid", next(fb).path("code").asText());
    }

    // ---------------------------------------------------------------- Tippen

    @Test
    void typingFrameRateLimitAndSilentDrops() throws Exception {
        start();
        Frames fa = connectWs(alice);
        Frames fb = connectWs(bob);
        Frames fc = connectWs(carol);
        fa.send("chat.typing", "{\"to\":\"" + bob + "\"}");
        JsonNode f = next(fb);
        assertEquals("chat.typing", f.path("type").asText());
        assertEquals(alice.toString(), f.path("data").path("from").asText());
        fa.send("chat.typing", "{\"to\":\"" + bob + "\"}");   // innerhalb von 2 s: still verworfen
        silent(fb);
        silent(fa);
        chat.presence().resetTyping(alice);                    // statt 2 s zu warten
        fa.send("chat.typing", "{\"to\":\"" + bob + "\"}");
        assertEquals("chat.typing", next(fb).path("type").asText());
        // nicht verbunden, ungültig, selbst: nichts, kein Error
        chat.presence().resetTyping(alice);
        fa.send("chat.typing", "{\"to\":\"" + carol + "\"}");
        fa.send("chat.typing", "{\"to\":\"nix\"}");
        fa.send("chat.typing", "{\"to\":\"" + alice + "\"}");
        silent(fc);
        silent(fa);
        // blockiert
        exec("INSERT INTO security.blocks (blocker_id, blocked_id) VALUES ('" + bob + "', '" + alice + "')");
        fa.send("chat.typing", "{\"to\":\"" + bob + "\"}");
        silent(fb);
        silent(fa);
        exec("DELETE FROM security.blocks");
        // Absender hat typing aus
        settings(alice, true, false, true);
        fa.send("chat.typing", "{\"to\":\"" + bob + "\"}");
        silent(fb);
        assertTrue(chat.presence().allowTyping(alice), "abgelehnte Signale verbrauchen das Limit nicht");
    }

    // ---------------------------------------------------------------- Online

    private List<String> presence(Frames f, String idsJson) throws Exception {
        for (UUID u : List.of(alice, bob, carol)) {
            chat.presence().resetPresence(u);
        }
        f.send("chat.presence", "{\"ids\":" + idsJson + "}");
        JsonNode r = next(f);
        assertEquals("chat.presence", r.path("type").asText(), r.toString());
        List<String> out = new ArrayList<>();
        r.path("data").path("online").forEach(n -> out.add(n.asText()));
        return out;
    }

    private void ping(Frames f, UUID u) throws Exception {
        f.send("chat.ping", "{}");
        for (int i = 0; i < 50 && !chat.presence().isOnline(u); i++) {
            Thread.sleep(50);
        }
        assertTrue(chat.presence().isOnline(u));
    }

    @Test
    void presenceOnlyConnectedPingedAndMutual() throws Exception {
        start();
        Frames fa = connectWs(alice);
        Frames fb = connectWs(bob);
        Frames fc = connectWs(carol);
        assertEquals(List.of(), presence(fa, "[\"" + bob + "\"]"), "bob hat nicht gepingt");
        ping(fb, bob);
        ping(fc, carol);
        String ids = "[\"" + bob + "\",\"" + carol + "\",\"" + bob + "\",\"" + UUID.randomUUID() + "\"]";
        assertEquals(List.of(bob.toString()), presence(fa, ids), "carol nicht verbunden, Unbekannte raus, keine Duplikate");
        assertEquals(List.of(), presence(fa, "[]"));
        // Auge um Auge
        settings(bob, true, true, false);
        assertEquals(List.of(), presence(fa, ids));
        settings(bob, true, true, true);
        settings(alice, true, true, false);
        assertEquals(List.of(), presence(fa, ids), "wer aus hat, bekommt []");
        settings(alice, true, true, true);
        assertEquals(List.of(bob.toString()), presence(fa, ids));
        // Ablauf
        chat.presence().forget(bob);
        assertEquals(List.of(), presence(fa, ids));
        ping(fb, bob);
        // blockiert
        exec("INSERT INTO security.blocks (blocker_id, blocked_id) VALUES ('" + bob + "', '" + alice + "')");
        assertEquals(List.of(), presence(fa, ids));
    }

    @Test
    void presenceIsRateLimitedAndAnswersEmpty() throws Exception {
        start();
        Frames fa = connectWs(alice);
        Frames fb = connectWs(bob);
        ping(fb, bob);
        String ids = "[\"" + bob + "\"]";
        assertEquals(List.of(bob.toString()), presence(fa, ids));
        fa.send("chat.presence", "{\"ids\":" + ids + "}");   // innerhalb von 3 s: still leer
        JsonNode r = next(fa);
        assertEquals("chat.presence", r.path("type").asText());
        assertEquals(0, r.path("data").path("online").size());
        assertEquals(0, count("SELECT count(*) FROM chat.conversations"), "presence legt keine Unterhaltung an");
    }

    @Test
    void presenceRejectsBadInput() throws Exception {
        start();
        Frames fa = connectWs(alice);
        StringBuilder many = new StringBuilder("[");
        for (int i = 0; i < 101; i++) {
            many.append(i > 0 ? "," : "").append('"').append(UUID.randomUUID()).append('"');
        }
        fa.send("chat.presence", "{\"ids\":" + many + "]}");
        assertEquals("chat.invalid", next(fa).path("code").asText());
        fa.send("chat.presence", "{\"ids\":[\"x\"]}");
        assertEquals("chat.invalid", next(fa).path("code").asText());
        fa.send("chat.presence", "{\"ids\":\"" + bob + "\"}");
        assertEquals("chat.invalid", next(fa).path("code").asText());
        fa.send("chat.presence", "{}");
        assertEquals("chat.invalid", next(fa).path("code").asText());
        StringBuilder hundred = new StringBuilder("[");
        for (int i = 0; i < 100; i++) {
            hundred.append(i > 0 ? "," : "").append('"').append(UUID.randomUUID()).append('"');
        }
        assertEquals(List.of(), presence(fa, hundred + "]"));
    }

    // ---------------------------------------------------------------- Seite und DSGVO

    @Test
    void readUptoAttributeOnlyWhenBothOn() throws Exception {
        start();
        send(alice, bob, "eins");
        String m2 = send(alice, bob, "zwei");
        assertFalse(get(alice, "/chat/" + bob).body().contains("data-read-upto"), "noch nichts gelesen");
        Frames fb = connectWs(bob);
        fb.send("chat.read", "{\"other\":\"" + alice + "\",\"upto\":\"" + m2 + "\"}");
        for (int i = 0; i < 50 && one("SELECT greatest(a_read_upto, b_read_upto) FROM chat.conversations") == null; i++) {
            Thread.sleep(50);
        }
        assertTrue(get(alice, "/chat/" + bob).body().contains("data-read-upto=\"" + m2 + "\""));
        assertFalse(get(bob, "/chat/" + alice).body().contains("data-read-upto"), "alice hat nichts gelesen");
        settings(bob, false, true, true);
        assertFalse(get(alice, "/chat/" + bob).body().contains("data-read-upto"));
        settings(bob, true, true, true);
        settings(alice, false, true, true);
        assertFalse(get(alice, "/chat/" + bob).body().contains("data-read-upto"));
    }

    @Test
    void gdprExportContainsSettings() throws Exception {
        start();
        ChatGdpr hook = new ChatGdpr(crypto().fields());
        try (Connection c = module("chat")) {
            c.setAutoCommit(false);
            asUser(c, alice);
            assertTrue(hook.export(alice, c).path("settings").isMissingNode());
            c.commit();
        }
        settings(alice, true, false, true);
        try (Connection c = module("chat")) {
            c.setAutoCommit(false);
            asUser(c, alice);
            JsonNode s = hook.export(alice, c).path("settings");
            assertTrue(s.path("read_receipts").asBoolean());
            assertFalse(s.path("typing").asBoolean());
            assertTrue(s.path("online").asBoolean());
            c.commit();
        }
    }
}
