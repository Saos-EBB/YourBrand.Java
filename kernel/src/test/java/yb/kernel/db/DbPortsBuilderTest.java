package yb.kernel.db;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yb.kernel.PostgresTest;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Minimaler Happy-Path für die DB-Ports: vergeben, widerrufen, ext-Schema, Sicherheitsprüfung. */
class DbPortsBuilderTest extends PostgresTest {

    private static final String FN = "prov.nearby(uuid, integer)";

    private record Mod(String name, Set<String> requires, Set<String> dbPorts, Set<String> dbUses) implements Module {
        @Override
        public void start(ModuleContext ctx) {
        }
    }

    @BeforeEach
    void freshDb() throws SQLException {
        resetDb();
    }

    @Test
    void grantsAndRevokesAndExtWorks(@TempDir Path dir) throws Exception {
        write(dir, "prov", """
                -- Funktion und View
                CREATE FUNCTION nearby(u uuid, km integer) RETURNS double precision
                    LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
                AS $$ SELECT ext.earth_distance(ext.ll_to_earth(48.2, 16.37), ext.ll_to_earth(48.3, 16.4)) $$;
                REVOKE EXECUTE ON FUNCTION nearby(uuid, integer) FROM PUBLIC;
                CREATE VIEW pub WITH (security_barrier) AS SELECT 1 AS x;
                """);
        Module prov = new Mod("prov", Set.of(), Set.of(FN, "prov.pub"), Set.of());
        Module cons = new Mod("cons", Set.of("prov"), Set.of(), Set.of(FN, "prov.pub"));
        run(dir, List.of(prov, cons));

        try (Connection c = module("cons"); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT prov.nearby(gen_random_uuid(), 1) > 0, (SELECT count(*) FROM prov.pub) = 1")) {
            rs.next();
            assertTrue(rs.getBoolean(1));
            assertTrue(rs.getBoolean(2));
        }

        run(dir, List.of(prov, new Mod("cons", Set.of("prov"), Set.of(), Set.of())));
        try (Connection c = module("cons"); Statement s = c.createStatement()) {
            assertThrows(SQLException.class, () -> s.executeQuery("SELECT prov.nearby(gen_random_uuid(), 1)"));
        }
        assertEquals("0", count("SELECT count(*) FROM kernel.port_grants"));
    }

    @Test
    void functionOpenToPublicIsRejected(@TempDir Path dir) throws Exception {
        write(dir, "prov", """
                -- offene Funktion
                CREATE FUNCTION nearby(u uuid, km integer) RETURNS integer
                    LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$ SELECT 1 $$;
                """);
        ModuleException e = assertThrows(ModuleException.class,
                () -> run(dir, List.of(new Mod("prov", Set.of(), Set.of(FN), Set.of()))));
        assertTrue(e.getMessage().contains("prov") && e.getMessage().contains(FN), e.getMessage());
    }

    private static void run(Path dir, List<Module> modules) throws Exception {
        try (URLClassLoader loader = new URLClassLoader(new URL[]{dir.toUri().toURL()}, Migrator.class.getClassLoader())) {
            Migrator.runModules(PG.getJdbcUrl(), secrets(), modules, loader);
        }
    }

    private static void write(Path dir, String module, String sql) throws Exception {
        Path file = dir.resolve("db/" + module + "/001.sql");
        Files.createDirectories(file.getParent());
        Files.writeString(file, sql);
    }

    private static String count(String sql) throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
