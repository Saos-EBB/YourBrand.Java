package yb.mod.auth;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
import yb.kernel.gdpr.GdprHook;
import yb.kernel.gdpr.GdprService;
import yb.kernel.http.Access;
import yb.kernel.http.Http;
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
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Passwort-Reset, Konto-Seite, DSGVO, Admin (Vertrag PR C, Handoff 12).
 *
 * Annahmen: Mandant {@code dev}; E-Mail eines Users ist {@code lower(handle)@example.org}; Mails über LogMail
 * ({@code yb.mail.dev}, Zeile enthält " an <to>," und den Link); der Löschjob läuft mit den
 * Standard-Intervallen (Wartezeit bis 30 s); {@code legal} ist hier eine Attrappe mit GdprHook (Export liefert die
 * Einwilligungen, Delete merkt sich die Option); der zweite Löschlauf entsteht über {@code GdprService}.
 */
class AuthAccountSpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PW = "correct horse battery";
    private static final String NEW_PW = "brand new password 42";
    private static final String PROBLEM = "application/problem+json";
    private static final Pattern SETUP_URL = Pattern.compile("/register\\?setup=([A-Za-z0-9_-]+)");

    static final AtomicReference<ModuleContext> LEGAL_CTX = new AtomicReference<>();
    static final List<Boolean> LEGAL_DELETES = new CopyOnWriteArrayList<>();

    /** Ersatz für mod-legal mit GDPR-Hook. */
    static final class LegalWithHook implements Module {
        @Override
        public String name() {
            return "legal";
        }

        @Override
        public Set<String> dbPorts() {
            return Set.of("legal.current_versions()", "legal.record_consent(uuid, text[])");
        }

        @Override
        public void start(ModuleContext ctx) {
            LEGAL_CTX.set(ctx);
            ctx.gdpr(new GdprHook() {
                @Override
                public JsonNode export(UUID user, Connection c) throws SQLException {
                    ArrayNode out = JSON.createArrayNode();
                    try (var p = c.prepareStatement("SELECT kind, version FROM legal.consents WHERE user_id = ? ORDER BY kind")) {
                        p.setObject(1, user);
                        try (ResultSet rs = p.executeQuery()) {
                            while (rs.next()) {
                                out.addObject().put("kind", rs.getString(1)).put("version", rs.getInt(2));
                            }
                        }
                    }
                    return out;
                }

                @Override
                public void delete(UUID user, DeleteOptions opts, Connection c) {
                    LEGAL_DELETES.add(opts.deleteOwnContent());
                }
            });
        }
    }

    static final class Probe implements Module {
        @Override
        public String name() {
            return "probe";
        }

        @Override
        public void start(ModuleContext ctx) {
            ctx.route(HandlerType.GET, "/probe/me", RouteClass.LIGHT, Access.USER, c -> {
                var p = Http.requirePrincipal(c);
                c.json(Map.of("userId", p.userId().toString(), "roles", new TreeSet<>(p.roles())));
            });
            ctx.route(HandlerType.GET, "/probe/admin", RouteClass.LIGHT, Access.role("admin"),
                    c -> c.json(Map.of("ok", true)));
        }
    }

    Kernel kernel;
    HttpClient http;
    ListAppender<ILoggingEvent> mails;
    ListAppender<ILoggingEvent> setupLog;
    Level setupLevel;
    final AtomicInteger ipCounter = new AtomicInteger(1);

    @BeforeEach
    void reset() throws Exception {
        resetDb();
        LEGAL_DELETES.clear();
        http = HttpClient.newHttpClient();
        mails = new ListAppender<>();
        mails.start();
        Logger l = (Logger) LoggerFactory.getLogger("yb.mail.dev");
        l.setLevel(Level.INFO);
        l.addAppender(mails);
        setupLog = new ListAppender<>();
        setupLog.start();
        Logger s = (Logger) LoggerFactory.getLogger("yb.mod.auth.setup");
        setupLevel = s.getLevel();
        s.setLevel(Level.WARN);
        s.addAppender(setupLog);
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
        ((Logger) LoggerFactory.getLogger("yb.mail.dev")).detachAppender(mails);
        Logger s = (Logger) LoggerFactory.getLogger("yb.mod.auth.setup");
        s.detachAppender(setupLog);
        s.setLevel(setupLevel);
    }

    private void start(boolean trustDevices) throws Exception {
        TenantConfig base = tenant("dev", List.of("legal", "auth", "probe"));
        Map<String, JsonNode> cfg = new LinkedHashMap<>();
        cfg.put("auth", JSON.readTree("{\"leakCheck\":false,\"devTrustNewDevices\":" + trustDevices + "}"));
        TenantConfig t = new TenantConfig(base.slug(), base.name(),
                new TenantConfig.Http(0, 1024 * 1024, base.http().limits(), List.of(ORIGIN), List.of("127.0.0.1", "::1")),
                base.db(), base.jobs(), base.ws(), base.texts(), base.modules(), cfg,
                new TenantConfig.Mail("log", "noreply@localhost"), null);
        kernel = TestKernel.start(t, secrets(), crypto(), null,
                List.<Module>of(new LegalWithHook(), new AuthModule(), new Probe()));
    }

    private void startDefault() throws Exception {
        start(true);
    }

    private String freshIp() {
        return "10.3." + (ipCounter.get() / 250) + "." + (ipCounter.getAndIncrement() % 250 + 1);
    }

    // ---- HTTP-Helfer ----

    final class Browser {
        final Map<String, String> jar = new LinkedHashMap<>();
        String ip = freshIp();
        String userAgent = "TestBrowser/1.0";

        HttpResponse<String> get(String path) throws Exception {
            return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path)), null,
                    HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<byte[]> getBytes(String path) throws Exception {
            return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path)), null,
                    HttpResponse.BodyHandlers.ofByteArray());
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder b = new StringBuilder();
            for (var e : form.entrySet()) {
                if (b.length() > 0) {
                    b.append('&');
                }
                b.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                        .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
            return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                    .header("Content-Type", "application/x-www-form-urlencoded").header("Origin", ORIGIN), b.toString(),
                    HttpResponse.BodyHandlers.ofString());
        }

        private <T> HttpResponse<T> send(HttpRequest.Builder b, String body, HttpResponse.BodyHandler<T> h) throws Exception {
            b.header("X-Forwarded-For", ip).header("Accept", PROBLEM + ", text/html;q=0.1")
                    .header("User-Agent", userAgent);
            if (!jar.isEmpty()) {
                StringBuilder c = new StringBuilder();
                for (var e : jar.entrySet()) {
                    if (c.length() > 0) {
                        c.append("; ");
                    }
                    c.append(e.getKey()).append('=').append(e.getValue());
                }
                b.header("Cookie", c.toString());
            }
            if (body != null) {
                b.POST(HttpRequest.BodyPublishers.ofString(body));
            }
            HttpResponse<T> r = http.send(b.build(), h);
            for (String sc : r.headers().allValues("Set-Cookie")) {
                String nv = sc.substring(0, sc.indexOf(';') < 0 ? sc.length() : sc.indexOf(';'));
                String name = nv.substring(0, nv.indexOf('='));
                String value = nv.substring(nv.indexOf('=') + 1);
                if ("0".equals(attrs(sc).get("max-age"))) {
                    jar.remove(name);
                } else {
                    jar.put(name, value);
                }
            }
            return r;
        }

        HttpResponse<String> login(String login, String pw) throws Exception {
            return post("/login", Map.of("login", login, "password", pw));
        }

        HttpResponse<String> probe() throws Exception {
            return get("/probe/me");
        }
    }

    private static Map<String, String> attrs(String setCookie) {
        Map<String, String> m = new LinkedHashMap<>();
        String[] parts = setCookie.split(";");
        for (int i = 1; i < parts.length; i++) {
            String p = parts[i].strip();
            int eq = p.indexOf('=');
            m.put((eq < 0 ? p : p.substring(0, eq)).toLowerCase(java.util.Locale.ROOT), eq < 0 ? "" : p.substring(eq + 1));
        }
        return m;
    }

    private static String setCookie(HttpResponse<?> r, String name) {
        return r.headers().allValues("Set-Cookie").stream().filter(s -> s.startsWith(name + "=")).findFirst().orElse(null);
    }

    private JsonNode json(HttpResponse<String> r) throws Exception {
        return JSON.readTree(r.body());
    }

    private String code(HttpResponse<String> r) throws Exception {
        return json(r).path("code").asText();
    }

    private void assertError(HttpResponse<String> r, int status, String code) throws Exception {
        assertEquals(status, r.statusCode(), r.body());
        assertEquals(code, code(r), r.body());
    }

    private String one(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? (rs.getObject(1) instanceof Boolean bo ? bo.toString() : rs.getString(1)) : null;
        }
    }

    private void exec(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    /** Wartet (max. 30 s), bis die Abfrage den erwarteten Wert liefert. */
    private void await(String sql, String expected) throws Exception {
        long end = System.currentTimeMillis() + 30_000;
        String last = null;
        while (System.currentTimeMillis() < end) {
            last = one(sql);
            if (expected.equals(last)) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("erwartet " + expected + " war " + last + " für " + sql);
    }

    private List<String> mails(String to, String marker, int expected) throws Exception {
        long end = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < end) {
            List<String> out = new ArrayList<>();
            for (ILoggingEvent e : new ArrayList<>(mails.list)) {
                String m = e.getFormattedMessage();
                if (m.contains(" an " + to + ",") && m.contains(marker)) {
                    out.add(m);
                }
            }
            if (out.size() >= expected) {
                return out;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("keine Mail an " + to + " mit " + marker);
    }

    private long mailCount(String to, String marker) {
        return new ArrayList<>(mails.list).stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains(" an " + to + ",") && m.contains(marker)).count();
    }

    private static String token(String mail, String path) {
        Matcher m = Pattern.compile(Pattern.quote(path) + "\\?token=([A-Za-z0-9_-]+)").matcher(mail);
        assertTrue(m.find(), mail);
        return m.group(1);
    }

    private static String mailOf(String handle) {
        return handle.toLowerCase() + "@example.org";
    }

    /** Registriert über HTTP, verifiziert per SQL. */
    private String user(String handle) throws Exception {
        registerUnverified(handle, null);
        exec("UPDATE auth.users SET verified_at = now() WHERE handle = '" + handle + "'");
        return one("SELECT id FROM auth.users WHERE handle = '" + handle + "'");
    }

    private void registerUnverified(String handle, String setup) throws Exception {
        Map<String, String> f = new LinkedHashMap<>(Map.of("handle", handle, "email", mailOf(handle),
                "password", PW, "consent", "on"));
        if (setup != null) {
            f.put("setup", setup);
        }
        HttpResponse<String> r = new Browser().post("/register", f);
        assertEquals(200, r.statusCode(), r.body());
    }

    /** Owner über das Setup-Token aus dem WARN-Log. */
    private String owner(String handle) throws Exception {
        Matcher m = null;
        for (ILoggingEvent e : new ArrayList<>(setupLog.list)) {
            Matcher x = SETUP_URL.matcher(e.getFormattedMessage());
            if (x.find()) {
                m = x;
            }
        }
        assertNotNull(m, "kein Setup-Token im Log");
        registerUnverified(handle, m.group(1));
        exec("UPDATE auth.users SET verified_at = now() WHERE handle = '" + handle + "'");
        assertEquals("owner", one("SELECT role FROM auth.users WHERE handle = '" + handle + "'"));
        return one("SELECT id FROM auth.users WHERE handle = '" + handle + "'");
    }

    /** Eingeloggter Browser (devTrustNewDevices). */
    private Browser loggedIn(String handle) throws Exception {
        return loggedIn(handle, "TestBrowser/1.0");
    }

    private Browser loggedIn(String handle, String ua) throws Exception {
        Browser b = new Browser();
        b.userAgent = ua;
        HttpResponse<String> r = b.login(handle, PW);
        assertEquals(303, r.statusCode(), r.body());
        assertEquals(200, b.probe().statusCode());
        return b;
    }

    private String requestReset(String email) throws Exception {
        Browser b = new Browser();
        HttpResponse<String> r = b.post("/reset", Map.of("email", email));
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("id=\"auth-reset-sent\""), r.body());
        return r.body();
    }

    private String resetToken(String handle, int n) throws Exception {
        return token(mails(mailOf(handle), "/reset/confirm?token=", n).getLast(), "/reset/confirm");
    }

    // ---- Reset ----

    @Test
    void resetFlowChangesPasswordKillsAllSessionsAndTokenIsSingleUse() throws Exception {
        startDefault();
        String id = user("rita");
        Browser b1 = loggedIn("rita");
        Browser b2 = loggedIn("rita", "Other/2.0");
        assertEquals("2", one("SELECT count(*) FROM auth.sessions WHERE user_id = '" + id + "'"));

        Browser anon = new Browser();
        HttpResponse<String> form = anon.get("/reset");
        assertEquals(200, form.statusCode());
        assertTrue(form.body().contains("name=\"email\""), form.body());
        requestReset(mailOf("rita"));
        String t = resetToken("rita", 1);
        assertEquals(1, mailCount(mailOf("rita"), "/reset/confirm?token="));

        // GET ändert nichts und ist no-store.
        HttpResponse<String> page = anon.get("/reset/confirm?token=" + t);
        assertEquals(200, page.statusCode(), page.body());
        assertTrue(page.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertTrue(page.body().contains("name=\"token\""), page.body());
        assertTrue(page.body().contains(t), page.body());
        assertTrue(page.body().contains("name=\"password\""), page.body());
        assertEquals("0", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'reset' AND used_at IS NOT NULL"));
        assertEquals("2", one("SELECT count(*) FROM auth.sessions WHERE user_id = '" + id + "'"));
        assertEquals(200, b1.probe().statusCode());
        String hashBefore = one("SELECT encode(secret, 'hex') FROM auth.credentials WHERE user_id = '" + id + "'");

        HttpResponse<String> done = anon.post("/reset/confirm", Map.of("token", t, "password", NEW_PW));
        assertEquals(200, done.statusCode(), done.body());
        assertTrue(done.body().contains("id=\"auth-reset-done\""), done.body());
        assertNotEquals(hashBefore, one("SELECT encode(secret, 'hex') FROM auth.credentials WHERE user_id = '" + id + "'"));
        assertEquals("0", one("SELECT count(*) FROM auth.sessions WHERE user_id = '" + id + "'"));
        assertEquals(401, b1.probe().statusCode());
        assertEquals(401, b2.probe().statusCode());
        assertEquals("0", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'reset' AND used_at IS NULL"));

        assertError(new Browser().login("rita", PW), 401, "auth.bad_credentials");
        assertEquals(303, new Browser().login("rita", NEW_PW).statusCode());

        // Token ist verbraucht.
        assertError(anon.post("/reset/confirm", Map.of("token", t, "password", "yet another password 9")), 400,
                "auth.token_invalid");
        assertEquals(303, new Browser().login("rita", NEW_PW).statusCode());
    }

    @Test
    void resetWithInvalidPasswordLeavesTokenUnused() throws Exception {
        startDefault();
        user("rhea");
        requestReset(mailOf("rhea"));
        String t = resetToken("rhea", 1);
        Browser anon = new Browser();
        assertError(anon.post("/reset/confirm", Map.of("token", t, "password", "short")), 400, "auth.password_invalid");
        assertEquals("0", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'reset' AND used_at IS NOT NULL"));
        assertEquals(200, anon.post("/reset/confirm", Map.of("token", t, "password", NEW_PW)).statusCode());
    }

    @Test
    void resetGarbageTokenIsInvalid() throws Exception {
        startDefault();
        assertError(new Browser().post("/reset/confirm", Map.of("token", "A".repeat(43), "password", NEW_PW)), 400,
                "auth.token_invalid");
        assertError(new Browser().post("/reset/confirm", Map.of("token", "garbage", "password", NEW_PW)), 400,
                "auth.token_invalid");
    }

    @Test
    void resetVerifiesAnUnverifiedUser() throws Exception {
        startDefault();
        registerUnverified("uve", null);
        assertNull(one("SELECT verified_at FROM auth.users WHERE handle = 'uve'"));
        requestReset(mailOf("uve"));
        String t = resetToken("uve", 1);
        assertEquals(200, new Browser().post("/reset/confirm", Map.of("token", t, "password", NEW_PW)).statusCode());
        assertNotNull(one("SELECT verified_at FROM auth.users WHERE handle = 'uve'"));
        assertEquals(303, new Browser().login("uve", NEW_PW).statusCode());
    }

    @Test
    void resetUnknownEmailLooksIdenticalAndSendsNoMail() throws Exception {
        startDefault();
        user("known");
        String unknown = requestReset("nobody-here@example.org");
        String known = requestReset(mailOf("known"));
        assertEquals(unknown, known);
        resetToken("known", 1);
        Thread.sleep(1500);
        assertEquals(0, mailCount("nobody-here@example.org", ""));
        assertEquals(1, mailCount(mailOf("known"), "/reset/confirm?token="));
        assertEquals("1", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'reset'"));
    }

    @Test
    void resetRateLimitSixthPerIpIs429() throws Exception {
        startDefault();
        Browser b = new Browser();
        for (int i = 0; i < 5; i++) {
            HttpResponse<String> r = b.post("/reset", Map.of("email", "x" + i + "@example.org"));
            assertEquals(200, r.statusCode(), "Versuch " + i);
        }
        assertError(b.post("/reset", Map.of("email", "x6@example.org")), 429, "auth.rate_limited");
        assertEquals(200, new Browser().post("/reset", Map.of("email", "x7@example.org")).statusCode());
    }

    // ---- Passwort ändern ----

    @Test
    void passwordChangeKeepsCurrentSessionKillsOthers() throws Exception {
        startDefault();
        String id = user("pam");
        Browser b1 = loggedIn("pam");
        Browser b2 = loggedIn("pam", "Other/2.0");

        assertError(b1.post("/account/password", Map.of("old", "not the old one", "password", NEW_PW)), 400,
                "auth.bad_credentials");
        assertEquals(200, b2.probe().statusCode());
        assertError(b1.post("/account/password", Map.of("old", PW, "password", "short")), 400, "auth.password_invalid");
        assertEquals(200, b2.probe().statusCode());

        HttpResponse<String> r = b1.post("/account/password", Map.of("old", PW, "password", NEW_PW));
        assertEquals(303, r.statusCode(), r.body());
        assertEquals("/account", r.headers().firstValue("Location").orElse(null));
        assertEquals(200, b1.probe().statusCode());
        assertEquals(401, b2.probe().statusCode());
        assertEquals("1", one("SELECT count(*) FROM auth.sessions WHERE user_id = '" + id + "'"));
        assertError(new Browser().login("pam", PW), 401, "auth.bad_credentials");
        assertEquals(303, new Browser().login("pam", NEW_PW).statusCode());
    }

    @Test
    void wrongOldPasswordCountsInAccountLimit() throws Exception {
        startDefault();
        user("lim");
        Browser b = loggedIn("lim");
        for (int i = 0; i < 5; i++) {
            assertError(b.post("/account/password", Map.of("old", "wrong password " + i, "password", NEW_PW)), 400,
                    "auth.bad_credentials");
        }
        assertError(b.post("/account/password", Map.of("old", "wrong password x", "password", NEW_PW)), 429,
                "auth.rate_limited");
    }

    // ---- Geräte ----

    @Test
    void deviceLogoutOfOwnOtherDeviceLogsItOutAndNeedsReconfirm() throws Exception {
        start(false);
        user("dev_u");
        Browser b1 = new Browser();
        b1.userAgent = "First/1.0";
        enroll(b1, "dev_u");
        Browser b2 = new Browser();
        b2.userAgent = "Second/1.0";
        enroll(b2, "dev_u");
        assertEquals(200, b1.probe().statusCode());
        assertEquals(200, b2.probe().statusCode());
        String second = one("SELECT id FROM auth.devices WHERE label = 'Second/1.0'");
        assertNotNull(second);

        HttpResponse<String> r = b1.post("/account/devices/" + second + "/logout", Map.of());
        assertEquals(303, r.statusCode(), r.body());
        assertEquals("/account", r.headers().firstValue("Location").orElse(null));
        assertEquals(200, b1.probe().statusCode());
        assertEquals(401, b2.probe().statusCode());
        assertEquals("0", one("SELECT count(*) FROM auth.devices WHERE id = '" + second + "'"));
        assertEquals("0", one("SELECT count(*) FROM auth.sessions WHERE device_id = '" + second + "'"));

        // Neuer Login im alten Browser: Gerät ist unbekannt, Bestätigung nötig.
        int before = (int) mailCount(mailOf("dev_u"), "/device/confirm?token=");
        HttpResponse<String> l = b2.login("dev_u", PW);
        assertEquals(200, l.statusCode(), l.body());
        assertTrue(l.body().contains("id=\"auth-check-mail\""), l.body());
        assertEquals(401, b2.probe().statusCode());
        mails(mailOf("dev_u"), "/device/confirm?token=", before + 1);
    }

    private void enroll(Browser b, String handle) throws Exception {
        int before = (int) mailCount(mailOf(handle), "/device/confirm?token=");
        HttpResponse<String> l = b.login(handle, PW);
        assertEquals(200, l.statusCode(), l.body());
        assertTrue(l.body().contains("id=\"auth-check-mail\""), l.body());
        String mail = mails(mailOf(handle), "/device/confirm?token=", before + 1).getLast();
        HttpResponse<String> c = b.post("/device/confirm", Map.of("token", token(mail, "/device/confirm")));
        assertEquals(303, c.statusCode(), c.body());
    }

    @Test
    void foreignOrInvalidDeviceIdIs404AndChangesNothing() throws Exception {
        startDefault();
        user("alice");
        user("bobby");
        Browser a = loggedIn("alice");
        Browser b = loggedIn("bobby");
        String bobDev = one("SELECT d.id FROM auth.devices d JOIN auth.users u ON u.id = d.user_id WHERE u.handle = 'bobby'");

        assertError(a.post("/account/devices/" + bobDev + "/logout", Map.of()), 404, "auth.not_found");
        assertError(a.post("/account/devices/not-a-uuid/logout", Map.of()), 404, "auth.not_found");
        assertError(a.post("/account/devices/" + UUID.randomUUID() + "/logout", Map.of()), 404, "auth.not_found");
        assertEquals("1", one("SELECT count(*) FROM auth.devices WHERE id = '" + bobDev + "'"));
        assertEquals(200, b.probe().statusCode());
        assertEquals(200, a.probe().statusCode());
    }

    @Test
    void ownCurrentDeviceLogoutIsAllowedAndLogsOut() throws Exception {
        startDefault();
        user("selfie");
        Browser b = loggedIn("selfie");
        String dev = one("SELECT id FROM auth.devices");
        HttpResponse<String> r = b.post("/account/devices/" + dev + "/logout", Map.of());
        assertEquals(303, r.statusCode(), r.body());
        assertEquals(401, b.probe().statusCode());
    }

    // ---- Konto-Seite ----

    @Test
    void accountPageRequiresLoginAndListsDevices() throws Exception {
        startDefault();
        user("page_u");
        HttpResponse<String> anon = new Browser().get("/account");
        assertEquals(401, anon.statusCode());
        assertTrue(anon.headers().firstValue("Content-Type").orElse("").startsWith(PROBLEM));
        assertEquals(401, new Browser().getBytes("/account/export").statusCode());
        assertEquals(401, new Browser().post("/account/password", Map.of("old", PW, "password", NEW_PW)).statusCode());
        assertEquals(401, new Browser().post("/account/delete", Map.of("password", PW)).statusCode());
        assertEquals(401, new Browser().post("/account/admin", Map.of("handle", "x", "action", "grant")).statusCode());

        Browser b = loggedIn("page_u");
        Browser b2 = loggedIn("page_u", "Other/2.0");
        String cur = one("SELECT id FROM auth.devices WHERE label = 'TestBrowser/1.0'");
        String other = one("SELECT id FROM auth.devices WHERE label = 'Other/2.0'");
        HttpResponse<String> r = b.get("/account");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("data-device=\"" + cur + "\""), r.body());
        assertTrue(r.body().contains("data-device=\"" + other + "\""), r.body());
        assertTrue(r.body().contains("data-current"), r.body());
        assertTrue(r.body().contains("/account/devices/" + other + "/logout"), r.body());
        assertTrue(r.body().contains("/account/export"), r.body());
        assertTrue(r.body().contains("/account/password"), r.body());
        assertTrue(r.body().contains("/account/delete"), r.body());
        assertFalse(r.body().contains("/account/admin"), "Admin-Formular nur für Owner");
        assertEquals(200, b2.probe().statusCode());
    }

    // ---- Export ----

    private Map<String, String> unzip(byte[] zip) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                out.put(e.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    @Test
    void exportIsZipWithAuthLegalAndManifest() throws Exception {
        startDefault();
        user("expo");
        Browser b = loggedIn("expo");
        HttpResponse<byte[]> r = b.getBytes("/account/export");
        assertEquals(200, r.statusCode());
        assertEquals("application/zip", r.headers().firstValue("Content-Type").orElse("").split(";")[0].strip());
        assertEquals("attachment; filename=\"export.zip\"", r.headers().firstValue("Content-Disposition").orElse(null));
        assertTrue(r.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        Map<String, String> z = unzip(r.body());
        assertTrue(z.keySet().containsAll(Set.of("auth.json", "legal.json", "manifest.json")), z.keySet().toString());

        JsonNode a = JSON.readTree(z.get("auth.json"));
        assertEquals("expo", a.path("handle").asText());
        assertEquals(mailOf("expo"), a.path("email").asText());
        assertEquals("user", a.path("role").asText());
        assertFalse(a.path("created_at").asText().isEmpty());
        assertFalse(a.path("verified_at").isMissingNode() || a.path("verified_at").isNull());
        assertEquals(1, a.path("devices").size(), z.get("auth.json"));
        JsonNode d = a.path("devices").get(0);
        assertEquals("TestBrowser/1.0", d.path("label").asText());
        assertFalse(d.path("created_at").asText().isEmpty());
        assertFalse(d.path("last_seen_at").asText().isEmpty());
        assertTrue(d.has("confirmed_at"));
        assertFalse(z.get("auth.json").contains("argon2"), "keine Credentials im Export");

        JsonNode l = JSON.readTree(z.get("legal.json"));
        Set<String> kinds = new TreeSet<>();
        l.forEach(n -> kinds.add(n.path("kind").asText()));
        assertEquals(Set.of("terms", "privacy"), kinds, z.get("legal.json"));
        assertTrue(JSON.readTree(z.get("manifest.json")).isObject());
    }

    // ---- Löschen ----

    @Test
    void deleteWrongPasswordIs400AndNothingHappens() throws Exception {
        startDefault();
        user("keepme");
        Browser b = loggedIn("keepme");
        assertError(b.post("/account/delete", Map.of("password", "not my password", "delete_content", "on")), 400,
                "auth.bad_credentials");
        assertEquals(200, b.probe().statusCode());
        assertEquals("0", one("SELECT count(*) FROM kernel.gdpr_requests WHERE kind = 'delete'"));
        assertNull(one("SELECT deleted_at FROM auth.users WHERE handle = 'keepme'"));
    }

    @Test
    void deleteMakesTombstoneLogsOutFreesEmailAndPassesOption() throws Exception {
        startDefault();
        String id = user("goner");
        Browser b = loggedIn("goner");
        Browser b2 = loggedIn("goner", "Other/2.0");
        exec("INSERT INTO auth.tokens (token_hash, user_id, purpose, expires_at) "
                + "VALUES ('\\xdeadbeef', '" + id + "', 'reset', now() + interval '1 hour')");

        HttpResponse<String> r = b.post("/account/delete", Map.of("password", PW, "delete_content", "on"));
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("id=\"auth-deleted\""), r.body());
        String sc = setCookie(r, "yb_session");
        assertNotNull(sc, r.headers().map().toString());
        assertEquals("0", attrs(sc).get("max-age"), sc);
        assertEquals(401, b.probe().statusCode());
        assertEquals(401, b2.probe().statusCode());

        await("SELECT deleted_at IS NOT NULL FROM auth.users WHERE id = '" + id + "'", "true");
        await("SELECT status FROM kernel.gdpr_requests WHERE kind = 'delete'", "done");
        assertTrue(one("SELECT handle FROM auth.users WHERE id = '" + id + "'").matches("deleted_[0-9a-f]{8}"));
        assertEquals("true", one("SELECT (email_enc IS NULL AND email_hash IS NULL) FROM auth.users WHERE id = '" + id + "'"));
        for (String t : List.of("credentials", "devices", "sessions", "tokens")) {
            assertEquals("0", one("SELECT count(*) FROM auth." + t + " WHERE user_id = '" + id + "'"), t);
        }
        // Einwilligungen bleiben als Nachweis, die Option kam an.
        assertEquals("2", one("SELECT count(*) FROM legal.consents WHERE user_id = '" + id + "'"));
        assertEquals(List.of(true), LEGAL_DELETES);

        assertError(new Browser().login("goner", PW), 401, "auth.bad_credentials");
        assertError(new Browser().login(mailOf("goner"), PW), 401, "auth.bad_credentials");
        // E-Mail und Handle sind wieder frei.
        registerUnverified("goner", null);
        assertEquals("2", one("SELECT count(*) FROM auth.users"));
        assertEquals("1", one("SELECT count(*) FROM auth.users WHERE handle = 'goner' AND deleted_at IS NULL"));
    }

    @Test
    void deleteWithoutCheckboxPassesFalse() throws Exception {
        startDefault();
        user("nobox");
        Browser b = loggedIn("nobox");
        HttpResponse<String> r = b.post("/account/delete", Map.of("password", PW));
        assertEquals(200, r.statusCode(), r.body());
        await("SELECT status FROM kernel.gdpr_requests WHERE kind = 'delete'", "done");
        assertEquals(List.of(false), LEGAL_DELETES);
    }

    @Test
    void deleteHookIsIdempotentOnSecondRun() throws Exception {
        startDefault();
        String id = user("twice");
        Browser b = loggedIn("twice");
        assertEquals(200, b.post("/account/delete", Map.of("password", PW, "delete_content", "on")).statusCode());
        await("SELECT status FROM kernel.gdpr_requests WHERE kind = 'delete'", "done");
        String handle = one("SELECT handle FROM auth.users WHERE id = '" + id + "'");
        String deletedAt = one("SELECT deleted_at::text FROM auth.users WHERE id = '" + id + "'");
        assertNotNull(deletedAt);

        // Zweiter Lauf des Löschjobs für denselben User.
        ctxGdpr().requestDelete(UUID.fromString(id), new DeleteOptions(true));
        await("SELECT count(*) FROM kernel.gdpr_requests WHERE kind = 'delete' AND status = 'done'", "2");
        assertEquals(handle, one("SELECT handle FROM auth.users WHERE id = '" + id + "'"));
        assertEquals(deletedAt, one("SELECT deleted_at::text FROM auth.users WHERE id = '" + id + "'"));
        assertEquals("1", one("SELECT count(*) FROM auth.users WHERE id = '" + id + "'"));
    }

    private GdprService ctxGdpr() {
        return LEGAL_CTX.get().port(GdprService.class);
    }

    @Test
    void ownerCannotDeleteAccount() throws Exception {
        startDefault();
        owner("boss");
        Browser b = loggedIn("boss");
        assertError(b.post("/account/delete", Map.of("password", PW, "delete_content", "on")), 400,
                "auth.owner_cannot_delete");
        assertEquals(200, b.probe().statusCode());
        assertEquals("0", one("SELECT count(*) FROM kernel.gdpr_requests WHERE kind = 'delete'"));
        assertNull(one("SELECT deleted_at FROM auth.users WHERE handle = 'boss'"));
    }

    // ---- Admin ----

    @Test
    void ownerGrantsAndRevokesAdminWithImmediateEffect() throws Exception {
        startDefault();
        owner("boss");
        user("tina");
        Browser ob = loggedIn("boss");
        Browser tb = loggedIn("tina");
        assertEquals(403, tb.get("/probe/admin").statusCode());
        assertTrue(ob.get("/account").body().contains("/account/admin"), "Owner sieht das Admin-Formular");

        HttpResponse<String> g = ob.post("/account/admin", Map.of("handle", "tina", "action", "grant"));
        assertEquals(303, g.statusCode(), g.body());
        assertEquals("/account", g.headers().firstValue("Location").orElse(null));
        assertEquals("admin", one("SELECT role FROM auth.users WHERE handle = 'tina'"));
        assertEquals(200, tb.get("/probe/admin").statusCode());

        HttpResponse<String> v = ob.post("/account/admin", Map.of("handle", "tina", "action", "revoke"));
        assertEquals(303, v.statusCode(), v.body());
        assertEquals("user", one("SELECT role FROM auth.users WHERE handle = 'tina'"));
        assertEquals(403, tb.get("/probe/admin").statusCode());
        assertEquals("owner", one("SELECT role FROM auth.users WHERE handle = 'boss'"));
    }

    @Test
    void nonOwnerCannotGrantAdmin() throws Exception {
        startDefault();
        owner("boss");
        user("tina");
        user("uma");
        Browser tb = loggedIn("tina");
        assertEquals(403, tb.post("/account/admin", Map.of("handle", "uma", "action", "grant")).statusCode());
        assertEquals(403, tb.post("/account/admin", Map.of("handle", "tina", "action", "grant")).statusCode());
        assertEquals("user", one("SELECT role FROM auth.users WHERE handle = 'uma'"));
        assertEquals("user", one("SELECT role FROM auth.users WHERE handle = 'tina'"));

        // Auch ein Admin ist kein Owner.
        exec("UPDATE auth.users SET role = 'admin' WHERE handle = 'tina'");
        assertEquals(403, tb.post("/account/admin", Map.of("handle", "uma", "action", "grant")).statusCode());
        assertEquals("user", one("SELECT role FROM auth.users WHERE handle = 'uma'"));
    }

    @Test
    void adminTargetOwnerUnknownOrDeletedIsInvalid() throws Exception {
        startDefault();
        owner("boss");
        user("gone_g");
        exec("UPDATE auth.users SET deleted_at = now() WHERE handle = 'gone_g'");
        Browser ob = loggedIn("boss");
        for (String action : List.of("grant", "revoke")) {
            assertError(ob.post("/account/admin", Map.of("handle", "boss", "action", action)), 400, "auth.admin_invalid");
            assertError(ob.post("/account/admin", Map.of("handle", "nobody_x", "action", action)), 400, "auth.admin_invalid");
            assertError(ob.post("/account/admin", Map.of("handle", "gone_g", "action", action)), 400, "auth.admin_invalid");
        }
        assertEquals("owner", one("SELECT role FROM auth.users WHERE handle = 'boss'"));
        assertEquals("user", one("SELECT role FROM auth.users WHERE handle = 'gone_g'"));
    }

    // ---- DB-Rechte der Rolle auth ----

    private void assertRejected(String sql) throws Exception {
        try (Connection c = module("auth"); Statement s = c.createStatement()) {
            assertThrows(SQLException.class, () -> s.execute(sql), sql);
        }
    }

    @Test
    void authRoleCannotCreateOrLeaveOwnerOrBan() throws Exception {
        startDefault();
        owner("boss");
        user("plain");
        // Positivkontrolle: user <-> admin darf die Rolle auth.
        try (Connection c = module("auth"); Statement s = c.createStatement()) {
            assertEquals(1, s.executeUpdate("UPDATE auth.users SET role = 'admin' WHERE handle = 'plain'"));
            assertEquals(1, s.executeUpdate("UPDATE auth.users SET role = 'user' WHERE handle = 'plain'"));
        }
        assertRejected("UPDATE auth.users SET role = 'owner' WHERE handle = 'plain'");
        assertRejected("UPDATE auth.users SET role = 'admin' WHERE handle = 'boss'");
        assertRejected("UPDATE auth.users SET role = 'user' WHERE handle = 'boss'");
        assertRejected("UPDATE auth.users SET banned_until = now() + interval '1 day' WHERE handle = 'plain'");
        assertEquals("owner", one("SELECT role FROM auth.users WHERE handle = 'boss'"));
        assertEquals("user", one("SELECT role FROM auth.users WHERE handle = 'plain'"));
        assertNull(one("SELECT banned_until FROM auth.users WHERE handle = 'plain'"));
    }
}
