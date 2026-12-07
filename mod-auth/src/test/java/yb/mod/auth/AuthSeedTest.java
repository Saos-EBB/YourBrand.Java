package yb.mod.auth;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.ports.devseed.SeedAccounts;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Der Seed-Port von auth (nur dev, nur für devseed): verifiziertes Konto über den normalen Hash-Weg, idempotent,
 * Login mit dem Passwort geht. In einem anderen Mandanten startet auth ohnehin nicht (mail "log" ist nur dev erlaubt).
 */
class AuthSeedTest extends PostgresTest {

    private static final String PW = "seed-password-for-tests";

    final class Probe implements Module {
        final AtomicReference<ModuleContext> ctx = new AtomicReference<>();

        @Override
        public String name() {
            return "probe";
        }

        @Override
        public void start(ModuleContext c) {
            ctx.set(c);
        }
    }

    Kernel kernel;
    Probe probe;
    HttpClient http;

    @BeforeEach
    void start() {
        resetDb0();
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        TenantConfig base = tenant("dev", List.of("legal", "auth", "probe"));
        Map<String, JsonNode> cfg = Map.of("auth", new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                .put("leakCheck", false).put("devTrustNewDevices", true));
        TenantConfig t = new TenantConfig(base.slug(), base.name(),
                new TenantConfig.Http(0, 1024 * 1024, base.http().limits(), List.of(ORIGIN), List.of("127.0.0.1")),
                base.db(), base.jobs(), base.ws(), base.texts(), base.modules(), cfg,
                new TenantConfig.Mail("log", "noreply@localhost"), null);
        probe = new Probe();
        kernel = TestKernel.start(t, secrets(), crypto(), null, List.<Module>of(new StubLegal(), new AuthModule(), probe));
    }

    private static void resetDb0() {
        try {
            resetDb();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
        http.close();
    }

    private String one(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    @Test
    void createsVerifiedAccountThatCanLogIn() throws Exception {
        SeedAccounts seed = probe.ctx.get().optionalPort(SeedAccounts.class).orElseThrow();
        UUID id = seed.createVerified("seed_01", "seed_01@seed.invalid", PW);
        assertNotNull(id);
        assertEquals("user", one("SELECT role FROM auth.users WHERE id = '" + id + "'"));
        assertEquals("true", one("SELECT (verified_at IS NOT NULL)::text FROM auth.users WHERE id = '" + id + "'"));
        assertEquals("1", one("SELECT count(*) FROM auth.credentials WHERE user_id = '" + id + "'"));
        // Einwilligung wie bei der Registrierung.
        assertTrue(Integer.parseInt(one("SELECT count(*) FROM legal.consents WHERE user_id = '" + id + "'")) >= 1);
        assertEquals(id, seed.findByHandle("seed_01").orElseThrow());
        assertTrue(seed.findByHandle("seed_02").isEmpty());

        HttpResponse<String> ok = login("seed_01", PW);
        assertEquals(303, ok.statusCode(), ok.body());
        assertEquals(401, login("seed_01", "wrong password 123").statusCode());
    }

    @Test
    void secondCallReturnsTheSameAccountAndChangesNothing() throws Exception {
        SeedAccounts seed = probe.ctx.get().optionalPort(SeedAccounts.class).orElseThrow();
        UUID id = seed.createVerified("seed_01", "seed_01@seed.invalid", PW);
        String before = one("SELECT encode(secret, 'hex') FROM auth.credentials WHERE user_id = '" + id + "'");
        assertEquals(id, seed.createVerified("Seed_01", "other@seed.invalid", "another-password-123"));
        assertEquals("1", one("SELECT count(*) FROM auth.users"));
        assertEquals(before, one("SELECT encode(secret, 'hex') FROM auth.credentials WHERE user_id = '" + id + "'"));
    }

    @Test
    void seedPortsAreAllowedOnlyForTenantDev() {
        for (String slug : List.of("prod", "acme", "dev2", "Dev", "")) {
            assertFalse(new yb.kernel.module.TenantInfo(slug, "de", List.of("de"), null).seedPortsAllowed(), slug);
        }
        assertTrue(new yb.kernel.module.TenantInfo("dev", "de", List.of("de"), null).seedPortsAllowed());
    }

    @Test
    void rejectsInvalidInput() {
        SeedAccounts seed = probe.ctx.get().optionalPort(SeedAccounts.class).orElseThrow();
        assertThrows(IllegalArgumentException.class, () -> seed.createVerified("seed_01", "a@seed.invalid", "kurz"));
        assertThrows(IllegalArgumentException.class, () -> seed.createVerified("admin", "a@seed.invalid", PW));
        assertThrows(IllegalArgumentException.class, () -> seed.createVerified("deleted_x1", "a@seed.invalid", PW));
    }

    private HttpResponse<String> login(String handle, String password) throws Exception {
        String body = "login=" + handle + "&password=" + java.net.URLEncoder.encode(password, java.nio.charset.StandardCharsets.UTF_8);
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kernel.port() + "/login"))
                .header("Content-Type", "application/x-www-form-urlencoded").header("Origin", ORIGIN)
                .header("Accept", "application/problem+json").header("X-Forwarded-For", "10.9.9.9")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
