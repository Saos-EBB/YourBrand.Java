package yb.kernel;

import io.javalin.http.HandlerType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import yb.kernel.config.TenantConfig;
import yb.kernel.http.Access;
import yb.kernel.http.ApiError;
import yb.kernel.http.RouteClass;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;
import yb.kernel.KernelRoutesTest.M;

import java.net.http.HttpClient;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** WebSocket-Endpunkt /ws gegen den echten Server, Principal über den Test-Resolver aus {@link KernelRoutesTest}. */
class WsTest extends PostgresTest {

    private static final String SECRET = "geheimer-text-4711";

    private static Kernel kernel;
    private static HttpClient http;

    @BeforeAll
    static void start() {
        Module auth = new M("testauth", ctx -> ctx.principalResolver(KernelRoutesTest::testPrincipal));
        Module app = new M("testws", ctx -> {
            ctx.ws("testws.echo", call -> call.reply("testws.echo",
                    Map.of("data", call.data(), "user", call.principal().userId().toString())));
            ctx.ws("testws.boom", call -> {
                throw new IllegalStateException(SECRET);
            });
            ctx.ws("testws.denied", call -> {
                throw new ApiError(403, "testws.denied");
            });
        });
        kernel = Kernel.start(tenant("ws", List.of("testauth", "testws")), secrets(), crypto(), List.of(auth, app));
        http = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        kernel.stop();
        http.close();
    }

    @Test
    void wrongOrMissingOriginIsRejected() {
        UUID user = UUID.randomUUID();
        assertEquals(403, WsClient.rejected(http, kernel.port(), "https://evil.example", user));
        assertEquals(403, WsClient.rejected(http, kernel.port(), ORIGIN + ".evil.example", user));
        assertEquals(403, WsClient.rejected(http, kernel.port(), null, user));
    }

    @Test
    void noUserIsRejected() {
        assertEquals(401, WsClient.rejected(http, kernel.port(), ORIGIN, null));
    }

    /** Origin kommt vor dem Principal: Eine fremde Seite erfährt nicht, ob der User eingeloggt ist. */
    @Test
    void originIsCheckedBeforeUser() {
        assertEquals(403, WsClient.rejected(http, kernel.port(), "https://evil.example", null));
    }

    @Test
    void sixthConnectionOfAUserIsRejected() throws Exception {
        UUID user = UUID.randomUUID();
        List<WsClient> open = new ArrayList<>();
        try {
            for (int i = 0; i < WS.maxConnectionsPerUser(); i++) {
                open.add(registered(WsClient.connect(http, kernel.port(), ORIGIN, user)));
            }
            assertEquals(503, WsClient.rejected(http, kernel.port(), ORIGIN, user));
            // Ein anderer User ist davon nicht betroffen.
            WsClient.connect(http, kernel.port(), ORIGIN, UUID.randomUUID()).close();
        } finally {
            open.forEach(WsClient::close);
        }
    }

    @Test
    void closedConnectionFreesItsSlot() throws Exception {
        UUID user = UUID.randomUUID();
        List<WsClient> open = new ArrayList<>();
        try {
            for (int i = 0; i < WS.maxConnectionsPerUser(); i++) {
                open.add(registered(WsClient.connect(http, kernel.port(), ORIGIN, user)));
            }
            open.removeFirst().socket.sendClose(1000, "").join();
            // Der Server trägt die Verbindung beim Close-Frame aus, das kann kurz dauern.
            long until = System.currentTimeMillis() + 5000;
            WsClient again = null;
            while (again == null && System.currentTimeMillis() < until) {
                try {
                    again = WsClient.connect(http, kernel.port(), ORIGIN, user);
                } catch (CompletionException e) {
                    Thread.sleep(50);
                }
            }
            assertTrue(again != null, "Platz wurde nach dem Schließen nicht frei");
            open.add(again);
        } finally {
            open.forEach(WsClient::close);
        }
    }

