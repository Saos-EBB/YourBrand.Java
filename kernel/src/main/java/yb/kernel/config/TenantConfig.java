package yb.kernel.config;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/** Inhalt einer tenant.json. Enthält nie Secrets – die kommen aus Env-Variablen. */
public record TenantConfig(
        String slug,
        String name,
        Http http,
        Db db,
        List<String> modules,
        Map<String, JsonNode> config) {

    /** {@code maxRequestBytes}: größter Request-Body in Bytes, den ein Handler lesen darf. */
    public record Http(int port, long maxRequestBytes) {
    }

    /** Verbindung zur Mandanten-DB. Usernamen sind fest, Passwörter kommen aus {@link DbSecrets}. */
    public record Db(String url, int poolSizePerModule, int statementTimeoutMs) {
    }
}
