package yb.kernel;

import org.junit.jupiter.api.Test;
import yb.kernel.KernelRoutesTest.M;
import yb.kernel.module.Module;

import yb.kernel.config.TenantConfig;

import java.net.Socket;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code Kernel.stop()} schließt alle WebSocket-Verbindungen mit 1012, bevor HTTP stoppt. */
class WsShutdownTest extends PostgresTest {

    @Test
    void stopClosesSessionsWithServiceRestart() throws Exception {
        Module auth = new M("testauth", ctx -> ctx.principalResolver(KernelRoutesTest::testPrincipal));
        Module app = new M("testws", ctx -> ctx.ws("testws.echo", call -> call.reply("testws.echo", null)));
        Kernel k = Kernel.start(tenant("wsstop", List.of("testauth", "testws")), secrets(), crypto(), List.of(auth, app));
        try (HttpClient http = HttpClient.newHttpClient()) {
            WsClient a = WsClient.connect(http, k.port(), ORIGIN, UUID.randomUUID());
            WsClient b = WsClient.connect(http, k.port(), ORIGIN, UUID.randomUUID());
            for (WsClient c : List.of(a, b)) {
                c.send("{\"type\":\"testws.echo\"}");
                c.next();
            }

            k.stop();

            assertEquals(1012, a.closeCode());
            assertEquals(1012, b.closeCode());
        } finally {
            k.stop();
        }
    }

    /** Nach closeAll (Shutdown begonnen, HTTP läuft noch) gibt es keine neuen Verbindungen mehr. */
    @Test
    void noNewConnectionsOnceClosing() {
        Kernel k = Kernel.start(tenant("wsclosing", List.of("testauth")), secrets(), crypto(),
                List.of(new M("testauth", ctx -> ctx.principalResolver(KernelRoutesTest::testPrincipal))));
        try (HttpClient http = HttpClient.newHttpClient()) {
            k.webSockets().closeAll(Duration.ZERO);

            assertEquals(503, WsClient.rejected(http, k.port(), ORIGIN, UUID.randomUUID()));
        } finally {
            k.stop();
        }
    }

    /**
     * Eine Gegenseite, die nicht mehr antwortet (TCP steht, aber keine Pongs), wird nach dem Idle-Timeout geschlossen.
     * Javalins automatische Pings würden genau das verhindern.
     */
    @Test
    void silentPeerIsClosedAfterIdleTimeout() throws Exception {
        TenantConfig t = tenant("wsidle", List.of("testauth"));
        TenantConfig fast = new TenantConfig(t.slug(), t.name(), t.http(), t.db(), t.jobs(),
                new TenantConfig.Ws(1000, 5, 16384, 20, 2), t.texts(), t.modules(), t.config());
        Kernel k = Kernel.start(fast, secrets(), crypto(),
                List.of(new M("testauth", ctx -> ctx.principalResolver(KernelRoutesTest::testPrincipal))));
        try (Socket raw = new Socket("localhost", k.port())) {
            // Handshake von Hand. Danach liest dieser Client nie wieder und beantwortet keinen Ping.
            raw.getOutputStream().write(("GET /ws HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\n"
                    + "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                    + "Sec-WebSocket-Version: 13\r\nOrigin: " + ORIGIN + "\r\nX-Test-User: " + UUID.randomUUID()
                    + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            byte[] head = new byte[12];
            assertEquals(12, raw.getInputStream().readNBytes(head, 0, 12));
            assertEquals("HTTP/1.1 101", new String(head, StandardCharsets.US_ASCII));
            JobsTest.await(() -> k.webSockets().connectionCount() == 1, "Verbindung nicht angemeldet");

            JobsTest.await(() -> k.webSockets().connectionCount() == 0, "Stumme Verbindung bleibt offen");
        } finally {
            k.stop();
        }
    }
}
