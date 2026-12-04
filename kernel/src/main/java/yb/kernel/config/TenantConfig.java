package yb.kernel.config;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/** Inhalt einer tenant.json. Enthält nie Secrets – die kommen aus Env-Variablen. */
public record TenantConfig(
        String slug,
        String name,
        Http http,
        List<String> modules,
        Map<String, JsonNode> config) {

    public record Http(int port) {
    }
}
