package yb.kernel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import yb.kernel.config.TenantConfig;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HealthTest extends PostgresTest {

    @Test
    void healthReturnsStatusTenantAndVersion() throws Exception {
        TenantConfig cfg = tenant("test", List.of());
        Kernel kernel = Kernel.start(cfg, secrets(), crypto(), List.of());
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(
                    URI.create("http://localhost:" + kernel.port() + "/health")).build();

            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            JsonNode body = new ObjectMapper().readTree(response.body());
            assertEquals("ok", body.get("status").asText());
            assertEquals("test", body.get("tenant").asText());
            assertEquals("dev", body.get("version").asText());
            assertEquals("ok", body.get("db").asText());
            assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElse(null));
            assertEquals("no-referrer", response.headers().firstValue("Referrer-Policy").orElse(null));
            assertEquals("DENY", response.headers().firstValue("X-Frame-Options").orElse(null));
        } finally {
            kernel.stop();
        }
    }
}
