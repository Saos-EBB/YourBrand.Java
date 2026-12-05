package yb.kernel;

import io.javalin.http.HandlerType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yb.kernel.config.TenantConfig;
import yb.kernel.http.Access;
import yb.kernel.http.RouteClass;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** LoadGuard mit Limit 1 pro Lastklasse: ein blockierter Request füllt seine Klasse. */
class LoadGuardTest extends PostgresTest {

    private static final AtomicInteger RESOLVER_CALLS = new AtomicInteger();

    private static Kernel kernel;
    private static HttpClient client;
    private static volatile CountDownLatch gate = new CountDownLatch(0);
    private static final Semaphore ENTERED = new Semaphore(0);

    record M(String name, java.util.function.Consumer<ModuleContext> onStart) implements Module {
        @Override
        public void start(ModuleContext ctx) {
            onStart.accept(ctx);
        }
    }

    @BeforeAll
    static void start() {
        Module m = new M("lg", ctx -> {
            ctx.principalResolver(c -> {
                RESOLVER_CALLS.incrementAndGet();
                return Optional.empty();
            });
            for (RouteClass rc : RouteClass.values()) {
                ctx.route(HandlerType.GET, "/lg/" + rc.name().toLowerCase(), rc, Access.PUBLIC, c -> {
                    ENTERED.release();
                    gate.await();
                    c.result("ok");
                });
            }
            ctx.route(HandlerType.GET, "/lg/boom", RouteClass.HEAVY, Access.PUBLIC, c -> {
                throw new IllegalStateException("kaputt");
            });
        });
        kernel = Kernel.start(tenant("loadguard", List.of("lg"), new TenantConfig.Limits(1, 1, 1)), secrets(), crypto(), List.of(m));
        client = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        kernel.stop();
        client.close();
    }

    /** Kein Permit aus einem früheren Test darf ein "angekommen" vortäuschen. */
    @BeforeEach
    void resetEntered() {
        ENTERED.drainPermits();
    }

    @AfterEach
    void openGate() {
        gate.countDown();
    }

    @Test
    void fullClassGets503ImmediatelyThenRecovers() throws Exception {
        gate = new CountDownLatch(1);
        CompletableFuture<HttpResponse<String>> first = sendAsync("/lg/heavy");
        assertTrue(ENTERED.tryAcquire(5, TimeUnit.SECONDS), "erster Request kam nicht im Handler an");
        int resolverCallsBefore = RESOLVER_CALLS.get();

        long start = System.nanoTime();
        HttpResponse<String> second = send("/lg/heavy");
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertEquals(503, second.statusCode());
        assertEquals("1", second.headers().firstValue("Retry-After").orElse(null));
        assertEquals("{\"type\":\"about:blank\",\"title\":\"" + title("http.overloaded") + "\",\"status\":503,\"code\":\"http.overloaded\"}",
                second.body());
        assertTrue(millis < 1000, "503 kam nicht sofort, sondern nach " + millis + " ms");
        assertEquals(resolverCallsBefore, RESOLVER_CALLS.get(), "Resolver lief trotz Überlast");
        assertFalse(first.isDone(), "erster Request war schon fertig, die Klasse also nicht voll");

        gate.countDown();
        assertEquals(200, first.get(5, TimeUnit.SECONDS).statusCode());
        assertEquals(200, send("/lg/heavy").statusCode());
    }

    @Test
    void permitIsReleasedWhenHandlerThrows() throws Exception {
        assertEquals(500, send("/lg/boom").statusCode());
        assertEquals(200, send("/lg/heavy").statusCode());
        assertEquals(500, send("/lg/boom").statusCode());
    }

    @Test
    void healthAnswersUnderFullLoad() throws Exception {
        gate = new CountDownLatch(1);
        List<CompletableFuture<HttpResponse<String>>> blocked = new ArrayList<>();
        for (RouteClass rc : RouteClass.values()) {
            blocked.add(sendAsync("/lg/" + rc.name().toLowerCase()));
        }
        assertTrue(ENTERED.tryAcquire(RouteClass.values().length, 5, TimeUnit.SECONDS), "nicht alle Klassen ausgelastet");
        for (RouteClass rc : RouteClass.values()) {
            assertEquals(503, send("/lg/" + rc.name().toLowerCase()).statusCode(), rc.name());
        }

        assertEquals(200, send("/health").statusCode());

        gate.countDown();
        for (var f : blocked) {
            assertEquals(200, f.get(5, TimeUnit.SECONDS).statusCode());
        }
    }

    private static HttpRequest request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + kernel.port() + path))
                .timeout(Duration.ofSeconds(10)).build();
    }

    private static HttpResponse<String> send(String path) throws Exception {
        return client.send(request(path), HttpResponse.BodyHandlers.ofString());
    }

    private static CompletableFuture<HttpResponse<String>> sendAsync(String path) {
        return client.sendAsync(request(path), HttpResponse.BodyHandlers.ofString());
    }
}
