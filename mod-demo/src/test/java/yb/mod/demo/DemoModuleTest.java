package yb.mod.demo;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import yb.kernel.config.TenantConfig;
import yb.kernel.http.HttpServer;
import yb.kernel.http.ModuleRoutes;
import yb.kernel.events.Events;
import yb.kernel.jobs.Jobs;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.Ports;
import yb.kernel.ws.WebSockets;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Das echte DemoModule hinter dem HTTP-Teil des Kernels, ohne auth-Modul und ohne DB (demo nutzt keine). */
class DemoModuleTest {

    private static final TenantConfig.Ws WS = new TenantConfig.Ws(1000, 5, 16384, 20, 60);

    private static Javalin app;
    private static HttpClient client;

    @BeforeAll
    static void start() {
        ModuleRoutes routes = new ModuleRoutes();
        Jobs jobs = new Jobs();
        var config = JsonNodeFactory.instance.objectNode().put("greeting", "servus");
        new DemoModule().start(new ModuleContext("demo", config, new Ports(), null, routes, jobs,
                new Events(jobs, null, List.of("demo")), new WebSockets(WS, List.of())));
        TenantConfig.Http http = new TenantConfig.Http(0, 1024 * 1024, new TenantConfig.Limits(200, 50, 5), List.of());
        app = HttpServer.start(http, r -> routes.install(r, http.limits()));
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
        assertEquals("{\"type\":\"about:blank\",\"title\":\"http.unauthorized\",\"status\":401,\"code\":\"http.unauthorized\"}",
                res.body());
    }

    private static HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
