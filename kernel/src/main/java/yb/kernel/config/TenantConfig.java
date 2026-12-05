package yb.kernel.config;

import com.fasterxml.jackson.annotation.JsonProperty;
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
        Ws ws,
        Texts texts,
        List<String> modules,
        Map<String, JsonNode> config,
        Mail mail,
        Storage storage) {

    /** Ohne Mail- und Storage-Block (Tests, Mandanten ohne beides). */
    public TenantConfig(String slug, String name, Http http, Db db, Jobs jobs, Ws ws, Texts texts,
                        List<String> modules, Map<String, JsonNode> config) {
        this(slug, name, http, db, jobs, ws, texts, modules, config, null, null);
    }

    /** Mail-Versand: {@code type} ist heute nur {@code log}, {@code from} der Absender. Der Block ist optional. */
    public record Mail(String type, String from) {
    }

    /**
     * {@code maxRequestBytes}: größter Request-Body in Bytes, den ein Handler lesen darf.
     * {@code limits}: gleichzeitige Requests pro Lastklasse (LoadGuard).
     * {@code allowedOrigins}: erlaubte {@code Origin}-Header für das WebSocket-Upgrade, exakt verglichen.
     * {@code trustedProxies}: IPs und CIDRs der Reverse-Proxys, nur von ihnen gilt {@code X-Forwarded-For}.
     * Optional in der JSON, fehlt es, ist die Liste leer.
     */
    public record Http(int port, long maxRequestBytes, Limits limits, List<String> allowedOrigins,
                       List<String> trustedProxies) {

        public Http {
            trustedProxies = trustedProxies == null ? List.of() : trustedProxies;
        }

        /** Ohne Proxys (Tests). */
        public Http(int port, long maxRequestBytes, Limits limits, List<String> allowedOrigins) {
            this(port, maxRequestBytes, limits, allowedOrigins, List.of());
        }
    }

    /** Limits des WebSocket-Endpunkts {@code /ws}. Nachrichten pro Sekunde und Bytes gelten pro Verbindung. */
    public record Ws(int maxConnections, int maxConnectionsPerUser, int maxMessageBytes, int maxMessagesPerSecond,
                     int idleTimeoutSeconds) {
    }

    /** {@code threads}: wie viele Jobs gleichzeitig laufen. */
    public record Jobs(int threads) {
    }

    /** Sprachen der Texte. {@code default} (in JSON) muss in {@code languages} stehen. */
    public record Texts(@JsonProperty("default") String defaultLanguage, List<String> languages) {
    }

    /** Höchstzahl gleichzeitiger Requests pro {@code RouteClass}. */
    public record Limits(int light, int normal, int heavy) {
    }

    /** Verbindung zur Mandanten-DB. Usernamen sind fest, Passwörter kommen aus {@link DbSecrets}. */
    public record Db(String url, int poolSizePerModule, int statementTimeoutMs) {
    }

    /** Ablage für Dateien. {@code type} ist {@code local}, {@code path} die Wurzel, darunter liegt {@code <slug>/}. */
    public record Storage(String type, String path) {
    }
}
