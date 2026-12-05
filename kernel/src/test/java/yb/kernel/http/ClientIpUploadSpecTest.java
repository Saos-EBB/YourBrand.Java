package yb.kernel.http;

import io.javalin.http.HandlerType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Client-IP hinter Proxys (X-Forwarded-For) und Upload-Limits pro Route. */
class ClientIpUploadSpecTest extends PostgresTest {

    private static final String PROBLEM = "application/problem+json";
    private static final long MAX = 1000;

    record M(String name, Consumer<ModuleContext> onStart) implements Module {
        @Override
        public void start(ModuleContext ctx) {
            onStart.accept(ctx);
        }
    }

    private static TenantConfig tenantWith(String slug, List<String> trustedProxies) {
        return new TenantConfig(slug, "Test",
                new TenantConfig.Http(0, 1024 * 1024, new TenantConfig.Limits(200, 50, 5), List.of(ORIGIN), trustedProxies),
                dbConfig(), new TenantConfig.Jobs(2), WS, TEXTS, List.of(slug), Map.of());
    }

    private static Kernel startIpKernel(String slug, List<String> trusted) {
        Module m = new M(slug, ctx -> ctx.route(HandlerType.GET, "/" + slug + "/ip", RouteClass.LIGHT, Access.PUBLIC,
                c -> c.result(Http.clientIp(c))));
        return Kernel.start(tenantWith(slug, trusted), secrets(), crypto(), List.of(m));
    }

