package yb.kernel.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code http.devTemplates} kompiliert zur Laufzeit und cacht nichts: nur im Mandanten {@code dev}. */
class DevTemplatesConfigTest {

    private static final Path VALID = Path.of("src/test/resources/config/valid.json");

    @TempDir
    Path dir;

    private TenantConfig load(String slug, String devTemplates) throws IOException {
        String json = Files.readString(VALID).replace("\"slug\": \"acme-1\"", "\"slug\": \"" + slug + "\"")
                .replace("\"maxRequestBytes\"", devTemplates + "\"maxRequestBytes\"");
        Path file = dir.resolve("tenant.json");
        Files.writeString(file, json);
        return ConfigLoader.load(file);
    }

    @Test
    void devTemplatesAreRejectedOutsideDev() {
        for (String slug : new String[] {"acme-1", "prod", "dev2", "staging"}) {
            ConfigException e = assertThrows(ConfigException.class, () -> load(slug, "\"devTemplates\": true, "), slug);
            assertTrue(e.getMessage().contains("http.devTemplates"), e.getMessage());
            assertTrue(e.getMessage().contains("'dev'"), e.getMessage());
        }
    }

    @Test
    void devTemplatesAreAllowedInDev() throws IOException {
        assertTrue(load("dev", "\"devTemplates\": true, ").http().devTemplates());
    }

    @Test
    void falseOrMissingIsFineEverywhere() throws IOException {
        assertEquals(false, load("acme-1", "\"devTemplates\": false, ").http().devTemplates());
        assertEquals(false, load("acme-1", "").http().devTemplates());
    }
}
