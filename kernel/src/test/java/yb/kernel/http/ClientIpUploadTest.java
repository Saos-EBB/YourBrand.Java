package yb.kernel.http;

import io.javalin.Javalin;
import io.javalin.http.HandlerType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import yb.kernel.config.TenantConfig;
import yb.kernel.texts.Texts;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientIpUploadTest {

    private static final long MAX = 1024 * 1024;
    private static final long UPLOAD = 10 * MAX;
    private static final TenantConfig.Limits LIMITS = new TenantConfig.Limits(200, 50, 5);
    private static final Texts TEXTS = Texts.load(Map.of(), new TenantConfig.Texts("de", List.of("de", "en")), null);

    private static Javalin trusted;
    private static Javalin untrusted;
    private static HttpClient client;

    private static Javalin server(List<String> proxies) {
        TenantConfig.Http cfg = new TenantConfig.Http(0, MAX, LIMITS, List.of(), proxies);
        ModuleRoutes mr = new ModuleRoutes();
        mr.add("t", HandlerType.GET, "/ip", RouteClass.LIGHT, Access.PUBLIC, c -> c.result(Http.clientIp(c)));
        mr.add("t", HandlerType.POST, "/echo", RouteClass.LIGHT, Access.PUBLIC,
                c -> c.result(String.valueOf(c.body().length())));
        mr.addUpload("t", "/up", RouteClass.LIGHT, Access.PUBLIC, UPLOAD,
                (c, in) -> c.result(String.valueOf(in.readAllBytes().length)));
        return HttpServer.start(cfg, TEXTS, j -> { }, mr.maxUploadBytes(), routes -> mr.install(routes, LIMITS, MAX));
    }

    @BeforeAll
    static void start() {
        trusted = server(List.of("127.0.0.1", "::1", "10.0.0.0/8", "fd00::/8"));
        untrusted = server(List.of());
        client = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        trusted.stop();
        untrusted.stop();
        client.close();
    }

    private static String ip(Javalin app, String... xff) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/ip"));
        for (String h : xff) {
            b.header("X-Forwarded-For", h);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    private static HttpResponse<String> post(Javalin app, String path, HttpRequest.BodyPublisher body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path)).POST(body).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest.BodyPublisher chunked(int n) {
        return HttpRequest.BodyPublishers.fromPublisher(
                HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(new byte[n])));
    }

    private static HttpRequest.BodyPublisher sized(int n) {
        return HttpRequest.BodyPublishers.ofByteArray(new byte[n]);
    }

    @Test
    void xffIgnoredWithoutTrustedProxy() throws Exception {
        assertEquals("127.0.0.1", ip(untrusted, "1.2.3.4"));
    }

    @Test
    void xffUsedFromTrustedPeer() throws Exception {
        assertEquals("1.2.3.4", ip(trusted, "1.2.3.4"));
        assertEquals("127.0.0.1", ip(trusted));
    }

    @Test
    void rightmostUntrustedWins() throws Exception {
        assertEquals("5.6.7.8", ip(trusted, "9.9.9.9, 5.6.7.8, 10.1.2.3"));
        assertEquals("5.6.7.8", ip(trusted, "9.9.9.9", "5.6.7.8, 10.1.2.3"));
        assertEquals("10.0.0.1", ip(trusted, "10.0.0.1, 10.9.9.9"));
        assertEquals("2001:db8:0:0:0:0:0:1", ip(trusted, "2001:0db8:0:0:0:0:0:1, fd00::5"));
    }

    @Test
    void malformedEntryStopsAtLastTrustedHop() throws Exception {
        assertEquals("127.0.0.1", ip(trusted, "1.2.3.4, evil.example.com"));
        assertEquals("10.1.1.1", ip(trusted, "1.2.3.4, garbage, 10.1.1.1"));
        assertEquals("127.0.0.1", ip(trusted, "1.2.3.4,,"));
        assertEquals("127.0.0.1", ip(trusted, "1.2.3"));
    }

    @Test
    void parserIsStrictAndLiteralOnly() {
        assertNull(TrustedProxies.parseIp("localhost"));
        assertNull(TrustedProxies.parseIp("1.2.3.256"));
        assertNull(TrustedProxies.parseIp("01.2.3.4"));
        assertNull(TrustedProxies.parseIp("1::2::3"));
        assertNull(TrustedProxies.parseIp("fe80::1%eth0"));
        assertNull(TrustedProxies.parseIp("[::1]"));
        assertNotNull(TrustedProxies.parseIp("::"));
        assertEquals("1.2.3.4", TrustedProxies.parseIp("::ffff:1.2.3.4").getHostAddress());
        assertThrows(IllegalArgumentException.class, () -> TrustedProxies.parse(List.of("10.0.0.0/33")));
        assertThrows(IllegalArgumentException.class, () -> TrustedProxies.parse(List.of("10.0.0.0/")));
        assertThrows(IllegalArgumentException.class, () -> TrustedProxies.parse(List.of("example.com")));
        TrustedProxies p = TrustedProxies.parse(List.of("192.168.0.0/22"));
        assertTrue(p.contains(TrustedProxies.parseIp("192.168.3.9")));
        assertFalse(p.contains(TrustedProxies.parseIp("192.168.4.1")));
    }

    @Test
    void uploadWithinLimit() throws Exception {
        HttpResponse<String> r = post(trusted, "/up", sized((int) (5 * MAX)));
        assertEquals(200, r.statusCode());
        assertEquals(String.valueOf(5 * MAX), r.body());
    }

    @Test
    void uploadOverLimitIs413() throws Exception {
        HttpResponse<String> r = post(trusted, "/up", sized((int) UPLOAD + 1));
        assertEquals(413, r.statusCode());
        assertTrue(r.body().contains("\"code\":\"http.too_large\""), r.body());
    }

    @Test
    void uploadWithoutContentLengthIs413() throws Exception {
        assertEquals(413, post(trusted, "/up", chunked(1000)).statusCode());
    }

    @Test
    void normalRouteKeepsItsLimitNextToLargeUpload() throws Exception {
        assertEquals(200, post(trusted, "/echo", sized((int) MAX)).statusCode());
        assertEquals(413, post(trusted, "/echo", sized((int) MAX + 1)).statusCode());
        // chunked: keine Content-Length, das Lesen bricht ab
        assertEquals(200, post(trusted, "/echo", chunked((int) MAX)).statusCode());
        HttpResponse<String> r = post(trusted, "/echo", chunked((int) MAX + 1));
        assertEquals(413, r.statusCode());
        assertTrue(r.body().contains("\"code\":\"http.too_large\""), r.body());
    }
}
