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
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Datenbank-Ports: Grants nur für deklarierte Objekte, Sicherheitsprüfung der Provider-Objekte. */
class DbPortsTest extends PostgresTest {

    private static final String FN = "prov.count_items(integer)";
    private static final String VIEW = "prov.items_v";

    private static final String GOOD_SQL = """
            -- provider port
            CREATE TABLE prov.items (id int);
            CREATE FUNCTION prov.count_items(integer) RETURNS bigint LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$ SELECT count(*) FROM prov.items WHERE id > $1 $$;
            REVOKE EXECUTE ON FUNCTION prov.count_items(integer) FROM PUBLIC;
            CREATE VIEW prov.items_v WITH (security_barrier) AS SELECT id FROM prov.items;
            """;

    private record Mod(String name, Set<String> requires, Set<String> uses, Set<String> dbPorts, Set<String> dbUses)
            implements Module {
        @Override
        public void start(ModuleContext ctx) {
        }
    }

    private static Mod provider(Set<String> ports) {
        return new Mod("prov", Set.of(), Set.of(), ports, Set.of());
    }

    private static Mod consumer(Set<String> dbUses) {
        return new Mod("cons", Set.of("prov"), Set.of(), Set.of(), dbUses);
    }

    @BeforeEach
    void freshDb() throws SQLException {
        resetDb();
    }

    private static void write(Path dir, String module, int version, String sql) throws Exception {
        Path file = dir.resolve("db/%s/%03d.sql".formatted(module, version));
        Files.createDirectories(file.getParent());
        Files.writeString(file, sql);
    }

    private static void migrate(Path dir, Module... modules) throws Exception {
        try (URLClassLoader loader = new URLClassLoader(new URL[]{dir.toUri().toURL()}, Migrator.class.getClassLoader())) {
            Migrator.runModules(PG.getJdbcUrl(), secrets(), List.of(modules), loader);
        }
    }

    private static void writeDefault(Path dir) throws Exception {
        write(dir, "prov", 1, GOOD_SQL);
        write(dir, "cons", 1, "-- leer\nCREATE TABLE t (id int);\n");
    }

    private static void callFunction() throws SQLException {
        try (Connection c = module("cons"); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT prov.count_items(0)")) {
            assertTrue(rs.next());
            assertEquals(0L, rs.getLong(1));
        }
    }

    private static void selectView() throws SQLException {
        try (Connection c = module("cons"); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT id FROM prov.items_v")) {
            assertEquals(1, rs.getMetaData().getColumnCount());
        }
    }

    private static void assertDenied(SQLException e) {
        assertEquals("42501", e.getSQLState(), e.getMessage());
    }

    private static void assertMessage(ModuleException e, String... parts) {
        for (String part : parts) {
            assertTrue(e.getMessage().contains(part), "Message enthält nicht '" + part + "': " + e.getMessage());
        }
    }

    // 1
    @Test
    void userWithoutDeclarationHasNoAccess(@TempDir Path dir) throws Exception {
        writeDefault(dir);
        migrate(dir, provider(Set.of(FN, VIEW)), consumer(Set.of()));

        assertDenied(assertThrows(SQLException.class, DbPortsTest::callFunction));
        assertDenied(assertThrows(SQLException.class, DbPortsTest::selectView));
    }

    // 2
    @Test
    void userWithDeclarationHasAccessToFunctionAndView(@TempDir Path dir) throws Exception {
        writeDefault(dir);
        migrate(dir, provider(Set.of(FN, VIEW)), consumer(Set.of(FN, VIEW)));

        assertDoesNotThrow(DbPortsTest::callFunction);
        assertDoesNotThrow(DbPortsTest::selectView);
    }

    @Test
    void declarationOfOnlyOneObjectGrantsOnlyThatOne(@TempDir Path dir) throws Exception {
        writeDefault(dir);
        migrate(dir, provider(Set.of(FN, VIEW)), consumer(Set.of(FN)));

        assertDoesNotThrow(DbPortsTest::callFunction);
        assertDenied(assertThrows(SQLException.class, DbPortsTest::selectView));
    }

