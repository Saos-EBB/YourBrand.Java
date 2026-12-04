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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HealthTest {

    @Test
    void healthReturnsStatusTenantAndVersion() throws Exception {
        TenantConfig cfg = new TenantConfig("test", "Test", new TenantConfig.Http(0),
                new TenantConfig.Db("jdbc:postgresql://localhost:5432/yb", 1, 1000), List.of(), Map.of());
        Kernel kernel = Kernel.start(cfg);
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(
                    URI.create("http://localhost:" + kernel.port() + "/health")).build();

            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            JsonNode body = new ObjectMapper().readTree(response.body());
            assertEquals("ok", body.get("status").asText());
            assertEquals("test", body.get("tenant").asText());
            assertEquals("dev", body.get("version").asText());
        } finally {
            kernel.stop();
        }
    }
}
