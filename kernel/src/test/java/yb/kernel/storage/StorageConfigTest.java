package yb.kernel.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yb.kernel.config.ConfigException;
import yb.kernel.config.ConfigLoader;
import yb.kernel.config.TenantConfig;
import yb.kernel.events.Events;
import yb.kernel.http.ModuleRoutes;
import yb.kernel.jobs.Jobs;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;
import yb.kernel.module.Ports;
import yb.kernel.settings.Settings;
import yb.kernel.texts.Texts;
import yb.kernel.ws.WebSockets;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Der storage-Block in tenant.json und {@code ModuleContext.storage()}. */
class StorageConfigTest {

    private static final Path VALID = Path.of("src/test/resources/config/valid.json");

    @TempDir
    Path tmp;

    private Path withStorage(String block) throws IOException {
        String json = Files.readString(VALID).replace("\"modules\":", block + ",\n  \"modules\":");
        Path f = tmp.resolve("tenant.json");
        Files.writeString(f, json);
        return f;
    }

    @Test
    void validStorageBlockIsRead() throws IOException {
        TenantConfig cfg = ConfigLoader.load(withStorage("\"storage\": {\"type\": \"local\", \"path\": \"data/storage\"}"));
        assertEquals(new TenantConfig.Storage("local", "data/storage"), cfg.storage());
        assertNull(ConfigLoader.load(VALID).storage());
    }

    @Test
    void wrongTypeNamesStorageType() throws IOException {
        Path f = withStorage("\"storage\": {\"type\": \"s3\", \"path\": \"x\"}");
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.load(f));
        assertTrue(e.getMessage().contains("storage.type"), e.getMessage());
    }

    @Test
    void blankPathNamesStoragePath() throws IOException {
        Path f = withStorage("\"storage\": {\"type\": \"local\", \"path\": \"  \"}");
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.load(f));
        assertTrue(e.getMessage().contains("storage.path"), e.getMessage());
    }

    private static ModuleContext ctx(Storage storage) {
        Jobs jobs = new Jobs();
        Texts texts = Texts.load(Map.of(), new TenantConfig.Texts("de", List.of("de", "en")), null);
        WebSockets ws = new WebSockets(new TenantConfig.Ws(10, 5, 16384, 20, 60), List.of("https://a.example"), texts);
        return new ModuleContext("demo", null, new Ports(), null, new ModuleRoutes(), jobs,
                new Events(jobs, null, List.of("demo")), ws, texts, new Settings(null), null, null, null, storage);
    }

    @Test
    void contextWithoutStorageFails() {
        ModuleException e = assertThrows(ModuleException.class, () -> ctx(null).storage());
        assertTrue(e.getMessage().contains("kein storage in tenant.json"), e.getMessage());
    }

    @Test
    void contextReturnsItsStorage() {
        Storage s = new LocalDiskStorage(Path.of("target/storage-test/slug"), "demo");
        assertSame(s, ctx(s).storage());
    }
}
