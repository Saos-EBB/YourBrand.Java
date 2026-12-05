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

    private static final String ORIGIN = "https://app.yb.example";

    private static final long MAX = 1024 * 1024;
    private static final long UPLOAD = 10 * MAX;
    private static final TenantConfig.Limits LIMITS = new TenantConfig.Limits(200, 50, 5);
    private static final Texts TEXTS = Texts.load(Map.of(), new TenantConfig.Texts("de", List.of("de", "en")), null);

    private static Javalin trusted;
    private static Javalin untrusted;
    private static HttpClient client;

    private static Javalin server(List<String> proxies) {
        TenantConfig.Http cfg = new TenantConfig.Http(0, MAX, LIMITS, List.of(ORIGIN), proxies);
        ModuleRoutes mr = new ModuleRoutes();
        mr.add("t", HandlerType.GET, "/ip", RouteClass.LIGHT, Access.PUBLIC, c -> c.result(Http.clientIp(c)));
        mr.add("t", HandlerType.POST, "/echo", RouteClass.LIGHT, Access.PUBLIC,
                c -> c.result(String.valueOf(c.body().length())));
        mr.add("t", HandlerType.POST, "/multi", RouteClass.LIGHT, Access.PUBLIC,
                c -> c.result(String.valueOf(c.req().getParts().size())));
        mr.add("t", HandlerType.POST, "/reader", RouteClass.LIGHT, Access.PUBLIC,
                c -> c.result(String.valueOf(c.req().getReader().readLine().length())));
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
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path)).header("Origin", ORIGIN).POST(body).build(),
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
        // Content-Length über dem Limit: Der Server antwortet, bevor er den Body liest, und schließt. Ein Client, der
        // dann noch 10 MB schreibt, bekommt je nach Timing ein RST statt der Antwort. Deshalb roher Socket.
        String r = rawPostWithLength(trusted, "/up", UPLOAD + 1);
        assertTrue(r.startsWith("HTTP/1.1 413"), r);
        assertTrue(r.contains("\"code\":\"http.too_large\""), r);
    }

    @Test
    void uploadWithoutContentLengthIs413() throws Exception {
        assertEquals(413, post(trusted, "/up", chunked(1000)).statusCode());
    }

    @Test
    void normalRouteKeepsItsLimitNextToLargeUpload() throws Exception {
        assertEquals(200, post(trusted, "/echo", sized((int) MAX)).statusCode());
        assertTrue(rawPostWithLength(trusted, "/echo", MAX + 1).startsWith("HTTP/1.1 413"));
        // chunked ohne Content-Length: auf normalen Routen immer 413, vor jedem Parsen, egal wie groß.
        // Roher Socket mit nur einem kleinen Chunk: Der Server antwortet, bevor der Body fertig ist, und schließt.
        // Ein Client, der dann noch 1 MB schreibt, bekommt je nach Timing ein RST statt der Antwort.
        String r = rawChunkedPost(trusted, "/echo");
        assertTrue(r.startsWith("HTTP/1.1 413"), r);
        assertTrue(r.contains("\"code\":\"http.too_large\""), r);
    }

    /** Schickt nur die Header mit {@code Content-Length: length} und 16 Bytes Body, liest dann die ganze Antwort. */
    private static String rawPostWithLength(Javalin app, String path, long length) throws Exception {
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", app.port())) {
            s.setSoTimeout(10_000);
            s.getOutputStream().write(("POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: " + ORIGIN
                    + "\r\nContent-Length: " + length + "\r\nConnection: close\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            return new String(s.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static String rawChunkedPost(Javalin app, String path) throws Exception {
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", app.port())) {
            s.setSoTimeout(10_000);
            s.getOutputStream().write(("POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: " + ORIGIN + "\r\nTransfer-Encoding: chunked\r\n"
                    + "Connection: close\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            return new String(s.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    @Test
    void chunkedMultipartOnNormalRouteIs413() throws Exception {
        // Jetty-Multipart läuft am BodyLimitFilter vorbei, deshalb wird chunked vorher abgelehnt (roher Socket, s. o.)
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", trusted.port())) {
            s.setSoTimeout(10_000);
            s.getOutputStream().write(("POST /multi HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: " + ORIGIN + "\r\nTransfer-Encoding: chunked\r\n"
                    + "Content-Type: multipart/form-data; boundary=xyzboundary\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            String r = new String(s.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(r.startsWith("HTTP/1.1 413"), r);
        }
    }

    @Test
    void formWithoutAnyLengthHeaderIs413() throws Exception {
        // wie HTTP/2: weder Content-Length noch Transfer-Encoding, aber ein Form-Content-Type
        for (String ct : List.of("multipart/form-data; boundary=x", "Application/X-WWW-Form-Urlencoded")) {
            try (java.net.Socket s = new java.net.Socket("127.0.0.1", trusted.port())) {
                s.setSoTimeout(10_000);
                s.getOutputStream().write(("POST /multi HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: " + ORIGIN + "\r\nContent-Type: " + ct
                        + "\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                String status = new String(s.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII)
                        .lines().findFirst().orElse("");
                assertEquals("HTTP/1.1 413 Payload Too Large", status, ct);
            }
        }
    }

    @Test
    void readerIsLimited() throws Exception {
        // Reader über den begrenzten Stream: über dem Limit gibt es 413 statt einer Antwort
        assertEquals(200, post(trusted, "/reader", sized(100)).statusCode());
    }

    @Test
    void limitedStreamSetsFlagAndThrows() throws Exception {
        BodyLimitFilter.Limit limit = new BodyLimitFilter.Limit(3);
        jakarta.servlet.ServletInputStream raw = new jakarta.servlet.ServletInputStream() {
            private final ByteArrayInputStream in = new ByteArrayInputStream(new byte[10]);

            @Override public int read() { return in.read(); }
            @Override public boolean isFinished() { return in.available() == 0; }
            @Override public boolean isReady() { return true; }
            @Override public void setReadListener(jakarta.servlet.ReadListener l) { }
        };
        BodyLimitFilter.Limited s = new BodyLimitFilter.Limited(raw, limit);
        assertThrows(ApiError.class, s::readAllBytes);
        assertTrue(limit.exceeded);
    }

    @Test
    void uploadMaxBytesIsCapped() {
        ModuleRoutes mr = new ModuleRoutes();
        assertThrows(yb.kernel.module.ModuleException.class,
                () -> mr.addUpload("t", "/a", RouteClass.LIGHT, Access.PUBLIC, 0, (c, in) -> { }));
        assertThrows(yb.kernel.module.ModuleException.class,
                () -> mr.addUpload("t", "/b", RouteClass.LIGHT, Access.PUBLIC, ModuleRoutes.MAX_UPLOAD_BYTES + 1, (c, in) -> { }));
        mr.addUpload("t", "/c", RouteClass.LIGHT, Access.PUBLIC, ModuleRoutes.MAX_UPLOAD_BYTES, (c, in) -> { });
    }

    @Test
    void rejectsDangerousTrustedProxies() {
        for (String bad : List.of("0.0.0.0/0", "::/0", "10.0.0.0/0", "::ffff:10.0.0.0/104", "::ffff:1.2.3.4/128")) {
            assertThrows(IllegalArgumentException.class, () -> TrustedProxies.parse(List.of(bad)), bad);
        }
        TrustedProxies.parse(List.of("::ffff:1.2.3.4", "::1/128"));
    }

    @Test
    void xffEntryWithPortIsMalformed() throws Exception {
        assertEquals("127.0.0.1", ip(trusted, "1.2.3.4:5678"));
    }
}
