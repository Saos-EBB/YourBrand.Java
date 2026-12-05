package yb.mod.demo;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.http.HttpServer;
import yb.kernel.http.ModuleRoutes;
import yb.kernel.http.Principal;
import yb.kernel.events.Events;
import yb.kernel.jobs.Jobs;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.Ports;
import yb.kernel.settings.Settings;
import yb.kernel.texts.Texts;
import yb.kernel.web.WebRuntime;
import yb.kernel.ws.WebSockets;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Das echte DemoModule hinter dem HTTP- und WebSocket-Teil des Kernels, ohne auth-Modul und ohne DB (demo nutzt keine). */
class DemoModuleTest {

    private static final TenantConfig.Ws WS = new TenantConfig.Ws(1000, 5, 16384, 20, 60);

    private static final String ORIGIN = "https://app.yb.example";

    private static Javalin app;
    private static HttpClient client;
    private static WebSockets ws;

    @BeforeAll
    static void start() {
        ModuleRoutes routes = new ModuleRoutes();
        Jobs jobs = new Jobs();
        Texts texts = Texts.load(Map.of("demo", DemoModule.class.getClassLoader()),
                new TenantConfig.Texts("de", List.of("de", "en")), null);
        ws = new WebSockets(WS, List.of(ORIGIN), texts);
        var config = JsonNodeFactory.instance.objectNode().put("greeting", "servus");
        new DemoModule().start(new ModuleContext("demo", config, new Ports(), null, routes, jobs,
                new Events(jobs, null, List.of("demo")), ws, texts, new Settings(null), null));
        TenantConfig.Http http = new TenantConfig.Http(0, 1024 * 1024, new TenantConfig.Limits(200, 50, 5), List.of(ORIGIN));
        // Ohne auth-Modul: Der Test-Resolver liest den User aus X-Test-User, nur für das WebSocket-Upgrade.
        // Vorübersetzte Templates aus dem Classpath, wie im Betrieb: die des Kernels und die des Moduls.
        TenantConfig cfg = new TenantConfig("demotest", "Demo Test", http, null, null, WS,
                new TenantConfig.Texts("de", List.of("de", "en")), List.of("demo"), Map.of());
        WebRuntime web = new WebRuntime(cfg, texts, Map.of(Texts.KERNEL, Kernel.class.getClassLoader(),
                "demo", DemoModule.class.getClassLoader()), routes.navEntries());
        app = HttpServer.start(http, texts, ws::configure, http.maxRequestBytes(), web.errorPages(), r -> {
            web.install(r);
            routes.install(r, http.limits(), http.maxRequestBytes());
            ws.install(r, c -> Optional.ofNullable(c.header("X-Test-User"))
                    .map(u -> new Principal(UUID.fromString(u), Set.of())));
        });
        client = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        app.stop();
        client.close();
    }

    @Test
    void helloReturnsGreetingFromConfig() throws Exception {
        HttpResponse<String> res = get("/demo/hello");

        assertEquals(200, res.statusCode());
        assertEquals("{\"greeting\":\"servus\"}", res.body());
    }

