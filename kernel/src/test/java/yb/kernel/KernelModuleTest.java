package yb.kernel;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KernelModuleTest extends PostgresTest {

    record M(String name, Set<String> requires, Runnable onStart) implements Module {
        @Override
        public void start(ModuleContext ctx) {
            onStart.run();
        }
    }

    @Test
    void failingModuleStopsStartAndIsNamed() {
        Module broken = new M("broken", Set.of(), () -> {
            throw new IllegalStateException("kaputt");
        });

        ModuleException e = assertThrows(ModuleException.class,
                () -> Kernel.start(tenant("test", List.of("broken")), secrets(), crypto(), List.of(broken)));
        assertTrue(e.getMessage().contains("Modul 'broken' konnte nicht starten"), e.getMessage());
    }

    @Test
    void healthListsModulesInStartOrder() throws Exception {
        Module shop = new M("shop", Set.of("auth"), () -> { });
        Module auth = new M("auth", Set.of(), () -> { });

        Kernel kernel = Kernel.start(tenant("test", List.of("shop", "auth")), secrets(), crypto(), List.of(shop, auth));
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(
                    URI.create("http://localhost:" + kernel.port() + "/health")).build();

            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            assertEquals(List.of("auth", "shop"),
                    new ObjectMapper().readValue(response.body(), Map.class).get("modules"));
        } finally {
            kernel.stop();
        }
    }
}
