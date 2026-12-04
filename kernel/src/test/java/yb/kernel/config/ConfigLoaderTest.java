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
        assertEquals(8080, cfg.http().port());
        assertEquals(new TenantConfig.Db("jdbc:postgresql://localhost:5432/yb", 10, 5000), cfg.db());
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
        assertFails("db-bad-pool.json", "Feld 'db.poolSize'");
    }

    @Test
    void rejectsStatementTimeoutOutOfRange() {
        assertFails("db-bad-timeout.json", "Feld 'db.statementTimeoutMs'");
    }

    @Test
    void readsDbSecretsFromEnv() {
        DbSecrets s = ConfigLoader.dbSecrets(Map.of(
                "YB_DB_MIGRATOR_PASSWORD", "geheim-m", "YB_DB_APP_PASSWORD", "geheim-a"));

        assertEquals("geheim-m", s.migratorPassword());
        assertEquals("geheim-a", s.appPassword());
        assertFalse(s.toString().contains("geheim"));
    }

    @Test
    void missingSecretNamesVariableButNoValue() {
        ConfigException e = assertThrows(ConfigException.class,
                () -> ConfigLoader.dbSecrets(Map.of("YB_DB_MIGRATOR_PASSWORD", "geheim-m")));

        assertEquals("Env-Variable YB_DB_APP_PASSWORD fehlt oder ist leer", e.getMessage());
    }

    @Test
    void blankSecretIsRejected() {
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.dbSecrets(Map.of(
                "YB_DB_MIGRATOR_PASSWORD", " ", "YB_DB_APP_PASSWORD", "geheim-a")));

        assertEquals("Env-Variable YB_DB_MIGRATOR_PASSWORD fehlt oder ist leer", e.getMessage());
    }

    private static void assertFails(String file, String expectedInMessage) {
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.load(DIR.resolve(file)));
        assertTrue(e.getMessage().contains(expectedInMessage),
                () -> "Meldung '" + e.getMessage() + "' enthält nicht '" + expectedInMessage + "'");
    }
}