    // 3
    @Test
    void withdrawnDeclarationRemovesAccessOnNextRun(@TempDir Path dir) throws Exception {
        writeDefault(dir);
        migrate(dir, provider(Set.of(FN, VIEW)), consumer(Set.of(FN, VIEW)));
        assertDoesNotThrow(DbPortsTest::callFunction);
        assertDoesNotThrow(DbPortsTest::selectView);

        migrate(dir, provider(Set.of(FN, VIEW)), consumer(Set.of(VIEW)));
        assertDenied(assertThrows(SQLException.class, DbPortsTest::callFunction));
        assertDoesNotThrow(DbPortsTest::selectView);

        migrate(dir, provider(Set.of(FN, VIEW)), consumer(Set.of()));
        assertDenied(assertThrows(SQLException.class, DbPortsTest::callFunction));
        assertDenied(assertThrows(SQLException.class, DbPortsTest::selectView));
    }

    @Test
    void secondRunKeepsAccess(@TempDir Path dir) throws Exception {
        writeDefault(dir);
        migrate(dir, provider(Set.of(FN, VIEW)), consumer(Set.of(FN, VIEW)));
        migrate(dir, provider(Set.of(FN, VIEW)), consumer(Set.of(FN, VIEW)));

        assertDoesNotThrow(DbPortsTest::callFunction);
        assertDoesNotThrow(DbPortsTest::selectView);
    }

    // 4
    @Test
    void entryNotExportedByProviderFails(@TempDir Path dir) throws Exception {
        writeDefault(dir);

        ModuleException e = assertThrows(ModuleException.class,
                () -> migrate(dir, provider(Set.of(VIEW)), consumer(Set.of(FN))));
        assertMessage(e, "cons", FN);
    }

    @Test
    void schemaOfModuleOutsideRequiresAndUsesFails(@TempDir Path dir) throws Exception {
        writeDefault(dir);
        write(dir, "stranger", 1, "-- x\nCREATE TABLE t (id int);\n");
        Mod stranger = new Mod("stranger", Set.of(), Set.of(), Set.of("stranger.thing"), Set.of());
        Mod cons = new Mod("cons", Set.of("prov"), Set.of(), Set.of(), Set.of("stranger.thing"));

        ModuleException e = assertThrows(ModuleException.class,
                () -> migrate(dir, provider(Set.of(FN)), stranger, cons));
        assertMessage(e, "cons", "stranger.thing");
    }

    @Test
    void nonExistingObjectFails(@TempDir Path dir) throws Exception {
        writeDefault(dir);
        String missing = "prov.gone(integer)";

        ModuleException e = assertThrows(ModuleException.class,
                () -> migrate(dir, provider(Set.of(FN, missing)), consumer(Set.of(missing))));
        assertMessage(e, missing);
    }

    @Test
    void inactiveUsesModuleIsSkippedSilently(@TempDir Path dir) throws Exception {
        write(dir, "cons", 1, "-- leer\nCREATE TABLE t (id int);\n");
        Mod cons = new Mod("cons", Set.of(), Set.of("prov"), Set.of(), Set.of(FN, VIEW));

        assertDoesNotThrow(() -> migrate(dir, cons));
    }

    @Test
    void activeUsesModuleIsGranted(@TempDir Path dir) throws Exception {
        writeDefault(dir);
        Mod cons = new Mod("cons", Set.of(), Set.of("prov"), Set.of(), Set.of(FN));

        migrate(dir, provider(Set.of(FN)), cons);

        assertDoesNotThrow(DbPortsTest::callFunction);
    }

    // 5
    @Test
    void portFunctionWithoutSearchPathFails(@TempDir Path dir) throws Exception {
        write(dir, "prov", 1, """
                -- ohne search_path
                CREATE TABLE prov.items (id int);
                CREATE FUNCTION prov.count_items(integer) RETURNS bigint LANGUAGE sql SECURITY DEFINER AS $$ SELECT count(*) FROM prov.items WHERE id > $1 $$;
                REVOKE EXECUTE ON FUNCTION prov.count_items(integer) FROM PUBLIC;
                """);

        ModuleException e = assertThrows(ModuleException.class, () -> migrate(dir, provider(Set.of(FN))));
        assertMessage(e, "prov", FN);
    }

