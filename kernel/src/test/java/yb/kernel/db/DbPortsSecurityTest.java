package yb.kernel.db;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yb.kernel.PostgresTest;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;
import yb.kernel.module.ModuleLoader;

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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Härtung der DB-Ports: Owner, Sprache, search_path, ungeschützte Funktionen, Abgleich, Normalisierung. */
class DbPortsSecurityTest extends PostgresTest {

    private static final String FN = "prov.f(integer)";

    private record Mod(String name, Set<String> requires, Set<String> dbPorts, Set<String> dbUses) implements Module {
        @Override
        public void start(ModuleContext ctx) {
        }
    }

    private Path dir;

    @BeforeEach
    void fresh() throws Exception {
        resetDb();
        dir = Files.createTempDirectory("ports");
    }

    private static Mod prov(String... ports) {
        return new Mod("prov", Set.of(), Set.of(ports), Set.of());
    }

    private static Mod cons(String... uses) {
        return new Mod("cons", Set.of("prov"), Set.of(), Set.of(uses));
    }

    private static String fn(String lang, String path, String body) {
        return "CREATE FUNCTION prov.f(integer) RETURNS integer LANGUAGE " + lang + " SECURITY DEFINER"
                + (path == null ? "" : " SET search_path = " + path) + " AS $$ " + body + " $$;\n"
                + "REVOKE EXECUTE ON FUNCTION prov.f(integer) FROM PUBLIC;\n";
    }

    private void sql(String... migrations) throws Exception {
        for (int i = 0; i < migrations.length; i++) {
            Path file = dir.resolve("db/prov/%03d.sql".formatted(i + 1));
            Files.createDirectories(file.getParent());
            Files.writeString(file, "-- m" + (i + 1) + "\n" + migrations[i]);
        }
    }

    private void run(Module... modules) throws Exception {
        try (URLClassLoader loader = new URLClassLoader(new URL[]{dir.toUri().toURL()}, Migrator.class.getClassLoader())) {
            Migrator.runModules(PG.getJdbcUrl(), secrets(), List.of(modules), loader);
        }
    }

    private void rejects(String what, Module... modules) {
        ModuleException e = assertThrows(ModuleException.class, () -> run(modules));
        assertTrue(e.getMessage().contains(what), e.getMessage());
    }

    private static void superSql(String sql) throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String one(String sql) throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    @Test
    void functionOwnedBySuperuserIsRejected() throws Exception {
        sql("SELECT 1;");
        run(prov());
        superSql("CREATE FUNCTION prov.f(integer) RETURNS integer LANGUAGE sql SECURITY DEFINER "
                + "SET search_path = pg_catalog, pg_temp AS 'SELECT 1'; REVOKE EXECUTE ON FUNCTION prov.f(integer) FROM PUBLIC");
        rejects(FN, prov(FN));
    }

    @Test
    void viewOwnedBySuperuserIsRejected() throws Exception {
        sql("SELECT 1;");
        run(prov());
        superSql("CREATE VIEW prov.v WITH (security_barrier) AS SELECT 1 AS x");
        rejects("prov.v", prov("prov.v"));
    }

    @Test
    void plpgsqlWithExecuteIsRejectedWithoutAccepted() throws Exception {
        sql(fn("plpgsql", "pg_catalog, pg_temp", "BEGIN EXECUTE 'select 1'; RETURN 1; END"));
        rejects(FN, prov(FN));

        resetDb();
        sql(fn("plpgsql", "pg_catalog, pg_temp", "BEGIN RETURN 1; END"));
        assertDoesNotThrow(() -> run(prov(FN)));
    }

    @Test
    void searchPathVariants() throws Exception {
        for (String bad : List.of("public", "pg_temp, pg_catalog", "pg_catalog, other", "pg_catalog", "pg_catalog, public, pg_temp", "''")) {
            resetDb();
            dir = Files.createTempDirectory("ports");
            sql(fn("sql", bad, "SELECT 1"));
            rejects(FN, prov(FN));
        }
        for (String good : List.of("pg_catalog, prov, pg_temp", "pg_catalog, prov, ext, pg_temp")) {
            resetDb();
            dir = Files.createTempDirectory("ports");
            sql(fn("sql", good, "SELECT 1"));
            assertDoesNotThrow(() -> run(prov(FN)), good);
        }
    }

