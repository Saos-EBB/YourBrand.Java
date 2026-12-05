package yb.mod.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.events.Events;
import yb.kernel.http.HttpServer;
import yb.kernel.http.ModuleRoutes;
import yb.kernel.jobs.Jobs;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.Ports;
import yb.kernel.settings.Settings;
import yb.kernel.texts.Texts;
import yb.kernel.web.WebRuntime;
import yb.kernel.ws.WebSockets;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Die Demo-Seite GET /demo und das Formular POST /demo/greet hinter dem HTTP-Teil des Kernels. */
class DemoPageTest {

    private static final String ORIGIN = "https://app.yb.example";

    private static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self'; "
            + "img-src 'self' blob: data:; media-src 'self' blob:; connect-src 'self'; frame-ancestors 'none'; "
            + "base-uri 'self'; form-action 'self'; object-src 'none'";

    private static final ObjectMapper JSON = new ObjectMapper();

    private static Javalin app;
    private static HttpClient client;

    @BeforeAll
    static void start() {
        ModuleRoutes routes = new ModuleRoutes();
        Jobs jobs = new Jobs();
        Texts texts = Texts.load(Map.of("demo", DemoModule.class.getClassLoader()),
                new TenantConfig.Texts("de", List.of("de", "en")), null);
        WebSockets ws = new WebSockets(new TenantConfig.Ws(1000, 5, 16384, 20, 60), List.of(ORIGIN), texts);
        var config = JsonNodeFactory.instance.objectNode().put("greeting", "servus");
        new DemoModule().start(new ModuleContext("demo", config, new Ports(), null, routes, jobs,
                new Events(jobs, null, List.of("demo")), ws, texts, new Settings(null), null));
        TenantConfig.Http http = new TenantConfig.Http(0, 1024 * 1024, new TenantConfig.Limits(200, 50, 5), List.of(ORIGIN));
        // Wie im Betrieb: vorübersetzte Templates von Kernel und Modul, Layout und Fehlerseiten über WebRuntime.
        TenantConfig cfg = new TenantConfig("demotest", "Demo Test", http, null, null, new TenantConfig.Ws(1000, 5, 16384, 20, 60),
                new TenantConfig.Texts("de", List.of("de", "en")), List.of("demo"), Map.of());
        WebRuntime web = new WebRuntime(cfg, texts, Map.of(Texts.KERNEL, Kernel.class.getClassLoader(),
                "demo", DemoModule.class.getClassLoader()), routes.navEntries());
        app = HttpServer.start(http, texts, ws::configure, http.maxRequestBytes(), web.errorPages(), r -> {
            web.install(r);
            routes.install(r, http.limits(), http.maxRequestBytes());
            ws.install(r, c -> Optional.empty());
        });
        client = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        app.stop();
        client.close();
    }

