package yb.kernel.config;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    private static void assertFails(String file, String expectedInMessage) {
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.load(DIR.resolve(file)));
        assertTrue(e.getMessage().contains(expectedInMessage),
                () -> "Meldung '" + e.getMessage() + "' enthält nicht '" + expectedInMessage + "'");
    }
}