    @Test
    void globalLimitRejectsAnyUser() throws Exception {
        TenantConfig t = tenant("wsglobal", List.of("testauth", "testws3"));
        TenantConfig small = new TenantConfig(t.slug(), t.name(), t.http(), t.db(), t.jobs(),
                new TenantConfig.Ws(2, 2, 16384, 20, 60), t.texts(), t.modules(), t.config());
        Kernel k = Kernel.start(small, secrets(), crypto(), List.of(
                new M("testauth", ctx -> ctx.principalResolver(KernelRoutesTest::testPrincipal)),
                new M("testws3", ctx -> ctx.ws("testws3.echo", call -> call.reply("testws3.echo", null)))));
        List<WsClient> open = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                WsClient c = WsClient.connect(http, k.port(), ORIGIN, UUID.randomUUID());
                open.add(c);
                c.send("{\"type\":\"testws3.echo\"}");
                c.next();
            }
            assertEquals(503, WsClient.rejected(http, k.port(), ORIGIN, UUID.randomUUID()));
        } finally {
            open.forEach(WsClient::close);
            k.stop();
        }
    }

    @Test
    void pingFloodClosesWithPolicyViolation() throws Exception {
        WsClient c = WsClient.connect(http, kernel.port(), ORIGIN, UUID.randomUUID());
        for (int i = 0; i < WS.maxMessagesPerSecond() * 3 && !c.closed.isDone(); i++) {
            try {
                c.socket.sendPing(ByteBuffer.wrap(new byte[]{1})).join();
            } catch (RuntimeException e) {
                break;
            }
        }
        assertEquals(1008, c.closeCode());
    }

    /** Fehler-Frame mit dem Text in der Standardsprache als title (ohne Text: der Code). */
    private static String errorFrame(String code) {
        return "{\"type\":\"error\",\"code\":\"" + code + "\",\"title\":\"" + title(code) + "\"}";
    }

    /** Wartet per Echo, bis der Server die Verbindung in onConnect eingetragen hat. */
    private static WsClient registered(WsClient c) throws InterruptedException {
        c.send("{\"type\":\"testws.echo\"}");
        c.next();
        return c;
    }

    @Test
    void echoThroughModuleHandler() throws Exception {
        UUID user = UUID.randomUUID();
        WsClient c = WsClient.connect(http, kernel.port(), ORIGIN, user);
        try {
            c.send("{\"type\":\"testws.echo\",\"data\":{\"x\":1}}");
            String frame = c.next();
            assertTrue(frame.startsWith("{\"type\":\"testws.echo\",\"data\":{"), frame);
            assertTrue(frame.contains("\"data\":{\"x\":1}"), frame);
            assertTrue(frame.contains("\"user\":\"" + user + "\""), frame);
        } finally {
            c.close();
        }
    }

    @Test
    void errorsComeBackAsFramesAndConnectionStaysOpen() throws Exception {
        WsClient c = WsClient.connect(http, kernel.port(), ORIGIN, UUID.randomUUID());
        try {
            c.send("{\"type\":\"testws.gibts_nicht\"}");
            assertEquals(errorFrame("ws.unknown_type"), c.next());

            for (String bad : List.of("kein json", "[1,2]", "{\"data\":1}", "{\"type\":7}", "null")) {
                c.send(bad);
                assertEquals(errorFrame("ws.bad_message"), c.next(), bad);
            }

            c.send("{\"type\":\"testws.denied\"}");
            assertEquals(errorFrame("testws.denied"), c.next());

            c.send("{\"type\":\"testws.boom\"}");
            String internal = c.next();
            assertTrue(internal.matches("\\{\"type\":\"error\",\"code\":\"ws.internal\",\"title\":\"Ein interner Fehler ist aufgetreten.\","
                    + "\"logId\":\"[0-9a-f-]{36}\"}"),
                    internal);
            assertFalse(internal.contains(SECRET), internal);

            c.send("{\"type\":\"testws.echo\"}");
            assertTrue(c.next().startsWith("{\"type\":\"testws.echo\""));
            assertFalse(c.closed.isDone());
        } finally {
            c.close();
        }
    }

    @Test
    void floodClosesWithPolicyViolation() throws Exception {
        WsClient c = WsClient.connect(http, kernel.port(), ORIGIN, UUID.randomUUID());
        // In Schüben von limit+1 Nachrichten, danach warten. Schreibt der Client weiter, während der Server schon
        // schließt, bekommt er je nach Timing "Broken pipe" statt des Close-Frames. Ein zweiter Schub nur, falls der
        // erste über eine Sekundengrenze lief und der Server deshalb noch nicht geschlossen hat.
        for (int burst = 0; burst < 3 && !c.closed.isDone(); burst++) {
            for (int i = 0; i <= WS.maxMessagesPerSecond(); i++) {
                c.send("{\"type\":\"testws.gibts_nicht\"}");
            }
            try {
                c.closed.get(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException notYet) {
                // nächster Schub
            }
        }
        assertEquals(1008, c.closeCode());
    }

    @Test
    void tooBigMessageClosesWithMessageTooBig() throws Exception {
        WsClient c = WsClient.connect(http, kernel.port(), ORIGIN, UUID.randomUUID());
        c.send("{\"type\":\"testws.echo\",\"data\":\"" + "x".repeat(WS.maxMessageBytes()) + "\"}");
        assertEquals(1009, c.closeCode());
    }

    @Test
    void withoutResolverEveryUpgradeIsRejected() {
        Kernel k = Kernel.start(tenant("wsnoauth", List.of("testws2")), secrets(), crypto(),
                List.of(new M("testws2", ctx -> ctx.ws("testws2.echo", call -> { }))));
        try {
            assertEquals(401, WsClient.rejected(http, k.port(), ORIGIN, UUID.randomUUID()));
        } finally {
            k.stop();
        }
    }

    @Test
    void foreignPrefixFailsStart() {
        Module m = new M("wsa", ctx -> ctx.ws("wsb.echo", call -> { }));
        ModuleException e = assertThrows(ModuleException.class,
                () -> Kernel.start(tenant("wsprefix", List.of("wsa")), secrets(), crypto(), List.of(m)));
        assertTrue(e.getMessage().contains("WS-Typ wsb.echo hat ein fremdes Präfix"), e.getMessage());
    }

    @Test
    void duplicateTypeFailsStart() {
        Module m = new M("wsa", ctx -> {
            ctx.ws("wsa.echo", call -> { });
            ctx.ws("wsa.echo", call -> { });
        });
        ModuleException e = assertThrows(ModuleException.class,
                () -> Kernel.start(tenant("wsdup", List.of("wsa")), secrets(), crypto(), List.of(m)));
        assertTrue(e.getMessage().contains("WS-Typ wsa.echo ist doppelt"), e.getMessage());
    }

    @Test
    void wsPathIsReservedForRoutes() {
        Module m = new M("wsa", ctx -> ctx.route(HandlerType.GET, "/ws", RouteClass.LIGHT, Access.PUBLIC, c -> { }));
        ModuleException e = assertThrows(ModuleException.class,
                () -> Kernel.start(tenant("wsroute", List.of("wsa")), secrets(), crypto(), List.of(m)));
        assertTrue(e.getMessage().contains("/ws ist für den Kernel reserviert"), e.getMessage());
    }

    @Test
    void registrationAfterStartFails() {
        AtomicReference<ModuleContext> saved = new AtomicReference<>();
        Kernel k = Kernel.start(tenant("wslate", List.of("wsa")), secrets(), crypto(), List.of(new M("wsa", saved::set)));
        try {
            ModuleException e = assertThrows(ModuleException.class, () -> saved.get().ws("wsa.late", call -> { }));
            assertTrue(e.getMessage().contains("ws() nach dem Start"), e.getMessage());
        } finally {
            k.stop();
        }
    }
}
