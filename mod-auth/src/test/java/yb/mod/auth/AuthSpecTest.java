package yb.mod.auth;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.Module;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec-Tests für mod-auth, PR A (Registrierung), geschrieben nur nach Handoff 12 und Vertrag A.
 *
 * Annahmen:
 * <ul>
 * <li>{@code mod-legal} liegt zur Laufzeit im Test-Classpath (test-scope), beide Module kommen per
 *     {@link ServiceLoader}; es gibt keinen Compile-Zugriff auf {@code LegalModule}.</li>
 * <li>Mandant hat den Slug {@code dev} (nur dort ist LogMail erlaubt), eigene Rechtstexte liegen in einem
 *     {@code @TempDir} unter {@code legal/}.</li>
 * <li>Tabelle {@code auth.users} hat {@code id, handle, role, verified_at, deleted_at}, {@code auth.tokens} hat
 *     {@code token_hash, purpose, used_at} (Entwurf), {@code auth.credentials} hat {@code kind, secret} mit dem
 *     Argon2-Encoded-String ({@code $argon2id$...}) als bytea, {@code legal.consents} hat
 *     {@code user_id, kind, version}.</li>
 * <li>Der Mail-Job {@code auth.mail} läuft mit den Standard-Intervallen des Schedulers (Wartezeit bis 30 s).</li>
 * <li>Die LogMail-Zeile enthält Empfänger und Body ({@code Mail von … an <to>, Betreff: …\n<body>}); die
 *     Exists-Mail enthält den Text "schon ein Konto" (de, Standardsprache).</li>
 * <li>Die Erfolgsantwort enthält nichts Userabhängiges (Body-Gleichheit byte-genau).</li>
 * <li>Fehlerantworten werden mit {@code Accept: application/problem+json} abgefragt und tragen {@code code}.</li>
 * <li>Ein Setup-Token wird beim Start vor dem ersten Request angelegt und geloggt.</li>
 * </ul>
 */
class AuthSpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PASSWORD = "correct-horse-battery";
    private static final Pattern VERIFY_URL = Pattern.compile(ORIGIN + "/verify\\?token=([A-Za-z0-9_-]+)");
    private static final Pattern SETUP_URL = Pattern.compile("/register\\?setup=([A-Za-z0-9_-]+)");
    private static final String BAD_TOKEN = "A".repeat(43);

    @TempDir
    Path tenantDir;

    private Kernel kernel;
    private final AtomicInteger ipCounter = new AtomicInteger(10);
    private final List<HttpServer> stubs = new ArrayList<>();
    private Logger mailLogger;
    private Logger setupLogger;
    private ListAppender<ILoggingEvent> mailLog;
    private ListAppender<ILoggingEvent> setupLog;
    private Level mailLevel;
    private Level setupLevel;
    private String ip;

    @BeforeEach
    void setUp() throws Exception {
        resetDb();
        Path legal = tenantDir.resolve("legal");
        Files.createDirectories(legal);
        for (String kind : List.of("terms", "privacy")) {
            Files.writeString(legal.resolve(kind + ".de.md"), kind + " Text", StandardCharsets.UTF_8);
            Files.writeString(legal.resolve(kind + ".en.md"), kind + " text", StandardCharsets.UTF_8);
        }
        mailLogger = (Logger) LoggerFactory.getLogger("yb.mail.dev");
        setupLogger = (Logger) LoggerFactory.getLogger("yb.mod.auth.setup");
        mailLevel = mailLogger.getLevel();
        setupLevel = setupLogger.getLevel();
        mailLogger.setLevel(Level.INFO);
        setupLogger.setLevel(Level.WARN);
        mailLog = attach(mailLogger);
        setupLog = attach(setupLogger);
        ip = nextIp();
    }

    @AfterEach
    void tearDown() {
        if (kernel != null) {
            kernel.stop();
            kernel = null;
        }
        for (HttpServer s : stubs) {
            s.stop(0);
        }
        mailLogger.detachAppender(mailLog);
        setupLogger.detachAppender(setupLog);
        mailLogger.setLevel(mailLevel);
        setupLogger.setLevel(setupLevel);
    }

    private static ListAppender<ILoggingEvent> attach(Logger l) {
        ListAppender<ILoggingEvent> a = new ListAppender<>();
        a.start();
        l.addAppender(a);
        return a;
    }

    private String nextIp() {
        return "10.1.0." + ipCounter.getAndIncrement();
    }

    // ---------- Start ----------

    private static ObjectNode authConfig(String leakUrl, Integer memory, Integer iterations, Integer maxHashes) {
        ObjectNode a = JSON.createObjectNode();
        a.put("leakCheck", leakUrl != null);
        if (leakUrl != null) {
            a.put("leakCheckUrl", leakUrl);
        }
        if (memory != null) {
            ObjectNode argon = a.putObject("argon2");
            argon.put("memoryKiB", memory);
            argon.put("iterations", iterations);
            argon.put("parallelism", 1);
        }
        if (maxHashes != null) {
            a.put("maxParallelHashes", maxHashes);
        }
        return a;
    }

    private Kernel startWith(ObjectNode auth) {
        Map<String, JsonNode> config = new HashMap<>();
        config.put("auth", auth);
        TenantConfig cfg = new TenantConfig("dev", "Test",
                new TenantConfig.Http(0, 1024 * 1024, new TenantConfig.Limits(200, 50, 5), List.of(ORIGIN),
                        List.of("127.0.0.1", "::1")),
                dbConfig(), new TenantConfig.Jobs(2), WS, TEXTS, List.of("legal", "auth"), config,
                new TenantConfig.Mail("log", "noreply@localhost"), null);
        // mod-auth darf mod-legal nicht kennen (Architektur-Test), deshalb die Test-Attrappe StubLegal mit denselben Ports
        return TestKernel.start(cfg, secrets(), crypto(), tenantDir, List.<Module>of(new StubLegal(), new AuthModule()));
    }

    /** Standard: Leak-Check aus (kein Netz). */
    private void start() {
        kernel = startWith(authConfig(null, null, null, null));
    }

    private void startWithLeak(String url) {
        kernel = startWith(authConfig(url, null, null, null));
    }

    private void restart() {
        kernel.stop();
        kernel = null;
        start();
    }

    // ---------- HTTP ----------

    record Resp(int status, String body) {
        String code() {
            try {
                return JSON.readTree(body).path("code").asText();
            } catch (IOException | RuntimeException e) {
                return "";
            }
        }
    }

    private static String form(Map<String, String> fields) {
        StringBuilder sb = new StringBuilder();
        for (var e : fields.entrySet()) {
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private Resp send(HttpRequest.Builder b) throws Exception {
        try (HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            HttpResponse<String> r = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
            return new Resp(r.statusCode(), r.body());
        }
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + kernel.port() + path);
    }

    private Resp get(String path) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).header("X-Forwarded-For", ip));
    }

    private Resp post(String path, Map<String, String> fields, String clientIp, boolean withOrigin) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/problem+json")
                .header("X-Forwarded-For", clientIp)
                .POST(HttpRequest.BodyPublishers.ofString(form(fields)));
        if (withOrigin) {
            b.header("Origin", ORIGIN);
        }
        return send(b);
    }

    private static Map<String, String> reg(String handle, String email, String password, boolean consent) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("handle", handle);
        m.put("email", email);
        m.put("password", password);
        if (consent) {
            m.put("consent", "on");
        }
        return m;
    }

    /** Jede Registrierung über diesen Helfer kommt von einer neuen IP, damit das Limit (5/h) andere Tests nicht stört. */
    private Resp register(String handle, String email, String password) throws Exception {
        return post("/register", reg(handle, email, password, true), nextIp(), true);
    }

    private static void assertError(Resp r, int status, String code) {
        assertEquals(status, r.status(), r.body());
        assertEquals(code, r.code(), r.body());
    }

    // ---------- Mail ----------

    private List<String> mails() {
        List<String> r = new ArrayList<>();
        for (ILoggingEvent e : new ArrayList<>(mailLog.list)) {
            r.add(e.getFormattedMessage());
        }
        return r;
    }

    private String awaitMail(Predicate<String> p) throws Exception {
        long end = System.nanoTime() + 30_000_000_000L;
        while (System.nanoTime() < end) {
            for (String m : mails()) {
                if (p.test(m)) {
                    return m;
                }
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Mail nicht angekommen, bisher: " + mails());
    }

    private String verifyToken(String email) throws Exception {
        String mail = awaitMail(m -> m.contains(email) && VERIFY_URL.matcher(m).find());
        Matcher m = VERIFY_URL.matcher(mail);
        assertTrue(m.find());
        return m.group(1);
    }

    // ---------- DB ----------

    private static long count(String sql, Object... args) throws SQLException {
        try (Connection c = superuser(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static String scalar(String sql, Object... args) throws SQLException {
        try (Connection c = superuser(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static long users() throws SQLException {
        return count("SELECT count(*) FROM auth.users");
    }

    // ---------- Leak-Stub ----------

    /** Antwortet auf GET /range/<PREFIX>; zählt Requests, merkt sich Pfad und Padding-Header. */
    private static final class Stub {
        final List<String> paths = new CopyOnWriteArrayList<>();
        final List<String> padding = new CopyOnWriteArrayList<>();
        HttpServer server;

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/range/";
        }
    }

    private Stub stub(int status, String body) throws IOException {
        Stub s = new Stub();
        s.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.server.createContext("/range/", ex -> {
            s.paths.add(ex.getRequestURI().getPath());
            s.padding.add(String.valueOf(ex.getRequestHeaders().getFirst("Add-Padding")));
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
            if (b.length > 0) {
                ex.getResponseBody().write(b);
            }
            ex.close();
        });
        s.server.start();
        stubs.add(s.server);
        return s;
    }

    private static String sha1Upper(String s) throws Exception {
        return HexFormat.of().withUpperCase().formatHex(
                MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    // ===================== Tests =====================

    @Test
    void registerThenVerifyFlow() throws Exception {
        start();
        Resp page = get("/register");
        assertEquals(200, page.status());
        assertTrue(page.body().contains("action=\"/register\""));
        assertTrue(page.body().contains("name=\"handle\"") && page.body().contains("name=\"email\"")
                && page.body().contains("name=\"password\"") && page.body().contains("name=\"consent\""));
        assertTrue(page.body().contains("/legal/terms") && page.body().contains("/legal/privacy"));
        assertFalse(page.body().contains("name=\"setup\""));

        Resp r = register("alice", "alice@example.com", PASSWORD);
        assertEquals(200, r.status(), r.body());
        assertEquals(1, users());
        assertEquals("user", scalar("SELECT role FROM auth.users WHERE handle = 'alice'"));
        assertNull(scalar("SELECT verified_at FROM auth.users WHERE handle = 'alice'"));
        assertEquals(1, count("SELECT count(*) FROM auth.credentials WHERE kind = 'password'"));
        assertEquals(1, count("SELECT count(*) FROM auth.tokens WHERE purpose = 'verify'"));

        String token = verifyToken("alice@example.com");
        // Nur der Hash steht in der DB, nie das Rohtoken.
        byte[] raw = Base64.getUrlDecoder().decode(token);
        assertEquals(32, raw.length);
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(raw);
        assertEquals(1, count("SELECT count(*) FROM auth.tokens WHERE token_hash = ? AND purpose = 'verify'", hash));

        // GET ändert nichts, zeigt ein Formular mit verstecktem Token.
        Resp g = get("/verify?token=" + token);
        assertEquals(200, g.status());
        assertTrue(g.body().contains("action=\"/verify\"") && g.body().contains("name=\"token\""));
        assertNull(scalar("SELECT verified_at FROM auth.users WHERE handle = 'alice'"));

        Resp v = post("/verify", Map.of("token", token), ip, true);
        assertEquals(200, v.status(), v.body());
        assertNotNull(scalar("SELECT verified_at FROM auth.users WHERE handle = 'alice'"));
        assertEquals(1, count("SELECT count(*) FROM auth.tokens WHERE token_hash = ? AND used_at IS NOT NULL", hash));

        // Wiederverwendung.
        assertError(post("/verify", Map.of("token", token), ip, true), 400, "auth.token_invalid");
    }

    @Test
    void verifyWithUnknownTokenFails() throws Exception {
        start();
        assertError(post("/verify", Map.of("token", BAD_TOKEN), ip, true), 400, "auth.token_invalid");
        assertError(post("/verify", Map.of("token", ""), ip, true), 400, "auth.token_invalid");
    }

    @Test
    void duplicateEmailGivesIdenticalResponseNoSecondUserAndExistsMail() throws Exception {
        start();
        Resp first = register("alice", "alice@example.com", PASSWORD);
        Resp fresh = register("bob", "bob@example.com", PASSWORD);
        assertEquals(200, first.status());
        assertEquals(200, fresh.status());
        verifyToken("alice@example.com");
        assertEquals(2, users());

        // gleiche E-Mail wie alice (Groß/Klein und Rand-Leerzeichen egal), anderer Handle
        Resp dup = register("carol", "Alice@Example.com", PASSWORD);
        assertEquals(200, dup.status(), dup.body());
        assertEquals(fresh.body(), dup.body(), "Antwort muss identisch zu einer frischen Registrierung sein");
        assertEquals(first.body(), dup.body());
        assertEquals(2, users());
        assertEquals(0, count("SELECT count(*) FROM auth.users WHERE lower(handle) = 'carol'"));

        String exists = awaitMail(m -> m.contains("schon ein Konto"));
        assertTrue(exists.contains("alice@example.com") || exists.contains("Alice@Example.com"), exists);
        assertFalse(exists.contains("/verify?token="), "Exists-Mail enthält kein Token");
        assertEquals(2, count("SELECT count(*) FROM auth.tokens WHERE purpose = 'verify'"));
    }

    @Test
    void handleRules() throws Exception {
        start();
        int i = 0;
        for (String bad : List.of("ab", "a".repeat(25), "bad name", "bad-name", "bäd", "a@b", "")) {
            assertError(register(bad, "bad" + (i++) + "@example.com", PASSWORD), 400, "auth.handle_invalid");
        }
        // Grenzen sind gültig
        assertEquals(200, register("abc", "a1@example.com", PASSWORD).status());
        assertEquals(200, register("a".repeat(24), "a2@example.com", PASSWORD).status());
        assertEquals(200, register("Under_Score9", "a3@example.com", PASSWORD).status());

        for (String reserved : List.of("admin", "Admin", "ROOT", "system", "support", "owner", "auth", "legal",
                "api", "www", "mail", "help", "info", "null", "undefined", "deleted", "deleted_abc123",
                "DELETED_x1y2")) {
            assertError(register(reserved, "res" + (i++) + "@example.com", PASSWORD), 400, "auth.handle_invalid");
        }
        assertEquals(3, users());
    }

    @Test
    void takenHandleIsCaseInsensitiveConflict() throws Exception {
        start();
        assertEquals(200, register("Dora", "dora@example.com", PASSWORD).status());
        assertError(register("dora", "other@example.com", PASSWORD), 409, "auth.handle_taken");
        assertError(register("DORA", "other2@example.com", PASSWORD), 409, "auth.handle_taken");
        assertEquals(1, users());
    }

    @Test
    void passwordLengthCountsCodePoints() throws Exception {
        start();
        String emoji = "😀"; // 1 Code Point, 2 UTF-16-Einheiten
        assertError(register("pw11", "pw11@example.com", emoji.repeat(11)), 400, "auth.password_invalid");
        assertEquals(200, register("pw12", "pw12@example.com", emoji.repeat(12)).status());
        assertEquals(200, register("pw128", "pw128@example.com", "a".repeat(128)).status());
        assertError(register("pw129", "pw129@example.com", "a".repeat(129)), 400, "auth.password_invalid");
        assertError(register("pw129b", "pw129b@example.com", emoji.repeat(129)), 400, "auth.password_invalid");
        assertEquals(2, users());
    }

    @Test
    void invalidEmailRejected() throws Exception {
        start();
        for (String bad : List.of("nomail", "a@b@c.de", "a b@example.com", "<a>@example.com", "a,b@example.com",
                "a@example.com;b@example.com", "a".repeat(250) + "@example.com")) {
            assertError(register("mailtest", bad, PASSWORD), 400, "auth.email_invalid");
        }
        assertEquals(0, users());
    }

    @Test
    void leakCheckHitRejectsAndSendsPrefixOnlyWithPadding() throws Exception {
        String sha = sha1Upper(PASSWORD);
        Stub s = stub(200, "0018A45C4D1DEF81644B54AB7F969B88D65:0\r\n"
                + sha.substring(5) + ":42\r\n" + "00D4F6E8FA6EECAD2A3AA415EEC418D38EC:3\r\n");
        startWithLeak(s.url());
        assertError(register("leaky", "leaky@example.com", PASSWORD), 400, "auth.password_pwned");
        assertEquals(0, users());
        assertEquals(List.of("/range/" + sha.substring(0, 5)), s.paths);
        assertEquals(List.of("true"), s.padding);
    }

    @Test
    void leakCheckPaddingEntryWithCountZeroIsAccepted() throws Exception {
        String sha = sha1Upper(PASSWORD);
        Stub s = stub(200, sha.substring(5) + ":0\r\n00D4F6E8FA6EECAD2A3AA415EEC418D38EC:3\r\n");
        startWithLeak(s.url());
        assertEquals(200, register("padded", "padded@example.com", PASSWORD).status());
        assertEquals(1, users());
        assertEquals(1, s.paths.size());
    }

    @Test
    void leakCheckNoHitAccepted() throws Exception {
        Stub s = stub(200, "00D4F6E8FA6EECAD2A3AA415EEC418D38EC:3\r\n");
        startWithLeak(s.url());
        assertEquals(200, register("clean", "clean@example.com", PASSWORD).status());
        assertEquals(1, users());
    }

    @Test
    void leakCheckFailsOpenOnServerErrorAndDeadPort() throws Exception {
        Stub s = stub(500, "");
        startWithLeak(s.url());
        assertEquals(200, register("open500", "open500@example.com", PASSWORD).status());
        assertEquals(1, users());
        kernel.stop();
        kernel = null;

        int dead;
        try (var ss = new java.net.ServerSocket(0)) {
            dead = ss.getLocalPort();
        }
        startWithLeak("http://127.0.0.1:" + dead + "/range/");
        assertEquals(200, register("opendead", "opendead@example.com", PASSWORD).status());
        assertEquals(2, users());
    }

    @Test
    void noConsentNoAccount() throws Exception {
        start();
        Resp r = post("/register", reg("noconsent", "nc@example.com", PASSWORD, false), ip, true);
        assertError(r, 400, "auth.consent_required");
        assertEquals(0, users());
        assertEquals(0, count("SELECT count(*) FROM auth.tokens WHERE purpose = 'verify'"));
        assertEquals(0, count("SELECT count(*) FROM legal.consents"));
    }

    @Test
    void consentRowsForTermsAndPrivacyExistAfterRegistration() throws Exception {
        start();
        assertEquals(200, register("cons", "cons@example.com", PASSWORD).status());
        Map<String, Integer> got = new HashMap<>();
        try (Connection c = superuser(); PreparedStatement ps = c.prepareStatement(
                "SELECT k.kind, k.version FROM legal.consents k JOIN auth.users u ON u.id = k.user_id "
                        + "WHERE u.handle = 'cons'");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                got.put(rs.getString(1), rs.getInt(2));
            }
        }
        assertEquals(Map.of("terms", 1, "privacy", 1), got);
    }

    @Test
    void setupTokenLoggedOnceMakesOwnerAndCannotBeReused() throws Exception {
        start();
        List<String> warns = new ArrayList<>();
        for (ILoggingEvent e : new ArrayList<>(setupLog.list)) {
            assertEquals(Level.WARN, e.getLevel());
            warns.add(e.getFormattedMessage());
        }
        assertEquals(1, warns.size(), "genau eine Setup-Zeile: " + warns);
        Matcher m = SETUP_URL.matcher(warns.get(0));
        assertTrue(m.find(), warns.get(0));
        String setup = m.group(1);
        assertEquals(1, count("SELECT count(*) FROM auth.tokens WHERE purpose = 'setup'"));

        // Formular trägt das Setup-Feld
        Resp page = get("/register?setup=" + setup);
        assertTrue(page.body().contains("name=\"setup\""));

        // falsches Token
        Map<String, String> bad = reg("boss", "boss@example.com", PASSWORD, true);
        bad.put("setup", BAD_TOKEN);
        assertError(post("/register", bad, ip, true), 400, "auth.setup_invalid");
        assertEquals(0, users());

        Map<String, String> good = reg("boss", "boss@example.com", PASSWORD, true);
        good.put("setup", setup);
        Resp r = post("/register", good, ip, true);
        assertEquals(200, r.status(), r.body());
        assertEquals("owner", scalar("SELECT role FROM auth.users WHERE handle = 'boss'"));
        assertEquals(1, count("SELECT count(*) FROM auth.tokens WHERE purpose = 'setup' AND used_at IS NOT NULL"));

        Map<String, String> again = reg("second", "second@example.com", PASSWORD, true);
        again.put("setup", setup);
        assertError(post("/register", again, ip, true), 400, "auth.setup_invalid");
        assertEquals(1, users());

        // Ohne Token wird man nie Owner.
        assertEquals(200, register("normal", "normal@example.com", PASSWORD).status());
        assertEquals("user", scalar("SELECT role FROM auth.users WHERE handle = 'normal'"));
        assertEquals(1, count("SELECT count(*) FROM auth.users WHERE role = 'owner'"));
    }

    @Test
    void restartWithOwnerLogsNoSetupToken() throws Exception {
        start();
        Matcher m = SETUP_URL.matcher(setupLog.list.get(0).getFormattedMessage());
        assertTrue(m.find());
        Map<String, String> f = reg("boss", "boss@example.com", PASSWORD, true);
        f.put("setup", m.group(1));
        assertEquals(200, post("/register", f, ip, true).status());
        long tokensBefore = count("SELECT count(*) FROM auth.tokens WHERE purpose = 'setup'");

        setupLog.list.clear();
        restart();
        assertEquals(0, setupLog.list.size(), "mit Owner kein Setup-Log: " + setupLog.list);
        assertEquals(tokensBefore, count("SELECT count(*) FROM auth.tokens WHERE purpose = 'setup'"));
    }

    @Test
    void restartWithoutOwnerCreatesAndLogsAnotherSetupToken() throws Exception {
        start();
        assertEquals(1, setupLog.list.size());
        setupLog.list.clear();
        restart();
        assertEquals(1, setupLog.list.size());
        assertEquals(2, count("SELECT count(*) FROM auth.tokens WHERE purpose = 'setup'"));
    }

    @Test
    void registrationRateLimitIsPerClientIp() throws Exception {
        start();
        String other = nextIp();
        for (int i = 0; i < 5; i++) {
            assertError(post("/register", reg("rl" + i, "rl" + i + "@example.com", PASSWORD, false), ip, true),
                    400, "auth.consent_required");
        }
        assertError(post("/register", reg("rl6", "rl6@example.com", PASSWORD, false), ip, true),
                429, "auth.rate_limited");
        // Auch ein gültiger Versuch ist dann gesperrt.
        assertError(post("/register", reg("rlvalid", "rlvalid@example.com", PASSWORD, true), ip, true), 429,
                "auth.rate_limited");
        assertEquals(0, users());

        // Andere IP unberührt.
        Resp ok = post("/register", reg("rlother", "rlother@example.com", PASSWORD, true), other, true);
        assertEquals(200, ok.status(), ok.body());
        assertEquals(1, users());
    }

    @Test
    void rateLimitCountsSuccessfulRegistrationsToo() throws Exception {
        start();
        for (int i = 0; i < 5; i++) {
            assertEquals(200, post("/register", reg("ok" + i, "ok" + i + "@example.com", PASSWORD, true), ip, true).status());
        }
        assertError(post("/register", reg("ok5", "ok5@example.com", PASSWORD, true), ip, true), 429, "auth.rate_limited");
        assertEquals(5, users());
    }

    @Test
    void badArgon2PairFailsStart() {
        for (int[] p : new int[][] {{1000, 1}, {19456, 1}, {47104, 2}, {19456, 3}}) {
            assertThrows(RuntimeException.class, () -> kernel = startWith(authConfig(null, p[0], p[1], null)),
                    "Paar " + p[0] + "/" + p[1] + " ist nicht erlaubt");
            assertNull(kernel);
        }
    }

    @Test
    void allowedArgon2PairStartsAndIsUsed() throws Exception {
        kernel = startWith(authConfig(null, 12288, 3, null));
        assertEquals(200, register("argon", "argon@example.com", PASSWORD).status());
        String hash = scalar("SELECT convert_from(secret, 'UTF8') FROM auth.credentials LIMIT 1");
        assertNotNull(hash);
        assertTrue(hash.startsWith("$argon2id$"), hash);
        assertTrue(hash.contains("m=12288,t=3,p=1"), hash);
    }

    @Test
    void invalidMaxParallelHashesFailsStart() {
        for (int n : new int[] {0, -1, 65}) {
            assertThrows(RuntimeException.class, () -> kernel = startWith(authConfig(null, null, null, n)),
                    "maxParallelHashes " + n);
            assertNull(kernel);
        }
    }

    @Test
    void postWithoutOriginIsForbiddenAndCreatesNothing() throws Exception {
        start();
        Resp r = post("/register", reg("csrf", "csrf@example.com", PASSWORD, true), ip, false);
        assertEquals(403, r.status(), r.body());
        assertEquals(0, users());
        assertEquals(403, post("/verify", Map.of("token", BAD_TOKEN), ip, false).status());
    }

    @Test
    void passwordAndEmailAreNeverStoredInPlaintext() throws Exception {
        start();
        assertEquals(200, register("hashy", "hashy@example.com", PASSWORD).status());
        String hash = scalar("SELECT convert_from(secret, 'UTF8') FROM auth.credentials LIMIT 1");
        assertTrue(hash.startsWith("$argon2id$"), hash);
        assertFalse(hash.contains(PASSWORD));
        assertNotEquals(PASSWORD, hash);
        assertEquals(0, count("SELECT count(*) FROM auth.users WHERE email_enc = convert_to('hashy@example.com', 'UTF8')"));
        assertEquals(0, count("SELECT count(*) FROM auth.users WHERE email_hash = convert_to('hashy@example.com', 'UTF8')"));
    }
}