    @Test
    void undeclaredPublicDefinerFunctionInGrantedSchemaIsRejected() throws Exception {
        sql(fn("sql", "pg_catalog, pg_temp", "SELECT 1"),
                "CREATE FUNCTION prov.leak() RETURNS integer LANGUAGE sql SECURITY DEFINER "
                        + "SET search_path = pg_catalog, pg_temp AS 'SELECT 1';");
        // Ohne Nutzer ist das Schema nicht freigegeben.
        assertDoesNotThrow(() -> run(prov(FN), new Mod("cons", Set.of("prov"), Set.of(), Set.of())));
        rejects("prov.leak()", prov(FN), cons(FN));
    }

    @Test
    void deactivatedConsumerLosesGrantsAndRows() throws Exception {
        sql(fn("sql", "pg_catalog, pg_temp", "SELECT 1"));
        run(prov(FN), cons(FN));
        assertEquals("t", one("SELECT has_function_privilege('cons', 'prov.f(integer)', 'EXECUTE')"));

        run(prov(FN));

        assertEquals("f", one("SELECT has_function_privilege('cons', 'prov.f(integer)', 'EXECUTE')"));
        assertEquals("f", one("SELECT has_schema_privilege('cons', 'prov', 'USAGE')"));
        assertEquals("0", one("SELECT count(*) FROM kernel.port_grants"));
        assertEquals("t", one("SELECT has_schema_privilege('prov', 'prov', 'USAGE')"));
    }

    @Test
    void schemaUsageStaysWhileAnotherEntryRemains() throws Exception {
        sql(fn("sql", "pg_catalog, pg_temp", "SELECT 1") + "CREATE VIEW prov.v WITH (security_barrier) AS SELECT 1 AS x;");
        run(prov(FN, "prov.v"), cons(FN, "prov.v"));
        run(prov(FN, "prov.v"), cons("prov.v"));

        assertEquals("t", one("SELECT has_schema_privilege('cons', 'prov', 'USAGE')"));
        assertEquals("f", one("SELECT has_function_privilege('cons', 'prov.f(integer)', 'EXECUTE')"));
        assertEquals("t", one("SELECT has_table_privilege('cons', 'prov.v', 'SELECT')"));
    }

    @Test
    void overloadsAreGrantedIndividually() throws Exception {
        sql(fn("sql", "pg_catalog, pg_temp", "SELECT 1")
                + "CREATE FUNCTION prov.f(text) RETURNS integer LANGUAGE sql SECURITY DEFINER "
                + "SET search_path = pg_catalog, pg_temp AS 'SELECT 2'; REVOKE EXECUTE ON FUNCTION prov.f(text) FROM PUBLIC;");
        run(prov(FN, "prov.f(text)"), cons(FN));

        assertEquals("t", one("SELECT has_function_privilege('cons', 'prov.f(integer)', 'EXECUTE')"));
        assertEquals("f", one("SELECT has_function_privilege('cons', 'prov.f(text)', 'EXECUTE')"));
    }

    @Test
    void typeAliasesMatchAcrossStarts() throws Exception {
        sql(fn("sql", "pg_catalog, pg_temp", "SELECT 1"));
        run(prov(FN), cons(FN));
        assertDoesNotThrow(() -> run(prov("prov.f(int4)"), cons(FN)));
        assertDoesNotThrow(() -> run(prov(FN), cons("prov.f(int4)")));

        assertEquals("t", one("SELECT has_function_privilege('cons', 'prov.f(integer)', 'EXECUTE')"));
        assertEquals("2", one("SELECT count(*) FROM kernel.port_grants"));
    }

    @Test
    void droppedObjectStillDeclaredIsRejected() throws Exception {
        sql(fn("sql", "pg_catalog, pg_temp", "SELECT 1"), "DROP FUNCTION prov.f(integer);");
        rejects(FN, prov(FN));
    }

