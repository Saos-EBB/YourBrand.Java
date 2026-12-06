package yb.mod.media;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.ports.devseed.SeedMedia;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Der Seed-Port von media: nur im Mandanten dev angeboten, sonst derselbe Weg wie ein Upload mit purpose=profile. */
class MediaSeedTest extends PostgresTest {

    static final class Probe implements Module {
        final AtomicReference<ModuleContext> ctx = new AtomicReference<>();

        @Override
        public String name() {
            return "probe";
        }

        @Override
        public void start(ModuleContext c) {
            ctx.set(c);
        }
    }

    @TempDir
    Path storageDir;

    Kernel kernel;
    Probe probe;

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
    }

    private void start(String slug) throws Exception {
        resetDb();
        TenantConfig base = tenant(slug, List.of("auth", "security", "media", "probe"));
        TenantConfig t = new TenantConfig(base.slug(), base.name(), base.http(), base.db(), base.jobs(), base.ws(),
                base.texts(), base.modules(), Map.of(), null, new TenantConfig.Storage("local", storageDir.toString()));
        probe = new Probe();
        kernel = TestKernel.start(t, secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), new StubSecurity(), new MediaModule(Transcoder.NOOP), probe));
    }

    private static String one(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static byte[] png() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }

    @Test
    void notOfferedOutsideDev() throws Exception {
        start("acme");
        assertTrue(probe.ctx.get().optionalPort(SeedMedia.class).isEmpty());
    }

    @Test
    void importsAPhotoLikeAProfileUpload() throws Exception {
        start("dev");
        SeedMedia seed = probe.ctx.get().optionalPort(SeedMedia.class).orElseThrow();
        UUID owner = UUID.fromString(one("INSERT INTO auth.users (handle, role) VALUES ('seed_01', 'user') RETURNING id"));

        UUID id = seed.importPhoto(owner, png());
        assertEquals("pending", one("SELECT status FROM media.files WHERE id = '" + id + "'"));
        assertEquals("profile", one("SELECT purpose FROM media.files WHERE id = '" + id + "'"));
        assertEquals("photo", one("SELECT kind FROM media.files WHERE id = '" + id + "'"));
        assertEquals("1", one("SELECT count(*) FROM kernel.scheduled_tasks WHERE task_name = 'media.transcode'"));
        assertFalse(seed.isApproved(id));
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("UPDATE media.files SET status = 'approved' WHERE id = '" + id + "'");
        }
        assertTrue(seed.isApproved(id));
        assertFalse(seed.isApproved(UUID.randomUUID()));
    }

    @Test
    void rejectsWrongContentLikeAnUpload() throws Exception {
        start("dev");
        SeedMedia seed = probe.ctx.get().optionalPort(SeedMedia.class).orElseThrow();
        UUID owner = UUID.fromString(one("INSERT INTO auth.users (handle, role) VALUES ('seed_01', 'user') RETURNING id"));
        assertThrows(yb.kernel.http.ApiError.class, () -> seed.importPhoto(owner, "kein Bild, nur Text".getBytes()));
        assertThrows(IllegalArgumentException.class, () -> seed.importPhoto(owner, new byte[0]));
        assertEquals("0", one("SELECT count(*) FROM media.files"));
    }
}
