package yb.mod.auth;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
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
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Registrierung, Verify, Setup-Token, Leak-Prüfung, Rate-Limit, GDPR-Hook (Vertrag PR A). */
class AuthRegisterTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PW = "correct horse battery";

    Kernel kernel;
    HttpClient http;
    ListAppender<ILoggingEvent> mails;
    ListAppender<ILoggingEvent> setupLog;
    final AtomicInteger ipCounter = new AtomicInteger(1);

    @BeforeEach
    void reset() throws Exception {
        resetDb();
        http = HttpClient.newHttpClient();
        mails = attach("yb.mail.dev");
        setupLog = attach("yb.mod.auth.setup");
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
        detach("yb.mail.dev", mails);
        detach("yb.mod.auth.setup", setupLog);
    }

    private static ListAppender<ILoggingEvent> attach(String logger) {
        ListAppender<ILoggingEvent> a = new ListAppender<>();
        a.start();
        Logger l = (Logger) LoggerFactory.getLogger(logger);
        l.setLevel(ch.qos.logback.classic.Level.INFO);
        l.addAppender(a);
        return a;
    }

    private static void detach(String logger, ListAppender<ILoggingEvent> a) {
        ((Logger) LoggerFactory.getLogger(logger)).detachAppender(a);
    }

    private void start(JsonNode auth) {
        start(auth, new TenantConfig.Mail("log", "noreply@localhost"), List.of("127.0.0.1"));
    }

    private void start(JsonNode auth, TenantConfig.Mail mail, List<String> proxies) {
        // Slug dev: nur dort ist LogMail erlaubt.
        TenantConfig base = tenant("dev", List.of("legal", "auth"));
        Map<String, JsonNode> cfg = new LinkedHashMap<>();
        if (auth != null) {
            cfg.put("auth", auth);
        }
        TenantConfig t = new TenantConfig(base.slug(), base.name(),
                new TenantConfig.Http(0, 1024 * 1024, base.http().limits(), List.of(ORIGIN), proxies),
                base.db(), base.jobs(), base.ws(), base.texts(), base.modules(), cfg, mail, null);
        kernel = TestKernel.start(t, secrets(), crypto(), null, List.<Module>of(new StubLegal(), new AuthModule()));
    }

    private void start(String authJson) throws Exception {
        start(JSON.readTree(authJson));
    }

    private HttpResponse<String> post(String path, Map<String, String> form, String ip) throws Exception {
        StringBuilder b = new StringBuilder();
        for (var e : form.entrySet()) {
            if (b.length() > 0) {
                b.append('&');
            }
            b.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Content-Type", "application/x-www-form-urlencoded").header("Origin", ORIGIN)
                .header("X-Forwarded-For", ip).header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(b.toString())).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private String freshIp() {
        return "10.1." + (ipCounter.get() / 250) + "." + (ipCounter.getAndIncrement() % 250 + 1);
    }

    private Map<String, String> form(String handle, String email, String pw) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("handle", handle);
        f.put("email", email);
        f.put("password", pw);
        f.put("consent", "on");
        return f;
    }

    private HttpResponse<String> register(String handle, String email) throws Exception {
        return post("/register", form(handle, email, PW), freshIp());
    }

    private String code(HttpResponse<String> r) throws Exception {
        return JSON.readTree(r.body()).path("code").asText();
    }

    private String one(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private List<String> mailBodies(String to, int expected) throws Exception {
        long end = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < end) {
            List<String> out = new ArrayList<>();
            for (ILoggingEvent e : new ArrayList<>(mails.list)) {
                if (e.getFormattedMessage().contains(" an " + to + ",")) {
                    out.add(e.getFormattedMessage());
                }
            }
            if (out.size() >= expected) {
                return out;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("keine Mail an " + to);
    }

    private String verifyToken(String mail) {
        Matcher m = Pattern.compile("/verify\\?token=([A-Za-z0-9_-]+)").matcher(mail);
        assertTrue(m.find(), mail);
        return m.group(1);
    }

    // ---- Start / Config ----

    @Test
    void badConfigIsStartError() throws Exception {
        for (String bad : new String[]{
                "{\"argon2\":{\"memoryKiB\":19456,\"iterations\":3}}",
                "{\"argon2\":{\"memoryKiB\":1024,\"iterations\":1}}",
                "{\"argon2\":{\"memoryKiB\":19456,\"iterations\":2,\"parallelism\":2}}",
                "{\"maxParallelHashes\":0}", "{\"maxParallelHashes\":65}", "{\"leakCheck\":\"yes\"}",
                "{\"leakCheckUrl\":\"ftp://x/\"}"}) {
            assertThrows(RuntimeException.class, () -> start(bad), bad);
            kernel = null;
            resetDb();
        }
    }

    @Test
    void allowedArgonPairsStart() throws Exception {
        start("{\"leakCheck\":false,\"argon2\":{\"memoryKiB\":7168,\"iterations\":5,\"parallelism\":1}}");
        assertEquals(200, register("alice", "alice@example.org").statusCode());
    }

    // ---- Registrierung ----

    @Test
    void registerAndVerify() throws Exception {
        start("{\"leakCheck\":false}");
        assertEquals(200, get("/register").statusCode());
        HttpResponse<String> r = register("Alice_1", "  Alice@Example.ORG ");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("Mail"), r.body());

        String mail = mailBodies("alice@example.org", 1).getFirst();
        assertTrue(mail.contains("Betreff: Bitte bestätige deine E-Mail-Adresse"), mail);
        assertTrue(mail.contains(ORIGIN + "/verify?token="), mail);
        String token = verifyToken(mail);

        assertEquals("user", one("SELECT role FROM auth.users WHERE handle = 'Alice_1'"));
        assertNull(one("SELECT verified_at FROM auth.users WHERE handle = 'Alice_1'"));
        // Rohtoken steht nirgends, nur SHA-256 der 32 Rohbytes.
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(java.util.Base64.getUrlDecoder().decode(token))),
                one("SELECT encode(token_hash, 'hex') FROM auth.tokens WHERE purpose = 'verify'"));
        assertTrue(one("SELECT secret FROM auth.credentials").startsWith("\\x24617267"), "argon2 Hash ($arg…)");

        // GET ändert nichts.
        HttpResponse<String> page = get("/verify?token=" + token);
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("method=\"post\"") && page.body().contains("action=\"/verify\""));
        assertNull(one("SELECT verified_at FROM auth.users WHERE handle = 'Alice_1'"));

        assertEquals(200, post("/verify", Map.of("token", token), freshIp()).statusCode());
        assertTrue(one("SELECT verified_at FROM auth.users WHERE handle = 'Alice_1'") != null);
        // Wiederverwendung scheitert.
        HttpResponse<String> again = post("/verify", Map.of("token", token), freshIp());
        assertEquals(400, again.statusCode());
        assertEquals("auth.token_invalid", code(again));
        assertEquals(400, post("/verify", Map.of("token", "nope"), freshIp()).statusCode());
    }

    @Test
    void expiredVerifyTokenFails() throws Exception {
        start("{\"leakCheck\":false}");
        register("bob_x", "bob@example.org");
        String token = verifyToken(mailBodies("bob@example.org", 1).getFirst());
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("UPDATE auth.tokens SET expires_at = now() - interval '1 minute'");
        }
        assertEquals("auth.token_invalid", code(post("/verify", Map.of("token", token), freshIp())));
    }

    @Test
    void emailIsEncryptedAndSearchable() throws Exception {
        start("{\"leakCheck\":false}");
        register("carol", "Carol@Example.org");
        mailBodies("carol@example.org", 1);
        UUID id = UUID.fromString(one("SELECT id FROM auth.users"));
        try (Connection c = superuser(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT email_enc, email_hash FROM auth.users")) {
            rs.next();
            byte[] enc = rs.getBytes(1);
            assertEquals("carol@example.org", new String(crypto().fields().decrypt(enc, "auth.users.email_enc:" + id),
                    StandardCharsets.UTF_8));
            assertThrows(RuntimeException.class, () -> crypto().fields().decrypt(enc, "auth.users.email_enc:" + UUID.randomUUID()));
            assertTrue(java.util.Arrays.equals(rs.getBytes(2), crypto().search().hash("auth.users.email", "carol@example.org")));
        }
    }

    @Test
    void consentIsRequiredAndRecorded() throws Exception {
        start("{\"leakCheck\":false}");
        Map<String, String> f = form("dave", "dave@example.org", PW);
        f.remove("consent");
        HttpResponse<String> r = post("/register", f, freshIp());
        assertEquals(400, r.statusCode());
        assertEquals("auth.consent_required", code(r));
        assertEquals("0", one("SELECT count(*) FROM auth.users"));

        assertEquals(200, register("dave", "dave@example.org").statusCode());
        assertEquals("2", one("SELECT count(*) FROM legal.consents c JOIN auth.users u ON u.id = c.user_id WHERE u.handle = 'dave'"));
    }

    @Test
    void failedConsentRollsBackTheAccount() throws Exception {
        start("{\"leakCheck\":false}");
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("CREATE OR REPLACE FUNCTION legal.record_consent(p_user uuid, p_kinds text[]) RETURNS void "
                    + "LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, legal, pg_temp "
                    + "AS $$ BEGIN RAISE EXCEPTION 'kaputt'; END $$");
        }
        assertEquals(500, register("erin_", "erin@example.org").statusCode());
        assertEquals("0", one("SELECT count(*) FROM auth.users"));
        assertEquals("0", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'verify'"));
        assertEquals("0", one("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'auth.mail'"));
    }

    @Test
    void handleRules() throws Exception {
        start("{\"leakCheck\":false}");
        for (String h : new String[]{"ab", "a".repeat(25), "bad name", "ümlaut", "adm1n!", "Admin", "ROOT", "deleted_12345678",
                "Deleted_x", "null", "support"}) {
            HttpResponse<String> r = register(h, h.replaceAll("[^a-z]", "") + "@example.org");
            assertEquals(400, r.statusCode(), h);
            assertEquals("auth.handle_invalid", code(r), h);
        }
        assertEquals(200, register("Frank", "frank@example.org").statusCode());
        HttpResponse<String> r = register("fRANK", "frank2@example.org");
        assertEquals(409, r.statusCode());
        assertEquals("auth.handle_taken", code(r));
        assertEquals("1", one("SELECT count(*) FROM auth.users"));
    }

    @Test
    void emailAndPasswordValidation() throws Exception {
        start("{\"leakCheck\":false}");
        for (String e : new String[]{"", "no-at", "a@b@c.org", "a,b@example.org", "<a>@example.org", "a b@example.org",
                "a".repeat(250) + "@example.org"}) {
            HttpResponse<String> r = register("user_" + Math.abs(e.hashCode() % 1000), e);
            assertEquals(400, r.statusCode(), e);
            assertEquals("auth.email_invalid", code(r), e);
        }
        for (String p : new String[]{"short", "x".repeat(11), "x".repeat(129)}) {
            HttpResponse<String> r = post("/register", form("gina_x", "gina@example.org", p), freshIp());
            assertEquals(400, r.statusCode());
            assertEquals("auth.password_invalid", code(r));
        }
        // 128 Code Points (Emoji = 2 UTF-16-Einheiten) sind erlaubt.
        assertEquals(200, post("/register", form("gina_y", "gina@example.org", "😀".repeat(128)), freshIp()).statusCode());
    }

    @Test
    void duplicateEmailLooksTheSameAndMailsTheOwner() throws Exception {
        start("{\"leakCheck\":false}");
        HttpResponse<String> first = register("hank_", "hank@example.org");
        mailBodies("hank@example.org", 1);
        HttpResponse<String> second = register("hank_2", "HANK@example.org");
        assertEquals(first.statusCode(), second.statusCode());
        assertEquals(first.body().replaceAll("(?s)<head.*?</head>", ""), second.body().replaceAll("(?s)<head.*?</head>", ""));
        List<String> all = mailBodies("hank@example.org", 2);
        assertTrue(all.stream().anyMatch(m -> m.contains("Betreff: Du hast schon ein Konto") && !m.contains("token=")), all.toString());
        assertEquals("1", one("SELECT count(*) FROM auth.users"));
        assertEquals("hank_", one("SELECT handle FROM auth.users"));
    }

    @Test
    void newAndDuplicatePathsHashExactlyOnce() throws Exception {
        start("{\"leakCheck\":false}");
        long before = Passwords.HASH_CALLS.get();
        assertEquals(200, register("once_a", "once@example.org").statusCode());
        assertEquals(1, Passwords.HASH_CALLS.get() - before, "neue Registrierung");
        before = Passwords.HASH_CALLS.get();
        assertEquals(200, register("once_b", "ONCE@example.org").statusCode());
        assertEquals(1, Passwords.HASH_CALLS.get() - before, "doppelte E-Mail");
    }

    @Test
    void rateLimitPerIp() throws Exception {
        start("{\"leakCheck\":false}");
        String ip = "10.9.9.9";
        for (int i = 0; i < 5; i++) {
            assertEquals(400, post("/register", form("x", "y", "z"), ip).statusCode());
        }
        HttpResponse<String> r = post("/register", form("x", "y", "z"), ip);
        assertEquals(429, r.statusCode());
        assertEquals("auth.rate_limited", code(r));
        assertEquals(400, post("/register", form("x", "y", "z"), "10.9.9.10").statusCode());
    }

    @Test
    void parallelHashLimitGives503() throws Exception {
        start("{\"leakCheck\":false,\"maxParallelHashes\":1}");
        java.util.concurrent.CountDownLatch inHash = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Passwords.hashHook = () -> {
            inHash.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            AtomicInteger first = new AtomicInteger();
            Thread t = Thread.startVirtualThread(() -> {
                try {
                    first.set(post("/register", form("par_a", "para@example.org", PW), freshIp()).statusCode());
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            assertTrue(inHash.await(10, java.util.concurrent.TimeUnit.SECONDS));
            // Die einzige Erlaubnis ist belegt: der zweite Request bekommt 503.
            HttpResponse<String> busy = post("/register", form("par_b", "parb@example.org", PW), freshIp());
            assertEquals(503, busy.statusCode());
            assertEquals("http.overloaded", code(busy));
            release.countDown();
            t.join();
            assertEquals(200, first.get());
        } finally {
            Passwords.hashHook = null;
            release.countDown();
        }
    }

    @Test
    void parallelSameEmailBehavesLikeSequential() throws Exception {
        start("{\"leakCheck\":false}");
        int[] st = raceBoth(form("race_a", "race@example.org", PW), form("race_b", "race@example.org", PW));
        assertEquals(200, st[0]);
        assertEquals(200, st[1]);
        assertEquals("1", one("SELECT count(*) FROM auth.users"));
        List<String> all = mailBodies("race@example.org", 2);
        assertTrue(all.stream().anyMatch(m -> m.contains("token=")), all.toString());
        assertTrue(all.stream().anyMatch(m -> m.contains("Betreff: Du hast schon ein Konto")), all.toString());
    }

    @Test
    void parallelSameHandleGives200And409() throws Exception {
        start("{\"leakCheck\":false}");
        int[] st = raceBoth(form("same_h", "h1@example.org", PW), form("SAME_H", "h2@example.org", PW));
        assertEquals(List.of(200, 409), java.util.stream.IntStream.of(st).sorted().boxed().toList());
        assertEquals("1", one("SELECT count(*) FROM auth.users"));
    }

    /** Beide Requests rechnen den Hash erst fertig (Barriere) und starten dann ihre tx fast gleichzeitig. */
    private int[] raceBoth(Map<String, String> a, Map<String, String> b) throws Exception {
        java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(2);
        Passwords.hashHook = () -> {
            try {
                barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
        try {
            int[] st = new int[2];
            Thread t1 = Thread.startVirtualThread(() -> st[0] = status(a));
            Thread t2 = Thread.startVirtualThread(() -> st[1] = status(b));
            t1.join();
            t2.join();
            return st;
        } finally {
            Passwords.hashHook = null;
        }
    }

    private int status(Map<String, String> f) {
        try {
            return post("/register", f, freshIp()).statusCode();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void existsMailIsLimitedPerAddress() throws Exception {
        start("{\"leakCheck\":false}");
        register("lim_a", "limit@example.org");
        mailBodies("limit@example.org", 1);
        HttpResponse<String> r1 = register("lim_b", "limit@example.org");
        HttpResponse<String> r2 = register("lim_c", "limit@example.org");
        HttpResponse<String> r3 = register("lim_d", "limit@example.org");
        assertEquals(200, r1.statusCode());
        assertEquals(r1.body().replaceAll("(?s)<head.*?</head>", ""), r3.body().replaceAll("(?s)<head.*?</head>", ""));
        assertEquals(200, r2.statusCode());
        // Eine Kontroll-Mail an eine andere Adresse zeigt, dass die Jobs der drei Versuche durch sind.
        register("lim_e", "control@example.org");
        mailBodies("control@example.org", 1);
        assertEquals(2, mailBodies("limit@example.org", 2).size());
    }

    @Test
    void ipv6LimiterKeysUseThe64Prefix() throws Exception {
        assertEquals(Limiter.ipKey("2001:db8:1:2:0:0:0:1"), Limiter.ipKey("2001:db8:1:2:aaaa:bbbb:cccc:dddd"));
        assertNotEquals(Limiter.ipKey("2001:db8:1:2:0:0:0:1"), Limiter.ipKey("2001:db8:1:3:0:0:0:1"));
        assertEquals("10.1.2.3", Limiter.ipKey("10.1.2.3"));
        start("{\"leakCheck\":false}");
        for (int i = 0; i < 5; i++) {
            assertEquals(400, post("/register", form("x", "y", "z"), "2001:db8:7:7:0:0:0:" + (i + 1)).statusCode());
        }
        assertEquals(429, post("/register", form("x", "y", "z"), "2001:db8:7:7:9:9:9:9").statusCode());
        assertEquals(400, post("/register", form("x", "y", "z"), "2001:db8:7:8:0:0:0:1").statusCode());
    }

    @Test
    void missingMailBlockIsStartError() throws Exception {
        ModuleException e = assertThrows(ModuleException.class,
                () -> start(JSON.readTree("{\"leakCheck\":false}"), null, List.of("127.0.0.1")));
        assertTrue(e.getMessage().contains("mail"), e.getMessage());
    }

    @Test
    void proxyWarningRules() throws Exception {
        assertTrue(AuthModule.proxyWarningNeeded("prod", List.of()));
        assertFalse(AuthModule.proxyWarningNeeded("prod", List.of("10.0.0.0/8")));
        assertFalse(AuthModule.proxyWarningNeeded("dev", List.of()));
        // Mandant dev ohne Proxys startet ohne diese WARN.
        ListAppender<ILoggingEvent> logs = attach("yb.mod.auth.AuthModule");
        try {
            start(JSON.readTree("{\"leakCheck\":false}"), new TenantConfig.Mail("log", "noreply@localhost"), List.of());
            assertTrue(logs.list.isEmpty());
        } finally {
            detach("yb.mod.auth.AuthModule", logs);
        }
    }

    @Test
    void heapGuardIsStartError() throws Exception {
        AuthConfig c = AuthConfig.parse(JSON.readTree("{\"maxParallelHashes\":4}"));
        c.checkHeap(Runtime.getRuntime().maxMemory());
        long need = 4L * 19456 * 1024;
        c.checkHeap(need * 2);
        assertThrows(ModuleException.class, () -> c.checkHeap(need * 2 - 1));
    }

    @Test
    void unverifiedAccountsExpireAfter48Hours() throws Exception {
        start("{\"leakCheck\":false}");
        register("old_u", "old@example.org");
        register("new_u", "new@example.org");
        register("ver_u", "ver@example.org");
        post("/verify", Map.of("token", verifyToken(mailBodies("ver@example.org", 1).getFirst())), freshIp());
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("UPDATE auth.users SET created_at = now() - interval '49 hours' WHERE handle IN ('old_u', 'ver_u')");
            s.execute("UPDATE auth.users SET created_at = now() - interval '47 hours' WHERE handle = 'new_u'");
        }
        try (Connection c = module("auth")) {
            c.setAutoCommit(false);
            Accounts.purgeUnverified(c);
            c.commit();
        }
        assertEquals("2", one("SELECT count(*) FROM auth.users"));
        assertNull(one("SELECT 1 FROM auth.users WHERE handle = 'old_u'"));
        assertEquals("2", one("SELECT count(*) FROM auth.credentials"));
    }

    @Test
    void unverifiedOwnerIsNeverPurged() throws Exception {
        start("{\"leakCheck\":false}");
        register("own_u", "own@example.org");
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            // Owner per Setup-Token, Mail nie bestätigt: Löschen hieße Aussperren bis zum nächsten Start.
            s.execute("UPDATE auth.users SET role = 'owner', created_at = now() - interval '49 hours' WHERE handle = 'own_u'");
        }
        try (Connection c = module("auth")) {
            c.setAutoCommit(false);
            Accounts.purgeUnverified(c);
            c.commit();
        }
        assertEquals("owner", one("SELECT role FROM auth.users WHERE handle = 'own_u'"));
    }

    @Test
    void roleCannotBeEscalatedToOwnerOrChangedOnOwnerByModuleRole() throws Exception {
        start("{\"leakCheck\":false}");
        register("priv_u", "priv@example.org");
        register("boss_u", "boss@example.org");
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("UPDATE auth.users SET role = 'owner' WHERE handle = 'boss_u'");
        }
        try (Connection c = module("auth"); Statement s = c.createStatement()) {
            // Admin vergeben darf das Modul (Owner-Funktion), Owner machen nie.
            assertThrows(java.sql.SQLException.class, () -> s.execute("UPDATE auth.users SET role = 'owner' WHERE handle = 'priv_u'"));
        }
        try (Connection c = module("auth"); Statement s = c.createStatement()) {
            assertThrows(java.sql.SQLException.class, () -> s.execute("UPDATE auth.users SET role = 'admin' WHERE handle = 'boss_u'"));
        }
        try (Connection c = module("auth"); Statement s = c.createStatement()) {
            assertThrows(java.sql.SQLException.class, () -> s.execute("UPDATE auth.users SET banned_until = 'infinity'"));
        }
        assertEquals("user", one("SELECT role FROM auth.users WHERE handle = 'priv_u'"));
        assertEquals("owner", one("SELECT role FROM auth.users WHERE handle = 'boss_u'"));
    }

    @Test
    void nonCanonicalTokensAreInvalid() throws Exception {
        String t = Tokens.generate();
        byte[] canonical = MessageDigest.getInstance("SHA-256").digest(java.util.Base64.getUrlDecoder().decode(t));
        assertTrue(java.util.Arrays.equals(Tokens.hash(t), canonical));
        // Padding und gekippte Endbits dekodieren evtl. zum selben Rohwert, sind aber nicht kanonisch.
        assertFalse(java.util.Arrays.equals(Tokens.hash(t + "="), canonical));
        char last = t.charAt(t.length() - 1);
        // Das letzte Zeichen trägt nur 4 nutzbare Bits: Varianten mit gleichen oberen Bits dekodieren gleich.
        String variant = null;
        for (char c : "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".toCharArray()) {
            String cand = t.substring(0, t.length() - 1) + c;
            if (c != last && java.util.Arrays.equals(java.util.Base64.getUrlDecoder().decode(cand), java.util.Base64.getUrlDecoder().decode(t))) {
                variant = cand;
                break;
            }
        }
        if (variant != null) {
            assertFalse(java.util.Arrays.equals(Tokens.hash(variant), canonical));
        }
    }

    // ---- Leak-Prüfung ----

    private HttpServer stub(AtomicReference<String> seenPath, AtomicReference<String> seenPadding, String sha1Suffix, int count) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/range/", ex -> {
            seenPath.set(ex.getRequestURI().getPath());
            seenPadding.set(ex.getRequestHeaders().getFirst("Add-Padding"));
            String body = "0000000000000000000000000000000000A:0\r\n" + sha1Suffix + ":" + count + "\r\n";
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        s.start();
        return s;
    }

    private static String sha1(String s) throws Exception {
        return HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void leakedPasswordIsRejectedWithKAnonymity() throws Exception {
        String h = sha1(PW);
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> pad = new AtomicReference<>();
        HttpServer s = stub(path, pad, h.substring(5), 42);
        try {
            start("{\"leakCheckUrl\":\"http://127.0.0.1:" + s.getAddress().getPort() + "/range/\"}");
            HttpResponse<String> r = register("ivan_", "ivan@example.org");
            assertEquals(400, r.statusCode());
            assertEquals("auth.password_pwned", code(r));
            assertEquals("/range/" + h.substring(0, 5), path.get());
            assertEquals("true", pad.get());
            assertEquals("0", one("SELECT count(*) FROM auth.users"));
            // Anderes Passwort: kein Treffer, geht durch.
            assertEquals(200, post("/register", form("ivan_", "ivan@example.org", "another long passphrase"), freshIp()).statusCode());
        } finally {
            s.stop(0);
        }
    }

    @Test
    void paddingZeroCountIsIgnored() throws Exception {
        String h = sha1(PW);
        HttpServer s = stub(new AtomicReference<>(), new AtomicReference<>(), h.substring(5), 0);
        try {
            start("{\"leakCheckUrl\":\"http://127.0.0.1:" + s.getAddress().getPort() + "/range/\"}");
            assertEquals(200, register("judy_", "judy@example.org").statusCode());
        } finally {
            s.stop(0);
        }
    }

    @Test
    void leakCheckFailsOpenWithoutLoggingThePassword() throws Exception {
        int dead;
        try (ServerSocket ss = new ServerSocket(0)) {
            dead = ss.getLocalPort();
        }
        ListAppender<ILoggingEvent> logs = attach("yb.mod.auth.LeakCheck");
        try {
            start("{\"leakCheckUrl\":\"http://127.0.0.1:" + dead + "/range/\"}");
            assertEquals(200, register("karl_", "karl@example.org").statusCode());
            assertEquals("1", one("SELECT count(*) FROM auth.users"));
            assertTrue(logs.list.stream().anyMatch(e -> e.getLevel().toString().equals("WARN")));
            String sha = sha1(PW);
            for (ILoggingEvent e : logs.list) {
                assertFalse(e.getFormattedMessage().contains(PW) || e.getFormattedMessage().contains(sha.substring(0, 5)));
            }
        } finally {
            detach("yb.mod.auth.LeakCheck", logs);
        }
    }

    @Test
    void leakCheckNon200FailsOpen() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", ex -> {
            ex.sendResponseHeaders(503, -1);
            ex.close();
        });
        s.start();
        try {
            start("{\"leakCheckUrl\":\"http://127.0.0.1:" + s.getAddress().getPort() + "/range/\"}");
            assertEquals(200, register("lena_", "lena@example.org").statusCode());
        } finally {
            s.stop(0);
        }
    }

    // ---- Setup-Token / Owner ----

    private String setupToken() throws Exception {
        long end = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < end && setupLog.list.isEmpty()) {
            Thread.sleep(50);
        }
        assertFalse(setupLog.list.isEmpty(), "kein Setup-Log");
        Matcher m = Pattern.compile("/register\\?setup=([A-Za-z0-9_-]+)").matcher(setupLog.list.getFirst().getFormattedMessage());
        assertTrue(m.find());
        assertEquals("WARN", setupLog.list.getFirst().getLevel().toString());
        return m.group(1);
    }

    @Test
    void setupTokenMakesExactlyOneOwner() throws Exception {
        start("{\"leakCheck\":false}");
        String token = setupToken();
        assertEquals(1, setupLog.list.size());
        assertEquals("1", one("SELECT count(*) FROM auth.tokens WHERE purpose = 'setup'"));
        assertEquals(200, get("/register?setup=" + token).statusCode());
        assertTrue(get("/register?setup=" + token).body().contains("name=\"setup\""));

        // falsches Token
        Map<String, String> bad = form("owner_", "owner@example.org", PW);
        bad.put("setup", "falsch");
        assertEquals("auth.setup_invalid", code(post("/register", bad, freshIp())));
        assertEquals("0", one("SELECT count(*) FROM auth.users"));

        Map<String, String> f = form("boss_", "boss@example.org", PW);
        f.put("setup", token);
        assertEquals(200, post("/register", f, freshIp()).statusCode());
        assertEquals("owner", one("SELECT role FROM auth.users WHERE handle = 'boss_'"));
        // nur einmal
        Map<String, String> g = form("boss2_", "boss2@example.org", PW);
        g.put("setup", token);
        assertEquals("auth.setup_invalid", code(post("/register", g, freshIp())));
        assertEquals("1", one("SELECT count(*) FROM auth.users"));
        // ohne Token ist man user
        register("normal_", "normal@example.org");
        assertEquals("user", one("SELECT role FROM auth.users WHERE handle = 'normal_'"));
    }

    @Test
    void secondOwnerIsImpossibleInTheDb() throws Exception {
        start("{\"leakCheck\":false}");
        String t1 = setupToken();
        kernel.stop();
        setupLog.list.clear();
        start("{\"leakCheck\":false}");
        String t2 = setupToken();
        assertNotEquals(t1, t2);
        Map<String, String> a = form("own_a", "owna@example.org", PW);
        a.put("setup", t1);
        assertEquals(200, post("/register", a, freshIp()).statusCode());
        Map<String, String> b = form("own_b", "ownb@example.org", PW);
        b.put("setup", t2);
        HttpResponse<String> r = post("/register", b, freshIp());
        assertEquals(400, r.statusCode());
        assertEquals("auth.setup_invalid", code(r));
        assertEquals("1", one("SELECT count(*) FROM auth.users WHERE role = 'owner'"));
        // Tombstone-Owner zählt nicht, weitere Starts mit Owner loggen nichts.
        kernel.stop();
        setupLog.list.clear();
        start("{\"leakCheck\":false}");
        // start() ist synchron: Ein Setup-Log wäre schon da.
        assertTrue(setupLog.list.isEmpty());
    }

    // ---- Logs ----

    @Test
    void noSecretsInLogs() throws Exception {
        start("{\"leakCheck\":false}");
        ListAppender<ILoggingEvent> all = attach("yb.mod.auth");
        try {
            register("log_", "logtest@example.org");
            String token = verifyToken(mailBodies("logtest@example.org", 1).getFirst());
            post("/verify", Map.of("token", token), freshIp());
            for (ILoggingEvent e : all.list) {
                String m = e.getFormattedMessage();
                assertFalse(m.contains(PW) || m.contains("logtest@example.org") || m.contains(token), m);
            }
        } finally {
            detach("yb.mod.auth", all);
        }
    }

    // ---- GDPR ----

    @Test
    void gdprExportAndTombstone() throws Exception {
        start("{\"leakCheck\":false}");
        register("mona_", "Mona@Example.org");
        mailBodies("mona@example.org", 1);
        UUID id = UUID.fromString(one("SELECT id FROM auth.users"));
        post("/verify", Map.of("token", verifyToken(mailBodies("mona@example.org", 1).getFirst())), freshIp());

        AuthGdpr hook = new AuthGdpr(crypto());
        try (Connection c = module("auth")) {
            c.setAutoCommit(false);
            JsonNode ex = hook.export(id, c);
            assertEquals("mona_", ex.path("handle").asText());
            assertEquals("mona@example.org", ex.path("email").asText());
            assertEquals("user", ex.path("role").asText());
            assertFalse(ex.path("created_at").isMissingNode());
            assertFalse(ex.path("verified_at").isNull());
            c.rollback();
        }
        for (int i = 0; i < 2; i++) { // idempotent
            try (Connection c = module("auth")) {
                c.setAutoCommit(false);
                hook.delete(id, new yb.kernel.gdpr.DeleteOptions(true), c);
                c.commit();
            }
        }
        assertEquals("deleted_" + id.toString().replace("-", "").substring(24), one("SELECT handle FROM auth.users"));
        assertNull(one("SELECT email_enc FROM auth.users"));
        assertNull(one("SELECT email_hash FROM auth.users"));
        assertTrue(one("SELECT deleted_at FROM auth.users") != null);
        assertEquals("0", one("SELECT count(*) FROM auth.credentials"));
        assertEquals("0", one("SELECT count(*) FROM auth.tokens WHERE user_id IS NOT NULL"));
        // die Adresse ist wieder frei
        assertEquals(200, register("mona_2", "mona@example.org").statusCode());
        assertEquals("2", one("SELECT count(*) FROM auth.users"));
        try (Connection c = module("auth")) {
            assertNull(hook.export(id, c).path("email").textValue());
        }
    }

    @Test
    void emailMustBePresentUnlessDeleted() throws Exception {
        start("{\"leakCheck\":false}");
        register("nina_", "nina@example.org");
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            assertThrows(java.sql.SQLException.class, () -> s.execute("UPDATE auth.users SET email_enc = NULL"));
        }
    }
}
