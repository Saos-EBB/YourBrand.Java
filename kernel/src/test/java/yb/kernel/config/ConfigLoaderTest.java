package yb.kernel.config;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigLoaderTest {

    private static final Path DIR = Path.of("src/test/resources/config");

    @Test
    void loadsValidFile() {
        TenantConfig cfg = ConfigLoader.load(DIR.resolve("valid.json"));

        assertEquals("acme-1", cfg.slug());
        assertEquals("Acme", cfg.name());
        assertEquals(new TenantConfig.Http(8080, 1048576, new TenantConfig.Limits(200, 50, 5)), cfg.http());
        assertEquals(new TenantConfig.Db("jdbc:postgresql://localhost:5432/yb", 10, 5000), cfg.db());
        assertEquals(new TenantConfig.Jobs(4), cfg.jobs());
        assertEquals(List.of("shop", "mail"), cfg.modules());
        assertEquals("EUR", cfg.config().get("shop").get("currency").asText());
    }

    @Test
    void rejectsBadSlug() {
        assertFails("bad-slug.json", "'slug'");
    }

    @Test
    void rejectsUnknownField() {
        assertFails("unknown-field.json", "unbekanntes Feld 'dbPassword'");
    }

    @Test
    void rejectsDuplicateModule() {
        assertFails("duplicate-module.json", "Modul 'shop' ist doppelt");
    }

    @Test
    void rejectsConfigKeyWithoutModule() {
        assertFails("config-without-module.json", "'config.mail'");
    }

    @Test
    void rejectsMissingFile() {
        assertFails("gibt-es-nicht.json", "nicht gefunden");
    }

    @Test
    void rejectsMissingDbBlock() {
        assertFails("db-missing.json", "Feld 'db' fehlt");
    }

    @Test
    void rejectsNonPostgresUrl() {
        assertFails("db-bad-url.json", "Feld 'db.url'");
    }

    @Test
    void rejectsPoolSizeOutOfRange() {
        assertFails("db-bad-pool.json", "Feld 'db.poolSizePerModule'");
    }

    @Test
    void rejectsMaxRequestBytesOutOfRange() {
        assertFails("http-bad-max-request.json", "Feld 'http.maxRequestBytes' muss zwischen 1024 und 52428800 liegen, ist 1023");
    }

    @Test
    void rejectsMissingLimits() {
        assertFails("http-missing-limits.json", "Feld 'http.limits' fehlt");
    }

    @Test
    void rejectsLimitOutOfRange() {
        assertFails("http-bad-limits.json", "Feld 'http.limits.heavy' muss zwischen 1 und 10000 liegen, ist 0");
    }

    @Test
    void rejectsJobThreadsOutOfRange() {
        assertFails("jobs-bad-threads.json", "Feld 'jobs.threads' muss zwischen 1 und 64 liegen, ist 65");
    }

    @Test
    void rejectsZeroJobThreads() {
        assertFails("jobs-zero-threads.json", "Feld 'jobs.threads' muss zwischen 1 und 64 liegen, ist 0");
    }

    @Test
    void rejectsMissingJobs() {
        assertFails("jobs-missing.json", "Feld 'jobs' fehlt");
    }

    @Test
    void rejectsStatementTimeoutOutOfRange() {
        assertFails("db-bad-timeout.json", "Feld 'db.statementTimeoutMs'");
    }

    private static final String MODULE_SECRET = "geheim-s-geheim-s-geheim-s-geheim-s";

    @Test
    void readsDbSecretsFromEnv() {
        DbSecrets s = ConfigLoader.dbSecrets(Map.of(
                "YB_DB_MIGRATOR_PASSWORD", "geheim-m", "YB_DB_KERNEL_PASSWORD", "geheim-k",
                "YB_DB_MODULE_SECRET", MODULE_SECRET));

        assertEquals("geheim-m", s.migratorPassword());
        assertEquals("geheim-k", s.kernelPassword());
        assertEquals(MODULE_SECRET, s.moduleSecret());
        assertFalse(s.toString().contains("geheim"));
    }

    @Test
    void missingSecretNamesVariableButNoValue() {
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.dbSecrets(Map.of(
                "YB_DB_MIGRATOR_PASSWORD", "geheim-m", "YB_DB_MODULE_SECRET", MODULE_SECRET)));

        assertEquals("Env-Variable YB_DB_KERNEL_PASSWORD fehlt oder ist leer", e.getMessage());
    }

    @Test
    void blankSecretIsRejected() {
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.dbSecrets(Map.of(
                "YB_DB_MIGRATOR_PASSWORD", " ", "YB_DB_KERNEL_PASSWORD", "geheim-k",
                "YB_DB_MODULE_SECRET", MODULE_SECRET)));

        assertEquals("Env-Variable YB_DB_MIGRATOR_PASSWORD fehlt oder ist leer", e.getMessage());
    }

    @Test
    void missingModuleSecretIsRejected() {
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.dbSecrets(Map.of(
                "YB_DB_MIGRATOR_PASSWORD", "geheim-m", "YB_DB_KERNEL_PASSWORD", "geheim-k")));

        assertEquals("Env-Variable YB_DB_MODULE_SECRET fehlt oder ist leer", e.getMessage());
    }

    @Test
    void shortModuleSecretNamesVariableButNoValue() {
        String tooShort = "geheim-s-31-zeichen-xxxxxxxxxxx";
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.dbSecrets(Map.of(
                "YB_DB_MIGRATOR_PASSWORD", "geheim-m", "YB_DB_KERNEL_PASSWORD", "geheim-k",
                "YB_DB_MODULE_SECRET", tooShort)));

        assertEquals("Env-Variable YB_DB_MODULE_SECRET muss mindestens 32 Zeichen lang sein", e.getMessage());
        assertFalse(e.getMessage().contains("geheim"));
    }

    private static void assertFails(String file, String expectedInMessage) {
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.load(DIR.resolve(file)));
        assertTrue(e.getMessage().contains(expectedInMessage),
                () -> "Meldung '" + e.getMessage() + "' enthält nicht '" + expectedInMessage + "'");
    }
}
