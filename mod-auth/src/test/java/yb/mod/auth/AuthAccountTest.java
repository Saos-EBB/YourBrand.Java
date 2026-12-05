package yb.mod.auth;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.http.HandlerType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.http.Access;
import yb.kernel.http.RouteClass;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Passwort-Reset, Konto-Seite, Export, Löschen, Admin-Rolle (Vertrag PR C). */
class AuthAccountTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PW = "correct horse battery";
    private static final String NEW_PW = "another staple horse";

    Kernel kernel;
    HttpClient http;
    ListAppender<ILoggingEvent> mails;
    final AtomicInteger ipCounter = new AtomicInteger(1);
    final AtomicInteger userCounter = new AtomicInteger(1);

    /** Modul mit einer Route nur für die Rolle admin: prüft, dass die Rolle sofort wirkt. */
    static final class Probe implements Module {
        @Override
        public String name() {
            return "probe";
        }

        @Override
        public void start(ModuleContext ctx) {
            ctx.route(HandlerType.GET, "/probe/admin", RouteClass.LIGHT, Access.role("admin"), c -> c.result("ok"));
        }
    }

    final class Browser {
        final Map<String, String> jar = new LinkedHashMap<>();

        HttpResponse<String> get(String path) throws Exception {
            return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path)).GET(), null, null, false);
        }

        HttpResponse<String> getHtml(String path) throws Exception {
            return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path)).GET(), null, "text/html", false);
        }

        HttpResponse<byte[]> getBytes(String path) throws Exception {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path)).GET();
            b.header("X-Forwarded-For", freshIp());
            addCookies(b);
            return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            return post(path, form, freshIp());
        }

        HttpResponse<String> post(String path, Map<String, String> form, String ip) throws Exception {
            StringBuilder b = new StringBuilder();
            for (var e : form.entrySet()) {
                if (b.length() > 0) {
                    b.append('&');
                }
                b.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                        .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
            return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                    .header("Content-Type", "application/x-www-form-urlencoded").header("Origin", ORIGIN)
                    .POST(HttpRequest.BodyPublishers.ofString(b.toString())), ip, null, true);
        }

        private void addCookies(HttpRequest.Builder b) {
            if (!jar.isEmpty()) {
                StringBuilder c = new StringBuilder();
                jar.forEach((k, v) -> c.append(c.length() > 0 ? "; " : "").append(k).append('=').append(v));
                b.header("Cookie", c.toString());
            }
        }

        private HttpResponse<String> send(HttpRequest.Builder b, String ip, String accept, boolean post) throws Exception {
            b.header("Accept", accept == null ? "application/problem+json" : accept);
            b.header("X-Forwarded-For", ip == null ? freshIp() : ip);
            addCookies(b);
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            for (String sc : r.headers().allValues("set-cookie")) {
                String nv = sc.substring(0, sc.indexOf(';'));
                String name = nv.substring(0, nv.indexOf('='));
                if (sc.contains("Max-Age=0")) {
                    jar.remove(name);
                } else {
                    jar.put(name, nv.substring(nv.indexOf('=') + 1));
                }
            }
            return r;
        }

        HttpResponse<String> login(String login, String pw) throws Exception {
            return post("/login", Map.of("login", login, "password", pw));
        }

        boolean loggedIn() throws Exception {
            return getHtml("/").body().contains("href=\"/logout\"");
        }
    }

    @BeforeEach
    void reset() throws Exception {
        resetDb();
        http = HttpClient.newHttpClient();
        mails = new ListAppender<>();
        mails.start();
        Logger l = (Logger) LoggerFactory.getLogger("yb.mail.dev");
        l.setLevel(ch.qos.logback.classic.Level.INFO);
        l.addAppender(mails);
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
        ((Logger) LoggerFactory.getLogger("yb.mail.dev")).detachAppender(mails);
    }

    private void start() {
        TenantConfig base = tenant("dev", List.of("legal", "auth", "probe"));
        Map<String, JsonNode> cfg = new LinkedHashMap<>();
        cfg.put("auth", JSON.createObjectNode().put("leakCheck", false).put("devTrustNewDevices", true));
        TenantConfig t = new TenantConfig(base.slug(), base.name(),
                new TenantConfig.Http(0, 1024 * 1024, base.http().limits(), List.of(ORIGIN), List.of("127.0.0.1")),
                base.db(), base.jobs(), base.ws(), base.texts(), base.modules(), cfg,
                new TenantConfig.Mail("log", "noreply@localhost"), null);
        kernel = TestKernel.start(t, secrets(), crypto(), null, List.<Module>of(new StubLegal(), new AuthModule(), new Probe()));
    }

    private String freshIp() {
        return "10.3." + (ipCounter.get() / 250) + "." + (ipCounter.getAndIncrement() % 250 + 1);
    }

    private String one(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private void exec(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    /** Verifizierter User (Registrierung per HTTP, Bestätigung per SQL). Liefert den Handle, E-Mail ist handle@example.org. */
    private String user() throws Exception {
        String handle = "user_" + userCounter.getAndIncrement();
        HttpResponse<String> r = new Browser().post("/register", Map.of("handle", handle, "email", handle + "@example.org",
                "password", PW, "consent", "on"));
        assertEquals(200, r.statusCode(), r.body());
        exec("UPDATE auth.users SET verified_at = now() WHERE handle = '" + handle + "'");
        return handle;
    }

    private Browser loggedIn(String handle) throws Exception {
        Browser b = new Browser();
        HttpResponse<String> r = b.login(handle, PW);
        assertEquals(303, r.statusCode(), r.body());
        assertTrue(b.loggedIn());
        return b;
    }

    @Test
    void startSessionRefusesUserWithPendingDelete() throws Exception {
        start();
        String h = user();
        loggedIn(h);
        exec("UPDATE auth.users SET delete_requested_at = now() WHERE handle = '" + h + "'");
        java.sql.SQLException e = assertThrows(java.sql.SQLException.class, () -> exec(
                "SELECT auth.start_session(u.id, d.id, '\\x01'::bytea, interval '1 day') "
                        + "FROM auth.users u JOIN auth.devices d ON d.user_id = u.id WHERE u.handle = '" + h + "'"));
        assertEquals("YB003", e.getSQLState());
    }

    private String owner() throws Exception {
        String h = user();
        exec("UPDATE auth.users SET role = 'owner' WHERE handle = '" + h + "'");
        return h;
    }

    private String idOf(String handle) throws Exception {
        return one("SELECT id FROM auth.users WHERE handle = '" + handle + "'");
    }

    private long countMails(String to, String part) {
        return new ArrayList<>(mails.list).stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains(" an " + to + ",") && m.contains(part)).count();
    }

    private String resetToken(String to, int expected) throws Exception {
        long end = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < end) {
            List<String> out = new ArrayList<>();
            for (ILoggingEvent e : new ArrayList<>(mails.list)) {
                String m = e.getFormattedMessage();
                if (m.contains(" an " + to + ",") && m.contains("/reset/confirm?token=")) {
                    out.add(m);
                }
            }
            if (out.size() >= expected) {
                Matcher m = Pattern.compile("/reset/confirm\\?token=([A-Za-z0-9_-]+)").matcher(out.get(expected - 1));
                assertTrue(m.find());
                return m.group(1);
            }
            Thread.sleep(100);
        }
        throw new AssertionError("keine Reset-Mail an " + to);
    }

    /** Wartet, bis kein Job auth.reset_request mehr in der Tabelle steht (ein Fehler ließe ihn stehen: dann Timeout). */
    private void awaitResetJobsDone() throws Exception {
        long end = System.currentTimeMillis() + 20_000;
        while (!"0".equals(one("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'auth.reset_request'"))
                && System.currentTimeMillis() < end) {
            Thread.sleep(50);
        }
        assertEquals("0", one("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'auth.reset_request'"));
    }

    private static String code(HttpResponse<String> r) throws Exception {
        return JSON.readTree(r.body()).path("code").asText();
    }

    // ---- Reset ----

    @Test
    void resetFlowReplacesPasswordAndKillsAllSessions() throws Exception {
        start();
        String h = user();
        Browser a = loggedIn(h);
        Browser b = loggedIn(h);

        Browser anon = new Browser();
        HttpResponse<String> form = anon.get("/reset");
        assertEquals(200, form.statusCode());
        assertTrue(form.body().contains("action=\"/reset\"") && form.body().contains("name=\"email\""), form.body());
        HttpResponse<String> sent = anon.post("/reset", Map.of("email", " " + h.toUpperCase() + "@Example.org "));
        assertEquals(200, sent.statusCode(), sent.body());
        assertTrue(sent.body().contains("id=\"auth-reset-sent\""), sent.body());
        String token = resetToken(h + "@example.org", 1);

        // GET ändert nichts, ist no-store.
        HttpResponse<String> page = anon.get("/reset/confirm?token=" + token);
        assertEquals(200, page.statusCode());
        assertEquals("no-store", page.headers().firstValue("Cache-Control").orElse(""));
        assertTrue(page.body().contains("action=\"/reset/confirm\"") && page.body().contains("name=\"password\"")
                && page.body().contains("value=\"" + token + "\""), page.body());
        assertEquals("0", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'reset' AND used_at IS NOT NULL"));
        assertTrue(a.loggedIn());

        // Zu kurzes Passwort verbraucht das Token nicht.
        assertEquals("auth.password_invalid", code(anon.post("/reset/confirm", Map.of("token", token, "password", "short"))));
        assertEquals("0", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'reset' AND used_at IS NOT NULL"));

        HttpResponse<String> done = anon.post("/reset/confirm", Map.of("token", token, "password", NEW_PW));
        assertEquals(200, done.statusCode(), done.body());
        assertTrue(done.body().contains("id=\"auth-reset-done\""), done.body());
        assertEquals("0", one("SELECT count(*) FROM auth.sessions"));
        assertFalse(a.loggedIn());
        assertFalse(b.loggedIn());

        // Token einmalig.
        HttpResponse<String> again = anon.post("/reset/confirm", Map.of("token", token, "password", "yet another one!"));
        assertEquals(400, again.statusCode());
        assertEquals("auth.token_invalid", code(again));
        // Altes Passwort tot, neues gilt.
        assertEquals(401, new Browser().login(h, PW).statusCode());
        assertEquals(303, new Browser().login(h, NEW_PW).statusCode());
    }

    @Test
    void resetMarksUnverifiedAddressVerifiedAndConsumesOtherResetTokens() throws Exception {
        start();
        String h = user();
        exec("UPDATE auth.users SET verified_at = NULL WHERE handle = '" + h + "'");
        Browser anon = new Browser();
        anon.post("/reset", Map.of("email", h + "@example.org"));
        String token = resetToken(h + "@example.org", 1);
        // Ein zweites offenes Token (z. B. aus einer früheren Anfrage).
        String other = Tokens.generate();
        exec("INSERT INTO auth.tokens (token_hash, user_id, purpose, expires_at) VALUES (decode('"
                + java.util.HexFormat.of().formatHex(Tokens.hash(other)) + "', 'hex'), '" + idOf(h)
                + "', 'reset', now() + interval '10 minutes')");
        assertEquals(200, anon.post("/reset/confirm", Map.of("token", token, "password", NEW_PW)).statusCode());
        assertNotNull(one("SELECT verified_at FROM auth.users WHERE handle = '" + h + "'"));
        assertEquals(400, anon.post("/reset/confirm", Map.of("token", other, "password", NEW_PW)).statusCode());
    }

    @Test
    void resetForUnknownAddressLooksTheSameAndSendsNothing() throws Exception {
        start();
        String h = user();
        Browser anon = new Browser();
        HttpResponse<String> known = anon.post("/reset", Map.of("email", h + "@example.org"));
        HttpResponse<String> unknown = anon.post("/reset", Map.of("email", "nobody@example.org"));
        HttpResponse<String> garbage = anon.post("/reset", Map.of("email", "not an address"));
        for (HttpResponse<String> r : List.of(known, unknown, garbage)) {
            assertEquals(200, r.statusCode(), r.body());
            assertTrue(r.body().contains("id=\"auth-reset-sent\""));
        }
        assertEquals(known.body(), unknown.body());
        assertEquals(known.body(), garbage.body());
        resetToken(h + "@example.org", 1);
        awaitResetJobsDone();
        assertEquals(0, countMails("nobody@example.org", ""));
        assertEquals("1", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'reset'"));
        // Die Adresse steht nicht im Klartext in der Job-Tabelle.
        assertNull(one("SELECT 1 FROM kernel.scheduled_tasks WHERE convert_from(task_data, 'UTF8') LIKE '%" + h + "@example.org%'"));
    }

    @Test
    void atMostOneResetMailPerAddressAndHour() throws Exception {
        start();
        String h = user();
        Browser anon = new Browser();
        anon.post("/reset", Map.of("email", h + "@example.org"));
        resetToken(h + "@example.org", 1);
        anon.post("/reset", Map.of("email", h + "@example.org"));
        awaitResetJobsDone();
        assertEquals(1, countMails(h + "@example.org", "/reset/confirm"));
    }

    @Test
    void resetRequestsAreRateLimitedPerIp() throws Exception {
        start();
        Browser anon = new Browser();
        String ip = "10.9.9.9";
        for (int i = 0; i < 5; i++) {
            assertEquals(200, anon.post("/reset", Map.of("email", "x" + i + "@example.org"), ip).statusCode());
        }
        HttpResponse<String> r = anon.post("/reset", Map.of("email", "x6@example.org"), ip);
        assertEquals(429, r.statusCode());
        assertEquals("auth.rate_limited", code(r));
    }

    @Test
    void resetConfirmRejectsGarbageAndUnknownTokens() throws Exception {
        start();
        Browser anon = new Browser();
        assertEquals("auth.token_invalid", code(anon.post("/reset/confirm", Map.of("token", "nope", "password", NEW_PW))));
        assertEquals("auth.token_invalid", code(anon.post("/reset/confirm", Map.of("token", Tokens.generate(), "password", NEW_PW))));
    }

    // ---- Konto-Seite ----

    @Test
    void accountPageListsOwnDevicesOnlyAndIsNoStore() throws Exception {
        start();
        String h = user();
        String other = user();
        Browser a = loggedIn(h);
        loggedIn(other);
        assertEquals(401, new Browser().get("/account").statusCode());

        HttpResponse<String> r = a.getHtml("/account");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(""));
        String myDevice = one("SELECT id FROM auth.devices WHERE user_id = '" + idOf(h) + "'");
        String foreign = one("SELECT id FROM auth.devices WHERE user_id = '" + idOf(other) + "'");
        assertTrue(r.body().contains("data-device=\"" + myDevice + "\""), r.body());
        assertTrue(r.body().contains("data-current"), r.body());
        assertTrue(r.body().contains("action=\"/account/devices/" + myDevice + "/logout\""));
        assertFalse(r.body().contains(foreign));
        assertTrue(r.body().contains("action=\"/account/password\"") && r.body().contains("href=\"/account/export\"")
                && r.body().contains("action=\"/account/delete\""));
        assertTrue(r.body().contains("name=\"delete_content\"") && r.body().contains("checked"));
        assertFalse(r.body().contains("action=\"/account/admin\""));
    }

    @Test
    void foreignDeviceLogoutIsNotFoundAndOwnDeviceLogoutDeletesIt() throws Exception {
        start();
        String h = user();
        String other = user();
        Browser a = loggedIn(h);
        Browser o = loggedIn(other);
        String mine = one("SELECT id FROM auth.devices WHERE user_id = '" + idOf(h) + "'");
        String theirs = one("SELECT id FROM auth.devices WHERE user_id = '" + idOf(other) + "'");

        HttpResponse<String> r = a.post("/account/devices/" + theirs + "/logout", Map.of());
        assertEquals(404, r.statusCode());
        assertEquals("auth.not_found", code(r));
        assertEquals("auth.not_found", code(a.post("/account/devices/not-a-uuid/logout", Map.of())));
        assertEquals("auth.not_found", code(a.post("/account/devices/" + UUID.randomUUID() + "/logout", Map.of())));
        assertTrue(o.loggedIn());
        assertEquals("1", one("SELECT count(*) FROM auth.devices WHERE id = '" + theirs + "'"));
        // Kein GET-Pfad.
        assertTrue(List.of(404, 405).contains(a.get("/account/devices/" + mine + "/logout").statusCode()));
        assertEquals("1", one("SELECT count(*) FROM auth.devices WHERE id = '" + mine + "'"));

        // Zweites Gerät desselben Users abmelden: Gerät weg, die andere Sitzung bleibt.
        Browser a2 = loggedIn(h);
        String second = one("SELECT id FROM auth.devices WHERE user_id = '" + idOf(h) + "' AND id <> '" + mine + "'");
        HttpResponse<String> ok = a.post("/account/devices/" + second + "/logout", Map.of());
        assertEquals(303, ok.statusCode());
        assertEquals("/account", ok.headers().firstValue("Location").orElse(""));
        assertEquals("0", one("SELECT count(*) FROM auth.devices WHERE id = '" + second + "'"));
        assertFalse(a2.loggedIn());
        assertTrue(a.loggedIn());

        // Das eigene aktuelle Gerät: erlaubt, danach ausgeloggt.
        assertEquals(303, a.post("/account/devices/" + mine + "/logout", Map.of()).statusCode());
        assertFalse(a.loggedIn());
    }

    @Test
    void passwordChangeKeepsOnlyTheCurrentSession() throws Exception {
        start();
        String h = user();
        Browser a = loggedIn(h);
        Browser b = loggedIn(h);

        HttpResponse<String> wrong = a.post("/account/password", Map.of("old", "wrong wrong wrong", "password", NEW_PW));
        assertEquals(400, wrong.statusCode());
        assertEquals("auth.bad_credentials", code(wrong));
        assertEquals("auth.password_invalid", code(a.post("/account/password", Map.of("old", PW, "password", "short"))));
        assertTrue(b.loggedIn());

        HttpResponse<String> ok = a.post("/account/password", Map.of("old", PW, "password", NEW_PW));
        assertEquals(303, ok.statusCode(), ok.body());
        assertEquals("/account", ok.headers().firstValue("Location").orElse(""));
        assertTrue(a.loggedIn());
        assertFalse(b.loggedIn());
        assertEquals("1", one("SELECT count(*) FROM auth.sessions"));
        assertEquals(401, new Browser().login(h, PW).statusCode());
        assertEquals(303, new Browser().login(h, NEW_PW).statusCode());
    }

    @Test
    void wrongOldPasswordCountsInAccountLimit() throws Exception {
        start();
        String h = user();
        Browser a = loggedIn(h);
        for (int i = 0; i < 5; i++) {
            assertEquals(400, a.post("/account/password", Map.of("old", "wrong " + i + " wrong", "password", NEW_PW)).statusCode());
        }
        HttpResponse<String> r = a.post("/account/password", Map.of("old", PW, "password", NEW_PW));
        assertEquals(429, r.statusCode());
        assertEquals("auth.rate_limited", code(r));
    }

    // ---- Export ----

    @Test
    void exportIsZipWithAuthAndLegalAndDevices() throws Exception {
        start();
        String h = user();
        Browser a = loggedIn(h);
        assertEquals(401, new Browser().getBytes("/account/export").statusCode());
        HttpResponse<byte[]> r = a.getBytes("/account/export");
        assertEquals(200, r.statusCode());
        assertEquals("application/zip", r.headers().firstValue("Content-Type").orElse("").split(";")[0]);
        assertEquals("attachment; filename=\"export.zip\"", r.headers().firstValue("Content-Disposition").orElse(""));
        assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(""));
        Map<String, byte[]> files = new HashMap<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(r.body()))) {
            for (var e = z.getNextEntry(); e != null; e = z.getNextEntry()) {
                files.put(e.getName(), z.readAllBytes());
            }
        }
        assertTrue(files.keySet().containsAll(List.of("auth.json", "legal.json", "manifest.json")), files.keySet().toString());
        JsonNode auth = JSON.readTree(files.get("auth.json"));
        assertEquals(h, auth.path("handle").asText());
        assertEquals(h + "@example.org", auth.path("email").asText());
        assertEquals("user", auth.path("role").asText());
        assertTrue(auth.has("created_at") && auth.has("verified_at"));
        assertEquals(1, auth.path("devices").size());
        JsonNode d = auth.path("devices").get(0);
        assertTrue(d.has("label") && d.has("created_at") && d.has("last_seen_at") && d.has("confirmed_at"));
        assertFalse(new String(files.get("auth.json"), StandardCharsets.UTF_8).contains("token_hash"));
        // Fremde Daten stehen nicht drin.
        String other = user();
        assertFalse(new String(files.get("auth.json"), StandardCharsets.UTF_8).contains(other));
    }

    // ---- Löschen ----

    @Test
    void deleteWithWrongPasswordOrAsOwnerIsRejected() throws Exception {
        start();
        String h = user();
        Browser a = loggedIn(h);
        HttpResponse<String> wrong = a.post("/account/delete", Map.of("password", "wrong wrong wrong", "delete_content", "on"));
        assertEquals(400, wrong.statusCode());
        assertEquals("auth.bad_credentials", code(wrong));
        assertEquals("0", one("SELECT count(*) FROM kernel.gdpr_requests"));
        assertTrue(a.loggedIn());

        String own = owner();
        Browser o = loggedIn(own);
        HttpResponse<String> r = o.post("/account/delete", Map.of("password", PW));
        assertEquals(400, r.statusCode());
        assertEquals("auth.owner_cannot_delete", code(r));
        assertEquals("0", one("SELECT count(*) FROM kernel.gdpr_requests"));
        assertTrue(o.loggedIn());
    }

    @Test
    void deleteMakesTombstoneLogsOutAndFreesTheEmail() throws Exception {
        start();
        String h = user();
        String id = idOf(h);
        Browser a = loggedIn(h);
        Browser a2 = loggedIn(h);
        HttpResponse<String> r = a.post("/account/delete", Map.of("password", PW));
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("id=\"auth-deleted\""), r.body());
        assertTrue(r.headers().allValues("set-cookie").stream().anyMatch(s -> s.startsWith("yb_session=") && s.contains("Max-Age=0")));
        assertFalse(a.loggedIn());
        assertFalse(a2.loggedIn());
        assertEquals("false", one("SELECT options->>'deleteOwnContent' FROM kernel.gdpr_requests"));

        long end = System.currentTimeMillis() + 20_000;
        while (one("SELECT deleted_at FROM auth.users WHERE id = '" + id + "'") == null && System.currentTimeMillis() < end) {
            Thread.sleep(100);
        }
        assertTrue(one("SELECT handle FROM auth.users WHERE id = '" + id + "'").startsWith("deleted_"));
        assertNull(one("SELECT email_hash FROM auth.users WHERE id = '" + id + "'"));
        assertNull(one("SELECT email_enc FROM auth.users WHERE id = '" + id + "'"));
        for (String t : List.of("sessions", "devices", "credentials", "tokens")) {
            assertEquals("0", one("SELECT count(*) FROM auth." + t + " WHERE user_id = '" + id + "'"), t);
        }
        assertEquals(401, new Browser().login(h, PW).statusCode());
        assertEquals(401, new Browser().login(h + "@example.org", PW).statusCode());

        // Die Adresse ist wieder frei, auch der Handle.
        HttpResponse<String> reg = new Browser().post("/register", Map.of("handle", h, "email", h + "@example.org",
                "password", PW, "consent", "on"));
        assertEquals(200, reg.statusCode(), reg.body());
        assertEquals("1", one("SELECT count(*) FROM auth.users WHERE email_hash IS NOT NULL"));
        assertEquals(1, countMails(h + "@example.org", "/verify?token="));
    }

    @Test
    void deleteHookIsIdempotent() throws Exception {
        start();
        String h = user();
        UUID id = UUID.fromString(idOf(h));
        loggedIn(h);
        AuthGdpr hook = new AuthGdpr(crypto());
        try (Connection c = superuser()) {
            hook.delete(id, DeleteOptions.defaults(), c);
            String first = one("SELECT handle || deleted_at FROM auth.users WHERE id = '" + id + "'");
            hook.delete(id, DeleteOptions.defaults(), c);
            assertEquals(first, one("SELECT handle || deleted_at FROM auth.users WHERE id = '" + id + "'"));
        }
        assertTrue(one("SELECT handle FROM auth.users WHERE id = '" + id + "'").startsWith("deleted_"));
        // Reset für ein gelöschtes Konto: gleiche Antwort, keine Mail.
        Browser anon = new Browser();
        assertEquals(200, anon.post("/reset", Map.of("email", h + "@example.org")).statusCode());
        awaitResetJobsDone();
        assertEquals(0, countMails(h + "@example.org", "/reset/confirm"));
        assertEquals("0", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'reset'"));
    }

    // ---- Admin ----

    @Test
    void onlyOwnerGrantsAndRevokesAdminAndItWorksImmediately() throws Exception {
        start();
        String own = owner();
        String target = user();
        String plain = user();
        Browser o = loggedIn(own);
        Browser t = loggedIn(target);
        Browser p = loggedIn(plain);

        // Das Admin-Formular sieht nur der Owner.
        assertTrue(o.getHtml("/account").body().contains("action=\"/account/admin\""));
        assertFalse(t.getHtml("/account").body().contains("action=\"/account/admin\""));
        assertEquals(403, t.get("/probe/admin").statusCode());

        // user bekommt 403, auch für sich selbst.
        assertEquals(403, p.post("/account/admin", Map.of("handle", plain, "action", "grant")).statusCode());
        assertEquals(401, new Browser().post("/account/admin", Map.of("handle", plain, "action", "grant")).statusCode());
        assertEquals("user", one("SELECT role FROM auth.users WHERE handle = '" + plain + "'"));

        HttpResponse<String> g = o.post("/account/admin", Map.of("handle", target.toUpperCase(), "action", "grant"));
        assertEquals(303, g.statusCode(), g.body());
        assertEquals("/account", g.headers().firstValue("Location").orElse(""));
        assertEquals("admin", one("SELECT role FROM auth.users WHERE handle = '" + target + "'"));
        // Sofort wirksam, ohne neuen Login.
        assertEquals(200, t.get("/probe/admin").statusCode());

        // Ein Admin darf selbst keine Rollen vergeben.
        assertEquals(403, t.post("/account/admin", Map.of("handle", plain, "action", "grant")).statusCode());

        assertEquals(303, o.post("/account/admin", Map.of("handle", target, "action", "revoke")).statusCode());
        assertEquals("user", one("SELECT role FROM auth.users WHERE handle = '" + target + "'"));
        assertEquals(403, t.get("/probe/admin").statusCode());
    }

    @Test
    void adminActionRejectsOwnerUnknownDeletedAndBadInput() throws Exception {
        start();
        String own = owner();
        String gone = user();
        Browser o = loggedIn(own);
        exec("UPDATE auth.users SET deleted_at = now(), handle = 'deleted_abcd1234', email_enc = NULL, email_hash = NULL "
                + "WHERE handle = '" + gone + "'");
        for (Map<String, String> form : List.of(
                Map.of("handle", own, "action", "revoke"),
                Map.of("handle", own, "action", "grant"),
                Map.of("handle", "nobody_x", "action", "grant"),
                Map.of("handle", "deleted_abcd1234", "action", "grant"),
                Map.of("handle", gone, "action", "grant"),
                Map.of("handle", own, "action", "promote"),
                Map.of("handle", "!!", "action", "grant"))) {
            HttpResponse<String> r = o.post("/account/admin", form);
            assertEquals(400, r.statusCode(), form + " " + r.body());
            assertEquals("auth.admin_invalid", code(r));
        }
        assertEquals("owner", one("SELECT role FROM auth.users WHERE handle = '" + own + "'"));
    }

    @Test
    void triggerBlocksOwnerChangesEvenViaDirectSqlAsModuleRole() throws Exception {
        start();
        String own = owner();
        String u = user();
        try (Connection c = module("auth"); Statement s = c.createStatement()) {
            // Admin vergeben und entziehen geht.
            s.execute("UPDATE auth.users SET role = 'admin' WHERE handle = '" + u + "'");
            s.execute("UPDATE auth.users SET role = 'user' WHERE handle = '" + u + "'");
            assertThrows(java.sql.SQLException.class, () -> s.execute("UPDATE auth.users SET role = 'owner' WHERE handle = '" + u + "'"));
        }
        try (Connection c = module("auth"); Statement s = c.createStatement()) {
            assertThrows(java.sql.SQLException.class, () -> s.execute("UPDATE auth.users SET role = 'admin' WHERE handle = '" + own + "'"));
        }
        try (Connection c = module("auth"); Statement s = c.createStatement()) {
            assertThrows(java.sql.SQLException.class, () -> s.execute("UPDATE auth.users SET role = 'user' WHERE handle = '" + own + "'"));
        }
        try (Connection c = module("auth"); Statement s = c.createStatement()) {
            assertThrows(java.sql.SQLException.class, () -> s.execute("UPDATE auth.users SET banned_until = 'infinity'"));
        }
        assertEquals("owner", one("SELECT role FROM auth.users WHERE handle = '" + own + "'"));
        assertEquals("user", one("SELECT role FROM auth.users WHERE handle = '" + u + "'"));
    }

    // ---- Review-Fixes ----

    @Test
    void parallelConfirmWithSameTokenSucceedsExactlyOnce() throws Exception {
        start();
        String h = user();
        Browser anon = new Browser();
        anon.post("/reset", Map.of("email", h + "@example.org"));
        String token = resetToken(h + "@example.org", 1);
        List<java.util.concurrent.Future<HttpResponse<String>>> fs = new ArrayList<>();
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            for (int i = 0; i < 4; i++) {
                String pw = "parallel password " + i;
                fs.add(pool.submit(() -> new Browser().post("/reset/confirm", Map.of("token", token, "password", pw))));
            }
        }
        int ok = 0;
        for (var f : fs) {
            HttpResponse<String> r = f.get();
            if (r.statusCode() == 200) {
                ok++;
            } else {
                assertEquals(400, r.statusCode(), r.body());
                assertEquals("auth.token_invalid", code(r));
            }
        }
        assertEquals(1, ok);
    }

    @Test
    void confirmWithUnknownTokenIsRateLimitedPerIp() throws Exception {
        start();
        Browser anon = new Browser();
        String ip = "10.8.8.8";
        for (int i = 0; i < 10; i++) {
            HttpResponse<String> r = anon.post("/reset/confirm", Map.of("token", Tokens.generate(), "password", NEW_PW), ip);
            assertEquals(400, r.statusCode());
            assertEquals("auth.token_invalid", code(r));
        }
        HttpResponse<String> r = anon.post("/reset/confirm", Map.of("token", Tokens.generate(), "password", NEW_PW), ip);
        assertEquals(429, r.statusCode());
        assertEquals("auth.rate_limited", code(r));
        assertEquals(400, anon.post("/reset/confirm", Map.of("token", Tokens.generate(), "password", NEW_PW), "10.8.8.9").statusCode());
    }

    @Test
    void expiredResetTokenIsRejectedBeforePasswordChecks() throws Exception {
        start();
        String h = user();
        Browser anon = new Browser();
        anon.post("/reset", Map.of("email", h + "@example.org"));
        String token = resetToken(h + "@example.org", 1);
        exec("UPDATE auth.tokens SET expires_at = now() - interval '1 minute' WHERE purpose = 'reset'");
        // Selbst mit einem ungültigen Passwort kommt token_invalid: Die Token-Prüfung steht vor allem Teuren.
        assertEquals("auth.token_invalid", code(anon.post("/reset/confirm", Map.of("token", token, "password", "x"))));
        assertEquals("auth.token_invalid", code(anon.post("/reset/confirm", Map.of("token", token, "password", NEW_PW))));
    }

    @Test
    void ownPasswordLimitIsSeparateFromLoginLimit() throws Exception {
        start();
        String h = user();
        Browser a = loggedIn(h);
        for (int i = 0; i < 5; i++) {
            assertEquals(400, a.post("/account/password", Map.of("old", "wrong " + i + " wrong", "password", NEW_PW)).statusCode());
        }
        assertEquals(429, a.post("/account/password", Map.of("old", PW, "password", NEW_PW)).statusCode());
        // Der Login des Inhabers bleibt offen.
        assertEquals(303, new Browser().login(h, PW).statusCode());

        String other = user();
        Browser b = loggedIn(other);
        for (int i = 0; i < 5; i++) {
            assertEquals(401, new Browser().login(other, "wrong " + i + " wrong").statusCode());
        }
        assertEquals(429, new Browser().login(other, "wrong x wrong").statusCode());
        assertEquals(303, b.post("/account/password", Map.of("old", PW, "password", NEW_PW)).statusCode());
    }

    @Test
    void adminTargetMustBeVerifiedAndNotBanned() throws Exception {
        start();
        String own = owner();
        String unverified = user();
        String banned = user();
        String fine = user();
        String leaving = user();
        exec("UPDATE auth.users SET verified_at = NULL WHERE handle = '" + unverified + "'");
        exec("UPDATE auth.users SET delete_requested_at = now() WHERE handle = '" + leaving + "'");
        exec("UPDATE auth.users SET banned_until = now() + interval '1 day' WHERE handle = '" + banned + "'");
        Browser o = loggedIn(own);
        for (String t : List.of(unverified, banned, leaving)) {
            HttpResponse<String> r = o.post("/account/admin", Map.of("handle", t, "action", "grant"));
            assertEquals(400, r.statusCode(), t);
            assertEquals("auth.admin_invalid", code(r));
            assertEquals("user", one("SELECT role FROM auth.users WHERE handle = '" + t + "'"));
        }
        assertEquals(303, o.post("/account/admin", Map.of("handle", fine, "action", "grant")).statusCode());
        // Entziehen geht immer, auch bei einem inzwischen gesperrten Admin.
        exec("UPDATE auth.users SET banned_until = now() + interval '1 day' WHERE handle = '" + fine + "'");
        assertEquals(303, o.post("/account/admin", Map.of("handle", fine, "action", "revoke")).statusCode());
        assertEquals("user", one("SELECT role FROM auth.users WHERE handle = '" + fine + "'"));
    }

    @Test
    void resetRevokesAllOpenTokensAndForgetsAllDevices() throws Exception {
        start();
        String h = user();
        Browser a = loggedIn(h);
        String uid = idOf(h);
        assertEquals("1", one("SELECT count(*) FROM auth.devices WHERE user_id = '" + uid + "'"));
        exec("INSERT INTO auth.tokens (token_hash, user_id, purpose, expires_at) VALUES (decode('"
                + java.util.HexFormat.of().formatHex(Tokens.hash(Tokens.generate())) + "', 'hex'), '" + uid
                + "', 'verify', now() + interval '1 hour')");
        Browser anon = new Browser();
        anon.post("/reset", Map.of("email", h + "@example.org"));
        String token = resetToken(h + "@example.org", 1);
        assertEquals(200, anon.post("/reset/confirm", Map.of("token", token, "password", NEW_PW)).statusCode());
        assertEquals("0", one("SELECT count(*) FROM auth.tokens WHERE user_id = '" + uid + "' AND used_at IS NULL"));
        assertEquals("0", one("SELECT count(*) FROM auth.devices WHERE user_id = '" + uid + "'"));
        assertFalse(a.loggedIn());
        // Das alte Geräte-Cookie gehört zu keinem Gerät mehr: neues Gerät, neues Cookie.
        String oldDevice = a.jar.get("yb_device");
        assertEquals(303, a.login(h, NEW_PW).statusCode());
        assertEquals("1", one("SELECT count(*) FROM auth.devices WHERE user_id = '" + uid + "'"));
        assertFalse(java.util.Objects.equals(oldDevice, a.jar.get("yb_device")));
    }

    @Test
    void passwordChangeKillsOpenResetTokens() throws Exception {
        start();
        String h = user();
        Browser a = loggedIn(h);
        Browser anon = new Browser();
        anon.post("/reset", Map.of("email", h + "@example.org"));
        String token = resetToken(h + "@example.org", 1);
        assertEquals(303, a.post("/account/password", Map.of("old", PW, "password", NEW_PW)).statusCode());
        HttpResponse<String> r = anon.post("/reset/confirm", Map.of("token", token, "password", "yet another one!"));
        assertEquals(400, r.statusCode());
        assertEquals("auth.token_invalid", code(r));
    }

    @Test
    void poisonResetJobIsDroppedAndResetKeepsWorking() throws Exception {
        start();
        String h = user();
        String id = UUID.randomUUID().toString();
        String json = "{\"id\":\"" + id + "\",\"lang\":\"de\",\"payload\":\"AAAA\"}";
        exec("INSERT INTO kernel.scheduled_tasks (task_name, task_instance, task_data, execution_time, picked, version) "
                + "VALUES ('auth.reset_request', '" + id + "', convert_to('" + json + "', 'UTF8'), now(), false, 1)");
        awaitResetJobsDone();
        new Browser().post("/reset", Map.of("email", h + "@example.org"));
        resetToken(h + "@example.org", 1);
    }

    @Test
    void pendingDeleteBlocksLoginResetAndSessions() throws Exception {
        start();
        String h = user();
        String uid = idOf(h);
        Browser a = loggedIn(h);
        Browser a2 = loggedIn(h);
        assertEquals(200, a.post("/account/delete", Map.of("password", PW)).statusCode());
        assertNotNull(one("SELECT delete_requested_at FROM auth.users WHERE id = '" + uid + "'"));
        assertFalse(a2.loggedIn());
        assertEquals(401, new Browser().login(h, PW).statusCode());
        assertEquals(401, a.post("/account/delete", Map.of("password", PW)).statusCode());
        new Browser().post("/reset", Map.of("email", h + "@example.org"));
        awaitResetJobsDone();
        // Der Job kann den Grabstein schon gesetzt haben: in beiden Fällen keine Reset-Mail.
        assertEquals(0, countMails(h + "@example.org", "/reset/confirm"));
        assertEquals("0", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'reset'"));
    }

    @Test
    void doubleDeleteRequestKeepsOneRequest() throws Exception {
        start();
        String h = user();
        String uid = idOf(h);
        Browser a = loggedIn(h);
        Browser b = loggedIn(h);
        List<java.util.concurrent.Future<HttpResponse<String>>> fs = new ArrayList<>();
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            fs.add(pool.submit(() -> a.post("/account/delete", Map.of("password", PW))));
            fs.add(pool.submit(() -> b.post("/account/delete", Map.of("password", PW))));
        }
        for (var f : fs) {
            assertTrue(List.of(200, 401).contains(f.get().statusCode()));
        }
        assertEquals("1", one("SELECT count(*) FROM kernel.gdpr_requests WHERE user_id = '" + uid + "' AND kind = 'delete'"));
        long end = System.currentTimeMillis() + 20_000;
        while (one("SELECT deleted_at FROM auth.users WHERE id = '" + uid + "'") == null && System.currentTimeMillis() < end) {
            Thread.sleep(100);
        }
        assertTrue(one("SELECT handle FROM auth.users WHERE id = '" + uid + "'").startsWith("deleted_"));
    }

    @Test
    void insertGuardsOnUsers() throws Exception {
        start();
        String own = owner();
        try (Connection c = module("auth"); Statement s = c.createStatement()) {
            assertThrows(java.sql.SQLException.class, () -> s.execute("INSERT INTO auth.users (handle, email_enc, email_hash, role) "
                    + "VALUES ('ins_admin', '\\x00', '\\x01', 'admin')"));
        }
        try (Connection c = module("auth"); Statement s = c.createStatement()) {
            // Ein zweiter lebender Owner scheitert am partiellen Unique-Index.
            assertThrows(java.sql.SQLException.class, () -> s.execute("INSERT INTO auth.users (handle, email_enc, email_hash, role) "
                    + "VALUES ('ins_owner', '\\x00', '\\x02', 'owner')"));
        }
        try (Connection c = module("auth"); Statement s = c.createStatement()) {
            s.execute("INSERT INTO auth.users (handle, email_enc, email_hash, role) VALUES ('ins_user', '\\x00', '\\x03', 'user')");
        }
        assertEquals("1", one("SELECT count(*) FROM auth.users WHERE role = 'owner'"));
        assertEquals("owner", one("SELECT role FROM auth.users WHERE handle = '" + own + "'"));
    }
}
