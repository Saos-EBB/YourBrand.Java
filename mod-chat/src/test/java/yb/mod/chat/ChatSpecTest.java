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
import yb.kernel.crypto.CryptoException;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.GdprService;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.io.ByteArrayInputStream;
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
import java.util.LinkedHashMap;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec-Tests PR A (Vertrag chat): Senden, Verlauf, Bearbeiten, Löschen, Übersicht, Verschlüsselung, Filter, DSGVO, WS.
 * Alle Zugriffe auf Attrappen-Tabellen (auth, connections, profile, media, security) stehen oben in den Helfern.
 */
class ChatSpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Testmodul: hält ctx und bietet ws-Echo zum Synchronisieren der WS-Registrierung. */
    static final class Probe implements Module {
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
        public void start(ModuleContext c) {
            ctx.set(c);
            c.ws("probe.echo", call -> call.reply("probe.echo", call.data()));
        }
    }

    static final class Ws implements WebSocket.Listener {
        final BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        private final StringBuilder partial = new StringBuilder();
        WebSocket socket;

        @Override
        public CompletableFuture<?> onText(WebSocket ws, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                frames.add(partial.toString());
                partial.setLength(0);
            }
            ws.request(1);
            return null;
        }

        JsonNode next() throws Exception {
            String f = frames.poll(10, TimeUnit.SECONDS);
            assertNotNull(f, "kein Frame innerhalb von 10 s");
            return JSON.readTree(f);
        }

        void close() {
            socket.abort();
        }
    }

    Kernel kernel;
    HttpClient http;
    Probe probe;
    final List<Ws> sockets = new ArrayList<>();

    @BeforeEach
    void reset() throws Exception {
        resetDb();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        startKernel(null);
    }

    private void startKernel(String chatConfigJson) throws Exception {
        probe = new Probe();
        TenantConfig base = tenant("dev", List.of("auth", "security", "profile", "connections", "media", "chat", "probe"),
                new TenantConfig.Limits(200, 50, 50));
        Map<String, JsonNode> cfg = new HashMap<>();
        if (chatConfigJson != null) {
            cfg.put("chat", JSON.readTree(chatConfigJson));
        }
        TenantConfig t = new TenantConfig(base.slug(), base.name(), base.http(), base.db(), base.jobs(), base.ws(),
                base.texts(), base.modules(), cfg);
        kernel = TestKernel.startFastJobs(t, secrets(), crypto(), null, List.<Module>of(
                new StubAuth(), new StubSecurity(), new StubProfile(), new StubConnections(), new StubMedia(),
                new ChatModule(), probe));
    }

    private void restart(String chatConfigJson) throws Exception {
        sockets.forEach(Ws::close);
        sockets.clear();
        kernel.stop();
        kernel = null;
        startKernel(chatConfigJson);
    }

    @AfterEach
    void stop() {
        sockets.forEach(Ws::close);
        sockets.clear();
        if (kernel != null) {
            kernel.stop();
            kernel = null;
        }
        http.close();
    }

    // ================= Helfer: Attrappen-Daten (bei Abweichung der Stubs nur hier anpassen) =================

    private UUID user() throws Exception {
        return user(true);
    }

    private UUID user(boolean withCard) throws Exception {
        UUID id = UUID.randomUUID();
        update("INSERT INTO auth.users (id, handle, role) VALUES (?, ?, 'user')", id, "u_" + id.toString().substring(0, 8));
        if (withCard) {
            addCard(id, "Name" + id.toString().substring(0, 6));
        }
        return id;
    }

    private void addCard(UUID id, String displayName) throws Exception {
        update("INSERT INTO profile.cards (user_id, display_name, city, age, main_photo_id) VALUES (?, ?, 'Wien', 30, NULL)",
                id, displayName);
    }

    private void removeCard(UUID id) throws Exception {
        update("DELETE FROM profile.cards WHERE user_id = ?", id);
    }

    /** Angenommene Verbindung in der Attrappe connections.accepted(a_id, b_id), a_id < b_id. */
    private void connect(UUID x, UUID y) throws Exception {
        update("INSERT INTO connections.accepted (a_id, b_id) VALUES (?, ?)", lo(x, y), hi(x, y));
    }

    private void disconnect(UUID x, UUID y) throws Exception {
        update("DELETE FROM connections.accepted WHERE a_id = ? AND b_id = ?", lo(x, y), hi(x, y));
    }

    private void block(UUID blocker, UUID blocked) throws Exception {
        update("INSERT INTO security.blocks (blocker_id, blocked_id) VALUES (?, ?)", blocker, blocked);
    }

    /** Datei in media.files; nur vorhandene Spalten der Attrappe werden gefüllt. */
    private UUID addMediaFile(UUID owner, String purpose, String status, boolean expired) throws Exception {
        UUID id = UUID.randomUUID();
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", id);
        v.put("owner_id", owner);
        v.put("kind", "photo");
        v.put("purpose", purpose);
        v.put("status", status);
        v.put("mime", "image/webp");
        v.put("bytes", 1000L);
        v.put("storage_key", "media/" + owner + "/" + id + ".webp");
        v.put("expires_at", expired ? java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(3600)) : null);
        List<String> cols = new ArrayList<>();
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "SELECT column_name FROM information_schema.columns WHERE table_schema = 'media' AND table_name = 'files'");
             ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                cols.add(rs.getString(1));
            }
        }
        List<String> use = new ArrayList<>();
        for (String col : v.keySet()) {
            if (cols.contains(col)) {
                use.add(col);
            }
        }
        String sql = "INSERT INTO media.files (" + String.join(", ", use) + ") VALUES ("
                + "?, ".repeat(use.size() - 1) + "?)";
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < use.size(); i++) {
                p.setObject(i + 1, v.get(use.get(i)));
            }
            p.executeUpdate();
        }
        return id;
    }

    private int shares(UUID file, UUID viewer) throws Exception {
        return count("SELECT count(*) FROM media.shares WHERE file_id = ? AND viewer_id = ?", file, viewer);
    }

    private int cases() throws Exception {
        return count("SELECT count(*) FROM security.cases");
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

    private int count(String sql, Object... args) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                p.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = p.executeQuery()) {
                assertTrue(rs.next());
                return Math.toIntExact(rs.getLong(1));
            }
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

    private List<UUID> ids(String sql, Object... args) throws Exception {
        List<UUID> out = new ArrayList<>();
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                p.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getObject(1, UUID.class));
                }
            }
        }
        return out;
    }

    // Postgres ordnet uuid byteweise (= Hex-Text), Javas UUID.compareTo vorzeichenbehaftet
    private static UUID lo(UUID x, UUID y) {
        return x.toString().compareTo(y.toString()) < 0 ? x : y;
    }

    private static UUID hi(UUID x, UUID y) {
        return x.toString().compareTo(y.toString()) < 0 ? y : x;
    }

    private int messageCount() throws Exception {
        return count("SELECT count(*) FROM chat.messages");
    }

    /** Nachrichten-IDs eines Paars, aufsteigend (DB-Reihenfolge). */
    private List<UUID> messageIds(UUID x, UUID y) throws Exception {
        return ids("SELECT id FROM chat.messages WHERE a_id = ? AND b_id = ? ORDER BY id", lo(x, y), hi(x, y));
    }

    private UUID lastMessage(UUID x, UUID y) throws Exception {
        List<UUID> l = messageIds(x, y);
        assertFalse(l.isEmpty());
        return l.get(l.size() - 1);
    }

    private byte[] bodyEnc(UUID id) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement("SELECT body_enc FROM chat.messages WHERE id = ?")) {
            p.setObject(1, id);
            try (ResultSet rs = p.executeQuery()) {
                assertTrue(rs.next());
                return rs.getBytes(1);
            }
        }
    }

    private String aad(UUID id) {
        return "chat.messages.body_enc:" + id;
    }

    private String plain(UUID id) throws Exception {
        byte[] b = bodyEnc(id);
        assertNotNull(b);
        return new String(crypto().fields().decrypt(b, aad(id)), StandardCharsets.UTF_8);
    }

    /** Fügt eine verschlüsselte Nachricht direkt ein (Conversation wird bei Bedarf angelegt). */
    private UUID insertMessage(UUID sender, UUID other, String text) throws Exception {
        UUID a = lo(sender, other);
        UUID b = hi(sender, other);
        update("INSERT INTO chat.conversations (a_id, b_id) VALUES (?, ?) ON CONFLICT DO NOTHING", a, b);
        UUID id = UUID.fromString(str("SELECT uuidv7()"));
        byte[] enc = crypto().fields().encrypt(text.getBytes(StandardCharsets.UTF_8), aad(id));
        update("INSERT INTO chat.messages (id, a_id, b_id, sender_id, body_enc) VALUES (?, ?, ?, ?, ?)", id, a, b, sender, enc);
        return id;
    }

    // ================= Helfer: HTTP =================

    private static String enc(Object o) {
        return URLEncoder.encode(String.valueOf(o), StandardCharsets.UTF_8);
    }

    private HttpResponse<String> post(UUID as, String path, Map<String, String> form, boolean origin, String accept) throws Exception {
        StringBuilder body = new StringBuilder();
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (body.length() > 0) {
                body.append('&');
            }
            body.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
        }
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (accept != null) {
            b.header("Accept", accept);
        }
        if (origin) {
            b.header("Origin", ORIGIN);
        }
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> send(UUID as, Object other, String text) throws Exception {
        return post(as, "/chat/" + enc(other) + "/send", Map.of("text", text), true, "application/problem+json");
    }

    private HttpResponse<String> sendMedia(UUID as, Object other, String text, Object mediaId) throws Exception {
        return post(as, "/chat/" + enc(other) + "/send", Map.of("text", text, "media_id", String.valueOf(mediaId)), true,
                "application/problem+json");
    }

    private HttpResponse<String> edit(UUID as, Object msg, String text) throws Exception {
        return post(as, "/chat/messages/" + enc(msg) + "/edit", Map.of("text", text), true, "application/problem+json");
    }

    private HttpResponse<String> delete(UUID as, Object msg, String scope) throws Exception {
        return post(as, "/chat/messages/" + enc(msg) + "/delete", Map.of("scope", scope), true, "application/problem+json");
    }

    private HttpResponse<String> get(UUID as, String path) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Accept", "text/html");
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> history(UUID as, Object other) throws Exception {
        return get(as, "/chat/" + enc(other));
    }

    private HttpResponse<String> historyBefore(UUID as, Object other, UUID before) throws Exception {
        return get(as, "/chat/" + enc(other) + "?before=" + before);
    }

    private void assertError(HttpResponse<String> r, int status, String code) throws Exception {
        assertEquals(status, r.statusCode(), r.body());
        assertEquals(code, JSON.readTree(r.body()).path("code").asText(), r.body());
    }

    private void assertSeeOther(HttpResponse<String> r, UUID other) {
        assertEquals(303, r.statusCode(), r.body());
        assertEquals("/chat/" + other, r.headers().firstValue("Location").orElse(null));
    }

    private static final Pattern MSG = Pattern.compile("data-message=\"([0-9a-f-]{36})\"");

    /** Reihenfolge der data-message-IDs auf der Seite. */
    private static List<String> shown(String html) {
        List<String> out = new ArrayList<>();
        Matcher m = MSG.matcher(html);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    /** HTML-Ausschnitt des Elements einer Nachricht (bis zum nächsten data-message oder Ende). */
    private static String segment(String html, UUID id) {
        int i = html.indexOf("data-message=\"" + id + "\"");
        assertTrue(i >= 0, "Nachricht " + id + " fehlt auf der Seite");
        int j = html.indexOf("data-message=\"", i + 10);
        return html.substring(i, j < 0 ? html.length() : j);
    }

    /** Annahme: Übersicht rendert den Zähler als data-unread="N" am Eintrag. */
    private static int unread(String html) {
        Matcher m = Pattern.compile("data-unread=\"(\\d+)\"").matcher(html);
        assertTrue(m.find(), "data-unread fehlt");
        return Integer.parseInt(m.group(1));
    }

    // ================= Helfer: WS =================

    private Ws connectWs(UUID user) throws Exception {
        Ws w = new Ws();
        w.socket = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
                .header("Origin", ORIGIN).header("X-Test-User", user.toString())
                .buildAsync(URI.create("ws://localhost:" + kernel.port() + "/ws"), w).join();
        sockets.add(w);
        sync(w);
        return w;
    }

    private void sync(Ws w) throws Exception {
        w.socket.sendText("{\"type\":\"probe.echo\",\"data\":{\"s\":1}}", true).join();
        JsonNode f = w.next();
        assertEquals("probe.echo", f.path("type").asText(), f.toString());
    }

    private JsonNode nextOfType(Ws w, String type) throws Exception {
        for (int i = 0; i < 10; i++) {
            JsonNode f = w.next();
            if (type.equals(f.path("type").asText())) {
                return f;
            }
        }
        throw new AssertionError("kein Frame " + type);
    }

    // ================= Senden =================

    @Test
    void sendStoresEncryptedAndRedirects() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        HttpResponse<String> r = post(a, "/chat/" + b + "/send", Map.of("text", "  Hallo Welt  "), true, null);
        assertSeeOther(r, b);
        assertEquals(1, messageCount());
        UUID id = lastMessage(a, b);
        assertEquals(7, id.version());
        assertEquals("Hallo Welt", plain(id));
        assertFalse(new String(bodyEnc(id), StandardCharsets.ISO_8859_1).contains("Hallo"), "Klartext in der DB");
        assertEquals(a, ids("SELECT sender_id FROM chat.messages WHERE id = ?", id).get(0));
        assertEquals(1, count("SELECT count(*) FROM chat.conversations WHERE a_id = ? AND b_id = ?", lo(a, b), hi(a, b)));
        assertEquals(1, count("SELECT count(*) FROM chat.messages WHERE id = ? AND a_id = ? AND b_id = ? AND edited_at IS NULL "
                + "AND deleted_at IS NULL AND media_id IS NULL", id, lo(a, b), hi(a, b)));
    }

    @Test
    void aadBindsCiphertextToMessageId() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertSeeOther(post(a, "/chat/" + b + "/send", Map.of("text", "eins"), true, null), b);
        UUID id = lastMessage(a, b);
        assertThrows(CryptoException.class, () -> crypto().fields().decrypt(bodyEnc(id), "chat.messages.body_enc:" + UUID.randomUUID()));
        assertThrows(CryptoException.class, () -> crypto().fields().decrypt(bodyEnc(id), "chat.messages.body:" + id));
    }

    @Test
    void messageIdsAreMonotonicV7() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        for (int i = 0; i < 10; i++) {
            assertEquals(303, send(a, b, "m" + i).statusCode());
        }
        List<UUID> l = ids("SELECT id FROM chat.messages ORDER BY id");
        assertEquals(10, l.size());
        // Sendereihenfolge = DB-Reihenfolge der IDs
        for (int i = 0; i < 10; i++) {
            assertEquals(7, l.get(i).version());
            assertEquals("m" + i, plain(l.get(i)));
        }
    }

    @Test
    void conversationUpsertOnePerPairAndSides() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertEquals(303, send(a, b, "hin").statusCode());
        assertEquals(303, send(b, a, "zurück").statusCode());
        assertEquals(303, send(a, b, "nochmal").statusCode());
        assertEquals(1, count("SELECT count(*) FROM chat.conversations"));
        assertEquals(1, count("SELECT count(*) FROM chat.conversations WHERE a_id = ? AND b_id = ?", lo(a, b), hi(a, b)));
        assertEquals(3, count("SELECT count(*) FROM chat.messages WHERE a_id = ? AND b_id = ?", lo(a, b), hi(a, b)));
        assertEquals(2, count("SELECT count(*) FROM chat.messages WHERE sender_id = ?", a));
        assertEquals(1, count("SELECT count(*) FROM chat.messages WHERE sender_id = ?", b));
    }

    @Test
    void notConnectedIs403AndStoresNothing() throws Exception {
        UUID a = user();
        UUID b = user();
        assertError(send(a, b, "hi"), 403, "chat.not_connected");
        assertEquals(0, messageCount());
        assertEquals(0, count("SELECT count(*) FROM chat.conversations"));
        // Verbindung wird vor der Textprüfung geprüft
        assertError(send(a, b, ""), 403, "chat.not_connected");
    }

    @Test
    void blockedIs403InBothDirections() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertEquals(303, send(a, b, "vorher").statusCode());
        block(a, b);
        assertError(send(a, b, "nachher"), 403, "chat.not_connected");
        assertError(send(b, a, "nachher"), 403, "chat.not_connected");
        assertEquals(1, messageCount());
        UUID c = user();
        UUID d = user();
        connect(c, d);
        block(d, c);
        assertError(send(c, d, "x"), 403, "chat.not_connected");
        assertError(send(d, c, "x"), 403, "chat.not_connected");
    }

    @Test
    void invalidTargetIs404() throws Exception {
        UUID a = user();
        assertError(send(a, a, "ich"), 404, "chat.not_found");
        assertError(send(a, "keine-uuid", "x"), 404, "chat.not_found");
        assertEquals(0, messageCount());
    }

    @Test
    void anonymousIs401AndMissingOriginIs403() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertEquals(401, send(null, b, "x").statusCode());
        assertEquals(401, get(null, "/chat").statusCode());
        assertEquals(403, post(a, "/chat/" + b + "/send", Map.of("text", "x"), false, "application/problem+json").statusCode());
        assertEquals(0, messageCount());
    }

    @Test
    void textValidation() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertError(send(a, b, ""), 400, "chat.invalid");
        assertError(send(a, b, "   \n  "), 400, "chat.invalid");
        assertError(send(a, b, "a\u0001b"), 400, "chat.invalid");
        assertError(send(a, b, "a\u0000b"), 400, "chat.invalid");
        assertError(send(a, b, "x".repeat(2001)), 400, "chat.invalid");
        assertEquals(0, messageCount());
        assertEquals(303, send(a, b, "é".repeat(2000)).statusCode());
        assertEquals(303, send(a, b, "😀".repeat(2000)).statusCode(), "Code Points, nicht UTF-16-Einheiten");
        assertEquals(303, send(a, b, "zeile1\nzeile2").statusCode());
        assertEquals(3, messageCount());
        assertEquals("zeile1\nzeile2", plain(lastMessage(a, b)));
    }

    @Test
    void configMaxLength() throws Exception {
        restart("{\"maxLength\": 10}");
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertEquals(303, send(a, b, "1234567890").statusCode());
        assertError(send(a, b, "12345678901"), 400, "chat.invalid");
        assertEquals(1, messageCount());
    }

    @Test
    void configUnknownKeyOrZeroFailsStart() throws Exception {
        for (String bad : List.of("{\"nope\": 1}", "{\"maxLength\": 0}", "{\"ratePerMinute\": 0}", "{\"maxLength\": \"x\"}")) {
            sockets.forEach(Ws::close);
            sockets.clear();
            if (kernel != null) {   // nach dem ersten Durchlauf läuft kein Kernel mehr
                kernel.stop();
            }
            kernel = null;
            assertThrows(Exception.class, () -> startKernel(bad), bad);
            kernel = null;
            resetDb();
        }
        startKernel(null);
    }

    @Test
    void rateLimitPerUser() throws Exception {
        restart("{\"ratePerMinute\": 3}");
        UUID a = user();
        UUID b = user();
        connect(a, b);
        for (int i = 0; i < 3; i++) {
            assertEquals(303, send(a, b, "m" + i).statusCode());
        }
        assertError(send(a, b, "zu viel"), 429, "chat.rate_limited");
        assertEquals(3, messageCount());
        // anderer User hat sein eigenes Limit
        assertEquals(303, send(b, a, "antwort").statusCode());
    }

    // ================= Wortfilter =================

    @Test
    void filterBlockIs422AndStoresNothing() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertError(send(a, b, "das ist verboten"), 422, "chat.blocked_content");
        assertEquals(0, messageCount());
        assertEquals(0, count("SELECT count(*) FROM chat.conversations"));
        assertEquals(0, cases());
    }

    @Test
    void filterFlagSendsAndCreatesCaseWithoutText() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertEquals(303, send(a, b, "gute werbung hier").statusCode());
        assertEquals(1, messageCount());
        UUID id = lastMessage(a, b);
        assertEquals("gute werbung hier", plain(id));
        assertEquals(1, cases());
        assertEquals(1, count("SELECT count(*) FROM security.cases WHERE kind = 'filter_hit' AND module = 'chat' AND ref_id = ? "
                + "AND subject_id = ? AND reporter_id IS NULL AND source = 'chat'", id, a));
        String details = str("SELECT details::text FROM security.cases");
        JsonNode d = JSON.readTree(details);
        assertTrue(d.path("lists").isArray() && d.path("lists").size() >= 1, details);
        assertFalse(details.contains("gute"), details);
        assertFalse(details.contains("hier"), details);
    }

    @Test
    void cleanTextCreatesNoCase() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertEquals(303, send(a, b, "alles in Ordnung").statusCode());
        assertEquals(0, cases());
    }

    @Test
    void filterBlockWinsWhenBothMatch() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertError(send(a, b, "werbung ist verboten"), 422, "chat.blocked_content");
        assertEquals(0, messageCount());
        assertEquals(0, cases());
    }

    // ================= Medien =================

    @Test
    void sendWithApprovedChatMediaClaimsAndShares() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        UUID file = addMediaFile(a, "chat", "approved", false);
        assertEquals(303, sendMedia(a, b, "Bild", file).statusCode());
        UUID id = lastMessage(a, b);
        assertEquals(file, ids("SELECT media_id FROM chat.messages WHERE id = ?", id).get(0));
        assertEquals(1, shares(file, b));
        assertEquals(0, shares(file, a), "Besitzer braucht keinen Share");
        // Medium ohne Text ist erlaubt
        UUID file2 = addMediaFile(a, "chat", "approved", false);
        assertEquals(303, sendMedia(a, b, "", file2).statusCode());
        assertEquals(1, shares(file2, b));
        assertEquals(2, messageCount());
    }

    @Test
    void invalidMediaIs400AndStoresNothing() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        UUID pending = addMediaFile(a, "chat", "pending", false);
        UUID rejected = addMediaFile(a, "chat", "rejected", false);
        UUID profile = addMediaFile(a, "profile", "approved", false);
        UUID foreign = addMediaFile(b, "chat", "approved", false);
        UUID expired = addMediaFile(a, "chat", "approved", true);
        for (UUID f : List.of(pending, rejected, profile, foreign, expired, UUID.randomUUID())) {
            assertError(sendMedia(a, b, "x", f), 400, "chat.media_invalid");
        }
        assertEquals(0, messageCount());
        assertEquals(0, count("SELECT count(*) FROM media.shares"));
    }

    @Test
    void shareOnlyForRecipientAndIdempotent() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        connect(a, b);
        connect(a, c);
        UUID file = addMediaFile(a, "chat", "approved", false);
        assertEquals(303, sendMedia(a, b, "1", file).statusCode());
        assertEquals(303, sendMedia(a, b, "2", file).statusCode());
        assertEquals(1, shares(file, b));
        assertEquals(0, shares(file, c));
        // fremde Datei kann nicht über a verteilt werden
        UUID cFile = addMediaFile(c, "chat", "approved", false);
        assertError(sendMedia(a, b, "x", cFile), 400, "chat.media_invalid");
        assertEquals(0, shares(cFile, b));
    }

    // ================= Verlauf =================

    @Test
    void historyShowsDecryptedEscapedText() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        String xss = "<script>alert(1)</script><img src=x onerror=alert(2)> & \"q\" 'q'";
        assertEquals(303, send(a, b, xss).statusCode());
        assertEquals(303, send(b, a, "Antwort").statusCode());
        HttpResponse<String> r = history(a, b);
        assertEquals(200, r.statusCode());
        assertTrue(r.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        String body = r.body();
        assertFalse(body.contains("<script>alert(1)"), "XSS unescaped");
        assertFalse(body.contains("<img src=x"), "XSS unescaped");
        assertTrue(body.contains("&lt;script&gt;alert(1)&lt;/script&gt;"), body);
        assertTrue(body.contains("&lt;img src=x onerror=alert(2)&gt;"), body);
        assertTrue(body.contains("&amp;"), body);
        assertTrue(body.contains("Antwort"));
        List<UUID> ids = messageIds(a, b);
        assertEquals(ids.stream().map(UUID::toString).toList(), shown(body), "aufsteigend");
        assertTrue(segment(body, ids.get(0)).contains("data-mine"));
        assertFalse(segment(body, ids.get(1)).contains("data-mine"));
        String other = history(b, a).body();
        assertFalse(segment(other, ids.get(0)).contains("data-mine"));
        assertTrue(segment(other, ids.get(1)).contains("data-mine"));
    }

    @Test
    void historyRequiresConnectionAndNoBlock() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        connect(a, b);
        assertEquals(303, send(a, b, "geheim").statusCode());
        // IDOR: c ist nicht verbunden
        HttpResponse<String> r = get(c, "/chat/" + a);
        assertEquals(404, r.statusCode());
        assertFalse(r.body().contains("geheim"));
        assertEquals(404, history(c, b).statusCode());
        assertEquals(404, history(a, UUID.randomUUID()).statusCode());
        assertEquals(404, history(a, "keine-uuid").statusCode());
        assertEquals(404, history(a, a).statusCode());
        assertEquals(401, history(null, b).statusCode());
        block(b, a);
        assertEquals(404, history(a, b).statusCode());
        assertEquals(404, history(b, a).statusCode());
    }

    @Test
    void historyAfterConnectionRemovedIs404() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertEquals(303, send(a, b, "x").statusCode());
        assertEquals(200, history(a, b).statusCode());
        disconnect(a, b);
        assertEquals(404, history(a, b).statusCode());
    }

    @Test
    void beforeCursorCannotLeakForeignConversation() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        UUID d = user();
        connect(a, b);
        connect(c, d);
        insertMessage(a, b, "meine-1");
        UUID foreign = insertMessage(c, d, "fremd-geheim");
        insertMessage(a, b, "meine-2");
        HttpResponse<String> r = historyBefore(a, b, foreign);
        assertEquals(200, r.statusCode());
        assertFalse(r.body().contains("fremd-geheim"));
        assertTrue(r.body().contains("meine-1"));
        assertFalse(r.body().contains("meine-2"), "nur id < before");
    }

    @Test
    void keysetPagination120Messages() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        List<UUID> all = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            all.add(i % 2 == 0 ? insertMessage(a, b, "nachricht-" + String.format("%03d", i))
                    : insertMessage(b, a, "nachricht-" + String.format("%03d", i)));
        }
        List<String> sorted = messageIds(a, b).stream().map(UUID::toString).toList();
        assertEquals(120, sorted.size());

        HttpResponse<String> p1 = history(a, b);
        assertEquals(200, p1.statusCode());
        List<String> s1 = shown(p1.body());
        assertEquals(50, s1.size());
        assertEquals(sorted.subList(70, 120), s1, "neueste 50, aufsteigend");
        assertTrue(p1.body().contains("before="), "Link auf ältere");
        assertTrue(p1.body().contains("nachricht-119"));
        assertFalse(p1.body().contains("nachricht-000"));

        HttpResponse<String> p2 = historyBefore(a, b, UUID.fromString(s1.get(0)));
        List<String> s2 = shown(p2.body());
        assertEquals(50, s2.size());
        assertEquals(sorted.subList(20, 70), s2);
        assertTrue(p2.body().contains("before="));

        HttpResponse<String> p3 = historyBefore(a, b, UUID.fromString(s2.get(0)));
        List<String> s3 = shown(p3.body());
        assertEquals(20, s3.size());
        assertEquals(sorted.subList(0, 20), s3);
        assertFalse(p3.body().contains("before="), "keine weitere Seite");
    }

    @Test
    void aadMismatchShowsUnreadableNotError() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        UUID m1 = insertMessage(a, b, "klartext-eins");
        UUID m2 = insertMessage(b, a, "klartext-zwei");
        update("UPDATE chat.messages SET body_enc = (SELECT body_enc FROM chat.messages WHERE id = ?) WHERE id = ?", m1, m2);
        // als b lesen: m1 ist dann fremd (kein Bearbeiten-Formular mit vorbelegtem Text), m2 unlesbar
        HttpResponse<String> r = history(b, a);
        assertEquals(200, r.statusCode());
        assertEquals(1, r.body().split("klartext-eins", -1).length - 1, "Klartext von m1 nur an seiner eigenen Stelle");
        assertFalse(segment(r.body(), m2).contains("klartext-eins"));
        assertFalse(r.body().contains("klartext-zwei"));
        assertTrue(shown(r.body()).contains(m2.toString()));
        assertThrows(CryptoException.class, () -> plain(m2));
    }

    @Test
    void hiddenForMeOnly() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertEquals(303, send(a, b, "weg-fuer-mich").statusCode());
        assertEquals(303, send(a, b, "bleibt").statusCode());
        UUID m = messageIds(a, b).get(0);
        assertSeeOther(delete(b, m, "me"), a);
        assertEquals(1, count("SELECT count(*) FROM chat.hidden WHERE user_id = ? AND message_id = ?", b, m));
        assertEquals(303, delete(b, m, "me").statusCode(), "idempotent");
        assertEquals(1, count("SELECT count(*) FROM chat.hidden"));
        assertFalse(history(b, a).body().contains("weg-fuer-mich"));
        assertTrue(history(b, a).body().contains("bleibt"));
        assertTrue(history(a, b).body().contains("weg-fuer-mich"), "Absender sieht sie weiter");
        assertNotNull(bodyEnc(m), "Inhalt bleibt");
        assertSeeOther(delete(a, m, "me"), b);
        assertFalse(history(a, b).body().contains("weg-fuer-mich"));
    }

    @Test
    void deleteForAllBySenderOnly() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        UUID file = addMediaFile(a, "chat", "approved", false);
        assertEquals(303, sendMedia(a, b, "loeschen-geheim", file).statusCode());
        UUID m = lastMessage(a, b);
        assertError(delete(b, m, "all"), 403, "chat.forbidden");
        assertNotNull(bodyEnc(m));
        assertSeeOther(delete(a, m, "all"), b);
        assertNull(bodyEnc(m));
        assertEquals(1, count("SELECT count(*) FROM chat.messages WHERE id = ? AND media_id IS NULL AND deleted_at IS NOT NULL", m));
        for (UUID u : List.of(a, b)) {
            String html = history(u, u.equals(a) ? b : a).body();
            assertFalse(html.contains("loeschen-geheim"));
            assertTrue(segment(html, m).contains("Nachricht gelöscht"), segment(html, m));
        }
        assertEquals(303, delete(a, m, "all").statusCode(), "erneut löschen ist harmlos");
    }

    @Test
    void deleteForeignOrInvalid() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        connect(a, b);
        connect(a, c);
        assertEquals(303, send(a, b, "privat").statusCode());
        UUID m = lastMessage(a, b);
        assertError(delete(c, m, "me"), 404, "chat.not_found");
        assertError(delete(c, m, "all"), 404, "chat.not_found");
        assertError(delete(a, UUID.randomUUID(), "all"), 404, "chat.not_found");
        assertError(delete(a, "keine-uuid", "all"), 404, "chat.not_found");
        assertEquals(400, delete(a, m, "weird").statusCode());
        assertEquals(401, delete(null, m, "me").statusCode());
        assertEquals(0, count("SELECT count(*) FROM chat.hidden"));
        assertNotNull(bodyEnc(m));
        assertNull(str("SELECT deleted_at::text FROM chat.messages WHERE id = ?", m));
    }

    // ================= Bearbeiten =================

    @Test
    void editBySenderKeepsAad() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertEquals(303, send(a, b, "alt").statusCode());
        UUID m = lastMessage(a, b);
        byte[] before = bodyEnc(m);
        assertSeeOther(edit(a, m, " neu & besser "), b);
        assertEquals("neu & besser", plain(m), "gleiche AAD (gleiche ID)");
        assertFalse(java.util.Arrays.equals(before, bodyEnc(m)));
        assertEquals(1, count("SELECT count(*) FROM chat.messages WHERE id = ? AND edited_at IS NOT NULL", m));
        String html = history(b, a).body();
        assertTrue(html.contains("neu &amp; besser"), html);
    }

    @Test
    void editByNonSenderForeignAndDeleted() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        connect(a, b);
        connect(a, c);
        assertEquals(303, send(a, b, "original").statusCode());
        UUID m = lastMessage(a, b);
        assertError(edit(b, m, "gehackt"), 403, "chat.forbidden");
        assertError(edit(c, m, "gehackt"), 404, "chat.not_found");
        assertError(edit(a, UUID.randomUUID(), "x"), 404, "chat.not_found");
        assertEquals(401, edit(null, m, "x").statusCode());
        assertEquals("original", plain(m));
        assertNull(str("SELECT edited_at::text FROM chat.messages WHERE id = ?", m));
        assertSeeOther(delete(a, m, "all"), b);
        assertError(edit(a, m, "wieder da"), 403, "chat.forbidden");
        assertNull(bodyEnc(m));
    }

    @Test
    void editValidatesLikeSend() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertEquals(303, send(a, b, "ok").statusCode());
        UUID m = lastMessage(a, b);
        assertError(edit(a, m, ""), 400, "chat.invalid");
        assertError(edit(a, m, "x".repeat(2001)), 400, "chat.invalid");
        assertError(edit(a, m, "a\u0001"), 400, "chat.invalid");
        assertError(edit(a, m, "jetzt verboten"), 422, "chat.blocked_content");
        assertEquals("ok", plain(m));
        assertNull(str("SELECT edited_at::text FROM chat.messages WHERE id = ?", m));
        block(b, a);
        assertError(edit(a, m, "geblockt"), 403, "chat.not_connected");
        assertEquals("ok", plain(m));
    }

    @Test
    void editAfterConnectionRemovedIs403() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertEquals(303, send(a, b, "ok").statusCode());
        UUID m = lastMessage(a, b);
        disconnect(a, b);
        assertError(edit(a, m, "neu"), 403, "chat.not_connected");
        assertEquals("ok", plain(m));
    }

    // ================= Übersicht =================

    @Test
    void overviewListsMyConversationsNewestFirst() throws Exception {
        UUID me = user();
        UUID x = user(false);
        UUID y = user(false);
        UUID stranger = user(false);
        UUID s2 = user(false);
        addCard(x, "Xaver Eins");
        addCard(y, "Yvonne Zwei");
        addCard(stranger, "Fremder Dritter");
        connect(me, x);
        connect(me, y);
        connect(stranger, s2);
        insertMessage(x, me, "von-x");
        insertMessage(y, me, "von-y");
        insertMessage(stranger, s2, "fremdes-gespraech");
        HttpResponse<String> r = get(me, "/chat");
        assertEquals(200, r.statusCode());
        assertTrue(r.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        String b = r.body();
        assertTrue(b.contains("Xaver Eins") && b.contains("Yvonne Zwei"), b);
        assertTrue(b.indexOf("Yvonne Zwei") < b.indexOf("Xaver Eins"), "neueste zuerst");
        assertTrue(b.contains("von-x") && b.contains("von-y"));
        assertFalse(b.contains("Fremder Dritter"));
        assertFalse(b.contains("fremdes-gespraech"));
        insertMessage(me, x, "jetzt-neu");
        String b2 = get(me, "/chat").body();
        assertTrue(b2.indexOf("Xaver Eins") < b2.indexOf("Yvonne Zwei"));
    }

    @Test
    void overviewTruncatesLastMessageTo80CodePoints() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        insertMessage(b, a, "q".repeat(80) + "Z".repeat(20));
        String html = get(a, "/chat").body();
        assertTrue(html.contains("q".repeat(70)), "gekürzt, aber vorhanden");
        assertFalse(html.contains("ZZZZZ"), "Rest abgeschnitten");
    }

    @Test
    void overviewEscapesLastMessage() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        insertMessage(b, a, "<script>alert(7)</script>");
        String html = get(a, "/chat").body();
        assertFalse(html.contains("<script>alert(7)"));
        assertTrue(html.contains("&lt;script&gt;"));
    }

    @Test
    void overviewUnreadCounter() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        insertMessage(b, a, "u1");
        UUID m2 = insertMessage(b, a, "u2");
        insertMessage(b, a, "u3");
        insertMessage(a, b, "eigene zaehlen nicht");
        assertEquals(3, unread(get(a, "/chat").body()));
        assertEquals(1, unread(get(b, "/chat").body()));
        String col = lo(a, b).equals(a) ? "a_read_upto" : "b_read_upto";
        update("UPDATE chat.conversations SET " + col + " = ? WHERE a_id = ? AND b_id = ?", m2, lo(a, b), hi(a, b));
        assertEquals(1, unread(get(a, "/chat").body()));
    }

    @Test
    void overviewShowsDeletedUserWithoutCard() throws Exception {
        UUID a = user();
        UUID b = user(false);
        connect(a, b);
        insertMessage(b, a, "alte-nachricht");
        String html = get(a, "/chat").body();
        assertTrue(html.contains("Gelöschter User"), html);
        assertTrue(html.contains("alte-nachricht"));
    }

    // ================= RLS und Rechte =================

    @Test
    void rlsRestrictsRoleChatToOwnRows() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        UUID m = insertMessage(a, b, "x");
        update("INSERT INTO chat.hidden (user_id, message_id) VALUES (?, ?)", a, m);
        update("INSERT INTO chat.settings (user_id) VALUES (?)", a);
        for (UUID who : List.of(a, b)) {
            assertEquals(1, roleCount(who, "chat.conversations"));
            assertEquals(1, roleCount(who, "chat.messages"));
        }
        assertEquals(0, roleCount(c, "chat.conversations"));
        assertEquals(0, roleCount(c, "chat.messages"));
        assertEquals(1, roleCount(a, "chat.hidden"));
        assertEquals(0, roleCount(b, "chat.hidden"));
        assertEquals(1, roleCount(a, "chat.settings"));
        assertEquals(0, roleCount(b, "chat.settings"));
        try (Connection conn = module("chat")) {
            asUser(conn, a);
            try (PreparedStatement p = conn.prepareStatement("DELETE FROM chat.messages WHERE id = ?")) {
                p.setObject(1, m);
                SQLException ex = assertThrows(SQLException.class, p::executeUpdate);
                assertEquals("42501", ex.getSQLState());
            }
        }
    }

    private int roleCount(UUID user, String table) throws Exception {
        try (Connection conn = module("chat")) {
            asUser(conn, user);
            try (PreparedStatement p = conn.prepareStatement("SELECT count(*) FROM " + table); ResultSet rs = p.executeQuery()) {
                rs.next();
                return Math.toIntExact(rs.getLong(1));
            }
        }
    }

    private static void asUser(Connection c, UUID user) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', ?, false)")) {
            p.setString(1, user.toString());
            p.execute();
        }
    }

    // ================= WebSocket =================

    @Test
    void sendPublishesNewMessageToBothUsers() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        connect(a, b);
        Ws wa = connectWs(a);
        Ws wa2 = connectWs(a);
        Ws wb = connectWs(b);
        Ws wc = connectWs(c);
        assertEquals(303, send(a, b, "live <b>").statusCode());
        UUID id = lastMessage(a, b);
        for (Ws w : List.of(wb, wa, wa2)) {
            JsonNode f = nextOfType(w, "chat.message.new");
            JsonNode d = f.path("data");
            assertEquals(id.toString(), d.path("id").asText(), f.toString());
            assertEquals(a.toString(), d.path("from").asText());
            assertEquals(b.toString(), d.path("to").asText());
            assertEquals("live <b>", d.path("text").asText(), "WS trägt Rohtext, der Client setzt per textContent");
            assertTrue(d.has("mediaId") && (d.path("mediaId").isNull() || d.path("mediaId").asText().isEmpty()), f.toString());
            assertTrue(d.has("at"), f.toString());
        }
        sync(wc);
        assertTrue(wc.frames.isEmpty(), "Unbeteiligte bekommt nichts");
    }

    @Test
    void rejectedSendPublishesNothing() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        Ws wb = connectWs(b);
        assertError(send(a, b, "verboten"), 422, "chat.blocked_content");
        assertError(send(a, b, ""), 400, "chat.invalid");
        block(a, b);
        assertError(send(a, b, "x"), 403, "chat.not_connected");
        sync(wb);
        assertTrue(wb.frames.isEmpty());
    }

    @Test
    void editAndDeletePublishToBoth() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertEquals(303, send(a, b, "eins").statusCode());
        UUID m = lastMessage(a, b);
        Ws wa = connectWs(a);
        Ws wb = connectWs(b);
        assertSeeOther(edit(a, m, "zwei"), b);
        for (Ws w : List.of(wa, wb)) {
            JsonNode f = nextOfType(w, "chat.message.edited");
            assertEquals(m.toString(), f.path("data").path("id").asText(), f.toString());
        }
        assertSeeOther(delete(a, m, "all"), b);
        for (Ws w : List.of(wa, wb)) {
            JsonNode f = nextOfType(w, "chat.message.deleted");
            assertEquals(m.toString(), f.path("data").path("id").asText(), f.toString());
        }
    }

    @Test
    void deleteForMePublishesNothingToOther() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertEquals(303, send(a, b, "eins").statusCode());
        UUID m = lastMessage(a, b);
        Ws wa = connectWs(a);
        assertSeeOther(delete(b, m, "me"), a);
        sync(wa);
        assertTrue(wa.frames.isEmpty(), "Ausblenden für mich ist privat");
    }

    // ================= DSGVO =================

    private JsonNode exportOf(UUID user) throws Exception {
        byte[] zip = probe.ctx.get().port(GdprService.class).export(user);
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                if (e.getName().equals("chat.json")) {
                    return JSON.readTree(z.readAllBytes());
                }
            }
        }
        return null;
    }

    private void awaitDone(UUID requestId) throws Exception {
        long end = System.nanoTime() + 90_000_000_000L;
        String status = null;
        while (System.nanoTime() < end) {
            status = str("SELECT status FROM kernel.gdpr_requests WHERE id = ?", requestId);
            if ("done".equals(status)) {
                return;
            }
            Thread.sleep(100);
        }
        assertEquals("done", status);
    }

    @Test
    void gdprExportContainsOnlyOwnTextsInPlaintext() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertEquals(303, send(a, b, "mein-text-1").statusCode());
        assertEquals(303, send(b, a, "text-der-anderen").statusCode());
        assertEquals(303, send(a, b, "mein-text-2").statusCode());
        UUID last = lastMessage(a, b);
        JsonNode e = exportOf(a);
        assertNotNull(e, "chat.json fehlt");
        String s = e.toString();
        assertTrue(s.contains("mein-text-1") && s.contains("mein-text-2"), s);
        assertFalse(s.contains("text-der-anderen"), s);
        assertTrue(s.contains(b.toString()), "Empfänger (an) enthalten");
        assertTrue(s.contains(last.toString()), "Nachrichten-ID enthalten");
        String other = exportOf(b).toString();
        assertTrue(other.contains("text-der-anderen"));
        assertFalse(other.contains("mein-text-1"));
        assertSeeOther(delete(a, last, "all"), b);
        assertFalse(exportOf(a).toString().contains("mein-text-2"), "gelöschte Nachricht ohne Text");
    }

    @Test
    void gdprDeleteOwnContentTrue() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        UUID file = addMediaFile(a, "chat", "approved", false);
        assertEquals(303, sendMedia(a, b, "a-text", file).statusCode());
        assertEquals(303, send(b, a, "b-text").statusCode());
        UUID mb = lastMessage(a, b);
        UUID ma = messageIds(a, b).get(0);
        update("INSERT INTO chat.hidden (user_id, message_id) VALUES (?, ?)", a, mb);
        // b blendet seine eigene Nachricht aus (nicht die von a), damit b danach "Nachricht gelöscht" sieht
        update("INSERT INTO chat.hidden (user_id, message_id) VALUES (?, ?)", b, mb);
        update("INSERT INTO chat.settings (user_id) VALUES (?)", a);
        update("INSERT INTO chat.settings (user_id) VALUES (?)", b);
        GdprService g = probe.ctx.get().port(GdprService.class);
        for (int i = 0; i < 2; i++) {
            awaitDone(g.requestDelete(a, DeleteOptions.defaults()));
            assertEquals(1, count("SELECT count(*) FROM chat.messages WHERE sender_id = ? AND body_enc IS NULL "
                    + "AND media_id IS NULL AND deleted_at IS NOT NULL", a), "Durchlauf " + i);
            assertEquals(0, count("SELECT count(*) FROM chat.messages WHERE sender_id = ? AND body_enc IS NOT NULL", a));
            assertEquals("b-text", plain(mb), "Nachricht der Gegenseite bleibt");
            assertEquals(0, count("SELECT count(*) FROM chat.hidden WHERE user_id = ?", a));
            assertEquals(0, count("SELECT count(*) FROM chat.settings WHERE user_id = ?", a));
            assertEquals(1, count("SELECT count(*) FROM chat.hidden WHERE user_id = ?", b), "fremde hidden bleibt");
            assertEquals(1, count("SELECT count(*) FROM chat.settings WHERE user_id = ?", b));
        }
        HttpResponse<String> hr = history(b, a);
        String html = hr.body();
        assertTrue(html.contains("Nachricht gelöscht"), hr.statusCode() + " " + html);
        assertFalse(html.contains("a-text"));
    }

    @Test
    void gdprDeleteOwnContentFalseKeepsMessages() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        assertEquals(303, send(a, b, "bleibt-stehen").statusCode());
        UUID m = lastMessage(a, b);
        update("INSERT INTO chat.hidden (user_id, message_id) VALUES (?, ?)", a, m);
        update("INSERT INTO chat.settings (user_id) VALUES (?)", a);
        GdprService g = probe.ctx.get().port(GdprService.class);
        for (int i = 0; i < 2; i++) {
            awaitDone(g.requestDelete(a, new DeleteOptions(false)));
            assertEquals("bleibt-stehen", plain(m), "Durchlauf " + i);
            assertEquals(1, count("SELECT count(*) FROM chat.messages WHERE id = ? AND deleted_at IS NULL", m));
            assertEquals(0, count("SELECT count(*) FROM chat.hidden WHERE user_id = ?", a));
            assertEquals(0, count("SELECT count(*) FROM chat.settings WHERE user_id = ?", a));
        }
        // ohne Profil des Gelöschten: Anzeige "Gelöschter User", Text bleibt
        removeCard(a);
        String html = get(b, "/chat").body();
        assertTrue(html.contains("Gelöschter User"), html);
        assertTrue(html.contains("bleibt-stehen"));
    }
}
