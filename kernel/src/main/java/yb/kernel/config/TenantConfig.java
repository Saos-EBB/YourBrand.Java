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
        Jobs jobs,
        List<String> modules,
        Map<String, JsonNode> config) {

    /**
     * {@code maxRequestBytes}: größter Request-Body in Bytes, den ein Handler lesen darf.
     * {@code limits}: gleichzeitige Requests pro Lastklasse (LoadGuard).
     */
    public record Http(int port, long maxRequestBytes, Limits limits) {
    }

    /** {@code threads}: wie viele Jobs gleichzeitig laufen. */
    public record Jobs(int threads) {
    }

    /** Höchstzahl gleichzeitiger Requests pro {@code RouteClass}. */
    public record Limits(int light, int normal, int heavy) {
    }

    /** Verbindung zur Mandanten-DB. Usernamen sind fest, Passwörter kommen aus {@link DbSecrets}. */
    public record Db(String url, int poolSizePerModule, int statementTimeoutMs) {
    }
}
