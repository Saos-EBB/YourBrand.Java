package yb.mod.auth;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleException;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Login, Geräte, Sessions, Principal, DB-Ports (Vertrag PR B). */
class AuthLoginTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PW = "correct horse battery";
    private static final Pattern TOKEN_COOKIE = Pattern.compile("^(yb_session|yb_device)=([A-Za-z0-9_-]{43}); (.*)$");

    Kernel kernel;
    HttpClient http;
    ListAppender<ILoggingEvent> mails;
    ListAppender<ILoggingEvent> allLogs;
    final AtomicInteger ipCounter = new AtomicInteger(1);
    final AtomicInteger userCounter = new AtomicInteger(1);

    /** Ein Browser: eigene Cookies, schickt sie mit und übernimmt Set-Cookie. */
    final class Browser {
        final Map<String, String> jar = new LinkedHashMap<>();
        final List<String> lastSetCookies = new ArrayList<>();

        HttpResponse<String> get(String path) throws Exception {
            return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path)).GET(), null, null);
        }

        HttpResponse<String> getHtml(String path) throws Exception {
            return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path)).GET(), null, "text/html");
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
                    .POST(HttpRequest.BodyPublishers.ofString(b.toString())), ip, null);
        }

        private HttpResponse<String> send(HttpRequest.Builder b, String ip, String accept) throws Exception {
            b.header("Accept", accept == null ? "application/problem+json" : accept);
            b.header("X-Forwarded-For", ip == null ? freshIp() : ip);
            if (!jar.isEmpty()) {
                StringBuilder c = new StringBuilder();
                jar.forEach((k, v) -> c.append(c.length() > 0 ? "; " : "").append(k).append('=').append(v));
                b.header("Cookie", c.toString());
            }
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            lastSetCookies.clear();
            lastSetCookies.addAll(r.headers().allValues("set-cookie"));
            for (String sc : lastSetCookies) {
                String nv = sc.substring(0, sc.indexOf(';'));
                String name = nv.substring(0, nv.indexOf('='));
                String value = nv.substring(nv.indexOf('=') + 1);
                if (sc.contains("Max-Age=0")) {
                    jar.remove(name);
                } else {
                    jar.put(name, value);
                }
            }
            return r;
        }

        String cookie(String name) {
            return jar.get(name);
        }

        HttpResponse<String> login(String login, String pw) throws Exception {
            return post("/login", Map.of("login", login, "password", pw), freshIp());
        }

        /** Die Navigation der Startseite: sichtbar (Link) oder nicht. */
        String home() throws Exception {
            return getHtml("/").body();
        }

        boolean loggedIn() throws Exception {
            return home().contains("href=\"/logout\"");
        }
    }

    @BeforeEach
    void reset() throws Exception {
        resetDb();
        http = HttpClient.newHttpClient();
        mails = attach("yb.mail.dev");
        allLogs = attach("ROOT");
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
        detach("yb.mail.dev", mails);
        detach("ROOT", allLogs);
    }

    private static ListAppender<ILoggingEvent> attach(String logger) {
        ListAppender<ILoggingEvent> a = new ListAppender<>();
        a.start();
        Logger l = (Logger) LoggerFactory.getLogger(logger);
        if (!"ROOT".equals(logger)) {
            l.setLevel(ch.qos.logback.classic.Level.INFO);
        }
        l.addAppender(a);
        return a;
    }

    private static void detach(String logger, ListAppender<ILoggingEvent> a) {
        ((Logger) LoggerFactory.getLogger(logger)).detachAppender(a);
    }

    private void start(boolean trustDevices) {
        TenantConfig base = tenant("dev", List.of("legal", "auth"));
        Map<String, JsonNode> cfg = new LinkedHashMap<>();
        cfg.put("auth", JSON.createObjectNode().put("leakCheck", false).put("devTrustNewDevices", trustDevices));
        TenantConfig t = new TenantConfig(base.slug(), base.name(),
                new TenantConfig.Http(0, 1024 * 1024, base.http().limits(), List.of(ORIGIN), List.of("127.0.0.1")),
                base.db(), base.jobs(), base.ws(), base.texts(), base.modules(), cfg,
                new TenantConfig.Mail("log", "noreply@localhost"), null);
        kernel = TestKernel.start(t, secrets(), crypto(), null, List.<Module>of(new StubLegal(), new AuthModule()));
    }

    private String freshIp() {
        return "10.2." + (ipCounter.get() / 250) + "." + (ipCounter.getAndIncrement() % 250 + 1);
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

    /** Legt einen verifizierten User an (Registrierung per HTTP, Bestätigung direkt in der DB). Liefert den Handle. */
    private String user() throws Exception {
        int n = userCounter.getAndIncrement();
        String handle = "user_" + n;
        HttpResponse<String> r = new Browser().post("/register", Map.of("handle", handle, "email", handle + "@example.org",
                "password", PW, "consent", "on"), freshIp());
        assertEquals(200, r.statusCode(), r.body());
        exec("UPDATE auth.users SET verified_at = now() WHERE handle = '" + handle + "'");
        return handle;
    }

    private String idOf(String handle) throws Exception {
        return one("SELECT id FROM auth.users WHERE handle = '" + handle + "'");
    }

    private String code(HttpResponse<String> r) throws Exception {
        return JSON.readTree(r.body()).path("code").asText();
    }

    private String deviceMail(String to, int expected) throws Exception {
        long end = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < end) {
            List<String> out = new ArrayList<>();
            for (ILoggingEvent e : new ArrayList<>(mails.list)) {
                String m = e.getFormattedMessage();
                if (m.contains(" an " + to + ",") && m.contains("/device/confirm?token=")) {
                    out.add(m);
                }
            }
            if (out.size() >= expected) {
                return out.get(expected - 1);
            }
            Thread.sleep(100);
        }
        throw new AssertionError("keine Geräte-Mail an " + to);
    }

    private String deviceToken(String mail) {
        Matcher m = Pattern.compile("/device/confirm\\?token=([A-Za-z0-9_-]+)").matcher(mail);
        assertTrue(m.find(), mail);
        return m.group(1);
    }

    private void waitForMails(String to, String subjectPart, long expected) throws Exception {
        long end = System.currentTimeMillis() + 15_000;
        while (countMailsTo(to, subjectPart) < expected && System.currentTimeMillis() < end) {
            Thread.sleep(100);
        }
        assertEquals(expected, countMailsTo(to, subjectPart));
    }

    private long countMailsTo(String to, String subjectPart) {
        return new ArrayList<>(mails.list).stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains(" an " + to + ",") && m.contains(subjectPart)).count();
    }

    // ---- Cookies, Login, Geräte ----

    @Test
    void newDeviceNeedsMailThenSessionWithExactCookieFlags() throws Exception {
        start(false);
        String handle = user();
        Browser b = new Browser();
        assertEquals(200, b.get("/login").statusCode());
        assertTrue(b.get("/login").body().contains("action=\"/login\""));

        HttpResponse<String> r = b.login(handle, PW);
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("id=\"auth-check-mail\""), r.body());
        assertNull(b.cookie("yb_session"), "ohne Bestätigung keine Session");
        String device = b.cookie("yb_device");
        assertNotNull(device);
        // Flags genau: dev-Mandant also ohne Secure.
        String sc = r.headers().allValues("set-cookie").stream().filter(s -> s.startsWith("yb_device=")).findFirst().orElseThrow();
        assertEquals("yb_device=" + device + "; Max-Age=34560000; Path=/; HttpOnly; SameSite=Lax", sc);
        assertEquals("0", one("SELECT count(*) FROM auth.sessions"));
        assertNull(one("SELECT confirmed_at FROM auth.devices"));
        // Rohtoken steht nicht in der DB, nur SHA-256.
        assertNull(one("SELECT 1 FROM auth.devices WHERE token_hash = convert_to('" + device + "', 'UTF8')"));

        String token = deviceToken(deviceMail(handle + "@example.org", 1));
        assertEquals("device", one("SELECT purpose FROM auth.tokens WHERE purpose = 'device'"));
        // GET ändert nichts.
        HttpResponse<String> page = b.get("/device/confirm?token=" + token);
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("action=\"/device/confirm\"") && page.body().contains("method=\"post\""), page.body());
        assertNull(one("SELECT confirmed_at FROM auth.devices"));

        HttpResponse<String> ok = b.post("/device/confirm", Map.of("token", token), freshIp());
        assertEquals(303, ok.statusCode(), ok.body());
        assertEquals("/", ok.headers().firstValue("Location").orElse(""));
        String session = b.cookie("yb_session");
        assertNotNull(session);
        String ssc = ok.headers().allValues("set-cookie").stream().filter(s -> s.startsWith("yb_session=")).findFirst().orElseThrow();
        assertEquals("yb_session=" + session + "; Max-Age=2592000; Path=/; HttpOnly; SameSite=Lax", ssc);
        assertTrue(TOKEN_COOKIE.matcher(ssc).matches(), ssc);
        assertNotNull(one("SELECT confirmed_at FROM auth.devices"));
        assertEquals("1", one("SELECT count(*) FROM auth.sessions"));
        assertEquals("1", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'device' AND used_at IS NOT NULL"));
        // In der DB nur der Hash.
        assertEquals(java.util.HexFormat.of().formatHex(Tokens.hash(session)), one("SELECT encode(token_hash, 'hex') FROM auth.sessions"));
        assertTrue(b.loggedIn());

        // Token einmalig.
        assertEquals(400, new Browser().post("/device/confirm", Map.of("token", token), freshIp()).statusCode());
    }

    @Test
    void knownConfirmedDeviceGetsSessionDirectly() throws Exception {
        start(false);
        String handle = user();
        Browser b = new Browser();
        b.login(handle, PW);
        b.post("/device/confirm", Map.of("token", deviceToken(deviceMail(handle + "@example.org", 1))), freshIp());
        b.post("/logout", Map.of(), freshIp());
        assertFalse(b.loggedIn());

        // Anmelden per E-Mail (Groß/Klein egal), dasselbe Gerät: direkt 303.
        HttpResponse<String> r = b.login(" " + handle.toUpperCase() + "@Example.org ", PW);
        assertEquals(303, r.statusCode(), r.body());
        assertTrue(b.loggedIn());
        assertEquals("1", one("SELECT count(*) FROM auth.devices"));
        assertEquals(1, countMailsTo(handle + "@example.org", "Neues Gerät"));
    }

    @Test
    void deviceCookieOfAnotherUserDoesNotCount() throws Exception {
        start(false);
        String a = user();
        String bUser = user();
        Browser ba = new Browser();
        ba.login(a, PW);
        ba.post("/device/confirm", Map.of("token", deviceToken(deviceMail(a + "@example.org", 1))), freshIp());
        String aDevice = ba.cookie("yb_device");

        // Derselbe Browser (Cookie von a) meldet sich als b an: neues Gerät für b, neues Cookie, Mail nötig.
        HttpResponse<String> r = ba.login(bUser, PW);
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("auth-check-mail"));
        assertNotEquals(aDevice, ba.cookie("yb_device"));
        assertEquals("2", one("SELECT count(*) FROM auth.devices"));
        assertEquals("1", one("SELECT count(*) FROM auth.devices WHERE user_id = '" + idOf(bUser) + "'"));
        deviceMail(bUser + "@example.org", 1);
    }

    @Test
    void unconfirmedDeviceGetsFreshTokenAndOldOneDies() throws Exception {
        start(false);
        String handle = user();
        Browser b = new Browser();
        b.login(handle, PW);
        String first = deviceToken(deviceMail(handle + "@example.org", 1));
        String cookie = b.cookie("yb_device");
        assertEquals(200, b.login(handle, PW).statusCode());
        assertEquals(cookie, b.cookie("yb_device"), "dasselbe Gerät");
        assertEquals("1", one("SELECT count(*) FROM auth.devices"));
        String second = deviceToken(deviceMail(handle + "@example.org", 2));
        assertNotEquals(first, second);
        assertEquals(400, b.post("/device/confirm", Map.of("token", first), freshIp()).statusCode());
        assertEquals(303, b.post("/device/confirm", Map.of("token", second), freshIp()).statusCode());
    }

    @Test
    void confirmInForeignBrowserFailsAndKeepsTokenUnused() throws Exception {
        start(false);
        String handle = user();
        Browser owner = new Browser();
        owner.login(handle, PW);
        String token = deviceToken(deviceMail(handle + "@example.org", 1));

        // Kein Cookie.
        Browser foreign = new Browser();
        HttpResponse<String> r = foreign.post("/device/confirm", Map.of("token", token), freshIp());
        assertEquals(400, r.statusCode());
        assertEquals("auth.device_mismatch", code(r));
        assertNull(foreign.cookie("yb_session"));
        // Ein anderes (ebenfalls echtes) Geräte-Cookie.
        Browser other = new Browser();
        other.login(handle, PW);
        assertNotEquals(owner.cookie("yb_device"), other.cookie("yb_device"));
        r = other.post("/device/confirm", Map.of("token", token), freshIp());
        assertEquals("auth.device_mismatch", code(r));
        // Ein Cookie mit gültiger Form, das zu keinem Gerät gehört.
        Browser junk = new Browser();
        junk.jar.put("yb_device", Tokens.generate());
        assertEquals("auth.device_mismatch", code(junk.post("/device/confirm", Map.of("token", token), freshIp())));

        assertNull(one("SELECT used_at FROM auth.tokens WHERE token_hash = decode('"
                + java.util.HexFormat.of().formatHex(Tokens.hash(token)) + "', 'hex')"));
        assertNull(one("SELECT confirmed_at FROM auth.devices WHERE token_hash = decode('"
                + java.util.HexFormat.of().formatHex(Tokens.hash(owner.cookie("yb_device"))) + "', 'hex')"));
        assertEquals("0", one("SELECT count(*) FROM auth.sessions"));
        // Im richtigen Browser geht es danach.
        assertEquals(303, owner.post("/device/confirm", Map.of("token", token), freshIp()).statusCode());
        // Ungültig und Form: gleicher Fehler wie unbekannt.
        assertEquals("auth.token_invalid", code(owner.post("/device/confirm", Map.of("token", "xyz"), freshIp())));
        assertEquals("auth.token_invalid", code(owner.post("/device/confirm", Map.of("token", Tokens.generate()), freshIp())));
    }

    @Test
    void expiredDeviceTokenFails() throws Exception {
        start(false);
        String handle = user();
        Browser b = new Browser();
        b.login(handle, PW);
        String token = deviceToken(deviceMail(handle + "@example.org", 1));
        exec("UPDATE auth.tokens SET expires_at = now() - interval '1 minute' WHERE purpose = 'device'");
        assertEquals("auth.token_invalid", code(b.post("/device/confirm", Map.of("token", token), freshIp())));
    }

    @Test
    void devTrustNewDevicesSkipsMail() throws Exception {
        start(true);
        String handle = user();
        Browser b = new Browser();
        HttpResponse<String> r = b.login(handle, PW);
        assertEquals(303, r.statusCode(), r.body());
        assertTrue(b.loggedIn());
        assertNotNull(one("SELECT confirmed_at FROM auth.devices"));
        assertEquals("0", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'device'"));
    }

    @Test
    void devTrustNewDevicesOutsideDevIsStartError() throws Exception {
        AuthConfig on = AuthConfig.parse(JSON.readTree("{\"devTrustNewDevices\":true}"));
        assertTrue(on.devTrustNewDevices());
        on.checkTenant("dev");
        for (String slug : List.of("prod", "acme", "dev2", "Dev")) {
            ModuleException e = assertThrows(ModuleException.class, () -> on.checkTenant(slug), slug);
            assertTrue(e.getMessage().contains("devTrustNewDevices"), e.getMessage());
        }
        AuthConfig.parse(JSON.readTree("{}")).checkTenant("prod");
        assertFalse(AuthConfig.parse(JSON.readTree("{}")).devTrustNewDevices());
        assertThrows(ModuleException.class, () -> AuthConfig.parse(JSON.readTree("{\"devTrustNewDevices\":\"yes\"}")));

        // Ganzer Kernel: Mandant ungleich dev scheitert beim Start (hier schon an LogMail, danach am Modul).
        TenantConfig base = tenant("prod", List.of("legal", "auth"));
        Map<String, JsonNode> cfg = Map.of("auth", JSON.createObjectNode().put("leakCheck", false).put("devTrustNewDevices", true));
        TenantConfig t = new TenantConfig(base.slug(), base.name(),
                new TenantConfig.Http(0, 1024 * 1024, base.http().limits(), List.of(ORIGIN), List.of("127.0.0.1")),
                base.db(), base.jobs(), base.ws(), base.texts(), base.modules(), cfg,
                new TenantConfig.Mail("log", "noreply@localhost"), null);
        assertThrows(RuntimeException.class,
                () -> TestKernel.start(t, secrets(), crypto(), null, List.<Module>of(new StubLegal(), new AuthModule())));
    }

    @Test
    void cookieHeadersCarryExactFlagsAndSecureOutsideDev() {
        assertEquals("yb_session=T; Max-Age=2592000; Path=/; HttpOnly; SameSite=Lax; Secure",
                new Cookies(true).header("yb_session", "T", Cookies.SESSION_MAX_AGE));
        assertEquals("yb_device=T; Max-Age=34560000; Path=/; HttpOnly; SameSite=Lax; Secure",
                new Cookies(true).header("yb_device", "T", Cookies.DEVICE_MAX_AGE));
        assertEquals("yb_session=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax", new Cookies(false).header("yb_session", "", 0));
    }

    @Test
    void labelIsShortenedAndCleaned() {
        assertNull(Login.label(null));
        assertNull(Login.label("  \r\n "));
        assertEquals("a b", Login.label("a\r\nb"));
        assertEquals(100, Login.label("x".repeat(300)).length());
    }

    // ---- Login: Fehler, Enumeration, Zeit ----

    @Test
    void wrongPasswordAndUnknownUserLookIdentical() throws Exception {
        start(true);
        String handle = user();
        Browser b = new Browser();
        HttpResponse<String> wrong = b.login(handle, "wrong password 123");
        HttpResponse<String> unknown = b.login("nobody_here", "wrong password 123");
        HttpResponse<String> unknownMail = b.login("nobody@example.org", "wrong password 123");
        assertEquals(401, wrong.statusCode());
        assertEquals(401, unknown.statusCode());
        assertEquals(401, unknownMail.statusCode());
        assertEquals("auth.bad_credentials", code(wrong));
        assertEquals(wrong.body(), unknown.body());
        assertEquals(wrong.body(), unknownMail.body());
        assertEquals(wrong.headers().firstValue("Content-Type"), unknown.headers().firstValue("Content-Type"));
        assertTrue(wrong.headers().allValues("set-cookie").isEmpty() && unknown.headers().allValues("set-cookie").isEmpty());
        // Fehlende Felder und zu lange Passwörter: ebenfalls bad_credentials.
        assertEquals("auth.bad_credentials", code(b.post("/login", Map.of("login", handle), freshIp())));
        assertEquals("auth.bad_credentials", code(b.login(handle, "x".repeat(5000))));
        assertEquals("auth.bad_credentials", code(b.login("a".repeat(500), PW)));
        // Gelöschte zählen als unbekannt.
        exec("UPDATE auth.users SET deleted_at = now() WHERE handle = '" + handle + "'");
        assertEquals("auth.bad_credentials", code(b.login(handle, PW)));
        assertNull(b.cookie("yb_session"));
    }

    @Test
    void wrongPasswordAndUnknownUserTakeEquallyLong() throws Exception {
        start(true);
        List<String> known = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            known.add(user());
        }
        Browser b = new Browser();
        // Warmup (JIT, Pool, Argon2-Speicher): zählt nicht.
        for (int i = 0; i < 3; i++) {
            b.login(known.get(0), "warmup wrong pw " + i);
            b.login("warm_unknown_" + i, "warmup wrong pw " + i);
        }
        long wrongNs = 0;
        long unknownNs = 0;
        int n = 20;
        for (int i = 0; i < n; i++) {
            // Abwechselnd, damit Drift beide gleich trifft. Pro Account höchstens 5 Versuche (hier 4 pro User, 3 Warmup nur user 0).
            String h = known.get(1 + i % 4);
            long t0 = System.nanoTime();
            assertEquals(401, b.login(h, "definitely wrong " + i).statusCode());
            wrongNs += System.nanoTime() - t0;
            t0 = System.nanoTime();
            assertEquals(401, b.login("unknown_user_" + i, "definitely wrong " + i).statusCode());
            unknownNs += System.nanoTime() - t0;
        }
        double diffMs = Math.abs(wrongNs - unknownNs) / 1e6 / n;
        assertTrue(diffMs < 50, "mittlere Differenz " + diffMs + " ms");
    }

    @Test
    void bannedUserCannotLogInAndExistingSessionDiesImmediately() throws Exception {
        start(true);
        String handle = user();
        Browser b = new Browser();
        assertEquals(303, b.login(handle, PW).statusCode());
        assertTrue(b.loggedIn());

        exec("SELECT auth.set_ban('" + idOf(handle) + "', 'infinity')");
        assertFalse(b.loggedIn(), "Session sofort ungültig (kein Cache)");
        assertEquals("0", one("SELECT count(*) FROM auth.sessions"));

        Browser b2 = new Browser();
        HttpResponse<String> r = b2.login(handle, PW);
        assertEquals(403, r.statusCode());
        assertEquals("auth.banned", code(r));
        assertNull(b2.cookie("yb_session"));
        // Falsches Passwort verrät die Sperre nicht.
        assertEquals("auth.bad_credentials", code(b2.login(handle, "wrong password 123")));

        // Entsperren geht. Eine abgelaufene Sperre ist keine, eine künftige beendet die Session sofort.
        exec("SELECT auth.set_ban('" + idOf(handle) + "', NULL)");
        assertEquals(303, b2.login(handle, PW).statusCode());
        assertTrue(b2.loggedIn());
        exec("SELECT auth.set_ban('" + idOf(handle) + "', now() - interval '1 minute')");
        assertTrue(b2.loggedIn(), "abgelaufene Sperre löscht nichts und sperrt nicht");
        exec("SELECT auth.set_ban('" + idOf(handle) + "', now() + interval '1 hour')");
        assertFalse(b2.loggedIn());
        assertEquals("0", one("SELECT count(*) FROM auth.sessions"));
    }

    @Test
    void banViaColumnOnlyKillsSessionAtResolver() throws Exception {
        start(true);
        String handle = user();
        Browser b = new Browser();
        b.login(handle, PW);
        // Auch eine Sperre direkt in der Spalte (ohne Port) wirkt sofort: der Resolver prüft banned_until selbst.
        exec("UPDATE auth.users SET banned_until = now() + interval '1 day'");
        assertFalse(b.loggedIn());
        exec("UPDATE auth.users SET banned_until = NULL");
        assertTrue(b.loggedIn());
    }

    @Test
    void notVerifiedGetsNoSessionAndOneMailPerHour() throws Exception {
        start(true);
        String handle = user();
        exec("UPDATE auth.users SET verified_at = NULL WHERE handle = '" + handle + "'");
        Browser b = new Browser();
        // Die Registrierung hat eine Verify-Mail geschickt, sie zählt als erste.
        waitForMails(handle + "@example.org", "bestätige", 1);
        HttpResponse<String> r = b.login(handle, PW);
        assertEquals(403, r.statusCode());
        assertEquals("auth.not_verified", code(r));
        assertNull(b.cookie("yb_session"));
        assertNull(b.cookie("yb_device"));
        waitForMails(handle + "@example.org", "bestätige", 2);
        assertEquals("auth.not_verified", code(b.login(handle, PW)));
        // Registrierung (1) + erneute Mail (1): das Token entsteht in derselben tx wie der Mail-Job.
        assertEquals("2", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'verify'"), "höchstens eine erneute Mail pro Stunde");
        // Mit falschem Passwort: bad_credentials, keine Info.
        assertEquals("auth.bad_credentials", code(b.login(handle, "wrong password 123")));
    }

    // ---- Rate-Limits ----

    @Test
    void ipRateLimitAfter20AttemptsEvenForDifferentAccounts() throws Exception {
        start(true);
        Browser b = new Browser();
        String ip = "203.0.113.7";
        for (int i = 0; i < 20; i++) {
            assertEquals(401, b.post("/login", Map.of("login", "nobody_" + i, "password", "whatever password"), ip).statusCode(), "Versuch " + i);
        }
        HttpResponse<String> r = b.post("/login", Map.of("login", "nobody_next", "password", "whatever password"), ip);
        assertEquals(429, r.statusCode());
        assertEquals("auth.rate_limited", code(r));
        // Andere IP geht weiter.
        assertEquals(401, b.login("nobody_next", "whatever password").statusCode());
        // IPv6: dasselbe /64 teilt das Limit.
        for (int i = 0; i < 20; i++) {
            b.post("/login", Map.of("login", "v6_" + i, "password", "whatever password"), "2001:db8:1:2:0:0:0:" + (i + 1));
        }
        assertEquals(429, b.post("/login", Map.of("login", "v6_x", "password", "whatever password"), "2001:db8:1:2:aaaa:0:0:9").statusCode());
        assertEquals(401, b.post("/login", Map.of("login", "v6_x", "password", "whatever password"), "2001:db8:1:3:0:0:0:1").statusCode());
    }

    @Test
    void accountRateLimitAfter5AttemptsEvenWithCorrectPassword() throws Exception {
        start(true);
        String handle = user();
        Browser b = new Browser();
        for (int i = 0; i < 5; i++) {
            assertEquals(401, b.login(handle, "wrong password " + i).statusCode(), "Versuch " + i);
        }
        HttpResponse<String> r = b.login(handle, PW);
        assertEquals(429, r.statusCode());
        assertEquals("auth.rate_limited", code(r));
        assertFalse(b.loggedIn());
        // Login per E-Mail ist derselbe Account.
        assertEquals(429, b.login(handle + "@example.org", PW).statusCode());
        // Ein anderer Account ist nicht betroffen.
        assertEquals(303, b.login(user(), PW).statusCode());
        // Auch unbekannte Eingaben zählen pro Eingabe (gleiche Antwortform).
        for (int i = 0; i < 5; i++) {
            assertEquals(401, b.login("ghost", "whatever password").statusCode());
        }
        assertEquals(429, b.login("GHOST", "whatever password").statusCode());
    }

    // ---- Session ----

    @Test
    void sessionTokenChangesAtEveryLoginAndForeignTokenIsNeverAdopted() throws Exception {
        start(true);
        String handle = user();
        Browser b = new Browser();
        assertEquals(303, b.login(handle, PW).statusCode());
        String first = b.cookie("yb_session");
        assertEquals(303, b.login(handle, PW).statusCode());
        String second = b.cookie("yb_session");
        assertNotEquals(first, second);
        assertEquals("1", one("SELECT count(*) FROM auth.sessions"), "die alte Session des Browsers ist gelöscht");
        Browser old = new Browser();
        old.jar.put("yb_session", first);
        assertFalse(old.loggedIn());

        // Fixation: ein vom Angreifer vorgegebenes (gültig geformtes) Token wird nie übernommen.
        String planted = Tokens.generate();
        Browser victim = new Browser();
        victim.jar.put("yb_session", planted);
        assertEquals(303, victim.login(handle, PW).statusCode());
        assertNotEquals(planted, victim.cookie("yb_session"));
        Browser attacker = new Browser();
        attacker.jar.put("yb_session", planted);
        assertFalse(attacker.loggedIn());
        assertNull(one("SELECT 1 FROM auth.sessions WHERE token_hash = decode('"
                + java.util.HexFormat.of().formatHex(Tokens.hash(planted)) + "', 'hex')"));
        // Müll im Cookie ist anonym, kein Fehler.
        Browser junk = new Browser();
        junk.jar.put("yb_session", "not-a-token");
        assertFalse(junk.loggedIn());
        assertEquals(200, junk.getHtml("/").statusCode());
    }

    @Test
    void thirdDeviceEvictsOldestAndShowsDeviceRemovedPage() throws Exception {
        start(true);
        String handle = user();
        Browser d1 = new Browser();
        Browser d2 = new Browser();
        Browser d3 = new Browser();
        assertEquals(303, d1.login(handle, PW).statusCode());
        assertEquals(303, d2.login(handle, PW).statusCode());
        // d2 zuletzt benutzt, d1 am längsten nicht: d1 fliegt raus.
        exec("UPDATE auth.sessions SET last_seen_at = now() - interval '1 minute' WHERE device_id = (SELECT id FROM auth.devices ORDER BY created_at LIMIT 1)");
        HttpResponse<String> r = d3.login(handle, PW);
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("id=\"auth-device-removed\""), r.body());
        assertTrue(r.body().contains("href=\"/\""), r.body());
        assertNotNull(d3.cookie("yb_session"));
        assertTrue(d3.loggedIn());
        assertTrue(d2.loggedIn());
        assertFalse(d1.loggedIn());
        assertEquals("2", one("SELECT count(DISTINCT device_id) FROM auth.sessions"));
        assertEquals("3", one("SELECT count(*) FROM auth.devices"), "das Gerät selbst bleibt (bestätigt), nur die Sessions gehen");
    }

    @Test
    void resolverRejectsExpiredUnconfirmedDeviceAndDeletedUser() throws Exception {
        start(true);
        String handle = user();
        Browser b = new Browser();
        b.login(handle, PW);
        assertTrue(b.loggedIn());

        exec("UPDATE auth.sessions SET expires_at = now() - interval '1 second'");
        assertFalse(b.loggedIn());
        exec("UPDATE auth.sessions SET expires_at = now() + interval '1 day'");
        assertTrue(b.loggedIn());

        exec("UPDATE auth.devices SET confirmed_at = NULL");
        assertFalse(b.loggedIn());
        exec("UPDATE auth.devices SET confirmed_at = now()");
        assertTrue(b.loggedIn());

        exec("UPDATE auth.users SET deleted_at = now()");
        assertFalse(b.loggedIn());
        exec("UPDATE auth.users SET deleted_at = NULL");
        assertTrue(b.loggedIn());
    }

    @Test
    void sessionIsExtendedAtMostEveryFiveMinutes() throws Exception {
        start(true);
        String handle = user();
        Browser b = new Browser();
        b.login(handle, PW);
        exec("UPDATE auth.sessions SET last_seen_at = now() - interval '1 minute', expires_at = now() + interval '10 days'");
        String lastSeen = one("SELECT last_seen_at::text FROM auth.sessions");
        String expires = one("SELECT expires_at::text FROM auth.sessions");
        assertTrue(b.loggedIn());
        assertEquals(lastSeen, one("SELECT last_seen_at::text FROM auth.sessions"), "unter 5 min: keine Änderung");
        assertEquals(expires, one("SELECT expires_at::text FROM auth.sessions"));

        exec("UPDATE auth.sessions SET last_seen_at = now() - interval '6 minutes', expires_at = now() + interval '10 days'");
        assertTrue(b.loggedIn());
        assertEquals("t", one("SELECT (last_seen_at > now() - interval '1 minute')::text FROM auth.sessions").substring(0, 1));
        assertEquals("t", one("SELECT (expires_at > now() + interval '29 days')::text FROM auth.sessions").substring(0, 1));
        assertEquals("t", one("SELECT (last_seen_at > now() - interval '1 minute')::text FROM auth.devices").substring(0, 1));
    }

    @Test
    void logoutDeletesSessionAndClearsCookie() throws Exception {
        start(true);
        String handle = user();
        Browser b = new Browser();
        b.login(handle, PW);
        String session = b.cookie("yb_session");
        HttpResponse<String> form = b.get("/logout");
        assertEquals(200, form.statusCode());
        assertTrue(form.body().contains("method=\"post\"") && form.body().contains("action=\"/logout\""), form.body());
        assertTrue(b.loggedIn(), "GET ändert nichts");

        HttpResponse<String> r = b.post("/logout", Map.of(), freshIp());
        assertEquals(303, r.statusCode());
        assertEquals("/", r.headers().firstValue("Location").orElse(""));
        assertEquals("yb_session=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax",
                r.headers().allValues("set-cookie").stream().filter(s -> s.startsWith("yb_session=")).findFirst().orElseThrow());
        assertEquals("0", one("SELECT count(*) FROM auth.sessions"));
        // Das alte Token ist tot, auch wenn jemand es noch hat.
        Browser replay = new Browser();
        replay.jar.put("yb_session", session);
        assertFalse(replay.loggedIn());
        // Gerät bleibt bekannt.
        assertNotNull(b.cookie("yb_device"));
        // Logout ohne Session geht auch.
        assertEquals(303, new Browser().post("/logout", Map.of(), freshIp()).statusCode());
    }

    @Test
    void postRoutesNeedOrigin() throws Exception {
        start(true);
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + "/login"))
                .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/problem+json")
                .POST(HttpRequest.BodyPublishers.ofString("login=a&password=b")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, r.statusCode());
    }

    // ---- Navigation ----

    @Test
    void guestNavOnlyWithoutPrincipalAndLogoutOnlyWithPrincipal() throws Exception {
        start(true);
        String handle = user();
        Browser b = new Browser();
        String anon = b.home();
        assertTrue(anon.contains("href=\"/login\"") && anon.contains("href=\"/register\""), anon);
        assertFalse(anon.contains("href=\"/logout\""), anon);

        b.login(handle, PW);
        String in = b.home();
        assertTrue(in.contains("href=\"/logout\""), in);
        assertFalse(in.contains("href=\"/login\"") || in.contains("href=\"/register\""), in);
    }

    // ---- DB ----

    @Test
    void dbPortsWorkAndAreOwnerOnly() throws Exception {
        start(true);
        String handle = user();
        String id = idOf(handle);
        assertEquals("user", one("SELECT auth.role_of('" + id + "')"));
        assertNull(one("SELECT auth.role_of('" + UUID.randomUUID() + "')"));
        exec("UPDATE auth.users SET deleted_at = now() WHERE id = '" + id + "'");
        assertNull(one("SELECT auth.role_of('" + id + "')"));
        exec("UPDATE auth.users SET deleted_at = NULL WHERE id = '" + id + "'");

        Browser b = new Browser();
        b.login(handle, PW);
        assertEquals("1", one("SELECT count(*) FROM auth.sessions"));
        exec("SELECT auth.revoke_sessions('" + id + "')");
        assertEquals("0", one("SELECT count(*) FROM auth.sessions"));

        // SECURITY DEFINER, fester search_path, nicht für PUBLIC.
        assertEquals("3", one("SELECT count(*) FROM pg_proc p WHERE p.pronamespace = 'auth'::regnamespace AND p.prosecdef "
                + "AND p.proname IN ('set_ban', 'revoke_sessions', 'role_of') AND p.proconfig IS NOT NULL "
                + "AND p.proconfig @> ARRAY['search_path=pg_catalog, auth, pg_temp']"));
        assertEquals("0", one("SELECT count(*) FROM pg_proc p WHERE p.pronamespace = 'auth'::regnamespace AND p.prosecdef "
                + "AND (p.proacl IS NULL OR has_function_privilege('public', p.oid, 'EXECUTE'))"));
        assertEquals("yb_migrator", one("SELECT pg_get_userbyid(proowner) FROM pg_proc WHERE proname = 'set_ban'"));
        // Das Modul darf role und Sperre nicht selbst ändern, auch nicht das Geräte-Token oder die Session-Zuordnung.
        for (String col : List.of("auth.users:banned_until", "auth.devices:token_hash", "auth.devices:user_id",
                "auth.sessions:token_hash", "auth.sessions:user_id", "auth.sessions:device_id", "auth.tokens:token_hash",
                "auth.tokens:device_id", "auth.credentials:user_id")) {
            String[] p = col.split(":");
            assertEquals("f", one("SELECT has_column_privilege('auth', '" + p[0] + "', '" + p[1] + "', 'UPDATE')"), col);
        }
        // role darf das Modul ändern (Admin vergeben), Owner-Wechsel sperrt ein Trigger (siehe AuthAccountTest).
        assertEquals("t", one("SELECT has_column_privilege('auth', 'auth.users', 'role', 'UPDATE')"));
        assertEquals("t", one("SELECT has_column_privilege('auth', 'auth.devices', 'confirmed_at', 'UPDATE')"));
        assertEquals("t", one("SELECT has_column_privilege('auth', 'auth.sessions', 'expires_at', 'UPDATE')"));
        assertEquals("t", one("SELECT has_column_privilege('auth', 'auth.tokens', 'used_at', 'UPDATE')"));
    }

    @Test
    void startSessionRejectsForeignOrUnconfirmedDevice() throws Exception {
        start(false);
        String a = user();
        String b = user();
        Browser ba = new Browser();
        ba.login(a, PW);
        ba.post("/device/confirm", Map.of("token", deviceToken(deviceMail(a + "@example.org", 1))), freshIp());
        Browser bb = new Browser();
        bb.login(b, PW);
        String devA = one("SELECT id FROM auth.devices WHERE user_id = '" + idOf(a) + "'");
        String devB = one("SELECT id FROM auth.devices WHERE user_id = '" + idOf(b) + "'");
        // Unbestätigtes Gerät und fremdes Gerät: Fehler, nichts geschrieben.
        assertThrows(java.sql.SQLException.class, () -> exec("SELECT auth.start_session('" + idOf(b) + "', '" + devB
                + "', '\\x00'::bytea, interval '1 day')"));
        assertThrows(java.sql.SQLException.class, () -> exec("SELECT auth.start_session('" + idOf(b) + "', '" + devA
                + "', '\\x00'::bytea, interval '1 day')"));
        assertEquals("1", one("SELECT count(*) FROM auth.sessions"));
    }

    // ---- Logs, GDPR ----

    @Test
    void logsContainNoPasswordsTokensOrEmails() throws Exception {
        start(false);
        String handle = user();
        Browser b = new Browser();
        b.login(handle, "wrong password 123");
        b.login(handle, PW);
        String token = deviceToken(deviceMail(handle + "@example.org", 1));
        b.post("/device/confirm", Map.of("token", token), freshIp());
        String session = b.cookie("yb_session");
        String device = b.cookie("yb_device");
        b.post("/logout", Map.of(), freshIp());
        for (ILoggingEvent e : new ArrayList<>(allLogs.list)) {
            if (e.getLoggerName().equals("yb.mail.dev")) {
                continue;
            }
            String m = e.getFormattedMessage() + (e.getThrowableProxy() == null ? "" : e.getThrowableProxy().getMessage());
            for (String secret : List.of(PW, "wrong password 123", token, session, device, handle + "@example.org")) {
                assertFalse(m.contains(secret), e.getLoggerName() + ": " + m);
            }
        }
    }

    @Test
    void gdprExportListsDevicesWithoutTokens() throws Exception {
        start(false);
        String handle = user();
        Browser b = new Browser();
        b.login(handle, PW);
        UUID id = UUID.fromString(idOf(handle));
        JsonNode out;
        try (Connection c = superuser()) {
            out = new AuthGdpr(crypto()).export(id, c);
        }
        assertEquals(handle, out.path("handle").asText());
        JsonNode devices = out.path("devices");
        assertEquals(1, devices.size());
        JsonNode d = devices.get(0);
        assertTrue(d.has("label") && d.has("created_at") && d.has("last_seen_at") && d.has("confirmed_at"), d.toString());
        assertTrue(d.path("confirmed_at").isNull());
        assertFalse(out.toString().contains(b.cookie("yb_device")));
        assertFalse(out.toString().contains("token_hash"));
        // Das Gerät der anderen User taucht nicht auf.
        String other = user();
        new Browser().login(other, PW);
        try (Connection c = superuser()) {
            assertEquals(1, new AuthGdpr(crypto()).export(id, c).path("devices").size());
        }
    }

    @Test
    void purgeExpiredRemovesOnlyStaleRows() throws Exception {
        start(false);
        String handle = user();
        Browser b = new Browser();
        b.login(handle, PW);
        exec("UPDATE auth.devices SET created_at = now() - interval '8 days'");
        exec("UPDATE auth.tokens SET expires_at = now() - interval '2 days' WHERE purpose = 'device'");
        try (Connection c = superuser()) {
            Accounts.purgeExpired(c);
        }
        assertEquals("0", one("SELECT count(*) FROM auth.devices"));
        assertEquals("0", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'device'"));
        assertEquals("1", one("SELECT count(*) FROM auth.users"));
    }

    // ---- Review-Fixes ----

    @Test
    void accountLimitCountsOnlyFailuresAndConfirmedDeviceBypassesIt() throws Exception {
        start(true);
        String handle = user();
        Browser owner = new Browser();
        assertEquals(303, owner.login(handle, PW).statusCode());
        // Erfolgreiche Logins zählen nicht: mehr als 5 gehen durch.
        for (int i = 0; i < 7; i++) {
            assertEquals(303, owner.login(handle, PW).statusCode(), "Login " + i);
        }
        // Ein Fremder sperrt mit 5 Fehlversuchen alle Anmeldungen ohne Gerät...
        Browser attacker = new Browser();
        for (int i = 0; i < 5; i++) {
            assertEquals(401, attacker.login(handle, "wrong password " + i).statusCode());
        }
        assertEquals(429, new Browser().login(handle, PW).statusCode());
        // ... aber nicht den Inhaber auf seinem bestätigten Gerät, mit richtigem und falschem Passwort.
        assertEquals(303, owner.login(handle, PW).statusCode());
        assertEquals(401, owner.login(handle, "wrong password x").statusCode());
        // Ein Cookie eines Geräts eines anderen Users hilft nicht.
        String other = user();
        Browser otherB = new Browser();
        assertEquals(303, otherB.login(other, PW).statusCode());
        Browser mixed = new Browser();
        mixed.jar.put("yb_device", otherB.cookie("yb_device"));
        assertEquals(429, mixed.login(handle, PW).statusCode());
        // Das IP-Limit gilt weiter, auch mit Gerät.
        String ip = "198.51.100.9";
        for (int i = 0; i < 20; i++) {
            owner.post("/login", Map.of("login", handle, "password", PW), ip);
        }
        assertEquals(429, owner.post("/login", Map.of("login", handle, "password", PW), ip).statusCode());
    }

    @Test
    void parallelWrongPasswordsCannotOutrunTheAccountLimit() throws Exception {
        start(true);
        String handle = user();
        // 10 parallele Fehlversuche aus verschiedenen Browsern (eigene IPs): Der Versuch wird vor dem Hash reserviert,
        // also kommen höchstens 5 bis zur Passwortprüfung, der Rest bekommt 429.
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(10);
        try {
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            List<java.util.concurrent.Future<Integer>> fs = new java.util.ArrayList<>();
            for (int i = 0; i < 10; i++) {
                int n = i;
                Browser b = new Browser();
                fs.add(pool.submit(() -> {
                    go.await();
                    return b.login(handle, "wrong password " + n).statusCode();
                }));
            }
            go.countDown();
            int unauthorized = 0;
            int limited = 0;
            for (java.util.concurrent.Future<Integer> f : fs) {
                int st = f.get(120, java.util.concurrent.TimeUnit.SECONDS);
                if (st == 401) {
                    unauthorized++;
                } else if (st == 429) {
                    limited++;
                } else {
                    // 503 nur, wenn die Hash-Semaphore auf einem langsamen Runner voll ist; der Versuch bleibt gezählt.
                    assertEquals(503, st);
                }
            }
            assertTrue(unauthorized <= 5, "höchstens 5 Versuche erreichen die Passwortprüfung: " + unauthorized);
            assertEquals(5, limited, "die übrigen 5 werden vor dem Hash abgewiesen");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void cookieNamesAreHostPrefixedOutsideDev() {
        Cookies prod = new Cookies(true);
        assertEquals("__Host-yb_session", prod.sessionName());
        assertEquals("__Host-yb_device", prod.deviceName());
        // __Host- verlangt Secure, Path=/ und kein Domain-Attribut.
        String h = prod.header(prod.sessionName(), "T", Cookies.SESSION_MAX_AGE);
        assertTrue(h.startsWith("__Host-yb_session=T;") && h.contains("; Secure") && h.contains("; Path=/")
                && !h.toLowerCase().contains("domain"), h);
        Cookies dev = new Cookies(false);
        assertEquals("yb_session", dev.sessionName());
        assertEquals("yb_device", dev.deviceName());
    }

    @Test
    void sessionHasAbsoluteLifetimeOf90Days() throws Exception {
        start(true);
        String handle = user();
        Browser b = new Browser();
        b.login(handle, PW);
        assertTrue(b.loggedIn());
        exec("UPDATE auth.sessions SET created_at = now() - interval '91 days', expires_at = now() + interval '20 days'");
        assertFalse(b.loggedIn(), "älter als 90 Tage, obwohl expires_at in der Zukunft liegt");

        // Knapp unter 90 Tagen: gültig, die Verlängerung geht höchstens bis created_at + 90 Tage.
        exec("UPDATE auth.sessions SET created_at = now() - interval '89 days', expires_at = now() + interval '1 hour', "
                + "last_seen_at = now() - interval '10 minutes'");
        assertTrue(b.loggedIn());
        assertEquals("t", one("SELECT (expires_at > now() + interval '23 hours' AND expires_at <= created_at + interval '90 days')::text "
                + "FROM auth.sessions").substring(0, 1));
        assertEquals("t", one("SELECT (expires_at < now() + interval '2 days')::text FROM auth.sessions").substring(0, 1));
    }

    @Test
    void startSessionRechecksUserStateAndKeepsOneSessionPerDevice() throws Exception {
        start(true);
        String handle = user();
        String id = idOf(handle);
        Browser b = new Browser();
        b.login(handle, PW);
        String dev = one("SELECT id FROM auth.devices");
        String call = "SELECT auth.start_session('" + id + "', '" + dev + "', '\\x01'::bytea, interval '1 day')";

        // Ein Gerät hat höchstens eine Session: die Login-Session ist ersetzt.
        exec(call);
        exec(call.replace("\\x01", "\\x02"));
        assertEquals("1", one("SELECT count(*) FROM auth.sessions WHERE device_id = '" + dev + "'"));
        assertFalse(b.loggedIn(), "die alte Session des Geräts ist weg");

        exec("UPDATE auth.users SET banned_until = now() + interval '1 hour'");
        assertEquals("YB001", sqlState(call));
        exec("UPDATE auth.users SET banned_until = now() - interval '1 hour', verified_at = NULL");
        assertEquals("YB002", sqlState(call));
        exec("UPDATE auth.users SET verified_at = now(), deleted_at = now()");
        assertEquals("YB003", sqlState(call));
        assertEquals("YB003", sqlState("SELECT auth.start_session('" + UUID.randomUUID() + "', '" + dev
                + "', '\\x01'::bytea, interval '1 day')"));
        exec("UPDATE auth.users SET deleted_at = NULL");
        exec(call);

        // Abbildung auf die Antworten des Logins.
        assertEquals("auth.banned", Login.sessionError(new yb.kernel.db.DbException("x", new java.sql.SQLException("m", "YB001"))).code());
        assertEquals("auth.not_verified", Login.sessionError(new RuntimeException(new java.sql.SQLException("m", "YB002"))).code());
        assertEquals("auth.bad_credentials", Login.sessionError(new java.sql.SQLException("m", "YB003")).code());
        assertNull(Login.sessionError(new java.sql.SQLException("m", "23505")));
        assertNull(Login.sessionError(new RuntimeException("x")));
    }

    private String sqlState(String sql) throws Exception {
        try {
            exec(sql);
            return null;
        } catch (java.sql.SQLException e) {
            return e.getSQLState();
        }
    }

    @Test
    void presentedSessionIsAlwaysDropped() throws Exception {
        start(false);
        String handle = user();
        Browser b = new Browser();
        b.login(handle, PW);
        b.post("/device/confirm", Map.of("token", deviceToken(deviceMail(handle + "@example.org", 1))), freshIp());
        String session = b.cookie("yb_session");
        assertTrue(sessionAlive(session));

        // Falsches Passwort mit gültiger Session: die Session ist danach weg.
        assertEquals(401, b.login(handle, "wrong password 1").statusCode());
        assertFalse(sessionAlive(session));

        // Neue Session, dann Login auf einem unbestätigten (neuen) Gerät: auch sie fällt weg.
        assertEquals(303, b.login(handle, PW).statusCode());
        String session2 = b.cookie("yb_session");
        assertTrue(sessionAlive(session2));
        b.jar.remove("yb_device");
        assertEquals(200, b.login(handle, PW).statusCode());
        assertFalse(sessionAlive(session2));
    }

    private boolean sessionAlive(String token) throws Exception {
        return one("SELECT 1 FROM auth.sessions WHERE token_hash = decode('"
                + java.util.HexFormat.of().formatHex(Tokens.hash(token)) + "', 'hex')") != null;
    }

    @Test
    void moduleRoleCannotChangeRoleOrBanButCanLockRow() throws Exception {
        start(true);
        user();
        try (Connection c = module("auth"); Statement s = c.createStatement()) {
            for (String sql : List.of("UPDATE auth.users SET role = 'owner'", "UPDATE auth.users SET banned_until = now()",
                    "UPDATE auth.users SET created_at = now()", "UPDATE auth.devices SET token_hash = '\\x00'",
                    "UPDATE auth.sessions SET user_id = user_id")) {
                assertThrows(java.sql.SQLException.class, () -> s.execute(sql), sql);
            }
            s.execute("SELECT 1 FROM auth.users FOR UPDATE");
        }
        assertEquals("f", one("SELECT has_table_privilege('auth', 'auth.users', 'UPDATE')"));
    }

    @Test
    void tokenPagesAndTheirErrorsAreNeverCached() throws Exception {
        start(true);
        Browser b = new Browser();
        for (String path : List.of("/device/confirm?token=abc", "/verify?token=abc")) {
            HttpResponse<String> r = b.get(path);
            assertEquals(200, r.statusCode());
            assertTrue(r.headers().firstValue("Cache-Control").orElse("").contains("no-store"), path);
        }
        for (String path : List.of("/device/confirm", "/verify")) {
            HttpResponse<String> r = b.post(path, Map.of("token", "nope"), freshIp());
            assertEquals(400, r.statusCode());
            assertTrue(r.headers().firstValue("Cache-Control").orElse("").contains("no-store"), path);
        }
        String handle = user();
        HttpResponse<String> bad = b.login(handle, "wrong password 1");
        assertTrue(bad.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        HttpResponse<String> ok = b.login(handle, PW);
        assertTrue(ok.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
    }
}