    private static String ip(Kernel k, String slug, String xff) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + k.port() + "/" + slug + "/ip"));
        if (xff != null) {
            b.header("X-Forwarded-For", xff);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> res = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, res.statusCode());
            return res.body();
        }
    }

    private static void assertLoopback(String ip) {
        assertTrue(ip.equals("127.0.0.1") || ip.equals("::1") || ip.equals("0:0:0:0:0:0:0:1"), ip);
    }

    @Test
    void xffIgnoredWithoutTrustedProxies() throws Exception {
        Kernel k = startIpKernel("ipnone", List.of());
        try {
            assertLoopback(ip(k, "ipnone", "203.0.113.9"));
            assertLoopback(ip(k, "ipnone", null));
        } finally {
            k.stop();
        }
    }

    @Test
    void xffUsedFromTrustedProxy() throws Exception {
        Kernel k = startIpKernel("iptrust", List.of("127.0.0.1/32", "::1/128"));
        try {
            assertEquals("203.0.113.9", ip(k, "iptrust", "203.0.113.9"));
            assertEquals("203.0.113.9", ip(k, "iptrust", "198.51.100.1, 203.0.113.9"));
            assertLoopback(ip(k, "iptrust", null));
        } finally {
            k.stop();
        }
    }

    @Test
    void rightmostUntrustedEntryWins() throws Exception {
        Kernel k = startIpKernel("ipmulti", List.of("127.0.0.1/32", "::1/128", "10.0.0.0/8"));
        try {
            assertEquals("203.0.113.9", ip(k, "ipmulti", "203.0.113.9, 10.0.0.5"));
            assertEquals("203.0.113.9", ip(k, "ipmulti", "203.0.113.9, 10.0.0.5, 10.1.2.3"));
        } finally {
            k.stop();
        }
    }

    @Test
    void spoofedLeftEntriesCannotWin() throws Exception {
        Kernel k = startIpKernel("ipspoof", List.of("127.0.0.1/32", "::1/128", "10.0.0.0/8"));
        try {
            // Der Client schickt "6.6.6.6", der Proxy hängt die echte Adresse rechts an.
            assertEquals("203.0.113.9", ip(k, "ipspoof", "6.6.6.6, 203.0.113.9"));
            assertEquals("203.0.113.9", ip(k, "ipspoof", "6.6.6.6, 7.7.7.7, 203.0.113.9, 10.0.0.5"));
            // Gefälschter Eintrag aus einem vertrauten Netz links ändert nichts.
            assertEquals("203.0.113.9", ip(k, "ipspoof", "10.0.0.1, 203.0.113.9"));
        } finally {
            k.stop();
        }
    }

    @Test
    void xffIgnoredWhenPeerNotTrusted() throws Exception {
        Kernel k = startIpKernel("ipother", List.of("192.0.2.0/24"));
        try {
            assertLoopback(ip(k, "ipother", "203.0.113.9"));
        } finally {
            k.stop();
        }
    }

    // ---- Uploads ----

    private static final AtomicLong MAX_READ = new AtomicLong();
    private static final AtomicLong NORMAL_RUNS = new AtomicLong();

    private static Kernel uploadKernel;

    private static synchronized Kernel uploadKernel() {
        if (uploadKernel == null) {
            Module m = new M("upl", ctx -> {
                ctx.upload("/upl/small", RouteClass.NORMAL, Access.PUBLIC, MAX,
                        (c, in) -> c.result(Long.toString(drain(in))));
                ctx.upload("/upl/big", RouteClass.HEAVY, Access.PUBLIC, 10L * 1024 * 1024,
                        (c, in) -> c.result(Long.toString(drain(in))));
                ctx.route(HandlerType.POST, "/upl/normal", RouteClass.NORMAL, Access.PUBLIC, c -> {
                    NORMAL_RUNS.incrementAndGet();
                    c.result(Integer.toString(c.bodyAsBytes().length));
                });
            });
            uploadKernel = Kernel.start(tenantWith("upl", List.of()), secrets(), crypto(), List.of(m));
        }
        return uploadKernel;
    }

    @AfterAll
    static synchronized void stopUploadKernel() {
        if (uploadKernel != null) {
            uploadKernel.stop();
            uploadKernel = null;
        }
    }

    /** Liest bis zum Ende und merkt sich jedes gelesene Byte in MAX_READ, auch wenn danach eine Exception fliegt. */
    private static long drain(InputStream in) throws Exception {
        long total = 0;
        byte[] buf = new byte[512];
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            MAX_READ.accumulateAndGet(total, Math::max);
        }
        return total;
    }

    private static HttpRequest.Builder post(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + uploadKernel().port() + path)).header("Origin", ORIGIN);
    }

    private static HttpResponse<String> send(HttpRequest req) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }
    }

    private static String rawPostWithLength(String path, long length) throws Exception {
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", uploadKernel().port())) {
            s.setSoTimeout(10_000);
            s.getOutputStream().write(("POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: " + ORIGIN
                    + "\r\nContent-Length: " + length + "\r\nConnection: close\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            return new String(s.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static void assertTooLarge(HttpResponse<String> res) {
        assertEquals(413, res.statusCode());
        assertTrue(res.headers().firstValue("Content-Type").orElse("").startsWith(PROBLEM));
        assertEquals("{\"type\":\"about:blank\",\"title\":\"Die Anfrage ist zu groß.\",\"status\":413,\"code\":\"http.too_large\"}",
                res.body());
    }

    @Test
    void uploadUnderLimitDeliversAllBytes() throws Exception {
        HttpResponse<String> res = send(post("/upl/small")
                .POST(HttpRequest.BodyPublishers.ofString("x".repeat(999))).build());
        assertEquals(200, res.statusCode());
        assertEquals("999", res.body());
    }

    @Test
    void uploadExactlyAtLimitIsAccepted() throws Exception {
        HttpResponse<String> res = send(post("/upl/small")
                .POST(HttpRequest.BodyPublishers.ofString("x".repeat((int) MAX))).build());
        assertEquals(200, res.statusCode());
        assertEquals("1000", res.body());
    }

    @Test
    void uploadOverLimitWithContentLengthIs413() throws Exception {
        MAX_READ.set(0);
        HttpResponse<String> res = send(post("/upl/small")
                .POST(HttpRequest.BodyPublishers.ofString("x".repeat(1001))).build());
        assertTooLarge(res);
        assertEquals(0, MAX_READ.get(), "Handler darf bei zu großem Content-Length nichts lesen");
    }

    @Test
    void uploadWithoutContentLengthIs413() throws Exception {
        HttpResponse<String> res = send(post("/upl/small")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(new byte[100]))).build());
        assertTooLarge(res);
    }

    @Test
    void chunkedBodyLargerThanLimitIs413AndHandlerNeverReadsMoreThanMax() throws Exception {
        MAX_READ.set(0);
        HttpResponse<String> res = send(post("/upl/small")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(new byte[5000]))).build());
        assertTooLarge(res);
        assertTrue(MAX_READ.get() <= MAX, "Handler las " + MAX_READ.get() + " Bytes, Limit " + MAX);
    }

    @Test
    void lyingContentLengthNeverGivesHandlerMoreThanDeclared() throws Exception {
        MAX_READ.set(0);
        byte[] head = ("POST /upl/small HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: " + ORIGIN + "\r\nContent-Length: 10\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        String response;
        try (Socket s = new Socket("127.0.0.1", uploadKernel().port())) {
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            out.write(head);
            out.write(new byte[500]);
            out.flush();
            response = new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
        assertTrue(response.startsWith("HTTP/1.1 200"), response);
        assertTrue(response.endsWith("10"), response);
        assertTrue(MAX_READ.get() <= 10, "Handler las " + MAX_READ.get());
    }

    @Test
    void normalRouteKeepsOneMegabyteLimitWhileUploadAllowsMore() throws Exception {
        byte[] atLimit = new byte[1024 * 1024];
        HttpResponse<String> okRes = send(post("/upl/normal").POST(HttpRequest.BodyPublishers.ofByteArray(atLimit)).build());
        assertEquals(200, okRes.statusCode());
        assertEquals("1048576", okRes.body());

        byte[] over = new byte[1024 * 1024 + 1];
        long runs = NORMAL_RUNS.get();
        // Über dem Limit antwortet der Server vor dem Lesen und schließt. Ein Client, der dann noch 1 MB schreibt,
        // bekommt je nach Timing ein RST. Deshalb roher Socket: nur Header und ein paar Bytes.
        String raw = rawPostWithLength("/upl/normal", over.length);
        assertTrue(raw.startsWith("HTTP/1.1 413"), raw);
        String head = raw.substring(0, raw.indexOf("\r\n\r\n"));
        assertTrue(head.lines().anyMatch(l -> l.toLowerCase(java.util.Locale.ROOT).startsWith("content-type: " + PROBLEM)), raw);
        assertTrue(raw.endsWith("{\"type\":\"about:blank\",\"title\":\"Die Anfrage ist zu groß.\",\"status\":413,\"code\":\"http.too_large\"}"), raw);
        assertEquals(runs, NORMAL_RUNS.get(), "Handler darf bei 413 nicht laufen");

        HttpResponse<String> up = send(post("/upl/big").POST(HttpRequest.BodyPublishers.ofByteArray(over)).build());
        assertEquals(200, up.statusCode());
        assertEquals("1048577", up.body());
    }
}