    @Test
    void portFunctionWithoutSecurityDefinerFails(@TempDir Path dir) throws Exception {
        write(dir, "prov", 1, """
                -- ohne security definer
                CREATE TABLE prov.items (id int);
                CREATE FUNCTION prov.count_items(integer) RETURNS bigint LANGUAGE sql SET search_path = pg_catalog, pg_temp AS $$ SELECT count(*) FROM prov.items WHERE id > $1 $$;
                REVOKE EXECUTE ON FUNCTION prov.count_items(integer) FROM PUBLIC;
                """);

        ModuleException e = assertThrows(ModuleException.class, () -> migrate(dir, provider(Set.of(FN))));
        assertMessage(e, "prov", FN);
    }

    @Test
    void portFunctionWithPublicExecuteFails(@TempDir Path dir) throws Exception {
        write(dir, "prov", 1, """
                -- ohne revoke
                CREATE TABLE prov.items (id int);
                CREATE FUNCTION prov.count_items(integer) RETURNS bigint LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$ SELECT count(*) FROM prov.items WHERE id > $1 $$;
                """);

        ModuleException e = assertThrows(ModuleException.class, () -> migrate(dir, provider(Set.of(FN))));
        assertMessage(e, "prov", FN);
    }

    @Test
    void portViewWithoutSecurityBarrierFails(@TempDir Path dir) throws Exception {
        write(dir, "prov", 1, """
                -- view ohne barrier
                CREATE TABLE prov.items (id int);
                CREATE VIEW prov.items_v AS SELECT id FROM prov.items;
                """);

        ModuleException e = assertThrows(ModuleException.class, () -> migrate(dir, provider(Set.of(VIEW))));
        assertMessage(e, "prov", VIEW);
    }

    // 6
    @Test
    void extSchemaOffersEarthdistanceToModuleRoles(@TempDir Path dir) throws Exception {
        write(dir, "cons", 1, "-- leer\nCREATE TABLE t (id int);\n");
        migrate(dir, new Mod("cons", Set.of(), Set.of(), Set.of(), Set.of()));

        try (Connection c = module("cons"); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT ext.ll_to_earth(48.2, 16.37) IS NOT NULL")) {
                assertTrue(rs.next());
                assertTrue(rs.getBoolean(1));
            }
            try (ResultSet rs = s.executeQuery(
                    "SELECT ext.earth_distance(ext.ll_to_earth(48.2, 16.37), ext.ll_to_earth(47.07, 15.44))")) {
                assertTrue(rs.next());
                double meters = rs.getDouble(1);
                // Wien–Graz, Großkreis ≈ 144 km
                assertTrue(meters > 140_000 && meters < 148_000, "Distanz in m: " + meters);
            }
        }
    }

    // 7
    @Test
    void invalidDbPortsFormatFails(@TempDir Path dir) throws Exception {
        writeDefault(dir);
        for (String bad : List.of(
                "prov.count_items(integer);drop",
                "prov.count_items(integer); DROP TABLE prov.items",
                "prov.Count_Items(integer)",
                "prov.count_items(INTEGER)",
                "prov.count_items (integer)",
                "prov.count_items(integer",
                "prov.\"count_items\"(integer)",
                "prov.count_items(integer) ",
                "")) {
            ModuleException e = assertThrows(ModuleException.class,
                    () -> migrate(dir, provider(Set.of(bad))), "Eintrag: '" + bad + "'");
            assertMessage(e, "prov");
        }
    }

    @Test
    void dbPortsEntryOfForeignSchemaFails(@TempDir Path dir) throws Exception {
        writeDefault(dir);
        String foreign = "cons.count_items(integer)";

        ModuleException e = assertThrows(ModuleException.class, () -> migrate(dir, provider(Set.of(foreign))));
        assertMessage(e, "prov", foreign);
    }

    @Test
    void invalidDbUsesFormatFails(@TempDir Path dir) throws Exception {
        writeDefault(dir);
        for (String bad : List.of(
                "prov.count_items(integer);drop",
                "prov.Count_Items(integer)",
                "prov.count_items (integer)",
                "prov.count_items(integer",
                "count_items(integer)",
                "prov.count_items(integer)--")) {
            ModuleException e = assertThrows(ModuleException.class,
                    () -> migrate(dir, provider(Set.of(FN)), consumer(Set.of(bad))), "Eintrag: '" + bad + "'");
            assertMessage(e, "cons");
        }
    }
}
