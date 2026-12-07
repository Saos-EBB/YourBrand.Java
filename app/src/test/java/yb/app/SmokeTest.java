package yb.app;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.ConfigLoader;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.Module;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rauchtest des ganzen Kerns: echter Kernel mit allen echten Modulen (Konfig aus tenants/dev/tenant.json),
 * echte Transkodierung, ein Postgres-Container, HTTP-Clients mit Cookies und WebSockets. Kein Browser.
 */
class SmokeTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEV_ORIGIN = "http://localhost:7070";
    private static final String PW = "correct-horse-battery-staple-42";

    @TempDir
    Path storage;

    Kernel kernel;
    ListAppender<ILoggingEvent> mails;

    /** Ein Browser: eigener Cookie-Topf, schreibende Requests mit Origin. */
    final class Browser {
        final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        final Map<String, String> cookies = new LinkedHashMap<>();

        String cookieHeader() {
            StringBuilder b = new StringBuilder();
            cookies.forEach((k, v) -> b.append(b.length() > 0 ? "; " : "").append(k).append('=').append(v));
            return b.toString();
        }

        HttpResponse<byte[]> send(HttpRequest.Builder b) throws Exception {
            if (!cookies.isEmpty()) {
                b.header("Cookie", cookieHeader());
            }
            HttpResponse<byte[]> r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            for (String sc : r.headers().allValues("Set-Cookie")) {
                String[] kv = sc.split(";")[0].split("=", 2);
                if (sc.contains("Max-Age=0")) {
                    cookies.remove(kv[0]);
                } else {
                    cookies.put(kv[0], kv[1]);
                }
            }
            return r;
        }

        URI uri(String path) {
            return URI.create("http://127.0.0.1:" + kernel.port() + path);
        }

        HttpResponse<byte[]> get(String path) throws Exception {
            return send(HttpRequest.newBuilder(uri(path)).header("Accept", "application/json"));
        }

        HttpResponse<byte[]> post(String path, Map<String, String> form) throws Exception {
            StringBuilder b = new StringBuilder();
            form.forEach((k, v) -> b.append(b.length() > 0 ? "&" : "")
                    .append(URLEncoder.encode(k, StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
            return send(HttpRequest.newBuilder(uri(path)).header("Origin", DEV_ORIGIN)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "application/json").header("X-Requested-With", "fetch")
                    .POST(HttpRequest.BodyPublishers.ofString(b.toString())));
        }

        HttpResponse<byte[]> upload(String path, byte[] body) throws Exception {
            return send(HttpRequest.newBuilder(uri(path)).header("Origin", DEV_ORIGIN)
                    .header("Content-Type", "application/octet-stream").header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)));
        }

        void expect(int status, HttpResponse<byte[]> r) {
            assertEquals(status, r.statusCode(), new String(r.body(), StandardCharsets.UTF_8));
        }

        /** WebSocket mit dem Cookie-Topf dieses Browsers. */
        Frames ws() {
            Frames f = new Frames();
            f.socket = http.newWebSocketBuilder().header("Origin", DEV_ORIGIN).header("Cookie", cookieHeader())
                    .buildAsync(URI.create("ws://127.0.0.1:" + kernel.port() + "/ws"), f).join();
            return f;
        }
    }

    static final class Frames implements WebSocket.Listener {
        final BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        private final StringBuilder partial = new StringBuilder();
        WebSocket socket;

        @Override
        public void onOpen(WebSocket ws) {
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                frames.add(partial.toString());
                partial.setLength(0);
            }
            ws.request(1);
            return null;
        }

        /** Kein Frame vom Typ {@code type} innerhalb von {@code millis}. */
        void expectNone(String type, long millis) throws Exception {
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
            while (System.nanoTime() < end) {
                String f = frames.poll(100, TimeUnit.MILLISECONDS);
                if (f != null) {
                    assertFalse(type.equals(JSON.readTree(f).path("type").asText()), "unerwarteter Frame: " + f);
                }
            }
        }

        /** Wartet auf einen Frame vom Typ {@code type}, andere (z. B. Präsenz) werden übersprungen. */
        JsonNode await(String type) throws Exception {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (System.nanoTime() < end) {
                String f = frames.poll(500, TimeUnit.MILLISECONDS);
                if (f != null) {
                    JsonNode n = JSON.readTree(f);
                    if (type.equals(n.path("type").asText())) {
                        return n.path("data");
                    }
                }
            }
            throw new AssertionError("kein WS-Frame " + type);
        }
    }

    @Test
    void wholeCore() throws Exception {
        long t0 = System.nanoTime();
        resetDb();
        mails = new ListAppender<>();
        mails.start();
        Logger mailLog = (Logger) LoggerFactory.getLogger("yb.mail.dev");
        ch.qos.logback.classic.Level oldLevel = mailLog.getLevel();
        mailLog.setLevel(ch.qos.logback.classic.Level.INFO);
        mailLog.addAppender(mails);
        try {
            startKernel();
            flow();
        } finally {
            mailLog.detachAppender(mails);
            mailLog.setLevel(oldLevel);
            if (kernel != null) {
                kernel.stop();
            }
        }
        System.out.println("SMOKE runtime: " + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) + " ms");
    }

    private void startKernel() throws Exception {
        TenantConfig dev = ConfigLoader.load(Path.of("../tenants/dev/tenant.json"));
        Map<String, JsonNode> cfg = new LinkedHashMap<>(dev.config());
        ObjectNode auth = ((ObjectNode) cfg.get("auth")).deepCopy();
        auth.put("leakCheck", false);   // kein Netz im Test
        cfg.put("auth", auth);
        TenantConfig.Http h = dev.http();
        TenantConfig t = new TenantConfig(dev.slug(), dev.name(),
                new TenantConfig.Http(0, h.maxRequestBytes(), h.limits(), h.allowedOrigins(), h.trustedProxies(), false),
                dbConfig(), dev.jobs(), dev.ws(), dev.texts(), dev.modules(), cfg, dev.mail(),
                new TenantConfig.Storage("local", storage.toString()), dev.theme());
        List<Module> mods = new ArrayList<>();
        ServiceLoader.load(Module.class).forEach(mods::add);
        Set<String> found = new HashSet<>();
        mods.forEach(m -> found.add(m.name()));
        assertTrue(found.containsAll(dev.modules()), found.toString());
        kernel = TestKernel.startFastJobs(t, secrets(), crypto(), Path.of("../tenants/dev").toAbsolutePath().normalize(), mods);
    }

    private void flow() throws Exception {
        // 1. Registrieren, Verifizieren, Login
        Browser a = new Browser();
        Browser b = new Browser();
        UUID ida = signUp(a, "alice_e2e", "alice-e2e@example.com");
        UUID idb = signUp(b, "bob_e2e", "bob-e2e@example.com");

        // 2. Profile
        profile(a, "Alice", "1995-04-12", 48.2082, 16.3738);
        profile(b, "Bob", "1993-09-30", 48.2100, 16.3700);

        // 3. A und B liken sich über discover, Match per WS. discover sendet discover.match;
        // connections.match schicken nur die Routen von connections (hier nicht benutzt).
        Frames wsA = a.ws();
        Frames wsB = b.ws();
        JsonNode r = JSON.readTree(a.post("/discover/like/" + idb, Map.of()).body());
        assertEquals("pending", r.path("result").asText());
        r = JSON.readTree(b.post("/discover/like/" + ida, Map.of()).body());
        assertEquals("accepted", r.path("result").asText());
        assertEquals(idb.toString(), wsA.await("discover.match").path("with").asText());
        assertEquals(ida.toString(), wsB.await("discover.match").path("with").asText());

        // 4. Chat: WS beim Empfänger, Klartext nicht in der DB
        String text = "Hallo Bob, geheimer-klartext-4711";
        HttpResponse<byte[]> sent = a.post("/chat/" + idb + "/send", Map.of("text", text));
        a.expect(200, sent);
        String msgId = JSON.readTree(sent.body()).path("id").asText();
        JsonNode frame = wsB.await("chat.message.new");
        assertEquals(text, frame.path("text").asText());
        assertEquals(msgId, frame.path("id").asText());
        try (Connection c = superuser(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT body_enc FROM chat.messages WHERE id = '" + msgId + "'")) {
            assertTrue(rs.next());
            assertNotNull(rs.getBytes(1));
        }
        assertNoPlaintext(text);

        // B antwortet (Text der Gegenseite, darf nie im Export von A stehen)
        String reply = "Antwort von Bob, bob-geheim-9";
        b.expect(200, b.post("/chat/" + ida + "/send", Map.of("text", reply)));
        // Auch A bekommt seine eigene frühere Nachricht als Frame: bis zur Antwort überspringen.
        JsonNode got = wsA.await("chat.message.new");
        if (text.equals(got.path("text").asText())) {
            got = wsA.await("chat.message.new");
        }
        assertEquals(reply, got.path("text").asText());
        assertEquals(reply, wsB.await("chat.message.new").path("text").asText());   // Echo an B: Warteschlange leeren
        assertNoPlaintext(reply);

        // 5. B blockiert A
        String pair = "((a_id = '" + ida + "' AND b_id = '" + idb + "') OR (a_id = '" + idb + "' AND b_id = '" + ida + "'))";
        assertEquals(1, count("SELECT count(*) FROM connections.connections WHERE " + pair));
        long messagesBefore = count("SELECT count(*) FROM chat.messages WHERE sender_id = '" + ida + "'");
        assertEquals(303, b.post("/security/block/" + ida, Map.of()).statusCode());
        HttpResponse<byte[]> denied = a.post("/chat/" + idb + "/send", Map.of("text", "noch da?"));
        a.expect(403, denied);
        assertEquals("chat.not_connected", JSON.readTree(denied.body()).path("code").asText());
        assertEquals(messagesBefore, count("SELECT count(*) FROM chat.messages WHERE sender_id = '" + ida + "'"));
        wsB.expectNone("chat.message.new", 1000);
        await("Verbindung weg", () -> count("SELECT count(*) FROM connections.connections WHERE " + pair) == 0);

        // 6. Export, Löschen
        HttpResponse<byte[]> export = a.get("/account/export");
        a.expect(200, export);
        Set<String> names = new HashSet<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(export.body()))) {
            for (ZipEntry e = z.getNextEntry(); e != null; e = z.getNextEntry()) {
                names.add(e.getName());
            }
        }
        for (String n : List.of("manifest.json", "auth.json", "profile.json", "media.json", "connections.json",
                "chat.json", "security.json", "discover.json")) {
            assertTrue(names.contains(n), n + " fehlt im Export: " + names);
        }
        JsonNode chatJson = JSON.readTree(zipEntry(export.body(), "chat.json"));
        String chatText = chatJson.toString();
        assertTrue(chatText.contains(text), chatText);
        assertFalse(chatText.contains("bob-geheim-9"), chatText);
        assertTrue(JSON.readTree(zipEntry(export.body(), "auth.json")).toString().contains("alice_e2e"));
        a.expect(200, a.post("/account/delete", Map.of("password", PW, "delete_content", "on")));
        await("Grabstein", () -> count("SELECT count(*) FROM auth.users WHERE id = '" + ida
                + "' AND handle LIKE 'deleted\\_%' AND deleted_at IS NOT NULL") == 1);
        await("Nachrichten gelöscht", () -> count("SELECT count(*) FROM chat.messages WHERE sender_id = '" + ida
                + "' AND deleted_at IS NOT NULL AND body_enc IS NULL") == 1);
    }

    private static String zipEntry(byte[] zip, String name) throws Exception {
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e = z.getNextEntry(); e != null; e = z.getNextEntry()) {
                if (e.getName().equals(name)) {
                    return new String(z.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError(name + " fehlt im Export");
    }

    /** Der Text steht in keiner Spalte der Tabellen von chat (als Text oder als UTF-8-Hex, auch in bytea). */
    private void assertNoPlaintext(String text) throws Exception {
        StringBuilder hex = new StringBuilder();
        for (byte x : text.getBytes(StandardCharsets.UTF_8)) {
            hex.append("%02x".formatted(x));
        }
        try (Connection c = superuser(); Statement s = c.createStatement();
             ResultSet cols = s.executeQuery("SELECT table_name, column_name FROM information_schema.columns "
                     + "WHERE table_schema = 'chat'")) {
            List<String[]> all = new ArrayList<>();
            while (cols.next()) {
                all.add(new String[]{cols.getString(1), cols.getString(2)});
            }
            assertFalse(all.isEmpty());
            for (String[] col : all) {
                String ref = "chat.\"" + col[0] + "\".\"" + col[1] + "\"::text";
                try (ResultSet rs = s.executeQuery("SELECT count(*) FROM chat.\"" + col[0] + "\" WHERE strpos(" + ref
                        + ", '" + text.replace("'", "''") + "') > 0 OR strpos(lower(" + ref + "), '" + hex + "') > 0")) {
                    rs.next();
                    assertEquals(0, rs.getLong(1), "Klartext in " + col[0] + "." + col[1]);
                }
            }
        }
    }

    private UUID signUp(Browser br, String handle, String email) throws Exception {
        br.expect(200, br.post("/register", Map.of("handle", handle, "email", email, "password", PW, "consent", "on")));
        String[] token = new String[1];
        await("Verify-Mail", () -> (token[0] = verifyToken(email)) != null);
        br.expect(200, br.post("/verify", Map.of("token", token[0])));
        HttpResponse<byte[]> login = br.post("/login", Map.of("login", handle, "password", PW));
        assertEquals(303, login.statusCode(), new String(login.body(), StandardCharsets.UTF_8));
        assertTrue(br.cookies.containsKey("yb_session"));
        try (Connection c = superuser(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT id FROM auth.users WHERE handle = '" + handle + "'")) {
            assertTrue(rs.next());
            return UUID.fromString(rs.getString(1));
        }
    }

    private String verifyToken(String email) {
        Pattern p = Pattern.compile("/verify\\?token=([A-Za-z0-9_-]+)");
        for (ILoggingEvent e : new ArrayList<>(mails.list)) {
            String m = e.getFormattedMessage();
            if (m.contains(email)) {
                Matcher mm = p.matcher(m);
                if (mm.find()) {
                    return mm.group(1);
                }
            }
        }
        return null;
    }

    private void profile(Browser br, String name, String birth, double lat, double lon) throws Exception {
        Map<String, String> texts = new LinkedHashMap<>();
        texts.put("display_name", name);
        texts.put("city", "Wien");
        texts.put("bio", "Rauchtest");
        br.expect(303, br.post("/profile/edit", texts));
        br.expect(303, br.post("/profile/birth", Map.of("birth_date", birth)));
        br.expect(303, br.post("/profile/location", Map.of("lat", String.valueOf(lat), "lon", String.valueOf(lon))));
        texts.put("published", "on");
        br.expect(303, br.post("/profile/edit", texts));

        HttpResponse<byte[]> up = br.upload("/media/upload?kind=photo&purpose=profile", png());
        br.expect(201, up);
        String file = JSON.readTree(up.body()).path("id").asText();
        await("Foto freigegeben", () -> count("SELECT count(*) FROM media.files WHERE id = '" + file
                + "' AND status = 'approved'") == 1);
        br.expect(303, br.post("/profile/media", Map.of("kind", "photo", "file_id", file)));
    }

    private static byte[] png() throws Exception {
        BufferedImage img = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < 64; x++) {
            for (int y = 0; y < 64; y++) {
                img.setRGB(x, y, (x * 4) << 16 | (y * 4) << 8 | 0x80);
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private long count(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private interface Check {
        boolean ok() throws Exception;
    }

    private static void await(String what, Check check) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < end) {
            try {
                if (check.ok()) {
                    return;
                }
            } catch (java.sql.SQLException e) {
                // noch nicht bereit
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timeout: " + what);
    }
}
