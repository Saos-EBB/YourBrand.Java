package yb.mod.auth;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.javalin.http.HandlerType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.http.Access;
import yb.kernel.http.Http;
import yb.kernel.http.RouteClass;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Login, Geräte, Sessions, Principal, Rate-Limits, Nav (Vertrag PR B, Handoff 12). */
class AuthLoginSpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PW = "correct horse battery";
    private static final String PROBLEM = "application/problem+json";

    /** Kleines Testmodul: eine USER-Route und eine Admin-Route, um den Principal zu sehen. */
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
    final AtomicInteger ipCounter = new AtomicInteger(1);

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

    private void start(String authJson) throws Exception {
        start("dev", authJson, new TenantConfig.Mail("log", "noreply@localhost"));
    }

    private void start(String slug, String authJson, TenantConfig.Mail mail) throws Exception {
        TenantConfig base = tenant(slug, List.of("legal", "auth", "probe"));
        Map<String, JsonNode> cfg = new LinkedHashMap<>();
        cfg.put("auth", JSON.readTree(authJson));
        TenantConfig t = new TenantConfig(base.slug(), base.name(),
                new TenantConfig.Http(0, 1024 * 1024, base.http().limits(), List.of(ORIGIN), List.of("127.0.0.1", "::1")),
                base.db(), base.jobs(), base.ws(), base.texts(), base.modules(), cfg, mail, null);
        kernel = TestKernel.start(t, secrets(), crypto(), null,
                List.<Module>of(new StubLegal(), new AuthModule(), new Probe()));
    }

    private void startDefault() throws Exception {
        start("{\"leakCheck\":false}");
    }

    private String freshIp() {
        return "10.2." + (ipCounter.get() / 250) + "." + (ipCounter.getAndIncrement() % 250 + 1);
    }

    // ---- HTTP-Helfer ----

    /** Ein Browser mit eigenem Cookie-Topf und fester IP. */
    final class Browser {
        final Map<String, String> jar = new LinkedHashMap<>();
        String ip = freshIp();
        String userAgent = "TestBrowser/1.0";

        HttpResponse<String> get(String path) throws Exception {
            return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path)), null);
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
                    .header("Content-Type", "application/x-www-form-urlencoded").header("Origin", ORIGIN), b.toString());
        }

        private HttpResponse<String> send(HttpRequest.Builder b, String body) throws Exception {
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
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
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

    private static String cookieValue(String setCookie) {
        return setCookie.substring(setCookie.indexOf('=') + 1, setCookie.indexOf(';') < 0 ? setCookie.length() : setCookie.indexOf(';'));
    }

    private JsonNode json(HttpResponse<String> r) throws Exception {
        return JSON.readTree(r.body());
    }

    private String code(HttpResponse<String> r) throws Exception {
        return json(r).path("code").asText();
    }

    private String one(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            // pgjdbc liefert boolean per getString als "t"/"f"
            return rs.next() ? (rs.getObject(1) instanceof Boolean bo ? bo.toString() : rs.getString(1)) : null;
        }
    }

    private void exec(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String sha256Hex(String base64url) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Base64.getUrlDecoder().decode(base64url)));
    }

    /** Alle Mails an to, deren Text marker enthält, mindestens expected (max. 15 s). */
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

    /** Registriert über HTTP und verifiziert per SQL (schnell). Mail-Adresse ist lower(handle)@example.org. */
    private String user(String handle) throws Exception {
        Browser b = new Browser();
        HttpResponse<String> r = b.post("/register", Map.of("handle", handle, "email", handle.toLowerCase() + "@example.org",
                "password", PW, "consent", "on"));
        assertEquals(200, r.statusCode(), r.body());
        exec("UPDATE auth.users SET verified_at = now() WHERE handle = '" + handle + "'");
        return one("SELECT id FROM auth.users WHERE handle = '" + handle + "'");
    }

    private static String mailOf(String handle) {
        return handle.toLowerCase() + "@example.org";
    }

    /** Neues Gerät: Login, Mail abwarten, im selben Browser bestätigen. Ergebnis ist die Bestätigungs-Antwort. */
    private HttpResponse<String> enroll(Browser b, String handle) throws Exception {
        int before = (int) mailCount(mailOf(handle), "/device/confirm?token=");
        HttpResponse<String> l = b.login(handle, PW);
        assertEquals(200, l.statusCode(), l.body());
        assertTrue(l.body().contains("id=\"auth-check-mail\""), l.body());
        String mail = mails(mailOf(handle), "/device/confirm?token=", before + 1).getLast();
        return b.post("/device/confirm", Map.of("token", token(mail, "/device/confirm")));
    }

    // ---- Login ok, Cookies, Principal ----

    @Test
    void loginOkCookieFlagsAndPrincipal() throws Exception {
        startDefault();
        String id = user("alice");
        Browser b = new Browser();
        HttpResponse<String> first = enroll(b, "alice");
        assertEquals(303, first.statusCode());
        assertEquals("/", first.headers().firstValue("Location").orElse(null));

        // Zweiter Login auf dem bestätigten Gerät: direkt 303.
        HttpResponse<String> r = b.login("alice", PW);
        assertEquals(303, r.statusCode(), r.body());
        assertEquals("/", r.headers().firstValue("Location").orElse(null));
        String sess = setCookie(r, "yb_session");
        assertNotNull(sess, r.headers().map().toString());
        Map<String, String> a = attrs(sess);
        assertTrue(a.containsKey("httponly"), sess);
        assertEquals("Lax", a.get("samesite"), sess);
        assertEquals("/", a.get("path"), sess);
        assertEquals("2592000", a.get("max-age"), sess);
        assertFalse(a.containsKey("secure"), "dev ohne Secure: " + sess);
        // 32 Rohbytes base64url ohne Padding.
        assertTrue(cookieValue(sess).matches("[A-Za-z0-9_-]{43}"), sess);
        assertEquals(sha256Hex(cookieValue(sess)),
                one("SELECT encode(token_hash, 'hex') FROM auth.sessions WHERE user_id = '" + id + "'"));
        assertEquals("1", one("SELECT count(*) FROM auth.sessions"));
        assertEquals("true", one("SELECT (expires_at > now() + interval '29 days' AND expires_at < now() + interval '31 days') "
                + "FROM auth.sessions"));

        // Device-Cookie wurde beim ersten Login gesetzt.
        String dev = b.jar.get("yb_device");
        assertNotNull(dev);
        assertEquals(sha256Hex(dev), one("SELECT encode(token_hash, 'hex') FROM auth.devices WHERE user_id = '" + id + "'"));

        HttpResponse<String> me = b.probe();
        assertEquals(200, me.statusCode(), me.body());
        assertEquals(id, json(me).path("userId").asText());
        assertEquals(1, json(me).path("roles").size());
        assertEquals("user", json(me).path("roles").get(0).asText());
    }

    @Test
    void deviceCookieFlags() throws Exception {
        startDefault();
        user("bob_b");
        Browser b = new Browser();
        HttpResponse<String> r = b.login("bob_b", PW);
        assertEquals(200, r.statusCode());
        String dev = setCookie(r, "yb_device");
        assertNotNull(dev, r.headers().map().toString());
        Map<String, String> a = attrs(dev);
        assertTrue(a.containsKey("httponly"), dev);
        assertEquals("Lax", a.get("samesite"), dev);
        assertEquals("/", a.get("path"), dev);
        assertEquals("34560000", a.get("max-age"), dev);
        assertFalse(a.containsKey("secure"), dev);
        assertTrue(cookieValue(dev).matches("[A-Za-z0-9_-]{43}"), dev);
        assertNull(setCookie(r, "yb_session"));
    }

    @Test
    void guestAndGarbageCookieHaveNoPrincipal() throws Exception {
        startDefault();
        Browser b = new Browser();
        assertEquals(401, b.probe().statusCode());
        b.jar.put("yb_session", "A".repeat(43));
        assertEquals(401, b.probe().statusCode());
        b.jar.put("yb_session", "notbase64");
        assertEquals(401, b.probe().statusCode());
    }

    @Test
    void roleComesFromTheDatabaseWithoutCache() throws Exception {
        startDefault();
        user("carol_c");
        Browser b = new Browser();
        enroll(b, "carol_c");
        assertEquals(403, b.get("/probe/admin").statusCode());
        exec("UPDATE auth.users SET role = 'admin' WHERE handle = 'carol_c'");
        assertEquals(200, b.get("/probe/admin").statusCode());
        assertEquals("admin", json(b.probe()).path("roles").get(0).asText());
    }

    @Test
    void sessionInvalidWhenExpiredDeviceUnconfirmedOrUserDeleted() throws Exception {
        startDefault();
        user("dora_d");
        Browser b = new Browser();
        enroll(b, "dora_d");
        assertEquals(200, b.probe().statusCode());

        exec("UPDATE auth.sessions SET expires_at = now() - interval '1 second'");
        assertEquals(401, b.probe().statusCode());
        exec("UPDATE auth.sessions SET expires_at = now() + interval '1 day'");
        assertEquals(200, b.probe().statusCode());

        exec("UPDATE auth.devices SET confirmed_at = NULL");
        assertEquals(401, b.probe().statusCode());
        exec("UPDATE auth.devices SET confirmed_at = now()");
        assertEquals(200, b.probe().statusCode());

        exec("UPDATE auth.users SET deleted_at = now()");
        assertEquals(401, b.probe().statusCode());
    }

    @Test
    void lastSeenAndExpiryAreExtendedAtMostEveryFiveMinutes() throws Exception {
        startDefault();
        user("emma_e");
        Browser b = new Browser();
        enroll(b, "emma_e");
        assertEquals(200, b.probe().statusCode());

        // Eine Minute alt: unverändert.
        exec("UPDATE auth.sessions SET last_seen_at = now() - interval '1 minute', expires_at = now() + interval '10 days'");
        String lastSeen = one("SELECT last_seen_at::text FROM auth.sessions");
        String expires = one("SELECT expires_at::text FROM auth.sessions");
        assertEquals(200, b.probe().statusCode());
        assertEquals(lastSeen, one("SELECT last_seen_at::text FROM auth.sessions"));
        assertEquals(expires, one("SELECT expires_at::text FROM auth.sessions"));

        // Zehn Minuten alt: verlängert auf 30 Tage.
        exec("UPDATE auth.sessions SET last_seen_at = now() - interval '10 minutes'");
        assertEquals(200, b.probe().statusCode());
        assertEquals("true", one("SELECT (last_seen_at > now() - interval '1 minute' "
                + "AND expires_at > now() + interval '29 days') FROM auth.sessions"));
    }

    // ---- Falsche Zugangsdaten ----

    @Test
    void wrongPasswordAndUnknownUserLookIdentical() throws Exception {
        startDefault();
        user("frank_f");
        HttpResponse<String> wrong = new Browser().login("frank_f", "wrong password here");
        HttpResponse<String> unknown = new Browser().login("nobody_here", "wrong password here");
        HttpResponse<String> unknownMail = new Browser().login("nobody@example.org", "wrong password here");
        for (HttpResponse<String> r : List.of(wrong, unknown, unknownMail)) {
            assertEquals(401, r.statusCode(), r.body());
            assertEquals("auth.bad_credentials", code(r));
        }
        ObjectNode w = (ObjectNode) json(wrong);
        w.remove("logId");
        w.remove("instance");
        for (HttpResponse<String> r : List.of(unknown, unknownMail)) {
            ObjectNode u = (ObjectNode) json(r);
            u.remove("logId");
            u.remove("instance");
            assertEquals(w, u);
        }
        assertNull(setCookie(wrong, "yb_session"));
        assertNull(setCookie(unknown, "yb_session"));
    }

    @Test
    void deletedUserCountsAsUnknown() throws Exception {
        startDefault();
        user("gina_g");
        exec("UPDATE auth.users SET deleted_at = now() WHERE handle = 'gina_g'");
        HttpResponse<String> r = new Browser().login("gina_g", PW);
        assertEquals(401, r.statusCode());
        assertEquals("auth.bad_credentials", code(r));
        r = new Browser().login("gina_g@example.org", PW);
        assertEquals(401, r.statusCode());
    }

    @Test
    void wrongPasswordAndUnknownUserTakeEquallyLong() throws Exception {
        startDefault();
        String[] known = {"time_a", "time_b", "time_c", "time_d", "time_w"};
        for (String h : known) {
            user(h);
        }
        // Warm-up (JIT, Argon2-Speicher): nicht gemessen, eigener Account.
        for (int i = 0; i < 3; i++) {
            new Browser().login("time_w", "wrong password here");
            new Browser().login("warm_unknown_" + i, "wrong password here");
        }
        long sumKnown = 0;
        long sumUnknown = 0;
        // 20 Versuche je Art, abwechselnd; 4 Accounts x 5 Versuche bleiben unter dem Account-Limit.
        for (int i = 0; i < 20; i++) {
            Browser k = new Browser();
            long t0 = System.nanoTime();
            HttpResponse<String> rk = k.login(known[i % 4], "wrong password here");
            sumKnown += System.nanoTime() - t0;
            Browser u = new Browser();
            t0 = System.nanoTime();
            HttpResponse<String> ru = u.login("unknown_user_" + i, "wrong password here");
            sumUnknown += System.nanoTime() - t0;
            assertEquals(401, rk.statusCode());
            assertEquals(401, ru.statusCode());
        }
        double meanKnownMs = sumKnown / 20.0 / 1e6;
        double meanUnknownMs = sumUnknown / 20.0 / 1e6;
        assertTrue(Math.abs(meanKnownMs - meanUnknownMs) < 50,
                "bekannt " + meanKnownMs + " ms, unbekannt " + meanUnknownMs + " ms");
        // Der Dummy-Hash läuft wirklich (sonst wäre unbekannt viel schneller): beide brauchen spürbar Zeit.
        assertTrue(meanUnknownMs > 5, "unbekannter User ohne Hash-Arbeit? " + meanUnknownMs);
    }

    @Test
    void loginByEmailAndByHandle() throws Exception {
        startDefault();
        String id = user("Henry_H");
        Browser b = new Browser();
        enroll(b, "Henry_H");
        // enroll + 4 Logins = 5 Versuche: genau das Account-Limit (5 in 15 min, jeder Versuch zählt)
        for (String login : new String[]{"henry_h", "HENRY_H", "  Henry_H@Example.ORG ", "henry_h@example.org"}) {
            HttpResponse<String> r = b.login(login, PW);
            assertEquals(303, r.statusCode(), login + ": " + r.body());
            assertEquals(id, json(b.probe()).path("userId").asText());
        }
        assertEquals(401, b.login("henry_h@example.com", PW).statusCode());
    }

    // ---- Nicht verifiziert / gesperrt ----

    @Test
    void notVerifiedGetsNewVerifyMailOncePerHour() throws Exception {
        startDefault();
        Browser reg = new Browser();
        assertEquals(200, reg.post("/register", Map.of("handle", "ida_i", "email", "ida_i@example.org", "password", PW,
                "consent", "on")).statusCode());
        mails("ida_i@example.org", "/verify?token=", 1);

        // Falsches Passwort verrät den Verify-Status nicht.
        assertEquals(401, new Browser().login("ida_i", "wrong password here").statusCode());

        HttpResponse<String> r = new Browser().login("ida_i", PW);
        assertEquals(403, r.statusCode(), r.body());
        assertEquals("auth.not_verified", code(r));
        assertNull(setCookie(r, "yb_session"));
        List<String> all = mails("ida_i@example.org", "/verify?token=", 2);
        assertEquals(2, all.size());
        assertNotEquals(token(all.get(0), "/verify"), token(all.get(1), "/verify"));

        // Zweiter Versuch innerhalb der Stunde: weiterhin 403, aber keine dritte Mail.
        HttpResponse<String> again = new Browser().login("ida_i", PW);
        assertEquals(403, again.statusCode());
        assertEquals("auth.not_verified", code(again));
        // Die Mail wird in derselben tx wie das Token geplant: zwei Tokens heißen zwei Mails, ohne zu warten.
        assertEquals("2", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'verify'"));
        assertEquals("0", one("SELECT count(*) FROM auth.sessions"));
        assertEquals("0", one("SELECT count(*) FROM auth.devices"));

        // Das neue Token verifiziert wirklich.
        assertEquals(200, new Browser().post("/verify", Map.of("token", token(all.get(1), "/verify"))).statusCode());
        assertNotNull(one("SELECT verified_at FROM auth.users WHERE handle = 'ida_i'"));
    }

    @Test
    void bannedUserSessionDiesImmediatelyAndLoginIsRefused() throws Exception {
        startDefault();
        String id = user("jack_j");
        Browser b = new Browser();
        enroll(b, "jack_j");
        assertEquals(200, b.probe().statusCode());

        exec("SELECT auth.set_ban('" + id + "', 'infinity')");
        assertEquals(401, b.probe().statusCode());
        assertEquals("0", one("SELECT count(*) FROM auth.sessions"));

        HttpResponse<String> r = b.login("jack_j", PW);
        assertEquals(403, r.statusCode(), r.body());
        assertEquals("auth.banned", code(r));
        assertNull(setCookie(r, "yb_session"));
        // Auch per E-Mail, und ohne Details im Body.
        r = new Browser().login("jack_j@example.org", PW);
        assertEquals(403, r.statusCode());
        assertFalse(r.body().contains("infinity"), r.body());
        // Falsches Passwort verrät die Sperre nicht.
        assertEquals(401, new Browser().login("jack_j", "wrong password here").statusCode());

        // Aufheben: Login geht wieder, die alte Session bleibt weg.
        exec("SELECT auth.set_ban('" + id + "', NULL)");
        assertEquals(401, b.probe().statusCode());
        assertEquals(303, b.login("jack_j", PW).statusCode());
        assertEquals(200, b.probe().statusCode());
    }

    @Test
    void banInThePastDoesNotBlockAndKeepsSessions() throws Exception {
        startDefault();
        user("kim_k");
        Browser b = new Browser();
        enroll(b, "kim_k");
        exec("UPDATE auth.users SET banned_until = now() - interval '1 hour'");
        assertEquals(200, b.probe().statusCode());
        assertEquals(303, b.login("kim_k", PW).statusCode());
    }

    @Test
    void revokeSessionsKillsAllSessionsButKeepsDevices() throws Exception {
        startDefault();
        String id = user("liam_l");
        Browser b1 = new Browser();
        Browser b2 = new Browser();
        enroll(b1, "liam_l");
        enroll(b2, "liam_l");
        assertEquals(200, b1.probe().statusCode());
        assertEquals(200, b2.probe().statusCode());
        exec("SELECT auth.revoke_sessions('" + id + "')");
        assertEquals(401, b1.probe().statusCode());
        assertEquals(401, b2.probe().statusCode());
        assertEquals("0", one("SELECT count(*) FROM auth.sessions"));
        assertEquals("2", one("SELECT count(*) FROM auth.devices"));
        assertEquals(303, b1.login("liam_l", PW).statusCode());
        assertEquals(200, b1.probe().statusCode());
    }

    @Test
    void roleOfPort() throws Exception {
        startDefault();
        String id = user("mona_m");
        assertEquals("user", one("SELECT auth.role_of('" + id + "')"));
        exec("UPDATE auth.users SET role = 'admin' WHERE id = '" + id + "'");
        assertEquals("admin", one("SELECT auth.role_of('" + id + "')"));
        assertNull(one("SELECT auth.role_of('00000000-0000-0000-0000-000000000001')"));
        exec("UPDATE auth.users SET deleted_at = now() WHERE id = '" + id + "'");
        assertNull(one("SELECT auth.role_of('" + id + "')"));
    }

    // ---- Geräte ----

    @Test
    void newDeviceNeedsMailAndGetsNoSession() throws Exception {
        startDefault();
        String id = user("nina_n");
        Browser b = new Browser();
        b.userAgent = "X".repeat(300);
        HttpResponse<String> r = b.login("nina_n", PW);
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("id=\"auth-check-mail\""), r.body());
        assertNull(setCookie(r, "yb_session"));
        assertNotNull(setCookie(r, "yb_device"));
        assertEquals(401, b.probe().statusCode());

        assertEquals("1", one("SELECT count(*) FROM auth.devices WHERE user_id = '" + id + "'"));
        assertNull(one("SELECT confirmed_at FROM auth.devices"));
        assertEquals("100", one("SELECT length(label) FROM auth.devices"));
        assertEquals("0", one("SELECT count(*) FROM auth.sessions"));

        String mail = mails("nina_n@example.org", "/device/confirm?token=", 1).getFirst();
        assertTrue(mail.contains(ORIGIN + "/device/confirm?token="), mail);
        String tok = token(mail, "/device/confirm");
        assertEquals(sha256Hex(tok), one("SELECT encode(token_hash, 'hex') FROM auth.tokens WHERE purpose = 'device'"));
        assertEquals(one("SELECT id FROM auth.devices"), one("SELECT device_id FROM auth.tokens WHERE purpose = 'device'"));
        assertEquals("true", one("SELECT (expires_at > now() + interval '28 minutes' AND expires_at <= now() + interval '30 minutes') "
                + "FROM auth.tokens WHERE purpose = 'device'"));
    }

    @Test
    void unconfirmedDeviceLoginSendsNewTokenAndNoSession() throws Exception {
        startDefault();
        user("olga_o");
        Browser b = new Browser();
        assertEquals(200, b.login("olga_o", PW).statusCode());
        mails("olga_o@example.org", "/device/confirm?token=", 1);
        HttpResponse<String> r = b.login("olga_o", PW);
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("id=\"auth-check-mail\""), r.body());
        assertNull(setCookie(r, "yb_session"));
        List<String> all = mails("olga_o@example.org", "/device/confirm?token=", 2);
        assertNotEquals(token(all.get(0), "/device/confirm"), token(all.get(1), "/device/confirm"));
        assertEquals("1", one("SELECT count(*) FROM auth.devices"));
    }

    @Test
    void confirmInSameBrowserStartsSession() throws Exception {
        startDefault();
        String id = user("paul_p");
        Browser b = new Browser();
        b.login("paul_p", PW);
        String tok = token(mails("paul_p@example.org", "/device/confirm?token=", 1).getFirst(), "/device/confirm");
        HttpResponse<String> r = b.post("/device/confirm", Map.of("token", tok));
        assertEquals(303, r.statusCode(), r.body());
        assertEquals("/", r.headers().firstValue("Location").orElse(null));
        String sess = setCookie(r, "yb_session");
        assertNotNull(sess);
        assertEquals("2592000", attrs(sess).get("max-age"));
        assertNotNull(one("SELECT confirmed_at FROM auth.devices"));
        assertNotNull(one("SELECT used_at FROM auth.tokens WHERE purpose = 'device'"));
        assertEquals(id, json(b.probe()).path("userId").asText());
    }

    @Test
    void confirmWithoutOrWithForeignDeviceCookieFailsAndTokenStaysUsable() throws Exception {
        startDefault();
        user("quin_q");
        user("rosa_r");
        Browser owner = new Browser();
        owner.login("quin_q", PW);
        String tok = token(mails("quin_q@example.org", "/device/confirm?token=", 1).getFirst(), "/device/confirm");

        // Ohne Cookie.
        Browser stranger = new Browser();
        HttpResponse<String> r = stranger.post("/device/confirm", Map.of("token", tok));
        assertEquals(400, r.statusCode(), r.body());
        assertEquals("auth.device_mismatch", code(r));
        assertNull(setCookie(r, "yb_session"));

        // Mit dem Gerät eines anderen Users.
        Browser other = new Browser();
        other.login("rosa_r", PW);
        assertNotNull(other.jar.get("yb_device"));
        r = other.post("/device/confirm", Map.of("token", tok));
        assertEquals(400, r.statusCode());
        assertEquals("auth.device_mismatch", code(r));

        // Mit einem Cookie, das gar kein Gerät ist.
        stranger.jar.put("yb_device", "B".repeat(43));
        r = stranger.post("/device/confirm", Map.of("token", tok));
        assertEquals(400, r.statusCode());
        assertEquals("auth.device_mismatch", code(r));

        assertNull(one("SELECT confirmed_at FROM auth.devices d JOIN auth.users u ON u.id = d.user_id WHERE u.handle = 'quin_q'"));
        assertNull(one("SELECT used_at FROM auth.tokens WHERE purpose = 'device' AND user_id = (SELECT id FROM auth.users WHERE handle = 'quin_q')"));
        assertEquals("0", one("SELECT count(*) FROM auth.sessions"));

        // Im richtigen Browser geht derselbe Token danach noch.
        r = owner.post("/device/confirm", Map.of("token", tok));
        assertEquals(303, r.statusCode(), r.body());
        assertEquals(200, owner.probe().statusCode());
    }

    @Test
    void deviceTokenIsSingleUseAndInvalidTokensFail() throws Exception {
        startDefault();
        user("sam_s");
        Browser b = new Browser();
        b.login("sam_s", PW);
        String tok = token(mails("sam_s@example.org", "/device/confirm?token=", 1).getFirst(), "/device/confirm");
        assertEquals(303, b.post("/device/confirm", Map.of("token", tok)).statusCode());

        Browser again = new Browser();
        again.jar.putAll(b.jar);
        again.jar.remove("yb_session");
        HttpResponse<String> r = again.post("/device/confirm", Map.of("token", tok));
        assertEquals(400, r.statusCode());
        assertEquals("auth.token_invalid", code(r));
        assertNull(setCookie(r, "yb_session"));

        for (String bad : new String[]{"nope", "", "A".repeat(43)}) {
            r = again.post("/device/confirm", Map.of("token", bad));
            assertEquals(400, r.statusCode(), bad);
            assertEquals("auth.token_invalid", code(r), bad);
        }
    }

    @Test
    void expiredDeviceTokenIsInvalid() throws Exception {
        startDefault();
        user("tina_t");
        Browser b = new Browser();
        b.login("tina_t", PW);
        String tok = token(mails("tina_t@example.org", "/device/confirm?token=", 1).getFirst(), "/device/confirm");
        exec("UPDATE auth.tokens SET expires_at = now() - interval '1 minute' WHERE purpose = 'device'");
        HttpResponse<String> r = b.post("/device/confirm", Map.of("token", tok));
        assertEquals(400, r.statusCode());
        assertEquals("auth.token_invalid", code(r));
        assertNull(one("SELECT confirmed_at FROM auth.devices"));
    }

    @Test
    void verifyTokenIsNotAValidDeviceToken() throws Exception {
        startDefault();
        Browser b = new Browser();
        b.post("/register", Map.of("handle", "uwe_u", "email", "uwe_u@example.org", "password", PW, "consent", "on"));
        String vt = token(mails("uwe_u@example.org", "/verify?token=", 1).getFirst(), "/verify");
        HttpResponse<String> r = b.post("/device/confirm", Map.of("token", vt));
        assertEquals(400, r.statusCode());
        assertEquals("auth.token_invalid", code(r));
    }

    @Test
    void getDeviceConfirmChangesNothing() throws Exception {
        startDefault();
        user("vera_v");
        Browser b = new Browser();
        b.login("vera_v", PW);
        String tok = token(mails("vera_v@example.org", "/device/confirm?token=", 1).getFirst(), "/device/confirm");
        HttpResponse<String> page = b.get("/device/confirm?token=" + tok);
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("method=\"post\""), page.body());
        assertTrue(page.body().contains("action=\"/device/confirm\""), page.body());
        assertTrue(page.body().contains("name=\"token\""), page.body());
        assertNull(setCookie(page, "yb_session"));
        assertNull(one("SELECT confirmed_at FROM auth.devices"));
        assertNull(one("SELECT used_at FROM auth.tokens WHERE purpose = 'device'"));
        assertEquals("0", one("SELECT count(*) FROM auth.sessions"));
        // Token funktioniert danach noch.
        assertEquals(303, b.post("/device/confirm", Map.of("token", tok)).statusCode());
    }

    @Test
    void thirdDeviceEvictsTheOldest() throws Exception {
        startDefault();
        String id = user("walt_w");
        Browser a = new Browser();
        Browser b = new Browser();
        Browser c = new Browser();
        assertEquals(303, enroll(a, "walt_w").statusCode());
        assertEquals(303, enroll(b, "walt_w").statusCode());
        assertEquals(200, a.probe().statusCode());
        assertEquals(200, b.probe().statusCode());

        HttpResponse<String> third = enroll(c, "walt_w");
        assertEquals(200, third.statusCode(), third.body());
        assertTrue(third.body().contains("id=\"auth-device-removed\""), third.body());
        assertTrue(third.body().contains("href=\"/\""), third.body());
        assertNotNull(setCookie(third, "yb_session"));

        assertEquals(401, a.probe().statusCode(), "ältestes Gerät abgemeldet");
        assertEquals(200, b.probe().statusCode());
        assertEquals(200, c.probe().statusCode());
        assertEquals("2", one("SELECT count(DISTINCT device_id) FROM auth.sessions WHERE user_id = '" + id + "'"));

        // Das abgemeldete Gerät bleibt bestätigt: Login geht direkt, dann fliegt das nächstälteste (b) raus.
        HttpResponse<String> back = a.login("walt_w", PW);
        assertEquals(200, back.statusCode(), back.body());
        assertTrue(back.body().contains("id=\"auth-device-removed\""), back.body());
        assertEquals(200, a.probe().statusCode());
        assertEquals(401, b.probe().statusCode());
        assertEquals(200, c.probe().statusCode());
    }

    @Test
    void twoDevicesDoNotEvictAnyone() throws Exception {
        startDefault();
        user("xena_x");
        Browser a = new Browser();
        Browser b = new Browser();
        HttpResponse<String> ra = enroll(a, "xena_x");
        HttpResponse<String> rb = enroll(b, "xena_x");
        assertEquals(303, ra.statusCode());
        assertEquals(303, rb.statusCode());
        assertEquals(200, a.probe().statusCode());
        assertEquals(200, b.probe().statusCode());
    }

    @Test
    void devTrustNewDevicesLogsInDirectlyInDev() throws Exception {
        start("{\"leakCheck\":false,\"devTrustNewDevices\":true}");
        user("yara_y");
        Browser b = new Browser();
        HttpResponse<String> r = b.login("yara_y", PW);
        assertEquals(303, r.statusCode(), r.body());
        assertEquals("/", r.headers().firstValue("Location").orElse(null));
        assertNotNull(setCookie(r, "yb_session"));
        assertNotNull(setCookie(r, "yb_device"));
        assertEquals(200, b.probe().statusCode());
        assertNotNull(one("SELECT confirmed_at FROM auth.devices"));
        assertEquals("0", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'device'"));
        // Die Mail-Verifizierung bleibt Pflicht.
        new Browser().post("/register", Map.of("handle", "zed_z", "email", "zed_z@example.org", "password", PW, "consent", "on"));
        HttpResponse<String> nv = new Browser().login("zed_z", PW);
        assertEquals(403, nv.statusCode());
        assertEquals("auth.not_verified", code(nv));
    }

    @Test
    void devTrustNewDevicesOutsideDevIsStartError() throws Exception {
        for (String slug : new String[]{"prod", "staging"}) {
            RuntimeException e = null;
            try {
                start(slug, "{\"leakCheck\":false,\"devTrustNewDevices\":true}", null);
            } catch (RuntimeException ex) {
                e = ex;
            }
            assertNotNull(e, slug);
            StringBuilder chain = new StringBuilder();
            for (Throwable t = e; t != null; t = t.getCause()) {
                chain.append(t.getMessage()).append('\n');
            }
            assertTrue(chain.toString().contains("devTrustNewDevices"), chain.toString());
            kernel = null;
            resetDb();
        }
    }

    // ---- Rate-Limits ----

    @Test
    void ipRateLimit21stAttemptIs429() throws Exception {
        startDefault();
        Browser b = new Browser();
        for (int i = 0; i < 20; i++) {
            HttpResponse<String> r = b.login("ghost_" + i, "wrong password here");
            assertEquals(401, r.statusCode(), "Versuch " + i);
        }
        HttpResponse<String> r = b.login("ghost_20", "wrong password here");
        assertEquals(429, r.statusCode());
        assertEquals("auth.rate_limited", code(r));
        // Eine andere IP ist nicht betroffen.
        assertEquals(401, new Browser().login("ghost_21", "wrong password here").statusCode());
    }

    @Test
    void ipv6RateLimitIsPerSlash64() throws Exception {
        startDefault();
        Browser b = new Browser();
        for (int i = 0; i < 20; i++) {
            b.ip = "2001:db8:5:5:" + (i + 1) + ":0:0:1";
            assertEquals(401, b.login("ghost6_" + i, "wrong password here").statusCode(), "Versuch " + i);
        }
        b.ip = "2001:db8:5:5:ffff:0:0:9";
        assertEquals(429, b.login("ghost6_x", "wrong password here").statusCode());
        b.ip = "2001:db8:5:6:0:0:0:1";
        assertEquals(401, b.login("ghost6_y", "wrong password here").statusCode());
    }

    @Test
    void accountRateLimit6thAttemptIs429() throws Exception {
        startDefault();
        user("acct_a");
        for (int i = 0; i < 5; i++) {
            assertEquals(401, new Browser().login("acct_a", "wrong password here").statusCode(), "Versuch " + i);
        }
        // Auch das richtige Passwort kommt nicht mehr durch, von einer frischen IP.
        HttpResponse<String> r = new Browser().login("acct_a", PW);
        assertEquals(429, r.statusCode());
        assertEquals("auth.rate_limited", code(r));
        // Die Mail-Form desselben Accounts zählt auf denselben Zähler.
        assertEquals(429, new Browser().login("acct_a@example.org", PW).statusCode());
        // Ein anderer Account ist frei.
        user("acct_b");
        assertEquals(401, new Browser().login("acct_b", "wrong password here").statusCode());
    }

    @Test
    void unknownInputIsRateLimitedPerNormalizedInputToo() throws Exception {
        startDefault();
        for (int i = 0; i < 5; i++) {
            assertEquals(401, new Browser().login("Nobody_X", "wrong password here").statusCode());
        }
        assertEquals(429, new Browser().login("nobody_x", "wrong password here").statusCode());
    }

    // ---- Session-Token ----

    @Test
    void sessionTokenChangesWithEveryLoginAndOldCookieDies() throws Exception {
        startDefault();
        String id = user("ben_b");
        Browser b = new Browser();
        enroll(b, "ben_b");
        String first = b.jar.get("yb_session");
        assertNotNull(first);

        // Zweiter Login im selben Browser mit der alten Session im Cookie.
        HttpResponse<String> r = b.login("ben_b", PW);
        assertEquals(303, r.statusCode());
        String second = cookieValue(setCookie(r, "yb_session"));
        assertNotEquals(first, second);
        assertEquals(second, b.jar.get("yb_session"));
        assertEquals("1", one("SELECT count(*) FROM auth.sessions WHERE user_id = '" + id + "'"));

        Browser replay = new Browser();
        replay.jar.put("yb_session", first);
        assertEquals(401, replay.probe().statusCode(), "alte Session ungültig");
        assertEquals(200, b.probe().statusCode());

        // Ein vorgegebenes Cookie (Fixation) wird beim Login nicht übernommen.
        Browser fix = new Browser();
        fix.jar.putAll(b.jar);
        fix.jar.put("yb_session", "F".repeat(43));
        r = fix.login("ben_b", PW);
        assertEquals(303, r.statusCode());
        assertNotEquals("F".repeat(43), cookieValue(setCookie(r, "yb_session")));
        Browser attacker = new Browser();
        attacker.jar.put("yb_session", "F".repeat(43));
        assertEquals(401, attacker.probe().statusCode());
    }

    @Test
    void sessionTokensDifferBetweenDevices() throws Exception {
        startDefault();
        user("cy_c");
        Browser a = new Browser();
        Browser b = new Browser();
        enroll(a, "cy_c");
        enroll(b, "cy_c");
        assertNotEquals(a.jar.get("yb_session"), b.jar.get("yb_session"));
        assertNotEquals(a.jar.get("yb_device"), b.jar.get("yb_device"));
    }

    // ---- Logout ----

    @Test
    void logoutDeletesSessionAndClearsCookie() throws Exception {
        startDefault();
        user("dan_d");
        Browser b = new Browser();
        enroll(b, "dan_d");
        String sess = b.jar.get("yb_session");

        HttpResponse<String> page = b.get("/logout");
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("method=\"post\"") && page.body().contains("action=\"/logout\""), page.body());
        assertEquals(200, b.probe().statusCode(), "GET /logout ändert nichts");

        Browser raw = new Browser();
        raw.jar.putAll(b.jar);
        HttpResponse<String> r = raw.post("/logout", Map.of());
        assertEquals(303, r.statusCode(), r.body());
        assertEquals("/", r.headers().firstValue("Location").orElse(null));
        String cleared = setCookie(r, "yb_session");
        assertNotNull(cleared);
        Map<String, String> a = attrs(cleared);
        assertEquals("0", a.get("max-age"), cleared);
        assertEquals("/", a.get("path"), cleared);
        assertEquals("0", one("SELECT count(*) FROM auth.sessions"));
        assertEquals("1", one("SELECT count(*) FROM auth.devices"));
        assertEquals(401, raw.probe().statusCode());

        // Das alte Cookie bleibt auch bei einem Angreifer wertlos.
        Browser replay = new Browser();
        replay.jar.put("yb_session", sess);
        assertEquals(401, replay.probe().statusCode());

        // Ohne Session: trotzdem 303.
        assertEquals(303, new Browser().post("/logout", Map.of()).statusCode());
        // Gerät bleibt bestätigt: Login geht wieder direkt.
        assertEquals(303, raw.login("dan_d", PW).statusCode());
    }

    // ---- Seiten / Nav ----

    @Test
    void loginPageHasTheForm() throws Exception {
        startDefault();
        HttpResponse<String> r = new Browser().get("/login");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("method=\"post\""), r.body());
        assertTrue(r.body().contains("action=\"/login\""), r.body());
        assertTrue(r.body().contains("name=\"login\""), r.body());
        assertTrue(r.body().contains("name=\"password\""), r.body());
        assertTrue(r.body().contains("type=\"password\""), r.body());
    }

    @Test
    void navShowsLoginAndRegisterOnlyForGuests() throws Exception {
        startDefault();
        user("eli_e");
        Browser b = new Browser();
        HttpResponse<String> guest = b.get("/");
        assertEquals(200, guest.statusCode());
        assertTrue(guest.body().contains("href=\"/login\""), guest.body());
        assertTrue(guest.body().contains("href=\"/register\""), guest.body());
        assertFalse(guest.body().contains("href=\"/logout\""), guest.body());

        enroll(b, "eli_e");
        HttpResponse<String> in = b.get("/");
        assertEquals(200, in.statusCode());
        assertFalse(in.body().contains("href=\"/login\""), in.body());
        assertFalse(in.body().contains("href=\"/register\""), in.body());
        assertTrue(in.body().contains("href=\"/logout\""), in.body());
    }

    @Test
    void failedLoginEchoesNoSecrets() throws Exception {
        startDefault();
        user("fay_f");
        HttpResponse<String> r = new Browser().login("fay_f", "wrong password here");
        assertEquals(401, r.statusCode());
        assertFalse(r.body().contains("wrong password here"));
        assertFalse(r.body().contains("fay_f@example.org"));
    }
}
