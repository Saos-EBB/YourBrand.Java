package yb.kernel;

import org.junit.jupiter.api.Test;
import yb.kernel.KernelRoutesTest.M;
import yb.kernel.module.Module;

import java.net.http.HttpClient;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code Kernel.stop()} schließt alle WebSocket-Verbindungen mit 1012, bevor HTTP stoppt. */
class WsShutdownTest extends PostgresTest {

    @Test
    void stopClosesSessionsWithServiceRestart() throws Exception {
        Module auth = new M("testauth", ctx -> ctx.principalResolver(KernelRoutesTest::testPrincipal));
        Module app = new M("testws", ctx -> ctx.ws("testws.echo", call -> call.reply("testws.echo", null)));
        Kernel k = Kernel.start(tenant("wsstop", List.of("testauth", "testws")), secrets(), List.of(auth, app));
        try (HttpClient http = HttpClient.newHttpClient()) {
            UUID user = UUID.randomUUID();
            WsClient a = WsClient.connect(http, k.port(), ORIGIN, user);
            WsClient b = WsClient.connect(http, k.port(), ORIGIN, UUID.randomUUID());
            for (WsClient c : List.of(a, b)) {
                c.send("{\"type\":\"testws.echo\"}");
                c.next();
            }

            k.stop();

            assertEquals(1012, a.closeCode());
            assertEquals(1012, b.closeCode());
        }
    }
}
