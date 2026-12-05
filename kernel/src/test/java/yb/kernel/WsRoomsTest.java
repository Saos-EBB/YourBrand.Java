package yb.kernel;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import yb.kernel.KernelRoutesTest.M;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleException;
import yb.kernel.ws.WsHub;

import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Räume, publish, join/leave, disconnect. {@code testroom} spielt die Rolle von demo mit {@code testroom:all}. */
class WsRoomsTest extends PostgresTest {

    private static Kernel kernel;
    private static HttpClient http;
    private static WsHub hub;
    private static volatile UUID slowUser;
    private static final CountDownLatch slowEntered = new CountDownLatch(1);
    private static final CountDownLatch slowRelease = new CountDownLatch(1);

    @BeforeAll
    static void start() {
        Module auth = new M("testauth", ctx -> ctx.principalResolver(KernelRoutesTest::testPrincipal));
        Module room = new M("testroom", ctx -> {
            ctx.ws("testroom.echo", call -> call.reply("testroom.echo", call.data()));
            // chat:evil hat ein fremdes Präfix und wird verworfen.
            ctx.rooms(user -> Set.of("testroom:all", "chat:evil"));
        });
        Module broken = new M("testbroken", ctx -> ctx.rooms(user -> {
            throw new IllegalStateException("DB weg");
        }));
        // Für SLOW_USER hängt rooms(), bis der Test es freigibt.
        Module slow = new M("testslow", ctx -> ctx.rooms(user -> {
            if (!user.equals(slowUser)) {
                return Set.of();
            }
            slowEntered.countDown();
            try {
                slowRelease.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Set.of("testslow:x");
        }));
        kernel = Kernel.start(tenant("wsrooms", List.of("testauth", "testroom", "testbroken", "testslow")), secrets(), crypto(),
                List.of(auth, room, broken, slow));
        http = HttpClient.newHttpClient();
        hub = kernel.webSockets().forModule("testroom");
    }

    @AfterAll
    static void stop() {
        kernel.stop();
        http.close();
    }

    @Test
    void publishToModuleRoomReachesBothUsers() throws Exception {
        WsClient a = connect(UUID.randomUUID());
        WsClient b = connect(UUID.randomUUID());
        try {
            hub.publish("testroom:all", "testroom.news", Map.of("n", 1));

            assertEquals("{\"type\":\"testroom.news\",\"data\":{\"n\":1}}", a.next());
            assertEquals("{\"type\":\"testroom.news\",\"data\":{\"n\":1}}", b.next());
        } finally {
            a.close();
            b.close();
        }
    }

    @Test
    void publishToUserRoomReachesOnlyThatUser() throws Exception {
        UUID userA = UUID.randomUUID();
        WsClient a = connect(userA);
        WsClient b = connect(UUID.randomUUID());
        try {
            hub.publish("user:" + userA, "testroom.private", "nur A");
            hub.publish("testroom:all", "testroom.marker", null);

            assertEquals("{\"type\":\"testroom.private\",\"data\":\"nur A\"}", a.next());
            assertEquals("{\"type\":\"testroom.marker\",\"data\":null}", a.next());
            // B bekommt als Erstes den Marker, die private Nachricht kam nie an.
            assertEquals("{\"type\":\"testroom.marker\",\"data\":null}", b.next());
        } finally {
            a.close();
            b.close();
        }
    }

    @Test
    void joinAndLeaveAffectAllSessionsOfTheUser() throws Exception {
        UUID user = UUID.randomUUID();
        WsClient a1 = connect(user);
        WsClient a2 = connect(user);
        WsClient other = connect(UUID.randomUUID());
        String room = "testroom:chat-" + user;
        try {
            hub.join(user, room);
            hub.publish(room, "testroom.chat", "hallo");
            assertEquals("{\"type\":\"testroom.chat\",\"data\":\"hallo\"}", a1.next());
            assertEquals("{\"type\":\"testroom.chat\",\"data\":\"hallo\"}", a2.next());
            hub.publish("testroom:all", "testroom.marker", null);
            assertEquals("{\"type\":\"testroom.marker\",\"data\":null}", other.next(), "fremder User war im Raum");
            a1.next();
            a2.next();
            assertTrue(kernel.webSockets().activeRooms().contains(room));

            hub.leave(user, room);
            hub.publish(room, "testroom.chat", "weg");
            hub.publish("testroom:all", "testroom.marker", null);
            assertEquals("{\"type\":\"testroom.marker\",\"data\":null}", a1.next());
            assertEquals("{\"type\":\"testroom.marker\",\"data\":null}", a2.next());
            assertTrue(!kernel.webSockets().activeRooms().contains(room), "leerer Raum wurde nicht entfernt");
        } finally {
            a1.close();
            a2.close();
            other.close();
        }
    }

    /** Ein leave, während rooms() noch läuft, wird durch den späteren Eintrag der Anfangsräume nicht rückgängig. */
    @Test
    void leaveDuringRoomsIsNotUndoneAndUserRoomWorksAtOnce() throws Exception {
        UUID user = UUID.randomUUID();
        slowUser = user;
        CompletableFuture<WsClient> connecting = CompletableFuture.supplyAsync(
                () -> WsClient.connect(http, kernel.port(), ORIGIN, user));
        assertTrue(slowEntered.await(5, TimeUnit.SECONDS), "rooms() wurde nicht aufgerufen");
        WsHub slowHub = kernel.webSockets().forModule("testslow");

        slowHub.leave(user, "testslow:x");
        WsClient a = connecting.get(5, TimeUnit.SECONDS);
        // user:<uuid> wirkt schon, während rooms() noch hängt.
        hub.publish("user:" + user, "testroom.early", null);
        assertEquals("{\"type\":\"testroom.early\",\"data\":null}", a.next());
        slowRelease.countDown();
        try {
            a.send("{\"type\":\"testroom.echo\"}");
            a.next(); // onConnect ist durch

            slowHub.publish("testslow:x", "testslow.chat", "weg");
            hub.publish("user:" + user, "testroom.marker", null);
            assertEquals("{\"type\":\"testroom.marker\",\"data\":null}", a.next());
            assertFalse(kernel.webSockets().activeRooms().contains("testslow:x"));
        } finally {
            slowUser = null;
            a.close();
        }
    }

    @Test
    void disconnectClosesAllSessionsOfTheUser() throws Exception {
        UUID user = UUID.randomUUID();
        WsClient a1 = connect(user);
        WsClient a2 = connect(user);
        WsClient other = connect(UUID.randomUUID());
        try {
            hub.disconnect(user);

            assertEquals(1000, a1.closeCode());
            assertEquals(1000, a2.closeCode());
            hub.publish("testroom:all", "testroom.marker", null);
            assertEquals("{\"type\":\"testroom.marker\",\"data\":null}", other.next());
        } finally {
            other.close();
        }
    }

    @Test
    void foreignRoomOrTypeIsAnError() {
        ModuleException room = assertThrows(ModuleException.class, () -> hub.publish("chat:1", "testroom.xy", null));
        assertTrue(room.getMessage().contains("Raum 'chat:1' gehört nicht dem Modul"), room.getMessage());

        ModuleException type = assertThrows(ModuleException.class, () -> hub.publish("testroom:all", "chat.xy", null));
        assertTrue(type.getMessage().contains("fremdes Präfix"), type.getMessage());

        for (String bad : List.of("user:keine-uuid", "user:" + UUID.randomUUID().toString().toUpperCase(), "testroom:")) {
            assertThrows(ModuleException.class, () -> hub.publish(bad, "testroom.xy", null), bad);
        }
        // user:<uuid> gehört dem Kernel: hinein- oder herausnehmen darf ein Modul dort niemanden.
        assertThrows(ModuleException.class, () -> hub.join(UUID.randomUUID(), "user:" + UUID.randomUUID()));
        assertThrows(ModuleException.class, () -> hub.leave(UUID.randomUUID(), "chat:1"));
        assertThrows(ModuleException.class, () -> hub.join(UUID.randomUUID(), "chat:1"));
        assertThrows(ModuleException.class, () -> kernel.webSockets().forModule("user"));
    }

    @Test
    void throwingRoomsStillConnectsWithoutThoseRooms() throws Exception {
        UUID user = UUID.randomUUID();
        WsClient a = connect(user);
        try {
            Set<String> rooms = kernel.webSockets().activeRooms();
            assertTrue(rooms.containsAll(Set.of("testroom:all", "user:" + user)), rooms.toString());
            assertTrue(rooms.stream().noneMatch(r -> r.startsWith("testbroken:") || r.startsWith("chat:")),
                    rooms.toString());
        } finally {
            a.close();
        }
    }

    @Test
    void roomMapIsEmptyAfterAllSessionsClosed() throws Exception {
        WsClient a = connect(UUID.randomUUID());
        WsClient b = connect(UUID.randomUUID());
        a.socket.sendClose(1000, "").join();
        b.socket.sendClose(1000, "").join();
        a.closeCode();
        b.closeCode();

        await(() -> kernel.webSockets().activeRooms().isEmpty(), "Räume bleiben nach dem Schließen: "
                + kernel.webSockets().activeRooms());
        assertEquals(0, kernel.webSockets().connectionCount());
    }

    /** Verbindet und wartet per Echo, bis onConnect samt Räumen durch ist. */
    private static WsClient connect(UUID user) throws InterruptedException {
        WsClient c = WsClient.connect(http, kernel.port(), ORIGIN, user);
        c.send("{\"type\":\"testroom.echo\"}");
        assertEquals("{\"type\":\"testroom.echo\",\"data\":null}", c.next());
        return c;
    }

    private static void await(BooleanSupplier condition, String message) throws InterruptedException {
        long until = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > until) {
                throw new AssertionError(message);
            }
            Thread.sleep(20);
        }
    }
}
