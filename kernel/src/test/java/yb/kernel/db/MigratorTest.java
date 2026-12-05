package yb.kernel.db;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yb.kernel.PostgresTest;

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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MigratorTest extends PostgresTest {

    private static final List<String> MODULES = List.of("testa", "testb");

    @BeforeEach
    void freshDb() throws SQLException {
        resetDb();
    }

    @Test
    void freshDbRecordsAllMigrations() throws SQLException {
        migrate(MODULES);

        assertEquals(List.of("kernel/1", "kernel/2", "kernel/3", "kernel/4", "kernel/5", "testa/1", "testa/2", "testb/1"), applied());
    }

    @Test
    void secondRunAddsNothing() throws SQLException {
        migrate(MODULES);
        String before = query("SELECT string_agg(module || version || applied_at, ',' ORDER BY module, version) FROM kernel.migrations");

        migrate(MODULES);

        assertEquals(before, query("SELECT string_agg(module || version || applied_at, ',' ORDER BY module, version) FROM kernel.migrations"));
    }

    @Test
    void changedFileAborts(@TempDir Path dir) throws Exception {
        write(dir, 1, "-- eins\nCREATE TABLE x (id int);\n");
        migrate(dir);
        write(dir, 1, "-- eins\nCREATE TABLE x (id bigint);\n");

        DbException e = assertThrows(DbException.class, () -> migrate(dir));
        assertEquals("Migration mtest/1 wurde nach dem Anwenden geändert (Checksumme weicht ab)", e.getMessage());
    }

    @Test
    void appliedVersionWithoutFileAborts(@TempDir Path dir) throws Exception {
        write(dir, 1, "-- eins\nCREATE TABLE x (id int);\n");
        write(dir, 2, "-- zwei\nCREATE TABLE y (id int);\n");
        migrate(dir);
        Files.delete(dir.resolve("db/mtest/002.sql"));

        DbException e = assertThrows(DbException.class, () -> migrate(dir));
        assertEquals("Migration mtest/2 ist in der DB eingetragen, aber db/mtest/002.sql fehlt", e.getMessage());
    }

    @Test
    void failingMigrationAbortsAndRecordsNothing(@TempDir Path dir) throws Exception {
        write(dir, 1, "-- kaputt\nCREATE TABLE x (id int);\nSELECT * FROM gibts_nicht;\n");

        DbException e = assertThrows(DbException.class, () -> migrate(dir));
        assertTrue(e.getMessage().startsWith("Migration mtest/1 fehlgeschlagen: "), e.getMessage());
        assertTrue(e.getMessage().contains("gibts_nicht"), e.getMessage());
        assertEquals("0", query("SELECT count(*) FROM kernel.migrations WHERE module = 'mtest'"));
        assertEquals("0", query("SELECT count(*) FROM pg_tables WHERE schemaname = 'mtest'"));
    }

    @Test
    void parallelMigratorsApplyEachMigrationOnce() throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<CompletableFuture<Void>> runs = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            runs.add(CompletableFuture.runAsync(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                migrate(MODULES);
            }));
        }
        go.countDown();
        CompletableFuture.allOf(runs.toArray(CompletableFuture[]::new)).join();

        assertEquals(List.of("kernel/1", "kernel/2", "kernel/3", "kernel/4", "kernel/5", "testa/1", "testa/2", "testb/1"), applied());
    }

    private static void migrate(List<String> modules) {
        Migrator.run(PG.getJdbcUrl(), secrets(), modules);
    }

    /** Migriert das Modul mtest aus einem eigenen Ordner, damit der Test Dateien ändern kann. */
    private static void migrate(Path dir) throws Exception {
        try (URLClassLoader loader = new URLClassLoader(new URL[]{dir.toUri().toURL()}, Migrator.class.getClassLoader())) {
            Migrator.run(PG.getJdbcUrl(), secrets(), List.of("mtest"), loader);
        }
    }

    private static void write(Path dir, int version, String sql) throws Exception {
        Path file = dir.resolve("db/mtest/%03d.sql".formatted(version));
        Files.createDirectories(file.getParent());
        Files.writeString(file, sql);
    }

    private static List<String> applied() throws SQLException {
        List<String> result = new ArrayList<>();
        try (Connection c = superuser(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT module, version FROM kernel.migrations ORDER BY module, version")) {
            while (rs.next()) {
                result.add(rs.getString(1) + "/" + rs.getInt(2));
            }
        }
        return result;
    }

    private static String query(String sql) throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
