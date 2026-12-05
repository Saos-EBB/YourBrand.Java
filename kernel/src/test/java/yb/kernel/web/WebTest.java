package yb.kernel.web;

import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.config.ConfigException;
import yb.kernel.config.ConfigLoader;
import yb.kernel.config.TenantConfig;
import yb.kernel.http.Access;
import yb.kernel.http.ApiError;
import yb.kernel.http.Principal;
import yb.kernel.http.RouteClass;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Web-Schicht: CSRF, CSP, jte-Escaping, Nav, Fehlerseiten, Static, Theme.
 *
 * Annahme: Das Test-Template liegt in {@code kernel/src/test/jte/testweb/page.jte} und ist unter
 * {@code "testweb/page.jte"} auffindbar (vorkompiliert oder per devTemplates).
 * Texte {@code testweb.nav.*} liegen in {@code src/test/resources/texts/testweb/}.
 */
class WebTest extends PostgresTest {

    static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' blob: data:; "
            + "media-src 'self' blob:; connect-src 'self'; frame-ancestors 'none'; base-uri 'self'; "
            + "form-action 'self'; object-src 'none'";
    static final String XSS = "<script>alert(1)</script>";
    static final UUID USER = UUID.randomUUID();
    static final List<String> MUTATING = List.of("POST", "PUT", "PATCH", "DELETE");

    @TempDir
    static Path root;

    private static Kernel kernel;
    private static HttpClient client;

    record M(String name, Consumer<ModuleContext> onStart) implements Module {
        @Override
        public void start(ModuleContext ctx) {
            onStart.accept(ctx);
        }
    }

    static Optional<Principal> principal(Context ctx) {
        String user = ctx.header("X-Test-User");
        return user == null ? Optional.empty() : Optional.of(new Principal(UUID.fromString(user), Set.of()));
    }

    @BeforeAll
    static void start() throws IOException {
        prepareDevTemplates();
        Module auth = new M("testauth", ctx -> ctx.principalResolver(WebTest::principal));
        Module web = new M("testweb", ctx -> {
            ctx.nav("testweb.nav.pub", "/w/pub", Access.PUBLIC, 10);
            ctx.nav("testweb.nav.user", "/w/user", Access.USER, 20);
            ctx.route(HandlerType.GET, "/w/page", RouteClass.NORMAL, Access.PUBLIC,
                    c -> Web.render(c, "testweb/page.jte", XSS));
            ctx.route(HandlerType.GET, "/w/json", RouteClass.LIGHT, Access.PUBLIC, c -> c.json(Map.of("a", 1)));
            ctx.route(HandlerType.GET, "/w/fail", RouteClass.LIGHT, Access.PUBLIC, c -> {
                throw new ApiError(404, "testweb.gone");
            });
            for (HandlerType t : List.of(HandlerType.POST, HandlerType.PUT, HandlerType.PATCH, HandlerType.DELETE)) {
                ctx.route(t, "/w/mut", RouteClass.LIGHT, Access.PUBLIC, c -> c.result("done"));
            }
        });
        TenantConfig base = tenant("web", List.of("testauth", "testweb"));
        TenantConfig.Http h = base.http();
        TenantConfig dev = new TenantConfig(base.slug(), base.name(),
                new TenantConfig.Http(h.port(), h.maxRequestBytes(), h.limits(), h.allowedOrigins(), h.trustedProxies(), true),
                base.db(), base.jobs(), base.ws(), base.texts(), base.modules(), base.config());
        kernel = Kernel.start(dev, secrets(), crypto(), List.of(auth, web));
        client = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        kernel.stop();
        client.close();
        System.clearProperty(WebRuntime.DEV_ROOT_PROPERTY);
    }