    @Test
    void pageIsHtmlWithExactCsp() throws Exception {
        HttpResponse<String> res = get("/demo");

        assertEquals(200, res.statusCode());
        assertTrue(res.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
        assertEquals(CSP, res.headers().firstValue("Content-Security-Policy").orElse(null));
    }

    @Test
    void pageContainsFormAndNav() throws Exception {
        String body = get("/demo").body();
        String lower = body.toLowerCase();

        assertTrue(body.contains("data-post"), body);
        assertTrue(body.contains("data-target"), body);
        assertTrue(body.contains("action=\"/demo/greet\""), body);
        assertTrue(lower.contains("method=\"post\""), body);
        assertTrue(body.contains("href=\"/demo\""), body);
        assertTrue(body.contains("<a href=\"/demo\">Demo</a>"), body);
        assertTrue(body.contains("data-target=\"#demo-target\""), body);
        assertTrue(body.contains("aria-live=\"polite\""), body);
        assertTrue(body.contains("autocomplete=\"name\""), body);
        assertTrue(body.contains("<html"), "ganze Seite im Layout");
    }

    @Test
    void pageHasNoInlineScriptOrStyle() throws Exception {
        String body = get("/demo").body();

        assertFalse(body.matches("(?is).*<script(?![^>]*\\ssrc\\s*=)[^>]*>.*"), body);
        assertFalse(body.toLowerCase().contains("style="), body);
        assertFalse(Pattern.compile("(?is)<[^>]+\\son[a-z]+\\s*=").matcher(body).find(), body);
    }

    @Test
    void greetEscapesName() throws Exception {
        HttpResponse<String> res = post("/demo/greet", "name=" + enc("<b>Kevin</b>"), ORIGIN);

        assertEquals(200, res.statusCode());
        assertTrue(res.body().contains("id=\"demo-result\""), res.body());
        assertTrue(res.body().contains("&lt;b&gt;Kevin&lt;/b&gt;"), res.body());
        assertFalse(res.body().contains("<b>Kevin</b>"), res.body());
        assertFalse(res.body().contains("<html"), "Fetch bekommt nur das Fragment");
    }

    @Test
    void greetWithoutFetchReturnsFullPageWithResult() throws Exception {
        HttpResponse<String> res = postWith("name=Anna", ORIGIN, Map.of());

        assertEquals(200, res.statusCode());
        assertTrue(res.body().contains("<html"), res.body());
        assertTrue(res.body().contains("<p id=\"demo-result\">Hallo Anna!</p>"), res.body());
    }

    @Test
    void greetWithSameOriginFetchSiteAndNoOriginIs200() throws Exception {
        HttpResponse<String> res = postWith("name=Anna", null, Map.of("Sec-Fetch-Site", "same-origin"));

        assertEquals(200, res.statusCode());
    }

    @Test
    void invalidNameWithoutFetchAndHtmlAcceptIsHtmlErrorPage() throws Exception {
        HttpResponse<String> res = postWith("name=", ORIGIN, Map.of("Accept", "text/html"));

        assertEquals(400, res.statusCode());
        assertTrue(res.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
        assertTrue(res.body().contains("<html"), res.body());
        assertTrue(res.body().contains("1 bis 50 Zeichen"), res.body());
    }

    @Test
    void cacheAndVaryHeadersOnPageAndFragment() throws Exception {
        HttpResponse<String> page = get("/demo");
        HttpResponse<String> fragment = post("/demo/greet", "name=Anna", ORIGIN);

        for (HttpResponse<String> res : List.of(page, fragment)) {
            assertEquals("private, no-cache", res.headers().firstValue("Cache-Control").orElse(null));
            assertTrue(res.headers().firstValue("Vary").orElse("").contains("X-Requested-With"));
        }
    }

    @Test
    void fiftyEmojiAreAccepted51Rejected() throws Exception {
        assertEquals(200, post("/demo/greet", "name=" + enc("😀".repeat(50)), ORIGIN).statusCode());
        assertNameInvalid(post("/demo/greet", "name=" + enc("😀".repeat(51)), ORIGIN));
    }

    @Test
    void greetWithoutOriginIs403() throws Exception {
        HttpResponse<String> res = post("/demo/greet", "name=Kevin", null);

        assertEquals(403, res.statusCode());
        assertEquals("http.csrf", JSON.readTree(res.body()).path("code").asText());
    }

    @Test
    void greetWithEmptyNameIs400() throws Exception {
        assertNameInvalid(post("/demo/greet", "name=", ORIGIN));
    }

    @Test
    void greetWithoutNameFieldIs400() throws Exception {
        assertNameInvalid(post("/demo/greet", "other=x", ORIGIN));
    }

    @Test
    void greetWith51CharsIs400() throws Exception {
        assertNameInvalid(post("/demo/greet", "name=" + "a".repeat(51), ORIGIN));
    }

    @Test
    void greetWith50CharsIs200() throws Exception {
        HttpResponse<String> res = post("/demo/greet", "name=" + "a".repeat(50), ORIGIN);

        assertEquals(200, res.statusCode());
        assertTrue(res.body().contains("id=\"demo-result\""), res.body());
    }

    private static void assertNameInvalid(HttpResponse<String> res) throws Exception {
        assertEquals(400, res.statusCode());
        JsonNode problem = JSON.readTree(res.body());
        assertEquals("demo.name_invalid", problem.path("code").asText());
        assertEquals("Bitte gib einen Namen mit 1 bis 50 Zeichen ein.", problem.path("title").asText());
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(String path, String form, String origin) throws Exception {
        return postWith(form, origin, Map.of("X-Requested-With", "fetch"));
    }

    private static HttpResponse<String> postWith(String form, String origin, Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + "/demo/greet"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form));
        headers.forEach(b::header);
        if (origin != null) {
            b.header("Origin", origin);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
