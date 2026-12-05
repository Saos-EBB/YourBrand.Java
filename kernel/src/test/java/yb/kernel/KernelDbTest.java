package yb.kernel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KernelDbTest extends PostgresTest {

    /** broken startet vor fine (alphabetisch), die Pools von kernel, broken und fine sind dann alle offen. */
    @Test
    void failingModuleLeavesAllPoolsClosed() throws Exception {
        List<String> pools = List.of("yb-poolclose-kernel", "yb-poolclose-broken", "yb-poolclose-fine");
        Map<String, Integer> openWhileStarting = new ConcurrentHashMap<>();
        Module broken = new Module() {
            @Override
            public String name() {
                return "broken";
            }

            @Override
            public void start(ModuleContext ctx) {
                pools.forEach(p -> openWhileStarting.put(p, connections(p)));
                throw new IllegalStateException("kaputt");
            }
        };
        Module fine = new Module() {
            @Override
            public String name() {
                return "fine";
            }

            @Override
            public void start(ModuleContext ctx) {
            }
        };

        assertThrows(ModuleException.class, () -> Kernel.start(
                tenant("poolclose", List.of("broken", "fine")), secrets(), crypto(), List.of(broken, fine)));

        for (String pool : pools) {
            assertTrue(openWhileStarting.get(pool) > 0, pool + " war beim Modulstart gar nicht offen");
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (pools.stream().mapToInt(KernelDbTest::connections).sum() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        for (String pool : pools) {
            assertEquals(0, connections(pool), pool);
        }
    }

    @Test
    void healthIs503WhenDbIsDown() throws Exception {
        Kernel kernel = Kernel.start(tenant("health", List.of()), secrets(), crypto(), List.of());
        var docker = DockerClientFactory.instance().client();
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + kernel.port() + "/health"))
                    .timeout(Duration.ofSeconds(5))
                    .build();
            assertEquals(200, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());

            docker.pauseContainerCmd(PG.getContainerId()).exec();
            try {
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

                assertEquals(503, response.statusCode());
                JsonNode body = new ObjectMapper().readTree(response.body());
                assertEquals("down", body.get("db").asText());
            } finally {
                docker.unpauseContainerCmd(PG.getContainerId()).exec();
            }
        } finally {
            kernel.stop();
        }
    }

    /** Offene Verbindungen eines Pools, erkannt am ApplicationName yb-<slug>-<modul|kernel>. */
    private static int connections(String applicationName) {
        try (Connection c = superuser();
             PreparedStatement p = c.prepareStatement("SELECT count(*) FROM pg_stat_activity WHERE application_name = ?")) {
            p.setString(1, applicationName);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