    /**
     * Das Test-Template liegt in {@code src/test/jte} und ist nicht vorübersetzt. Es wird deshalb im Dev-Modus
     * ({@code http.devTemplates}) aus einem Temp-Ordner geladen, der die Kernel-Templates und dieses Template enthält.
     */
    private static void prepareDevTemplates() throws IOException {
        copyTree(Path.of("src/main/jte"), root.resolve("kernel/src/main/jte"));
        copyTree(Path.of("src/test/jte"), root.resolve("mod-testweb/src/main/jte"));
        System.setProperty(WebRuntime.DEV_ROOT_PROPERTY, root.toString());
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (var files = Files.walk(from)) {
            for (Path p : files.toList()) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(p, target);
                }
            }
        }
    }

    private static HttpResponse<String> send(String method, String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + kernel.port() + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (headers.length > 0) {
            b.headers(headers);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String type(HttpResponse<?> res) {
        return res.headers().firstValue("Content-Type").orElse("");
    }

    private static void assertCsrf(HttpResponse<String> res) {
        assertEquals(403, res.statusCode(), res.body());
        assertTrue(type(res).startsWith("application/problem+json"), type(res));
        assertTrue(res.body().contains("\"code\":\"http.csrf\""), res.body());
    }

    @Test
    void mutatingWithoutOriginIs403Csrf() throws Exception {
        for (String m : MUTATING) {
            assertCsrf(send(m, "/w/mut"));
        }
    }

    @Test
    void mutatingWithForeignOriginIs403Csrf() throws Exception {
        for (String m : MUTATING) {
            assertCsrf(send(m, "/w/mut", "Origin", "https://evil.example"));
        }
    }

    @Test
    void mutatingWithAllowedOriginPasses() throws Exception {
        for (String m : MUTATING) {
            HttpResponse<String> res = send(m, "/w/mut", "Origin", ORIGIN);
            assertEquals(200, res.statusCode(), m);
            assertEquals("done", res.body(), m);
        }
    }

    @Test
    void mutatingWithoutOriginButSameOriginFetchSitePasses() throws Exception {
        for (String m : MUTATING) {
            HttpResponse<String> res = send(m, "/w/mut", "Sec-Fetch-Site", "same-origin");
            assertEquals(200, res.statusCode(), m);
        }
    }

    @Test
    void mutatingWithCrossSiteFetchSiteAndNoOriginIs403() throws Exception {
        assertCsrf(send("POST", "/w/mut", "Sec-Fetch-Site", "cross-site"));
    }

    @Test
    void getNeedsNoOrigin() throws Exception {
        assertEquals(200, send("GET", "/w/json").statusCode());
    }

    @Test
    void securityHeadersOnPageAndJson() throws Exception {
        for (String path : List.of("/w/page", "/w/json", "/w/fail", "/")) {
            HttpResponse<String> res = send("GET", path);
            assertEquals(CSP, res.headers().firstValue("Content-Security-Policy").orElse(null), path);
            assertEquals("nosniff", res.headers().firstValue("X-Content-Type-Options").orElse(null), path);
            assertNotNull(res.headers().firstValue("X-Frame-Options").orElse(null), path);
        }
    }

    @Test
    void jteEscapesModelValues() throws Exception {
        HttpResponse<String> res = send("GET", "/w/page");

        assertEquals(200, res.statusCode(), res.body());
        assertTrue(type(res).startsWith("text/html"), type(res));
        assertTrue(res.body().contains("&lt;script&gt;"), res.body());
        assertFalse(res.body().contains("<script>alert"), res.body());
    }

    @Test
    void pageIsWrappedInKernelLayout() throws Exception {
        String body = send("GET", "/w/page").body();

        assertTrue(body.contains("/legal/"), body);
        assertTrue(body.contains("id=\"model\""), body);
    }

    @Test
    void navShowsPublicAlwaysAndUserOnlyWithPrincipal() throws Exception {
        String anon = send("GET", "/").body();
        assertTrue(anon.contains("/w/pub"), anon);
        assertFalse(anon.contains("/w/user"), anon);

        String user = send("GET", "/", "X-Test-User", USER.toString()).body();
        assertTrue(user.contains("/w/pub"), user);
        assertTrue(user.contains("/w/user"), user);
    }

    @Test
    void navIsOrderedByOrder() throws Exception {
        String user = send("GET", "/", "X-Test-User", USER.toString()).body();
        assertTrue(user.indexOf("/w/pub") < user.indexOf("/w/user"), user);
    }

    @Test
    void startPageShowsTenantName() throws Exception {
        HttpResponse<String> res = send("GET", "/", "Accept", "text/html");

        assertEquals(200, res.statusCode(), res.body());
        assertTrue(type(res).startsWith("text/html"), type(res));
        assertTrue(res.body().contains("Test"), res.body());
    }

    @Test
    void browserGetsHtmlErrorPage() throws Exception {
        HttpResponse<String> res = send("GET", "/w/fail", "Accept", "text/html,application/xhtml+xml,*/*;q=0.8");

        assertEquals(404, res.statusCode());
        assertTrue(type(res).startsWith("text/html"), type(res));
        assertTrue(res.body().contains("404"), res.body());
    }

    @Test
    void browserGetsHtmlErrorPageForUnknownPath() throws Exception {
        HttpResponse<String> res = send("GET", "/gibt/es/nicht", "Accept", "text/html");

        assertEquals(404, res.statusCode());
        assertTrue(type(res).startsWith("text/html"), type(res));
        assertTrue(res.body().contains("404"), res.body());
    }

    @Test
    void jsonAcceptGetsProblemJson() throws Exception {
        HttpResponse<String> res = send("GET", "/w/fail", "Accept", "application/json");

        assertEquals(404, res.statusCode());
        assertTrue(type(res).startsWith("application/problem+json"), type(res));
        assertTrue(res.body().contains("\"code\":\"testweb.gone\""), res.body());
    }

    @Test
    void kernelStaticFilesAreServed() throws Exception {
        HttpResponse<String> js = send("GET", "/static/kernel/app.js");
        assertEquals(200, js.statusCode());
        assertTrue(type(js).contains("javascript"), type(js));

        HttpResponse<String> css = send("GET", "/static/kernel/base.css");
        assertEquals(200, css.statusCode());
        assertTrue(type(css).startsWith("text/css"), type(css));
    }

    @Test
    void unknownStaticFileIs404() throws Exception {
        assertEquals(404, send("GET", "/static/kernel/nope.js").statusCode());
    }

    @Test
    void staticTraversalWithDotDotIs404() throws Exception {
        for (String path : List.of("/static/kernel/../../x", "/static/kernel/..%2f..%2fx")) {
            assertEquals(404, rawStatus(path), path);
        }
        // Ein Pfad, der über die Wurzel hinaus führt, weist schon Jetty mit 400 ab, er erreicht den Kernel nie.
        int escaping = rawStatus("/static/kernel/../../../etc/passwd");
        assertTrue(escaping == 404 || escaping == 400, "Status " + escaping);
    }

    @Test
    void staticTraversalEncodedIs404() throws Exception {
        for (String path : List.of("/static/kernel/%2e%2e/%2e%2e/x", "/static/kernel/%2e%2e%2f%2e%2e%2fx",
                "/static/kernel/%2E%2E/pom.xml", "/static/%2e%2e/kernel/app.js")) {
            assertEquals(404, rawStatus(path), path);
        }
    }

    @Test
    void themeWithNonHexColorFailsAtLoad(@TempDir Path tmp) throws IOException {
        for (String bad : List.of("red", "#12", "#gggggg", "javascript:alert(1)", "#fff; background:url(x)", "url(x)")) {
            Path f = tenantFile(tmp, "\"theme\": {\"primary\": \"" + bad + "\", \"bg\": \"#ffffff\", \"text\": \"#000000\"}");
            assertThrows(ConfigException.class, () -> ConfigLoader.load(f), bad);
        }
        Path ok = tenantFile(tmp, "\"theme\": {\"primary\": \"#336699\", \"bg\": \"#ffffff\", \"text\": \"#000\"}");
        assertEquals(new TenantConfig.Theme("#336699", "#ffffff", "#000"), ConfigLoader.load(ok).theme());
    }

    private static Path tenantFile(Path dir, String block) throws IOException {
        String json = Files.readString(Path.of("src/test/resources/config/valid.json"))
                .replace("\"modules\":", block + ",\n  \"modules\":");
        Path f = dir.resolve("tenant.json");
        Files.writeString(f, json);
        return f;
    }

    /** Roher Request, damit der Client den Pfad nicht normalisiert. */
    private static int rawStatus(String path) throws IOException {
        try (Socket s = new Socket("localhost", kernel.port())) {
            s.setSoTimeout(5000);
            s.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            InputStream in = s.getInputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.toString(StandardCharsets.ISO_8859_1).contains("\r\n")) {
                    break;
                }
            }
            String line = out.toString(StandardCharsets.ISO_8859_1).split("\r\n", 2)[0];
            return Integer.parseInt(line.split(" ")[1]);
        }
    }
}
