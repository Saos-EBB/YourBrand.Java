package yb.mod.devseed;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.Module;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.LocalDate;
import java.time.Period;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Seed, Idempotenz, Sicherheitsgrenzen (nur dev, kein Passwort in der Config) und die Seite {@code /devseed}. */
class DevseedTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PASSWORD = "seed-password-for-tests";
    private static final List<String> NAMES = List.of("auth", "media", "profile", "connections", "discover", "chat", "devseed");

    Kernel kernel;
    HttpClient http;

    @BeforeEach
    void setUp() throws Exception {
        resetDb();
        Stubs.CALLS.passwords.clear();
        Stubs.CALLS.published.clear();
        Stubs.CALLS.photoSet.clear();
        Stubs.CALLS.photos.clear();
        Stubs.CALLS.approvalChecks.clear();
        Stubs.CALLS.messages.clear();
        Stubs.CALLS.created.set(0);
        Seeder.baseDelay = Duration.ofMillis(100);
        Stubs.CALLS.photoOwner.clear();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
            kernel = null;
        }
        http.close();
    }

    private void start(String slug, String devseedJson, Function<String, String> env) throws Exception {
        List<Module> mods = List.of(new Stubs.Auth(), new Stubs.Media(), new Stubs.Profile(), new Stubs.Connections(),
                new Stubs.Discover(), new Stubs.Chat(), new DevseedModule(env));
        TenantConfig base = tenant(slug, NAMES);
        Map<String, JsonNode> cfg = devseedJson == null ? Map.of() : Map.of("devseed", JSON.readTree(devseedJson));
        TenantConfig t = new TenantConfig(base.slug(), base.name(), base.http(), base.db(), base.jobs(), base.ws(),
                base.texts(), base.modules(), cfg);
        kernel = TestKernel.startFastJobs(t, secrets(), crypto(), null, mods);
    }

    private static Function<String, String> env(String password) {
        return k -> DevseedModule.ENV_PASSWORD.equals(k) ? password : null;
    }

    private static void await(BooleanSupplier cond) throws Exception {
        long end = System.currentTimeMillis() + 30_000;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > end) {
                throw new AssertionError("Zeit abgelaufen");
            }
            Thread.sleep(100);
        }
    }

    private UUID user(String handle, String role) throws Exception {
        UUID id = UUID.randomUUID();
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO auth.users (id, handle, role) VALUES (?, ?, ?)")) {
            p.setObject(1, id);
            p.setString(2, handle);
            p.setString(3, role);
            p.executeUpdate();
        }
        return id;
    }

    private int count(String sql) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(sql); ResultSet rs = p.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private HttpResponse<String> send(String method, UUID as, String path) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + path))
                .header("Origin", ORIGIN).header("Accept", "text/html");
        if (as != null) {
            b.header("X-Test-User", as.toString());
        }
        b.method(method, "POST".equals(method) ? HttpRequest.BodyPublishers.ofString("") : HttpRequest.BodyPublishers.noBody());
        if ("POST".equals(method)) {
            b.header("Content-Type", "application/x-www-form-urlencoded");
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void refusesEveryTenantExceptDev() {
        // Die Attrappen bieten ihre Ports hier nicht an: devseed muss schon vorher mit eigener Meldung scheitern.
        Exception e = assertThrows(Exception.class, () -> start("prod", "{\"users\": 2}", env(PASSWORD)));
        assertTrue(String.valueOf(e.getMessage()).contains("devseed ist nur im Mandanten dev erlaubt"), e.getMessage());
        assertTrue(Stubs.CALLS.passwords.isEmpty());
    }

    @Test
    void passwordInConfigIsAStartError() {
        Exception e = assertThrows(Exception.class, () -> start("dev", "{\"password\": \"x\"}", env(PASSWORD)));
        assertTrue(String.valueOf(e.getMessage()).contains("YB_DEVSEED_PASSWORD"), e.getMessage());
        assertFalse(String.valueOf(e.getMessage()).contains(PASSWORD));
    }

    @Test
    void invalidConfigIsAStartError() {
        assertThrows(Exception.class, () -> start("dev", "{\"users\": 201}", env(PASSWORD)));
        assertThrows(Exception.class, () -> start("dev", "{\"users\": 5, \"foo\": 1}", env(PASSWORD)));
        assertThrows(Exception.class, () -> start("dev", "{\"center\": [1]}", env(PASSWORD)));
        assertThrows(Exception.class, () -> start("dev", "{\"users\": 5}", env("zu kurz")));
    }

    @Test
    void withoutPasswordNothingIsCreated() throws Exception {
        start("dev", "{\"users\": 3}", env(null));
        Thread.sleep(1500);
        assertEquals(0, Stubs.CALLS.created.get());
        assertEquals(0, count("SELECT count(*) FROM auth.users"));
    }

    @Test
    void seedsUsersWithProfilesAndPhotosAndIsIdempotent() throws Exception {
        start("dev", "{\"users\": 5, \"center\": [48.2082, 16.3738], \"radiusKm\": 30}", env(PASSWORD));
        await(() -> Stubs.CALLS.photoSet.size() == 5);

        assertEquals(5, count("SELECT count(*) FROM auth.users WHERE handle ~ '^seed_0[1-5]$'"));
        assertEquals(5, Stubs.CALLS.published.size());
        assertEquals(new HashSet<>(List.of(PASSWORD)), new HashSet<>(Stubs.CALLS.passwords));
        for (Stubs.Publish p : Stubs.CALLS.published) {
            int age = Period.between(p.birth(), LocalDate.now()).getYears();
            assertTrue(age >= 20 && age <= 45, "Alter " + age);
            assertTrue(p.interests().size() >= 3 && p.interests().size() <= 6);
            assertEquals(p.interests().size(), new HashSet<>(p.interests()).size());
            assertTrue(distanceKm(48.2082, 16.3738, p.lat(), p.lon()) <= 31, "Radius");
            assertNotNull(p.name());
            assertEquals(Stubs.CALLS.photoSet.get(p.user()) != null, true);
        }
        for (byte[] png : Stubs.CALLS.photos.values()) {
            assertEquals((byte) 0x89, png[0]);
            assertEquals((byte) 'P', png[1]);
        }
        // Wiederholung des Fotos: erst der zweite Abruf gibt frei.
        assertTrue(Stubs.CALLS.approvalChecks.values().stream().allMatch(n -> n.get() >= 2));

        kernel.stop();
        start("dev", "{\"users\": 5}", env(PASSWORD));
        Thread.sleep(1500);
        assertEquals(5, Stubs.CALLS.created.get());
        assertEquals(5, Stubs.CALLS.published.size());
    }

    @Test
    void completesHalfCreatedUsersWithoutDuplicatePhotos() throws Exception {
        // Konto ohne Profil (ein früherer Lauf brach ab) und eines mit wartendem Foto.
        start("dev", "{\"users\": 3}", env(null));   // legt nur Schema und Tabellen an
        kernel.stop();
        UUID half = user("seed_01", "user");
        UUID withPhoto = user("seed_02", "user");
        UUID photo = UUID.randomUUID();
        Stubs.CALLS.photoOwner.put(withPhoto, photo);
        start("dev", "{\"users\": 3}", env(PASSWORD));
        await(() -> Stubs.CALLS.photoSet.size() == 3);
        assertEquals(3, Stubs.CALLS.published.size());
        assertEquals(1, Stubs.CALLS.created.get());   // nur seed_03 ist neu
        assertEquals(photo, Stubs.CALLS.photoSet.get(withPhoto));
        assertEquals(2, Stubs.CALLS.photos.size());   // seed_02 behielt sein Foto
        assertNotNull(Stubs.CALLS.photoSet.get(half));
    }

    @Test
    void pageAndActionsAreOwnerOnly() throws Exception {
        start("dev", "{\"users\": 4}", env(PASSWORD));
        await(() -> Stubs.CALLS.photoSet.size() == 4);
        UUID owner = user("boss", "owner");
        UUID plain = user("plain", "user");

        assertEquals(401, send("GET", null, "/devseed").statusCode());
        assertEquals(403, send("GET", plain, "/devseed").statusCode());
        assertEquals(403, send("POST", plain, "/devseed/like-me").statusCode());
        assertEquals(403, send("POST", plain, "/devseed/matches").statusCode());
        assertEquals(0, count("SELECT count(*) FROM connections.links"));

        HttpResponse<String> page = send("GET", owner, "/devseed");
        assertEquals(200, page.statusCode());
        assertEquals("no-store", page.headers().firstValue("Cache-Control").orElse(""));
        assertTrue(page.body().contains("4 von 4"), page.body());
    }

    @Test
    void likeMeCreatesPendingRequestsAndMatchesCreatesAcceptedWithMessages() throws Exception {
        start("dev", "{\"users\": 4}", env(PASSWORD));
        await(() -> Stubs.CALLS.photoSet.size() == 4);
        UUID owner = user("boss", "owner");

        assertEquals(303, send("POST", owner, "/devseed/like-me").statusCode());
        assertEquals(4, count("SELECT count(*) FROM connections.links WHERE to_id = '" + owner + "'"));
        assertEquals(0, count("SELECT count(*) FROM connections.links WHERE from_id = '" + owner + "'"));
        assertTrue(Stubs.CALLS.messages.isEmpty());
        // Wiederholung ändert nichts.
        assertEquals(303, send("POST", owner, "/devseed/like-me").statusCode());
        assertEquals(4, count("SELECT count(*) FROM connections.links"));

        assertEquals(303, send("POST", owner, "/devseed/matches").statusCode());
        // 3 gegenseitige Paare = 6 Zeilen, plus die eine offene Anfrage von seed_04.
        assertEquals(3, count("SELECT count(*) FROM connections.links l JOIN connections.links r "
                + "ON l.from_id = r.to_id AND l.to_id = r.from_id WHERE l.from_id = '" + owner + "'"));
        assertEquals(3, Stubs.CALLS.messages.size());
        assertTrue(Stubs.CALLS.messages.stream().allMatch(m -> m.to().equals(owner)));
        assertTrue(Stubs.CALLS.messages.get(0).text().contains("seed_0"));

        // Idempotent: kein zweiter Satz Nachrichten.
        assertEquals(303, send("POST", owner, "/devseed/matches").statusCode());
        assertEquals(3, Stubs.CALLS.messages.size());
        assertEquals(7, count("SELECT count(*) FROM connections.links"));
    }

    private static double distanceKm(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 6371 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }
}
