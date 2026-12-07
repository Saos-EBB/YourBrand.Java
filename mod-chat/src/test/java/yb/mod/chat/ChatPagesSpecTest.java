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
import yb.kernel.gdpr.GdprService;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.nio.file.Files;
import java.nio.file.Path;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec-Tests PR C (Vertrag chat-contract-C): Seiten, Nav-Badge, chat.js.
 * Nicht erreichbar aus mod-chat: "Badge wirft" (braucht einen Kernel-Badge, den chat nicht werfen laesst).
 */
class ChatPagesSpecTest extends PostgresTest {

    static final class Probe implements Module {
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
        }
    }

    Kernel kernel;
    HttpClient http;
    Probe probe;
    ChatModule chat;

    @BeforeEach
    void reset() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        probe = new Probe();
        chat = new ChatModule();
        TenantConfig base = tenant("dev", List.of("auth", "security", "profile", "connections", "media", "chat", "probe"),
                new TenantConfig.Limits(200, 50, 50));
        TenantConfig t = new TenantConfig(base.slug(), base.name(), base.http(), base.db(), base.jobs(), base.ws(),
                base.texts(), base.modules(), new HashMap<String, JsonNode>());
        kernel = TestKernel.startFastJobs(t, secrets(), crypto(), null, List.<Module>of(
                new StubAuth(), new StubSecurity(), new StubProfile(), new StubConnections(), new StubMedia(), chat, probe));
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
            kernel = null;
        }
        http.close();
    }

    // ================= Helfer: Daten =================

    private UUID user() throws Exception {
        UUID id = UUID.randomUUID();
        update("INSERT INTO auth.users (id, handle, role) VALUES (?, ?, 'user')", id, "u_" + id.toString().substring(0, 8));
        update("INSERT INTO profile.cards (user_id, display_name, city, age, main_photo_id) VALUES (?, ?, 'Wien', 30, NULL)",
                id, "Name" + id.toString().substring(0, 6));
        return id;
    }

    private void connect(UUID x, UUID y) throws Exception {
        update("INSERT INTO connections.accepted (a_id, b_id) VALUES (?, ?)", lo(x, y), hi(x, y));
    }

    private UUID insertMessage(UUID sender, UUID other, String text) throws Exception {
        return insertMessage(sender, other, text, null);
    }

    private UUID insertMessage(UUID sender, UUID other, String text, UUID media) throws Exception {
        UUID a = lo(sender, other);
        UUID b = hi(sender, other);
        update("INSERT INTO chat.conversations (a_id, b_id) VALUES (?, ?) ON CONFLICT DO NOTHING", a, b);
        UUID id = UUID.fromString(str("SELECT uuidv7()"));
        byte[] enc = crypto().fields().encrypt(text.getBytes(StandardCharsets.UTF_8), "chat.messages.body_enc:" + id);
        update("INSERT INTO chat.messages (id, a_id, b_id, sender_id, body_enc, media_id) VALUES (?, ?, ?, ?, ?, ?)",
                id, a, b, sender, enc, media);
        return id;
    }

    private UUID file(UUID owner, String kind, String expiresSql) throws Exception {
        UUID id = UUID.randomUUID();
        update("INSERT INTO media.files (id, owner_id, kind, purpose, status, expires_at) VALUES (?, ?, ?, 'chat', 'approved', "
                + expiresSql + ")", id, owner, kind);
        return id;
    }

    // Postgres ordnet uuid byteweise (= Hex-Text)
    private static UUID lo(UUID x, UUID y) {
        return x.toString().compareTo(y.toString()) < 0 ? x : y;
    }

    private static UUID hi(UUID x, UUID y) {
        return x.toString().compareTo(y.toString()) < 0 ? y : x;
    }

    // ================= Helfer: SQL =================

    private void update(String sql, Object... args) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                p.setObject(i + 1, args[i]);
            }
            p.executeUpdate();
        }
    }

    private String str(String sql, Object... args) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                p.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static String enc(Object o) {
        return URLEncoder.encode(String.valueOf(o), StandardCharsets.UTF_8);
    }

    private HttpResponse<String> post(UUID as, String path, Map<String, String> form, boolean origin) throws Exception {
        StringBuilder body = new StringBuilder();
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (body.length() > 0) {
                body.append('&');
            }
            body.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
        }
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "text/html")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (origin) {
            b.header("Origin", ORIGIN);
        }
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

    private static String js() throws Exception {
        return Files.readString(Path.of("src/main/resources/static/chat/chat.js"), StandardCharsets.UTF_8);
    }

    private static final Pattern BADGE = Pattern.compile("data-nav-badge[^>]*>\\s*([0-9+]+)\\s*<");
    private static final Pattern SCRIPT_SRC = Pattern.compile("<script[^>]*src=\"/static/chat/chat\\.js[^\"]*\"");

    private static String badge(String html) {
        Matcher m = BADGE.matcher(html);
        return m.find() ? m.group(1) : null;
    }

    private static void assertCsp(String html) {
        assertFalse(Pattern.compile("<script(?![^>]*\\bsrc=)", Pattern.CASE_INSENSITIVE).matcher(html).find(), "Inline-Script");
        assertFalse(Pattern.compile("\\sstyle=", Pattern.CASE_INSENSITIVE).matcher(html).find(), "style=");
        assertFalse(Pattern.compile("\\son[a-z]+=\"", Pattern.CASE_INSENSITIVE).matcher(html).find(), "Inline-Handler");
    }

    // ================= Uebersicht =================

    @Test
    void overviewRendersRowsLinksUnreadSettingsAndScript() throws Exception {
        UUID me = user();
        UUID x = user();
        UUID y = user();
        connect(me, x);
        connect(me, y);
        insertMessage(x, me, "eins");
        insertMessage(x, me, "zwei");
        insertMessage(x, me, "drei");
        insertMessage(me, y, "nur ich");
        HttpResponse<String> r = get(me, "/chat");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        String b = r.body();
        assertTrue(b.contains("href=\"/chat/settings\""), b);
        assertTrue(b.contains("href=\"/chat/" + x + "\""), b);
        assertTrue(b.contains("href=\"/chat/" + y + "\""), b);
        assertTrue(b.contains("data-unread=\"3\""), b);
        assertFalse(b.contains("data-unread=\"0\""), "0 darf nicht erscheinen");
        assertTrue(b.contains("data-presence=\"" + x + "\""), b);
        assertTrue(SCRIPT_SRC.matcher(b).find(), b);
        assertCsp(b);
    }

    // ================= Unterhaltung =================

    @Test
    void conversationRendersContainerFormUploadTypingPresence() throws Exception {
        UUID me = user();
        UUID o = user();
        connect(me, o);
        insertMessage(o, me, "hallo");
        HttpResponse<String> r = get(me, "/chat/" + o);
        assertEquals(200, r.statusCode(), r.body());
        String b = r.body();
        assertTrue(b.contains("data-chat=\"" + o + "\""), b);
        assertTrue(b.contains("data-me=\"" + me + "\""), b);
        assertTrue(b.contains("id=\"chat-messages\""), b);
        assertTrue(Pattern.compile("<form[^>]*method=\"post\"[^>]*action=\"/chat/" + o + "/send\"|<form[^>]*action=\"/chat/" + o
                + "/send\"[^>]*method=\"post\"").matcher(b).find(), b);
        assertTrue(b.contains("<textarea") && b.contains("name=\"text\""), b);
        assertTrue(Pattern.compile("<input[^>]*id=\"chat-media-id\"[^>]*>").matcher(b).find(), b);
        assertTrue(b.contains("name=\"media_id\""), b);
        Matcher up = Pattern.compile("<input[^>]*data-chat-upload[^>]*>").matcher(b);
        assertTrue(up.find(), b);
        assertTrue(up.group().contains("type=\"file\""), up.group());
        assertTrue(up.group().contains("accept=\"image/jpeg,image/png,image/webp,audio/*,video/mp4,video/quicktime,video/webm\""),
                up.group());
        assertTrue(b.contains("data-upload-status"), b);
        assertTrue(b.contains("<noscript>"), b);
        assertTrue(b.contains("data-typing"), b);
        assertTrue(b.contains("data-presence=\"" + o + "\""), b);
        assertTrue(b.contains("data-text-typing=") && b.contains("data-text-deleted="), b);
        assertTrue(SCRIPT_SRC.matcher(b).find(), b);
        assertCsp(b);
    }

    @Test
    void sendWithoutJsRedirectsAndMessageAppears() throws Exception {
        UUID me = user();
        UUID o = user();
        connect(me, o);
        HttpResponse<String> r = post(me, "/chat/" + o + "/send", Map.of("text", "ohne js"), true);
        assertEquals(303, r.statusCode(), r.body());
        assertEquals("/chat/" + o, r.headers().firstValue("Location").orElse(null));
        assertTrue(get(me, "/chat/" + o).body().contains("ohne js"));
    }

    @Test
    void messageTextIsEscaped() throws Exception {
        UUID me = user();
        UUID o = user();
        connect(me, o);
        insertMessage(o, me, "<script>alert(1)</script>");
        String b = get(me, "/chat/" + o).body();
        assertFalse(b.contains("<script>alert(1)"), b);
        assertTrue(b.contains("&lt;script&gt;alert(1)"), b);
        assertCsp(b);
    }

    @Test
    void expiredMediaShowsExpiredText() throws Exception {
        UUID me = user();
        UUID o = user();
        connect(me, o);
        UUID gone = file(o, "photo", "now() - interval '1 hour'");
        UUID live = file(o, "photo", "now() + interval '1 day'");
        UUID m1 = insertMessage(o, me, "alt", gone);
        UUID m2 = insertMessage(o, me, "neu", live);
        String b = get(me, "/chat/" + o).body();
        int i1 = b.indexOf("data-message=\"" + m1 + "\"");
        int i2 = b.indexOf("data-message=\"" + m2 + "\"");
        assertTrue(i1 >= 0 && i2 >= 0, b);
        String s1 = b.substring(i1, i2 > i1 ? i2 : b.length());
        String s2 = b.substring(i2, i2 > i1 ? b.length() : i1);
        assertTrue(s1.contains("data-media-expired"), s1);
        assertFalse(s1.contains("/media/" + gone), s1);
        assertFalse(s2.contains("data-media-expired"), s2);
        assertTrue(s2.contains("/media/" + live), s2);
    }

    // ================= Nav-Badge =================

    @Test
    void navBadgeShowsUnreadForRecipientOnly() throws Exception {
        UUID me = user();
        UUID o = user();
        connect(me, o);
        insertMessage(o, me, "a");
        insertMessage(o, me, "b");
        insertMessage(o, me, "c");
        assertEquals("3", badge(get(me, "/chat").body()));
        assertEquals("3", badge(get(me, "/").body()), "Badge auch auf anderen Seiten");
        assertNull(badge(get(o, "/chat").body()), "Absender hat nichts ungelesen");
    }

    @Test
    void navBadgeAbsentForZeroAndGuests() throws Exception {
        UUID me = user();
        assertNull(badge(get(me, "/chat").body()));
        UUID o = user();
        connect(me, o);
        insertMessage(o, me, "x");
        assertNull(badge(get(null, "/").body()), "Gast sieht keinen Badge");
    }

    @Test
    void navBadgeCapsAt99Plus() throws Exception {
        UUID me = user();
        UUID o = user();
        connect(me, o);
        for (int i = 0; i < 100; i++) {
            insertMessage(o, me, "m" + i);
        }
        assertEquals("99+", badge(get(me, "/chat").body()));
    }

    // ================= chat.js =================

    @Test
    void jsExistsAndAvoidsDangerousApis() throws Exception {
        String s = js();
        assertFalse(s.isBlank());
        for (String bad : new String[] {"innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "eval("}) {
            assertFalse(s.contains(bad), bad);
        }
        assertFalse(Pattern.compile("\\bnew Function\\b").matcher(s).find());
    }

    @Test
    void jsContainsProtocolAndBackoff() throws Exception {
        String s = js();
        for (String need : new String[] {"textContent", "/ws", "chat.ping", "chat.presence", "chat.read", "chat.typing",
                "chat.message.new", "chat.message.edited", "chat.message.deleted", "30000", "data-text-typing",
                "data-text-deleted", "data-read-upto", "data-online", "X-Requested-With", "/media/upload"}) {
            assertTrue(s.contains(need), need);
        }
    }

    @Test
    void jsServedAsStaticAsset() throws Exception {
        UUID me = user();
        HttpResponse<String> r = get(me, "/static/chat/chat.js");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("textContent"));
    }
}
