package yb.kernel.http;

import io.javalin.Javalin;
import io.javalin.http.BadRequestResponse;
import io.javalin.http.ConflictResponse;
import io.javalin.http.ForbiddenResponse;
import io.javalin.http.ImATeapotResponse;
import io.javalin.http.NotFoundResponse;
import io.javalin.http.UnauthorizedResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import yb.kernel.config.TenantConfig;
import yb.kernel.texts.Texts;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpServerTest {

    private static final String PROBLEM = "application/problem+json";
    private static final String ORIGIN = "http://localhost:7070";
    private static final String SECRET = "geheimer-text-4711";

    /** Nur die Kernel-Texte, Standardsprache de. */
    static final Texts TEXTS = Texts.load(Map.of(),
            new TenantConfig.Texts("de", List.of("de", "en")), null);

    private static Javalin app;
    private static HttpClient client;

    @BeforeAll
    static void start() {
        app = HttpServer.start(new TenantConfig.Http(0, 1024, new TenantConfig.Limits(200, 50, 5), List.of(ORIGIN)), TEXTS, routes -> {
            routes.get("/ok", ctx -> ctx.result("ok"));
            routes.get("/missing", ctx -> {
                throw new ApiError(404, "demo.not_found");
            });
            routes.get("/boom", ctx -> {
                throw new IllegalStateException(SECRET);
            });
            routes.post("/echo", ctx -> ctx.result(ctx.body()));
            routes.get("/bad", ctx -> {
                throw new BadRequestResponse(SECRET);
            });
            routes.get("/conflict", ctx -> {
                throw new ConflictResponse(SECRET);
            });
            routes.get("/teapot", ctx -> {
                throw new ImATeapotResponse(SECRET);
            });
            routes.get("/unauthorized", ctx -> {
                throw new UnauthorizedResponse(SECRET);
            });
            routes.get("/forbidden", ctx -> {
                throw new ForbiddenResponse(SECRET);
            });
            routes.get("/notfound", ctx -> {
                throw new NotFoundResponse(SECRET);
            });
            routes.get("/redirect", ctx -> ctx.redirect("/ok"));
        });
        client = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        app.stop();
        client.close();
    }

    /** 404 mit eigenem Code: Javalins 404-Mapping darf ihn nicht überschreiben. Ohne Text ist der title der Code. */
    @Test
    void apiErrorBecomesProblemJson() throws Exception {
        HttpResponse<String> res = send(get("/missing"));

        assertEquals(404, res.statusCode());
        assertEquals(PROBLEM, contentType(res));
        assertEquals("{\"type\":\"about:blank\",\"title\":\"demo.not_found\",\"status\":404,\"code\":\"demo.not_found\"}",
                res.body());
    }

    @Test
    void unexpectedExceptionIs500WithoutDetails() throws Exception {
        HttpResponse<String> res = send(get("/boom"));

        assertEquals(500, res.statusCode());
        assertEquals(PROBLEM, contentType(res));
        assertFalse(res.body().contains(SECRET), res.body());
        assertFalse(res.body().contains("IllegalStateException"), res.body());
        assertFalse(res.body().contains("at yb."), res.body());
        assertTrue(res.body().matches(
                "\\{\"type\":\"about:blank\",\"title\":\"Ein interner Fehler ist aufgetreten.\",\"status\":500,\"code\":\"http.internal\","
                        + "\"logId\":\"[0-9a-f-]{36}\"}"), res.body());
    }

    /** Die Message von Javalins Antwort-Exceptions kann Nutzereingaben enthalten und landet nie in der Antwort. */
    @Test
    void javalinResponseExceptionsBecomeProblemWithoutMessage() throws Exception {
        Map<String, Integer> cases = Map.of(
                "/bad", 400, "/unauthorized", 401, "/forbidden", 403, "/notfound", 404, "/conflict", 409, "/teapot", 418);
        Map<Integer, String> codes = Map.of(400, "http.bad_request", 401, "http.unauthorized", 403, "http.forbidden",
                404, "http.not_found", 409, "http.conflict", 418, "http.status_418");
        for (var c : cases.entrySet()) {
            HttpResponse<String> res = send(get(c.getKey()));
            int status = c.getValue();
            String code = codes.get(status);

            assertEquals(status, res.statusCode(), c.getKey());
            assertEquals(PROBLEM, contentType(res), c.getKey());
            assertEquals("{\"type\":\"about:blank\",\"title\":\"" + TEXTS.get("de", code) + "\",\"status\":" + status
                    + ",\"code\":\"" + code + "\"}", res.body(), c.getKey());
            assertFalse(res.body().contains(SECRET), c.getKey());
        }
    }

    /** Unter 400 kein Problem-Body: ein Redirect bleibt ein Redirect. */
    @Test
    void redirectStaysRedirect() throws Exception {
        HttpResponse<String> res = send(get("/redirect"));

        assertEquals(302, res.statusCode());
        assertEquals("/ok", res.headers().firstValue("Location").orElse(null));
        assertFalse(contentType(res).equals(PROBLEM));
    }

    @Test
    void unknownPathIs404Problem() throws Exception {
        HttpResponse<String> res = send(get("/gibtsnicht"));

        assertEquals(404, res.statusCode());
        assertEquals(PROBLEM, contentType(res));
        assertEquals("{\"type\":\"about:blank\",\"title\":\"Nicht gefunden.\",\"status\":404,\"code\":\"http.not_found\"}",
                res.body());
    }

    @Test
    void wrongMethodIs405Problem() throws Exception {
        HttpResponse<String> res = send(request("/ok").header("Origin", ORIGIN).DELETE().build());

        assertEquals(405, res.statusCode());
        assertEquals(PROBLEM, contentType(res));
        assertEquals("{\"type\":\"about:blank\",\"title\":\"Diese Methode ist hier nicht erlaubt.\",\"status\":405,"
                + "\"code\":\"http.method_not_allowed\"}", res.body());
    }

    @Test
    void tooLargeBodyIs413Problem() throws Exception {
        HttpResponse<String> ok = send(request("/echo").header("Origin", ORIGIN).POST(HttpRequest.BodyPublishers.ofString("x".repeat(1024))).build());
        assertEquals(200, ok.statusCode());

        HttpResponse<String> res = send(request("/echo").header("Origin", ORIGIN).POST(HttpRequest.BodyPublishers.ofString("x".repeat(1025))).build());
        assertEquals(413, res.statusCode());
        assertEquals(PROBLEM, contentType(res));
        assertEquals("{\"type\":\"about:blank\",\"title\":\"Die Anfrage ist zu groß.\",\"status\":413,\"code\":\"http.too_large\"}",
                res.body());
    }

    @Test
    void securityHeadersOnEveryResponse() throws Exception {
        Map<String, String> expected = Map.of(
                "X-Content-Type-Options", "nosniff",
                "Referrer-Policy", "no-referrer",
                "X-Frame-Options", "DENY");
        for (String path : List.of("/ok", "/gibtsnicht", "/boom")) {
            HttpResponse<String> res = send(get(path));
            expected.forEach((name, value) ->
                    assertEquals(value, res.headers().firstValue(name).orElse(null), path + " " + name));
        }
    }

    @Test
    void invalidCodeIsRejected() {
        for (String code : List.of("Demo.x", "ab", "demo.with space", "demo.\nx", "demo-x", "1demo")) {
            assertThrows(IllegalArgumentException.class, () -> new ApiError(400, code), code);
        }
        assertThrows(IllegalArgumentException.class, () -> new ApiError(200, "demo.ok"));
    }

    private static HttpRequest get(String path) {
        return request(path).build();
    }

    private static HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + path));
    }

    private static HttpResponse<String> send(HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /** Nur der Medientyp, ohne Parameter wie charset. */
    private static String contentType(HttpResponse<String> res) {
        return res.headers().firstValue("Content-Type").orElse("").split(";")[0].trim();
    }
}
