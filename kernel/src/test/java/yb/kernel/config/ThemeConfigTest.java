package yb.kernel.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ThemeConfigTest {

    private static final Path VALID = Path.of("src/test/resources/config/valid.json");

    @TempDir
    Path dir;

    private TenantConfig load(String extra) throws IOException {
        String json = Files.readString(VALID).replaceFirst("\\{", "{ " + extra + ",");
        Path file = dir.resolve("tenant.json");
        Files.writeString(file, json);
        return ConfigLoader.load(file);
    }

    @Test
    void themeIsOptionalWithDefaults() {
        TenantConfig cfg = ConfigLoader.load(VALID);

        assertNull(cfg.theme());
        assertEquals(new TenantConfig.Theme("#FF5FC8", "#141218", "#F3EBF6"), cfg.themeOrDefault());
        assertFalse(cfg.http().devTemplates());
    }

    @Test
    void acceptsThreeAndSixDigitHexAndFillsMissingWithDefaults() throws IOException {
        TenantConfig cfg = load("\"theme\": { \"primary\": \"#AbC\", \"bg\": \"#112233\" }");

        assertEquals(new TenantConfig.Theme("#AbC", "#112233", "#F3EBF6"), cfg.themeOrDefault());
    }

    @Test
    void rejectsNonHexColors() {
        for (String bad : new String[] {"red", "#12", "#12345", "#1234567", "#ggg", "0b5cad", "#fff;}</style>", "url(x)",
                "#fff } body { display:none", ""}) {
            ConfigException e = assertThrows(ConfigException.class,
                    () -> load("\"theme\": { \"primary\": \"" + bad.replace("\"", "\\\"") + "\" }"), bad);
            assertTrue(e.getMessage().contains("theme.primary"), e.getMessage());
        }
        assertThrows(ConfigException.class, () -> load("\"theme\": { \"bg\": \"blue\" }"));
        assertThrows(ConfigException.class, () -> load("\"theme\": { \"text\": \"#xyz\" }"));
    }

    @Test
    void unknownThemeFieldIsRejected() {
        assertThrows(ConfigException.class, () -> load("\"theme\": { \"accent\": \"#fff\" }"));
    }
}