    @Test
    void unresolvableTypeIsModuleException() throws Exception {
        sql("SELECT 1;");
        rejects("prov.f(nosuchtype)", prov("prov.f(nosuchtype)"));
    }

    @Test
    void reservedModuleNames() {
        for (String name : List.of("ext", "public", "information_schema", "pg_x", "yb_kernel", "yb_migrator", "postgres")) {
            Module m = new Mod(name, Set.of(), Set.of(), Set.of());
            assertThrows(ModuleException.class, () -> ModuleLoader.resolve(List.of(name), List.of(m)), name);
        }
        assertFalse(ModuleLoader.NAME.matcher("Ext").matches());
    }

    @Test
    void sqlRunningBuiltinIsRejected() throws Exception {
        sql("CREATE FUNCTION prov.f(integer) RETURNS text LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp "
                + "AS $$ SELECT QUERY_TO_XML('select 1', true, false, '')::text $$;\n"
                + "REVOKE EXECUTE ON FUNCTION prov.f(integer) FROM PUBLIC;");
        rejects("QUERY_TO_XML", prov(FN));
    }

    @Test
    void undeclaredDefinerFunctionGrantedToConsumerIsRejected() throws Exception {
        sql(fn("sql", "pg_catalog, pg_temp", "SELECT 1"),
                "CREATE FUNCTION prov.leak() RETURNS integer LANGUAGE sql SECURITY DEFINER "
                        + "SET search_path = pg_catalog, pg_temp AS 'SELECT 1';\n"
                        + "REVOKE EXECUTE ON FUNCTION prov.leak() FROM PUBLIC;\n"
                        + "GRANT EXECUTE ON FUNCTION prov.leak() TO cons;");
        // Rolle cons muss vor der Migration von prov existieren
        rejects("prov.leak()", cons(FN), prov(FN));
    }

    private static final String INTERNAL = "CREATE FUNCTION prov.internal() RETURNS integer LANGUAGE sql SECURITY DEFINER "
            + "SET search_path = pg_catalog, pg_temp AS 'SELECT 1';\n"
            + "REVOKE EXECUTE ON FUNCTION prov.internal() FROM PUBLIC;\n";

    @Test
    void undeclaredDefinerFunctionGrantedOnlyToOwnRoleIsAccepted() throws Exception {
        sql(fn("sql", "pg_catalog, pg_temp", "SELECT 1"), INTERNAL + "GRANT EXECUTE ON FUNCTION prov.internal() TO prov;");
        assertDoesNotThrow(() -> run(prov(FN), cons(FN)));
    }

    @Test
    void undeclaredDefinerFunctionGrantedToThirdRoleIsRejected() throws Exception {
        sql(fn("sql", "pg_catalog, pg_temp", "SELECT 1"),
                INTERNAL + "GRANT EXECUTE ON FUNCTION prov.internal() TO prov;\n"
                        + "GRANT EXECUTE ON FUNCTION prov.internal() TO third;");
        Mod third = new Mod("third", Set.of(), Set.of(), Set.of());
        rejects("prov.internal()", third, prov(FN), cons(FN));
    }

    @Test
    void undeclaredDefinerFunctionGrantedToPublicIsRejectedEvenWithOwnGrant() throws Exception {
        sql(fn("sql", "pg_catalog, pg_temp", "SELECT 1"),
                "CREATE FUNCTION prov.internal() RETURNS integer LANGUAGE sql SECURITY DEFINER "
                        + "SET search_path = pg_catalog, pg_temp AS 'SELECT 1';\n"
                        + "GRANT EXECUTE ON FUNCTION prov.internal() TO prov;");
        rejects("prov.internal()", prov(FN), cons(FN));
    }

    @Test
    void privilegedExistingRoleIsRefused() throws Exception {
        sql("SELECT 1;");
        superSql("CREATE ROLE badmod LOGIN CREATEROLE");
        DbException e = assertThrows(DbException.class, () -> run(new Mod("badmod", Set.of(), Set.of(), Set.of())));
        assertTrue(e.getMessage().contains("badmod"), e.getMessage());
    }
}
