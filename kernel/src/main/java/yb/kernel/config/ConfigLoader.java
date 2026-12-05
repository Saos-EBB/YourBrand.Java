package yb.kernel.config;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import yb.kernel.http.TrustedProxies;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Liest und prüft eine tenant.json. */
public final class ConfigLoader {

    public static final String ENV_VAR = "YB_TENANT";
    public static final String DEFAULT_PATH = "tenants/dev/tenant.json";
    public static final String ENV_MIGRATOR_PASSWORD = "YB_DB_MIGRATOR_PASSWORD";
    public static final String ENV_KERNEL_PASSWORD = "YB_DB_KERNEL_PASSWORD";
    public static final String ENV_MODULE_SECRET = "YB_DB_MODULE_SECRET";
    static final int MODULE_SECRET_MIN_LENGTH = 32;

    static final long MAX_REQUEST_BYTES_MIN = 1024;
    static final long MAX_REQUEST_BYTES_MAX = 50L * 1024 * 1024;

    /** {@code https://host[:port]} oder in Dev {@code http://localhost:port}, ohne Pfad und ohne / am Ende. */
    static final Pattern ORIGIN = Pattern.compile(
            "^(https://[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*(:[0-9]{1,5})?|http://localhost:[0-9]{1,5})$");

    /** {@code #rgb} oder {@code #rrggbb}: landet in CSS, deshalb keine anderen Werte. */
    static final Pattern HEX_COLOR = Pattern.compile("^#([0-9a-fA-F]{3}|[0-9a-fA-F]{6})$");

    static final Pattern LANGUAGE = Pattern.compile("^[a-z]{2}$");

