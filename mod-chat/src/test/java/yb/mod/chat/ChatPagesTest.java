package yb.mod.chat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.module.Module;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Seiten (Übersicht, Unterhaltung), Nav-Badge und chat.js (statische Prüfung). */
class ChatPagesTest extends PostgresTest {

    Kernel kernel;
    HttpClient http;
    UUID alice;
    UUID bob;

    @BeforeEach
    void setUp() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        List<Module> mods = List.of(new StubAuth(), new StubConnections(), new StubProfile(), new StubMedia(),
                new ChatModule(), new StubSecurity());
        kernel = TestKernel.startFastJobs(tenant("dev", List.of("auth", "security", "connections", "profile", "media", "chat")),
                secrets(), crypto(), null, mods);
        alice = user("alice");
        bob = user("bob");
        exec("INSERT INTO connections.accepted (a_id, b_id) VALUES ('" + alice + "', '" + bob + "')");
        exec("INSERT INTO profile.cards (user_id, display_name) VALUES ('" + bob + "', 'Bob')");
    }

    @AfterEach
    void stop() {
        kernel.stop();
        http.close();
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

    private void exec(String sql) throws Exception {
        try (Connection c = superuser(); java.sql.Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private HttpResponse<String> get(UUID as, String path) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", "text/html");
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> send(UUID from, UUID to, String text) throws Exception {
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + "/chat/" + to + "/send"))
                .header("Origin", ORIGIN).header("X-Test-User", from.toString())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("text=" + URLEncoder.encode(text, StandardCharsets.UTF_8))).build();
        return http.send(r, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void overviewShowsLinksUnreadPresenceAndScript() throws Exception {
        assertEquals(303, send(alice, bob, "hallo").statusCode());
        String body = get(bob, "/chat").body();
        assertTrue(body.contains("href=\"/chat/" + alice + "\""), body);
        assertTrue(body.contains("href=\"/chat/settings\""), body);
        assertTrue(body.contains("data-unread=\"1\""), body);
        assertTrue(body.contains("data-presence=\"" + alice + "\""), body);
        assertTrue(body.matches("(?s).*<script src=\"/static/chat/chat\\.js\\?v=[0-9a-f]{12}\" defer></script>.*"), body);
        assertFalse(body.matches("(?s).*<script(?![^>]*\\bsrc=)[^>]*>.*"), body);
        assertFalse(body.contains("style="), body);
    }

    @Test
    void conversationRendersContainerFormUploadAndEscapesText() throws Exception {
        assertEquals(303, send(alice, bob, "<script>alert(1)</script>").statusCode());
        String body = get(bob, "/chat/" + alice).body();
        assertTrue(body.contains("data-chat=\"" + alice + "\""), body);
        assertTrue(body.contains("data-me=\"" + bob + "\""), body);
        assertTrue(body.contains("id=\"chat-messages\""), body);
        assertTrue(body.contains("action=\"/chat/" + alice + "/send\""), body);
        assertTrue(body.contains("id=\"chat-media-id\""), body);
        assertTrue(body.contains("data-chat-upload"), body);
        assertTrue(body.contains("data-upload-status"), body);
        assertTrue(body.contains("data-typing"), body);
        assertTrue(body.contains("data-presence=\"" + alice + "\""), body);
        assertTrue(body.contains("data-text-typing=\"tippt"), body);
        assertTrue(body.contains("data-text-deleted=\"Nachricht gelöscht\""), body);
        assertTrue(body.contains("&lt;script&gt;alert(1)&lt;/script&gt;"), body);
        assertFalse(body.contains("<script>alert"), body);
        assertFalse(body.matches("(?s).*<script(?![^>]*\\bsrc=)[^>]*>.*"), body);
        assertFalse(body.contains("style="), body);
    }

    @Test
    void expiredMediaShowsNoticeInsteadOfElement() throws Exception {
        UUID file = UUID.randomUUID();
        exec("INSERT INTO media.files (id, owner_id, kind, purpose, status, expires_at) VALUES ('" + file + "', '" + alice
                + "', 'photo', 'chat', 'approved', now() + interval '1 hour')");
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + "/chat/" + bob + "/send"))
                .header("Origin", ORIGIN).header("X-Test-User", alice.toString())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("text=bild&media_id=" + file)).build();
        assertEquals(303, http.send(r, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertTrue(get(bob, "/chat/" + alice).body().contains("<img src=\"/media/" + file + "\""));
        exec("UPDATE media.files SET expires_at = now() - interval '1 minute'");
        String body = get(bob, "/chat/" + alice).body();
        assertTrue(body.contains("data-media-expired"), body);
        assertTrue(body.contains("Medium abgelaufen"), body);
        assertFalse(body.contains("<img src=\"/media/" + file), body);
    }

    @Test
    void navBadgeShowsUnreadForRecipientOnly() throws Exception {
        assertFalse(get(bob, "/chat").body().contains("data-nav-badge"));
        assertEquals(303, send(alice, bob, "eins").statusCode());
        assertEquals(303, send(alice, bob, "zwei").statusCode());
        assertTrue(get(bob, "/chat").body().contains("<span class=\"nav-badge\" data-nav-badge>2</span>"));
        assertFalse(get(alice, "/chat").body().contains("data-nav-badge"));
        assertFalse(get(null, "/").body().contains("data-nav-badge"));
        // Lesemarke setzen: der Badge verschwindet
        String last;
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "SELECT id FROM chat.messages ORDER BY id DESC LIMIT 1"); ResultSet rs = p.executeQuery()) {
            rs.next();
            last = rs.getString(1);
        }
        exec("UPDATE chat.conversations SET a_read_upto = CASE WHEN a_id = '" + bob + "' THEN '" + last
                + "'::uuid ELSE a_read_upto END, b_read_upto = CASE WHEN b_id = '" + bob + "' THEN '" + last
                + "'::uuid ELSE b_read_upto END");
        assertFalse(get(bob, "/chat").body().contains("data-nav-badge"));
    }

    @Test
    void newMessageFrameCarriesMediaKind() throws Exception {
        UUID file = UUID.randomUUID();
        exec("INSERT INTO media.files (id, owner_id, kind, purpose, status, expires_at) VALUES ('" + file + "', '" + alice
                + "', 'audio', 'chat', 'approved', now() + interval '1 hour')");
        java.util.concurrent.BlockingQueue<String> frames = new java.util.concurrent.LinkedBlockingQueue<>();
        http.newWebSocketBuilder().header("Origin", ORIGIN).header("X-Test-User", bob.toString())
                .buildAsync(URI.create("ws://localhost:" + kernel.port() + "/ws"), new java.net.http.WebSocket.Listener() {
                    @Override
                    public java.util.concurrent.CompletionStage<?> onText(java.net.http.WebSocket ws, CharSequence d, boolean last) {
                        frames.add(d.toString());
                        ws.request(1);
                        return null;
                    }

                    @Override
                    public void onOpen(java.net.http.WebSocket ws) {
                        ws.request(1);
                    }
                }).join();
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + "/chat/" + bob + "/send"))
                .header("Origin", ORIGIN).header("X-Test-User", alice.toString())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("text=klang&media_id=" + file)).build();
        assertEquals(303, http.send(r, HttpResponse.BodyHandlers.ofString()).statusCode());
        String frame = frames.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        assertTrue(frame != null && frame.contains("\"mediaKind\":\"audio\""), frame);
        assertEquals(303, send(alice, bob, "ohne").statusCode());
        String plain = frames.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        assertTrue(plain != null && plain.contains("\"mediaKind\":null"), plain);
    }

    @Test
    void scriptHasNoDangerousSinksAndKeepsContractFeatures() throws Exception {
        Path js = Path.of("src/main/resources/static/chat/chat.js");
        String s = Files.readString(js);
        for (String bad : List.of("innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "eval(")) {
            assertFalse(s.contains(bad), bad);
        }
        for (String need : List.of("textContent", "/ws", "chat.ping", "chat.presence", "chat.read", "chat.typing", "30000")) {
            assertTrue(s.contains(need), need);
        }
        assertEquals(200, http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port()
                + "/static/chat/chat.js")).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
    }
}
