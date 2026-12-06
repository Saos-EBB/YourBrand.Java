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
 * Spec-Tests PR B (Vertrag chat-contract-B): Einstellungen, Lesemarken, Tippen, Online, data-read-upto, DSGVO.
 * Annahme: {@code ChatModule.presence()} liefert ein Objekt mit {@code forget(UUID)} (paket-privater Test-Hook).
 */
class ChatPresenceSpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();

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
    ChatModule chat;
    final List<Ws> sockets = new ArrayList<>();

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
        sockets.forEach(Ws::close);
        sockets.clear();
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

    private void block(UUID blocker, UUID blocked) throws Exception {
        update("INSERT INTO security.blocks (blocker_id, blocked_id) VALUES (?, ?)", blocker, blocked);
    }

    private void flags(UUID user, boolean readReceipts, boolean typing, boolean online) throws Exception {
        update("INSERT INTO chat.settings (user_id, read_receipts, typing, online) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT (user_id) DO UPDATE SET read_receipts = EXCLUDED.read_receipts, typing = EXCLUDED.typing, "
                + "online = EXCLUDED.online", user, readReceipts, typing, online);
    }

    private UUID insertMessage(UUID sender, UUID other, String text) throws Exception {
        UUID a = lo(sender, other);
        UUID b = hi(sender, other);
        update("INSERT INTO chat.conversations (a_id, b_id) VALUES (?, ?) ON CONFLICT DO NOTHING", a, b);
        UUID id = UUID.fromString(str("SELECT uuidv7()"));
        byte[] enc = crypto().fields().encrypt(text.getBytes(StandardCharsets.UTF_8), "chat.messages.body_enc:" + id);
        update("INSERT INTO chat.messages (id, a_id, b_id, sender_id, body_enc) VALUES (?, ?, ?, ?, ?)", id, a, b, sender, enc);
        return id;
    }

    /** Lesemarke von {@code reader} in der Unterhaltung mit {@code other}. */
    private String readMark(UUID reader, UUID other) throws Exception {
        String col = reader.equals(lo(reader, other)) ? "a_read_upto" : "b_read_upto";
        return str("SELECT " + col + " FROM chat.conversations WHERE a_id = ? AND b_id = ?", lo(reader, other), hi(reader, other));
    }

    private void setMark(UUID reader, UUID other, UUID upto) throws Exception {
        String col = reader.equals(lo(reader, other)) ? "a_read_upto" : "b_read_upto";
        update("UPDATE chat.conversations SET " + col + " = ? WHERE a_id = ? AND b_id = ?", upto, lo(reader, other), hi(reader, other));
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

    private static void asUser(Connection c, UUID user) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', ?, false)")) {
            p.setString(1, user.toString());
            p.execute();
        }
    }

    // ================= Helfer: HTTP =================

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

    private void wsSend(Ws w, String type, String dataJson) throws Exception {
        w.socket.sendText("{\"type\":\"" + type + "\",\"data\":" + dataJson + "}", true).join();
    }

    private void read(Ws w, Object other, Object upto) throws Exception {
        wsSend(w, "chat.read", "{\"other\":\"" + other + "\",\"upto\":\"" + upto + "\"}");
    }

    private void typing(Ws w, Object to) throws Exception {
        wsSend(w, "chat.typing", "{\"to\":\"" + to + "\"}");
    }

    private void ping(Ws w) throws Exception {
        wsSend(w, "chat.ping", "{}");
        sync(w); // gleiche Verbindung: der Ping ist verarbeitet, bevor das Echo kommt
    }

    private JsonNode presence(Ws w, List<?> ids) throws Exception {
        StringBuilder sb = new StringBuilder("{\"ids\":[");
        for (int i = 0; i < ids.size(); i++) {
            sb.append(i > 0 ? "," : "").append('"').append(ids.get(i)).append('"');
        }
        wsSend(w, "chat.presence", sb.append("]}").toString());
        return w.next();
    }

    private List<String> online(JsonNode reply) {
        assertEquals("chat.presence", reply.path("type").asText(), reply.toString());
        assertTrue(reply.path("data").path("online").isArray(), reply.toString());
        List<String> out = new ArrayList<>();
        reply.path("data").path("online").forEach(n -> out.add(n.asText()));
        return out;
    }

    private void assertError(JsonNode f, String code) {
        assertEquals("error", f.path("type").asText(), f.toString());
        assertEquals(code, f.path("code").asText(), f.toString());
    }

    private void assertNoFrame(Ws w) throws Exception {
        Thread.sleep(500);
        assertTrue(w.frames.isEmpty(), "unerwarteter Frame: " + w.frames);
    }

    // ================= Einstellungen: Seite und POST =================

    private static boolean checked(String html, String name) {
        Matcher m = Pattern.compile("<input[^>]*name=\"" + name + "\"[^>]*>").matcher(html);
        assertTrue(m.find(), "Checkbox " + name + " fehlt");
        return m.group().contains("checked");
    }

    private int flagRows(UUID user) throws Exception {
        return Integer.parseInt(str("SELECT count(*) FROM chat.settings WHERE user_id = ?", user));
    }

    @Test
    void settingsPageDefaultsAllOnAndHasForm() throws Exception {
        UUID a = user();
        HttpResponse<String> r = get(a, "/chat/settings");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertTrue(r.body().contains("action=\"/chat/settings\""), r.body());
        assertTrue(r.body().contains("method=\"post\""), r.body());
        for (String n : List.of("read_receipts", "typing", "online")) {
            assertTrue(checked(r.body(), n), n + " muss ohne Zeile angehakt sein");
        }
        assertEquals(401, get(null, "/chat/settings").statusCode());
    }

    @Test
    void settingsPageReflectsStoredState() throws Exception {
        UUID a = user();
        flags(a, false, true, false);
        String body = get(a, "/chat/settings").body();
        assertFalse(checked(body, "read_receipts"));
        assertTrue(checked(body, "typing"));
        assertFalse(checked(body, "online"));
    }

    @Test
    void settingsPostSavesAndMissingFieldMeansOff() throws Exception {
        UUID a = user();
        HttpResponse<String> r = post(a, "/chat/settings", Map.of("read_receipts", "on", "online", "on"), true);
        assertEquals(303, r.statusCode(), r.body());
        assertEquals("/chat/settings", r.headers().firstValue("Location").orElse(null));
        assertEquals("true", str("SELECT read_receipts::text FROM chat.settings WHERE user_id = ?", a));
        assertEquals("false", str("SELECT typing::text FROM chat.settings WHERE user_id = ?", a));
        assertEquals("true", str("SELECT online::text FROM chat.settings WHERE user_id = ?", a));
        // zweiter POST ohne alles: Upsert, alles aus
        assertEquals(303, post(a, "/chat/settings", Map.of(), true).statusCode());
        assertEquals(1, flagRows(a));
        assertEquals("false", str("SELECT read_receipts::text FROM chat.settings WHERE user_id = ?", a));
        assertEquals("false", str("SELECT online::text FROM chat.settings WHERE user_id = ?", a));
        // wieder an
        assertEquals(303, post(a, "/chat/settings", Map.of("read_receipts", "on", "typing", "on", "online", "on"), true).statusCode());
        assertEquals("true", str("SELECT typing::text FROM chat.settings WHERE user_id = ?", a));
    }

    @Test
    void settingsPostIgnoresForeignUserId() throws Exception {
        UUID a = user();
        UUID victim = user();
        assertEquals(303, post(a, "/chat/settings", Map.of("user_id", victim.toString(), "userId", victim.toString()), true).statusCode());
        assertEquals(0, flagRows(victim));
        assertEquals(1, flagRows(a));
    }

    @Test
    void settingsPostWithoutOriginIs403AndAnonymousIs401() throws Exception {
        UUID a = user();
        assertEquals(403, post(a, "/chat/settings", Map.of("typing", "on"), false).statusCode());
        assertEquals(0, flagRows(a));
        assertEquals(401, post(null, "/chat/settings", Map.of("typing", "on"), true).statusCode());
    }

    // ================= peer_flags und RLS =================

    @Test
    void peerFlagsEmptyWithoutConversationAndRlsHidesForeignSettings() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c3 = user();
        flags(b, false, false, false);
        try (Connection c = module("chat")) {
            asUser(c, a);
            try (PreparedStatement p = c.prepareStatement("SELECT * FROM chat.peer_flags(?)")) {
                p.setObject(1, b);
                // Vertrag geändert (Review): peer_flags braucht keine Unterhaltung mehr, jeder Aufrufer prüft vorher
                // die Verbindung. Geliefert werden nur die drei Flags.
                try (ResultSet rs = p.executeQuery()) {
                    assertTrue(rs.next(), "Flags auch ohne Unterhaltung");
                    assertEquals(3, rs.getMetaData().getColumnCount());
                    assertFalse(rs.getBoolean("read_receipts"));
                    assertFalse(rs.getBoolean("typing"));
                    assertFalse(rs.getBoolean("online"));
                }
            }
            try (PreparedStatement p = c.prepareStatement("SELECT count(*) FROM chat.settings WHERE user_id = ?")) {
                p.setObject(1, b);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    assertEquals(0, rs.getLong(1), "fremde settings sind direkt nicht lesbar");
                }
            }
        }
        insertMessage(a, b, "hallo");
        try (Connection c = module("chat")) {
            asUser(c, a);
            try (PreparedStatement p = c.prepareStatement("SELECT read_receipts, typing, online FROM chat.peer_flags(?)")) {
                p.setObject(1, b);
                try (ResultSet rs = p.executeQuery()) {
                    assertTrue(rs.next());
                    assertFalse(rs.getBoolean(1));
                    assertFalse(rs.getBoolean(2));
                    assertFalse(rs.getBoolean(3));
                    assertFalse(rs.next());
                }
            }
            asUser(c, c3);
            try (PreparedStatement p = c.prepareStatement("SELECT count(*) FROM chat.peer_flags(?)")) {
                p.setObject(1, b);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    // geänderter Vertrag: auch ein Dritter bekommt die Flags; die Aufrufer in chat prüfen die Verbindung
                    assertEquals(1, rs.getLong(1), "Dritter: genau eine Zeile Flags, sonst nichts");
                }
            }
        }
    }

    @Test
    void peerFlagsDefaultToTrueWithoutRow() throws Exception {
        UUID a = user();
        UUID b = user();
        insertMessage(a, b, "x");
        try (Connection c = module("chat")) {
            asUser(c, a);
            try (PreparedStatement p = c.prepareStatement("SELECT read_receipts, typing, online FROM chat.peer_flags(?)")) {
                p.setObject(1, b);
                try (ResultSet rs = p.executeQuery()) {
                    assertTrue(rs.next());
                    assertTrue(rs.getBoolean(1));
                    assertTrue(rs.getBoolean(2));
                    assertTrue(rs.getBoolean(3));
                }
            }
        }
    }

    // ================= chat.read =================

    @Test
    void readSetsMarkAndNotifiesPeerWhenBothOn() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        UUID m = insertMessage(a, b, "hi");
        Ws wa = connectWs(a);
        Ws wb = connectWs(b);
        read(wb, a, m);
        JsonNode f = wa.next();
        assertEquals("chat.read", f.path("type").asText(), f.toString());
        assertEquals(b.toString(), f.path("data").path("by").asText());
        assertEquals(m.toString(), f.path("data").path("upto").asText());
        assertEquals(m.toString(), readMark(b, a));
        assertNull(readMark(a, b));
        assertNoFrame(wb); // keine Antwort an den Leser
    }

    @Test
    void readWithReaderReceiptsOffSetsMarkButSendsNothing() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        flags(b, false, true, true);
        UUID m = insertMessage(a, b, "hi");
        Ws wa = connectWs(a);
        Ws wb = connectWs(b);
        read(wb, a, m);
        assertNoFrame(wa);
        assertEquals(m.toString(), readMark(b, a));
    }

    @Test
    void readWithPeerReceiptsOffSetsMarkButSendsNothing() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        flags(a, false, true, true);
        UUID m = insertMessage(a, b, "hi");
        Ws wa = connectWs(a);
        Ws wb = connectWs(b);
        read(wb, a, m);
        assertNoFrame(wa);
        assertEquals(m.toString(), readMark(b, a));
    }

    @Test
    void readGoingBackwardsOrRepeatedSendsNoFrameAndKeepsMark() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        UUID m1 = insertMessage(a, b, "1");
        UUID m2 = insertMessage(a, b, "2");
        Ws wa = connectWs(a);
        Ws wb = connectWs(b);
        read(wb, a, m2);
        assertEquals(m2.toString(), wa.next().path("data").path("upto").asText());
        read(wb, a, m1);
        assertNoFrame(wa);
        assertEquals(m2.toString(), readMark(b, a));
        read(wb, a, m2);
        assertNoFrame(wa);
        assertEquals(m2.toString(), readMark(b, a));
    }

    @Test
    void readWithForeignMessageHasNoEffect() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        connect(a, b);
        insertMessage(a, b, "ok");
        UUID foreign = insertMessage(a, c, "andere Unterhaltung");
        Ws wa = connectWs(a);
        Ws wb = connectWs(b);
        read(wb, a, foreign);
        assertNoFrame(wa);
        assertNoFrame(wb);
        assertNull(readMark(b, a));
        read(wb, a, UUID.randomUUID());
        assertNoFrame(wa);
        assertNull(readMark(b, a));
    }

    @Test
    void readWhenNotConnectedOrBlockedIsErrorFrame() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID m = insertMessage(a, b, "hi");
        Ws wa = connectWs(a);
        Ws wb = connectWs(b);
        read(wb, a, m);
        assertError(wb.next(), "chat.not_connected");
        connect(a, b);
        block(a, b);
        read(wb, a, m);
        assertError(wb.next(), "chat.not_connected");
        assertNoFrame(wa);
        assertNull(readMark(b, a));
    }

    @Test
    void readWithGarbageOtherOrSelfIsNotConnectedAndBadUptoIsInvalid() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        UUID m = insertMessage(a, b, "hi");
        Ws wb = connectWs(b);
        read(wb, "kaputt", m);
        assertError(wb.next(), "chat.not_connected");
        read(wb, b, m);
        assertError(wb.next(), "chat.not_connected");
        read(wb, a, "keine-uuid");
        assertError(wb.next(), "chat.invalid");
        assertNull(readMark(b, a));
    }

    // ================= chat.typing =================

    @Test
    void typingIsForwardedThenThrottledPer2Seconds() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        Ws wa = connectWs(a);
        Ws wb = connectWs(b);
        long t0 = System.nanoTime();
        typing(wa, b);
        JsonNode f = wb.next();
        assertEquals("chat.typing", f.path("type").asText(), f.toString());
        assertEquals(a.toString(), f.path("data").path("from").asText());
        typing(wa, b);
        assertNoFrame(wb);
        assertNoFrame(wa); // kein Error beim Verwerfen
        long wait = 2_150L - (System.nanoTime() - t0) / 1_000_000L;
        if (wait > 0) {
            Thread.sleep(wait);
        }
        typing(wa, b);
        f = wb.next();
        assertEquals("chat.typing", f.path("type").asText(), f.toString());
        assertEquals(a.toString(), f.path("data").path("from").asText());
    }

    @Test
    void typingOffForSenderSendsNothing() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        flags(a, true, false, true);
        Ws wa = connectWs(a);
        Ws wb = connectWs(b);
        typing(wa, b);
        assertNoFrame(wb);
        assertNoFrame(wa);
    }

    @Test
    void typingWhenNotConnectedOrBlockedOrInvalidSendsNothing() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID c = user();
        connect(a, b);
        Ws wa = connectWs(a);
        Ws wb = connectWs(b);
        Ws wc = connectWs(c);
        typing(wa, c);
        typing(wa, "kaputt");
        typing(wa, a);
        assertNoFrame(wc);
        assertNoFrame(wa);
        block(b, a);
        Thread.sleep(2_100); // Drossel abwarten, damit nur der Block zählt
        typing(wa, b);
        assertNoFrame(wb);
        assertNoFrame(wa);
    }

    // ================= chat.ping und chat.presence =================

    @Test
    void presenceListsOnlyConnectedPingedUsersInInputOrderWithoutDuplicates() throws Exception {
        UUID a = user();
        UUID b = user();
        UUID d = user();
        UUID stranger = user();
        UUID quiet = user();
        connect(a, b);
        connect(a, d);
        connect(a, quiet);
        Ws wa = connectWs(a);
        Ws wb = connectWs(b);
        Ws wd = connectWs(d);
        Ws ws = connectWs(stranger);
        ping(wb);
        ping(wd);
        ping(ws);
        assertNoFrame(wb); // ping hat keine Antwort
        assertEquals(List.of(d.toString(), b.toString()),
                online(presence(wa, List.of(d, b, d, stranger, quiet, UUID.randomUUID(), b))));
    }

    @Test
    void presenceEmptyWithoutPing() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        Ws wa = connectWs(a);
        connectWs(b);
        assertEquals(List.of(), online(presence(wa, List.of(b))));
    }

    @Test
    void presenceRespectsBothOnlineFlagsEyeForEye() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        Ws wa = connectWs(a);
        Ws wb = connectWs(b);
        ping(wa);
        ping(wb);
        assertEquals(List.of(b.toString()), online(presence(wa, List.of(b))));
        assertEquals(List.of(a.toString()), online(presence(wb, List.of(a))));
        flags(b, true, true, false);
        assertEquals(List.of(), online(presence(wa, List.of(b))), "b ist unsichtbar");
        assertEquals(List.of(), online(presence(wb, List.of(a))), "wer aus hat, bekommt immer []");
        flags(b, true, true, true);
        flags(a, true, true, false);
        assertEquals(List.of(), online(presence(wa, List.of(b))));
        assertEquals(List.of(), online(presence(wb, List.of(a))));
    }

    @Test
    void presenceDropsBlockedUsersAndForgottenPings() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        Ws wa = connectWs(a);
        Ws wb = connectWs(b);
        ping(wb);
        assertEquals(List.of(b.toString()), online(presence(wa, List.of(b))));
        chat.presence().forget(b); // Ablauf der 70 s simuliert
        chat.presence().resetPresence(a); // Rate-Limit 1 pro 3 s (Review) zurücksetzen, sonst wäre [] trivial
        assertEquals(List.of(), online(presence(wa, List.of(b))));
        ping(wb);
        chat.presence().resetPresence(a);
        assertEquals(List.of(b.toString()), online(presence(wa, List.of(b))));
        block(a, b);
        chat.presence().resetPresence(a);
        assertEquals(List.of(), online(presence(wa, List.of(b))));
        assertEquals(List.of(), online(presence(wb, List.of(a))));
    }

    @Test
    void presenceValidatesInput() throws Exception {
        UUID a = user();
        Ws wa = connectWs(a);
        List<String> hundred = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            hundred.add(UUID.randomUUID().toString());
        }
        assertEquals(List.of(), online(presence(wa, hundred)));
        List<String> tooMany = new ArrayList<>(hundred);
        tooMany.add(UUID.randomUUID().toString());
        assertError(presence(wa, tooMany), "chat.invalid");
        assertError(presence(wa, List.of("keine-uuid")), "chat.invalid");
        assertError(presence(wa, List.of(UUID.randomUUID(), "x")), "chat.invalid");
        wsSend(wa, "chat.presence", "{\"ids\":\"abc\"}");
        assertError(wa.next(), "chat.invalid");
        wsSend(wa, "chat.presence", "{\"ids\":{\"a\":1}}");
        assertError(wa.next(), "chat.invalid");
    }

    // ================= Seite: data-read-upto =================

    private static final Pattern READ_UPTO = Pattern.compile("<ul id=\"chat-messages\"[^>]*data-read-upto=\"([0-9a-f-]{36})\"");

    @Test
    void pageShowsPeerReadMarkOnlyWhenBothReceiptsOn() throws Exception {
        UUID a = user();
        UUID b = user();
        connect(a, b);
        UUID m = insertMessage(a, b, "hi");
        setMark(b, a, m);
        String body = get(a, "/chat/" + b).body();
        Matcher mt = READ_UPTO.matcher(body);
        assertTrue(mt.find(), body);
        assertEquals(m.toString(), mt.group(1));

        flags(b, false, true, true);
        assertFalse(get(a, "/chat/" + b).body().contains("data-read-upto"), "Gegenseite aus");
        flags(b, true, true, true);
        flags(a, false, true, true);
        assertFalse(get(a, "/chat/" + b).body().contains("data-read-upto"), "eigene aus");
        flags(a, true, true, true);
        assertTrue(READ_UPTO.matcher(get(a, "/chat/" + b).body()).find());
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

    @Test
    void gdprExportContainsSettingsFlags() throws Exception {
        UUID a = user();
        flags(a, true, false, true);
        JsonNode ex = exportOf(a);
        assertNotNull(ex);
        JsonNode s = ex.path("settings");
        if (s.isArray()) {
            assertEquals(1, s.size(), ex.toString());
            s = s.get(0);
        }
        assertTrue(s.isObject(), ex.toString());
        assertTrue(s.path("read_receipts").asBoolean(false), ex.toString());
        assertTrue(s.has("typing") && !s.path("typing").asBoolean(true), ex.toString());
        assertTrue(s.path("online").asBoolean(false), ex.toString());
    }
}