    private static final Pattern SLUG = Pattern.compile("^[a-z0-9-]{2,32}$");

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);

    private ConfigLoader() {
    }

    /** Pfad aus {@code YB_TENANT}, sonst {@value #DEFAULT_PATH}. */
    public static Path pathFromEnv() {
        String env = System.getenv(ENV_VAR);
        return Path.of(env == null || env.isBlank() ? DEFAULT_PATH : env);
    }

    /** DB-Secrets aus der Umgebung. Die Meldung nennt bei Fehlern nur die Variable, nie einen Wert. */
    public static DbSecrets dbSecrets(Map<String, String> env) {
        String moduleSecret = requireEnv(env, ENV_MODULE_SECRET);
        if (moduleSecret.length() < MODULE_SECRET_MIN_LENGTH) {
            throw new ConfigException("Env-Variable " + ENV_MODULE_SECRET + " muss mindestens "
                    + MODULE_SECRET_MIN_LENGTH + " Zeichen lang sein");
        }
        return new DbSecrets(requireEnv(env, ENV_MIGRATOR_PASSWORD), requireEnv(env, ENV_KERNEL_PASSWORD), moduleSecret);
    }

    private static String requireEnv(Map<String, String> env, String name) {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            throw new ConfigException("Env-Variable " + name + " fehlt oder ist leer");
        }
        return value;
    }

    public static TenantConfig load(Path path) {
        if (!Files.isRegularFile(path)) {
            throw new ConfigException("Tenant-Datei nicht gefunden: " + path);
        }
        TenantConfig cfg;
        try {
            cfg = MAPPER.readValue(path.toFile(), TenantConfig.class);
        } catch (UnrecognizedPropertyException e) {
            throw new ConfigException(path + ": unbekanntes Feld '" + e.getPropertyName() + "'");
        } catch (JacksonException e) {
            throw new ConfigException(path + ": ungültiges JSON – " + e.getOriginalMessage());
        } catch (IOException e) {
            throw new ConfigException(path + ": nicht lesbar – " + e.getMessage());
        }
        validate(cfg, path);
        return cfg;
    }

    private static void validate(TenantConfig cfg, Path path) {
        if (cfg.slug() == null || !SLUG.matcher(cfg.slug()).matches()) {
            fail(path, "slug", "muss auf " + SLUG.pattern() + " passen, ist '" + cfg.slug() + "'");
        }
        if (cfg.name() == null || cfg.name().isBlank()) {
            fail(path, "name", "darf nicht leer sein");
        }
        if (cfg.http() == null) {
            fail(path, "http", "fehlt");
        }
        int port = cfg.http().port();
        if (port < 1 || port > 65535) {
            fail(path, "http.port", "muss zwischen 1 und 65535 liegen, ist " + port);
        }
        if (cfg.http().devTemplates() && !"dev".equals(cfg.slug())) {
            fail(path, "http.devTemplates", "ist nur im Mandanten 'dev' erlaubt (kompiliert Templates zur Laufzeit, Assets ohne Cache)");
        }
        long maxRequestBytes = cfg.http().maxRequestBytes();
        if (maxRequestBytes < MAX_REQUEST_BYTES_MIN || maxRequestBytes > MAX_REQUEST_BYTES_MAX) {
            fail(path, "http.maxRequestBytes", "muss zwischen " + MAX_REQUEST_BYTES_MIN + " und "
                    + MAX_REQUEST_BYTES_MAX + " liegen, ist " + maxRequestBytes);
        }
        TenantConfig.Limits limits = cfg.http().limits();
        if (limits == null) {
            fail(path, "http.limits", "fehlt");
        }
        checkLimit(path, "light", limits.light());
        checkLimit(path, "normal", limits.normal());
        checkLimit(path, "heavy", limits.heavy());
        if (cfg.http().allowedOrigins() == null) {
            fail(path, "http.allowedOrigins", "fehlt");
        }
        for (String origin : cfg.http().allowedOrigins()) {
            if (origin == null || !ORIGIN.matcher(origin).matches()) {
                fail(path, "http.allowedOrigins", "Eintrag '" + origin + "' muss https://host[:port] oder http://localhost:port sein");
            }
            checkOriginPort(path, origin);
        }
        try {
            TrustedProxies.parse(cfg.http().trustedProxies());
        } catch (IllegalArgumentException e) {
            fail(path, "http.trustedProxies", e.getMessage());
        }
        if (cfg.db() == null) {
            fail(path, "db", "fehlt");
        }
        String url = cfg.db().url();
        if (url == null || !url.startsWith("jdbc:postgresql://")) {
            fail(path, "db.url", "muss mit jdbc:postgresql:// beginnen");
        }
        int poolSize = cfg.db().poolSizePerModule();
        if (poolSize < 1 || poolSize > 20) {
            fail(path, "db.poolSizePerModule", "muss zwischen 1 und 20 liegen, ist " + poolSize);
        }
        int timeout = cfg.db().statementTimeoutMs();
        if (timeout < 100 || timeout > 60000) {
            fail(path, "db.statementTimeoutMs", "muss zwischen 100 und 60000 liegen, ist " + timeout);
        }
        if (cfg.jobs() == null) {
            fail(path, "jobs", "fehlt");
        }
        int threads = cfg.jobs().threads();
        if (threads < 1 || threads > 64) {
            fail(path, "jobs.threads", "muss zwischen 1 und 64 liegen, ist " + threads);
        }
        TenantConfig.Ws ws = cfg.ws();
        if (ws == null) {
            fail(path, "ws", "fehlt");
        }
        checkRange(path, "ws.maxConnections", ws.maxConnections(), 1, 100_000);
        checkRange(path, "ws.maxConnectionsPerUser", ws.maxConnectionsPerUser(), 1, Math.min(100, ws.maxConnections()));
        checkRange(path, "ws.maxMessageBytes", ws.maxMessageBytes(), 256, 1024 * 1024);
        checkRange(path, "ws.maxMessagesPerSecond", ws.maxMessagesPerSecond(), 5, 1000);
        checkRange(path, "ws.idleTimeoutSeconds", ws.idleTimeoutSeconds(), 10, 3600);
        TenantConfig.Texts texts = cfg.texts();
        if (texts == null || texts.languages() == null || texts.languages().isEmpty()) {
            fail(path, "texts.languages", "fehlt oder ist leer");
        }
        Set<String> langs = new HashSet<>();
        for (String lang : texts.languages()) {
            if (lang == null || !LANGUAGE.matcher(lang).matches() || !langs.add(lang)) {
                fail(path, "texts.languages", "Eintrag '" + lang + "' muss auf " + LANGUAGE.pattern() + " passen und eindeutig sein");
            }
        }
        if (!langs.contains(texts.defaultLanguage())) {
            fail(path, "texts.default", "'" + texts.defaultLanguage() + "' steht nicht in texts.languages");
        }
        if (cfg.mail() != null) {
            if (cfg.mail().type() == null || cfg.mail().type().isBlank()) {
                fail(path, "mail.type", "darf nicht leer sein");
            }
            if (!MailAddress.isPlausible(cfg.mail().from())) {
                fail(path, "mail.from", "muss eine Adresse mit genau einem @ ohne Zeilenumbruch sein");
            }
        }
        TenantConfig.Storage storage = cfg.storage();
        if (storage != null) {
            if (!"local".equals(storage.type())) {
                fail(path, "storage.type", "muss 'local' sein, ist '" + storage.type() + "'");
            }
            if (storage.path() == null || storage.path().isBlank()) {
                fail(path, "storage.path", "fehlt oder ist leer");
            }
        }
        TenantConfig.Theme theme = cfg.theme();
        if (theme != null) {
            checkColor(path, "theme.primary", theme.primary());
            checkColor(path, "theme.bg", theme.bg());
            checkColor(path, "theme.text", theme.text());
        }
        if (cfg.modules() == null) {
            fail(path, "modules", "fehlt");
        }
        Set<String> seen = new HashSet<>();
        for (String module : cfg.modules()) {
            if (!seen.add(module)) {
                fail(path, "modules", "Modul '" + module + "' ist doppelt");
            }
        }
        if (cfg.config() == null) {
            fail(path, "config", "fehlt");
        }
        for (String key : cfg.config().keySet()) {
            if (!seen.contains(key)) {
                fail(path, "config." + key, "kein passender Eintrag in modules");
            }
        }
    }

    private static void checkColor(Path path, String field, String value) {
        if (value != null && !HEX_COLOR.matcher(value).matches()) {
            fail(path, field, "muss eine Hex-Farbe wie #0b5cad oder #fff sein");
        }
    }

    private static void checkLimit(Path path, String name, int value) {
        if (value < 1 || value > 10000) {
            fail(path, "http.limits." + name, "muss zwischen 1 und 10000 liegen, ist " + value);
        }
    }

    /** Browser lassen den Standard-Port im Origin weg, {@code https://x:443} würde also nie passen. */
    private static void checkOriginPort(Path path, String origin) {
        int colon = origin.lastIndexOf(':');
        if (colon <= "https:".length()) {
            return;
        }
        int port = Integer.parseInt(origin.substring(colon + 1));
        if (port < 1 || port > 65535 || (origin.startsWith("https://") && port == 443)) {
            fail(path, "http.allowedOrigins", "Eintrag '" + origin + "' hat einen ungültigen Port (1–65535, ohne :443)");
        }
    }

    private static void checkRange(Path path, String field, int value, int min, int max) {
        if (value < min || value > max) {
            fail(path, field, "muss zwischen " + min + " und " + max + " liegen, ist " + value);
        }
    }

    private static void fail(Path path, String field, String reason) {
        throw new ConfigException(path + ": Feld '" + field + "' " + reason);
    }
}