    @Test
    void meWithoutAuthModuleIs401() throws Exception {
        HttpResponse<String> res = get("/demo/me");

        assertEquals(401, res.statusCode());
        assertTrue(res.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"));
        assertEquals("{\"type\":\"about:blank\",\"title\":\"Bitte melde dich an.\",\"status\":401,\"code\":\"http.unauthorized\"}",
                res.body());
    }

    @Test
    void pageHasFormNavAndCsp() throws Exception {
        HttpResponse<String> res = get("/demo");

        assertEquals(200, res.statusCode());
        assertTrue(res.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
        assertTrue(res.headers().firstValue("Content-Security-Policy").orElse("").contains("script-src 'self'"));
        assertTrue(res.body().contains("data-post=\"/demo/greet\""), res.body());
        assertTrue(res.body().contains("data-target=\"#demo-target\""));
        assertTrue(res.body().contains("<a href=\"/demo\">Demo</a>"), res.body());
        assertTrue(res.body().contains("<html"), "ganze Seite im Layout");
    }

    @Test
    void greetFetchReturnsEscapedFragmentOnly() throws Exception {
        HttpResponse<String> res = post("name=%3Cb%3EAnna%3C%2Fb%3E", "X-Requested-With", "fetch");

        assertEquals(200, res.statusCode());
        assertTrue(res.body().contains("id=\"demo-result\""), res.body());
        assertTrue(res.body().contains("Hallo &lt;b&gt;Anna&lt;/b&gt;!"), res.body());
        assertFalse(res.body().contains("<b>"));
        assertFalse(res.body().contains("<html"), "nur das Fragment");
    }

    @Test
    void greetWithoutJsReturnsFullPageWithResult() throws Exception {
        HttpResponse<String> res = post("name=Anna");

        assertEquals(200, res.statusCode());
        assertTrue(res.body().contains("<html"));
        assertTrue(res.body().contains("<p id=\"demo-result\">Hallo Anna!</p>"), res.body());
    }

    @Test
    void greetWithoutOriginIs403() throws Exception {
        HttpResponse<String> res = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + "/demo/greet"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("name=Anna")).build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(403, res.statusCode());
    }

    @Test
    void invalidNameIs400() throws Exception {
        for (String body : List.of("name=", "name=%20%20", "", "name=" + "a".repeat(51))) {
            HttpResponse<String> res = post(body);

            assertEquals(400, res.statusCode(), body);
            assertTrue(res.body().contains("demo.name_invalid"), res.body());
            assertTrue(res.body().contains("höchstens 50 Zeichen"), res.body());
        }
        assertEquals(200, post("name=" + "a".repeat(50)).statusCode());
    }

    @Test
    void echoAndDemoAllRoom() throws Exception {
        BlockingQueue<String> a = new LinkedBlockingQueue<>();
        BlockingQueue<String> b = new LinkedBlockingQueue<>();
        WebSocket wa = connect(a);
        WebSocket wb = connect(b);
        try {
            wa.sendText("{\"type\":\"demo.echo\",\"data\":{\"x\":1}}", true).join();
            assertEquals("{\"type\":\"demo.echo\",\"data\":{\"x\":1}}", a.poll(5, TimeUnit.SECONDS));
            wb.sendText("{\"type\":\"demo.echo\"}", true).join();
            assertEquals("{\"type\":\"demo.echo\",\"data\":null}", b.poll(5, TimeUnit.SECONDS));

            ws.forModule("demo").publish("demo:all", "demo.news", "für alle");

            assertEquals("{\"type\":\"demo.news\",\"data\":\"für alle\"}", a.poll(5, TimeUnit.SECONDS));
            assertEquals("{\"type\":\"demo.news\",\"data\":\"für alle\"}", b.poll(5, TimeUnit.SECONDS));
        } finally {
            wa.abort();
            wb.abort();
        }
    }

    private static WebSocket connect(BlockingQueue<String> frames) {
        return client.newWebSocketBuilder()
                .header("Origin", ORIGIN)
                .header("X-Test-User", UUID.randomUUID().toString())
                .buildAsync(URI.create("ws://localhost:" + app.port() + "/ws"), new WebSocket.Listener() {
                    private final StringBuilder partial = new StringBuilder();

                    @Override
                    public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
                        partial.append(data);
                        if (last) {
                            frames.add(partial.toString());
                            partial.setLength(0);
                        }
                        w.request(1);
                        return null;
                    }
                }).join();
    }

    private static HttpResponse<String> post(String form, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + "/demo/greet"))
                .header("Content-Type", "application/x-www-form-urlencoded").header("Origin", ORIGIN)
                .POST(HttpRequest.BodyPublishers.ofString(form));
        if (headers.length > 0) {
            b.headers(headers);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
