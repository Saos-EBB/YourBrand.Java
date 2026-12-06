package yb.mod.profile;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.http.ApiError;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.ports.devseed.SeedProfiles;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Der Seed-Port von profile: nur im Mandanten dev angeboten, sonst geht er über die normale Schreib-API. */
class ProfileSeedTest extends PostgresTest {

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

    Kernel kernel;
    Probe probe;

    @AfterEach
    void tearDown() {
        if (kernel != null) {
            kernel.stop();
        }
    }

    private void start(String slug) throws Exception {
        resetDb();
        probe = new Probe();
        kernel = TestKernel.start(tenant(slug, List.of("auth", "media", "legal", "profile", "probe")), secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), new StubMedia(), new StubLegal(), new StubSecurity(), new ProfileModule(), probe));
    }

    private static String one(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    @Test
    void notOfferedOutsideDev() throws Exception {
        start("acme");
        assertTrue(probe.ctx.get().optionalPort(SeedProfiles.class).isEmpty());
    }

    @Test
    void publishesProfileThroughTheWriteApiAndSetsThePhotoLater() throws Exception {
        start("dev");
        SeedProfiles seed = probe.ctx.get().optionalPort(SeedProfiles.class).orElseThrow();
        UUID user = UUID.randomUUID();
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO auth.users (id, handle) VALUES ('" + user + "', 'seed_01')");
        }
        LocalDate birth = LocalDate.now().minusYears(30);
        seed.publish(user, "Anna", birth, 48.2, 16.37, List.of("music", "hiking", "yoga"), null);

        assertEquals("true", one("SELECT is_published::text FROM profile.profiles WHERE user_id = '" + user + "'"));
        assertEquals("Anna", one("SELECT display_name FROM profile.profiles WHERE user_id = '" + user + "'"));
        assertEquals(birth.toString(), one("SELECT birth_date::text FROM profile.sensitive WHERE user_id = '" + user + "'"));
        assertEquals("3", one("SELECT count(*) FROM profile.user_interests WHERE user_id = '" + user + "'"));
        assertEquals("1", one("SELECT count(*) FROM profile.card WHERE user_id = '" + user + "'"));

        // Das Foto kommt später: eine fremde oder unbekannte Datei lehnt die normale Prüfung ab.
        assertThrows(ApiError.class, () -> seed.setPhoto(user, UUID.randomUUID()));
        UUID file = UUID.randomUUID();
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO media.files (id, owner_id, purpose, status) VALUES ('" + file + "', '" + user + "', 'profile', 'approved')");
        }
        seed.setPhoto(user, file);
        assertEquals(file.toString(), one("SELECT main_photo_id::text FROM profile.profiles WHERE user_id = '" + user + "'"));
    }
}
