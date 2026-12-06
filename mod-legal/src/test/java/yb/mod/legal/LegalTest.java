package yb.mod.legal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yb.kernel.Kernel;
import yb.kernel.TestKernel;
import yb.kernel.PostgresTest;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegalTest extends PostgresTest {

    @TempDir
    Path dir;
    Kernel kernel;

    @BeforeEach
    void reset() throws Exception {
        resetDb();
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
        }
    }

    /** Mit Nutzer-Modul, das die beiden Ports deklariert. */
    record User(String name, Set<String> dbUses) implements Module {
        @Override
        public Set<String> requires() {
            return Set.of("legal");
        }

        @Override
        public void start(ModuleContext ctx) {
        }
    }

    private void doc(String name, String text) throws Exception {
        Files.createDirectories(dir.resolve("legal"));
        Files.writeString(dir.resolve("legal").resolve(name), text);
    }

    private void allDocs(String suffix) throws Exception {
        for (String lang : List.of("de", "en")) {
            doc("terms." + lang + ".md", "Terms " + lang + suffix);
            doc("privacy." + lang + ".md", "Privacy " + lang + suffix);
        }
    }

    private void start(String slug, Module... extra) {
        List<Module> mods = new ArrayList<>(List.of(new LegalModule()));
        List<String> names = new ArrayList<>(List.of("legal"));
        for (Module m : extra) {
            mods.add(m);
            names.add(m.name());
        }
        kernel = TestKernel.start(tenant(slug, names), secrets(), crypto(), dir, mods);
    }

    private List<String> query(String sql) throws SQLException {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        }
    }

    private String get(String path) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + kernel.port() + path)).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
        }
    }

    private int status(String path) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + kernel.port() + path)).build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode();
        }
    }

    /** Modul, das nur record_own_consent nennt (wie profile) und seinen Kontext herausgibt. */
    record OwnUser(java.util.concurrent.atomic.AtomicReference<ModuleContext> ctx) implements Module {
        @Override
        public String name() {
            return "legalown";
        }

        @Override
        public Set<String> requires() {
            return Set.of("legal");
        }

        @Override
        public Set<String> dbUses() {
            return Set.of("legal.record_own_consent(text[])");
        }

        @Override
        public void start(ModuleContext c) {
            ctx.set(c);
        }
    }

    private void own(ModuleContext c, UUID user, String... kinds) {
        c.db().tx(user, con -> {
            try (PreparedStatement p = con.prepareStatement("SELECT legal.record_own_consent(?)")) {
                p.setArray(1, con.createArrayOf("text", kinds));
                p.execute();
            }
            return null;
        });
    }

    @Test
    void recordOwnConsentTakesUserFromTxAndOnlyArt9Kinds() throws Exception {
        allDocs(" v1");
        doc("art9_health.de.md", "Einwilligung Gesundheit");
        var ctx = new java.util.concurrent.atomic.AtomicReference<ModuleContext>();
        start("legaltest", new OwnUser(ctx));
        UUID user = UUID.randomUUID();
        own(ctx.get(), user, "art9_health");
        assertEquals(List.of("art9_health:1"), query("SELECT kind || ':' || version FROM legal.consents WHERE user_id = '" + user + "'"));
        // Keine anderen Arten, auch nicht gemischt, nichts wird geschrieben.
        assertThrows(RuntimeException.class, () -> own(ctx.get(), user, "terms"));
        assertThrows(RuntimeException.class, () -> own(ctx.get(), user, "art9_health", "privacy"));
        // Ohne Dokument, ohne User in der tx, ohne Arten.
        assertThrows(RuntimeException.class, () -> own(ctx.get(), user, "art9_religion"));
        assertThrows(RuntimeException.class, () -> own(ctx.get(), null, "art9_health"));
        assertThrows(RuntimeException.class, () -> own(ctx.get(), user));
        assertEquals(List.of("1"), query("SELECT count(*) FROM legal.consents WHERE user_id = '" + user + "'"));
        // Nicht für PUBLIC ausführbar.
        assertEquals(List.of("f"), query("SELECT has_function_privilege('public', 'legal.record_own_consent(text[])', 'EXECUTE')"));
    }

    @Test
    void art9KindsAreOptionalDocumentsWithOwnPage() throws Exception {
        allDocs(" v1");
        start("legaltest");
        assertEquals(List.of(), query("SELECT kind FROM legal.documents WHERE kind LIKE 'art9\\_%'"));
        assertEquals(404, status("/legal/art9_health"));
        kernel.stop();
        doc("art9_health.de.md", "Einwilligung Gesundheit");
        doc("art9_religion.en.md", "Consent religion");
        start("legaltest");
        assertEquals(List.of("art9_health:de:1", "art9_religion:en:1"),
                query("SELECT kind || ':' || lang || ':' || version FROM legal.documents WHERE kind LIKE 'art9\\_%' ORDER BY 1"));
        assertEquals(200, status("/legal/art9_health"));
        assertEquals(404, status("/legal/art9_orientation"));
        // Die CHECK-Constraints lassen die neuen Arten für Einwilligungen zu, unbekannte weiterhin nicht.
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO legal.consents (user_id, document_id, kind, version) "
                    + "SELECT gen_random_uuid(), id, kind, version FROM legal.documents WHERE kind = 'art9_health'");
            assertThrows(SQLException.class, () -> s.execute("INSERT INTO legal.consents (user_id, document_id, kind, version) "
                    + "SELECT gen_random_uuid(), id, 'art9_other', version FROM legal.documents LIMIT 1"));
        }
    }

    @Test
    void newFileMakesNewVersionSameFileDoesNot() throws Exception {
        allDocs(" v1");
        start("legaltest");
        kernel.stop();
        start("legaltest");
        assertEquals(List.of("1"), query("SELECT version FROM legal.documents WHERE kind='terms' AND lang='de'"));
        kernel.stop();
        doc("terms.de.md", "Terms de v2");
        start("legaltest");
        assertEquals(List.of("1", "2"),
                query("SELECT version FROM legal.documents WHERE kind='terms' AND lang='de' ORDER BY version"));
        assertEquals(List.of("1"), query("SELECT version FROM legal.documents WHERE kind='terms' AND lang='en'"));
    }

    @Test
    void missingRequiredDocumentFailsStartOutsideDev() throws Exception {
        doc("terms.de.md", "x");
        ModuleException e = assertThrows(ModuleException.class, () -> start("legaltest"));
        assertTrue(e.getMessage().contains("privacy.de.md"), e.getMessage());
    }

    @Test
    void devCreatesPlaceholders() throws Exception {
        start("dev");
        assertTrue(Files.exists(dir.resolve("legal/terms.de.md")));
        assertTrue(Files.exists(dir.resolve("legal/privacy.de.md")));
        assertEquals(200, status("/legal/terms"));
        assertEquals(404, status("/legal/imprint"));
    }

    @Test
    void consentsAreAppendOnlyEvenForTheOwnerRole() throws Exception {
        allDocs("");
        start("legaltest");
        UUID user = UUID.randomUUID();
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO legal.consents (user_id, document_id, kind, version) "
                    + "SELECT '" + user + "', id, kind, version FROM legal.documents WHERE kind = 'terms' AND lang = 'de'");
        }
        try (Connection c = module("legal"); Statement s = c.createStatement()) {
            assertThrows(SQLException.class, () -> s.execute("UPDATE legal.consents SET version = 2"));
            assertThrows(SQLException.class, () -> s.execute("DELETE FROM legal.consents"));
            assertThrows(SQLException.class, () -> s.execute("TRUNCATE legal.consents"));
        }
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            assertThrows(SQLException.class, () -> s.execute("DELETE FROM legal.consents"));
            assertThrows(SQLException.class, () -> s.execute("TRUNCATE legal.consents"));
        }
        assertEquals(List.of("1"), query("SELECT count(*) FROM legal.consents"));
    }

    @Test
    void recordConsentWritesCurrentVersionsViaPort() throws Exception {
        allDocs(" v1");
        start("legaltest", new User("other", Set.of(LegalModule.CURRENT_VERSIONS, LegalModule.RECORD_CONSENT)));
        kernel.stop();
        doc("privacy.de.md", "Privacy de v2");
        start("legaltest", new User("other", Set.of(LegalModule.CURRENT_VERSIONS, LegalModule.RECORD_CONSENT)));
        UUID user = UUID.randomUUID();
        try (Connection c = module("other")) {
            try (PreparedStatement p = c.prepareStatement("SELECT * FROM legal.record_consent(?, ?)")) {
                p.setObject(1, user);
                p.setArray(2, c.createArrayOf("text", new String[] {"terms", "privacy"}));
                p.execute();
            }
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(
                    "SELECT kind || ':' || version FROM legal.current_versions() ORDER BY 1")) {
                List<String> v = new ArrayList<>();
                while (rs.next()) {
                    v.add(rs.getString(1));
                }
                assertEquals(List.of("privacy:2", "terms:1"), v);
            }
        }
        assertEquals(List.of("privacy:2", "terms:1"), query(
                "SELECT kind || ':' || version FROM legal.consents WHERE user_id = '" + user + "' ORDER BY 1"));
        try (Connection c = module("other")) {
            for (String[] bad : new String[][] {{"nope"}, {"imprint"}}) {
                try (PreparedStatement p = c.prepareStatement("SELECT legal.record_consent(?, ?)")) {
                    p.setObject(1, UUID.randomUUID());
                    p.setArray(2, c.createArrayOf("text", bad));
                    assertThrows(SQLException.class, p::execute);
                }
            }
            try (PreparedStatement p = c.prepareStatement("SELECT legal.record_consent(?, ?)")) {
                p.setObject(1, null);
                p.setArray(2, c.createArrayOf("text", new String[] {"terms"}));
                assertThrows(SQLException.class, p::execute);
            }
        }
    }

    @Test
    void portGrantsOnlyForDeclaringModule() throws Exception {
        allDocs("");
        start("legaltest", new User("other", Set.of(LegalModule.RECORD_CONSENT)), new User("plain", Set.of()));
        try (Connection c = module("plain"); Statement s = c.createStatement()) {
            assertThrows(SQLException.class,
                    () -> s.execute("SELECT legal.record_consent('" + UUID.randomUUID() + "', ARRAY['terms'])"));
        }
        try (Connection c = module("other"); Statement s = c.createStatement()) {
            s.execute("SELECT legal.record_consent('" + UUID.randomUUID() + "', ARRAY['terms'])");
            assertThrows(SQLException.class, () -> s.execute("SELECT * FROM legal.consents"));
        }
    }

    @Test
    void pageEscapesHtmlAndKeepsLineBreaks() throws Exception {
        allDocs("");
        doc("imprint.de.md", "<script>alert(1)</script>\nzweite Zeile\n\nAbsatz & zwei");
        start("legaltest");
        String body = get("/legal/imprint");
        assertTrue(body.contains("id=\"legal-body\""), body);
        assertFalse(body.contains("<script>alert"), body);
        assertTrue(body.contains("&lt;script&gt;alert(1)&lt;/script&gt;<br>zweite Zeile"), body);
        assertTrue(body.contains("Absatz &amp; zwei"), body);
        assertTrue(body.contains("Version 1, veröffentlicht am "), body);
        assertTrue(body.contains(" (UTC)"), body);
    }

    // --- Review-Fixes ---

    private void recordConsent(String module, UUID user, String... kinds) throws Exception {
        try (Connection c = module(module); PreparedStatement p = c.prepareStatement("SELECT legal.record_consent(?, ?)")) {
            p.setObject(1, user);
            p.setArray(2, c.createArrayOf("text", kinds));
            p.execute();
        }
    }

    @Test
    void consentReferencesDocumentAndDeduplicates() throws Exception {
        allDocs(" v1");
        start("legaltest", new User("other", Set.of(LegalModule.RECORD_CONSENT)));
        UUID user = UUID.randomUUID();
        recordConsent("other", user, "terms", "terms", "privacy");
        assertEquals(List.of("privacy", "terms"), query("SELECT c.kind FROM legal.consents c JOIN legal.documents d "
                + "ON d.id = c.document_id AND d.kind = c.kind AND d.version = c.version AND d.lang = 'de' "
                + "WHERE c.user_id = '" + user + "' ORDER BY 1"));
        assertEquals(List.of("2"), query("SELECT count(*) FROM legal.consents WHERE user_id = '" + user + "'"));
    }

    @Test
    void legalRoleCannotInsertConsentsDirectly() throws Exception {
        allDocs("");
        start("legaltest");
        try (Connection c = module("legal"); Statement s = c.createStatement()) {
            assertThrows(SQLException.class, () -> s.execute(
                    "INSERT INTO legal.consents (user_id, document_id, kind, version) "
                            + "SELECT gen_random_uuid(), id, kind, version FROM legal.documents LIMIT 1"));
            s.execute("SELECT * FROM legal.consents");
        }
    }

    @Test
    void bomAndLineEndingChangesMakeNoNewVersion() throws Exception {
        allDocs("");
        start("legaltest");
        kernel.stop();
        doc("terms.de.md", "\uFEFFTerms de\r\n\r\n\r\n");
        start("legaltest");
        assertEquals(List.of("1"), query("SELECT version FROM legal.documents WHERE kind='terms' AND lang='de'"));
        assertEquals(List.of("Terms de\n"), query("SELECT body FROM legal.documents WHERE kind='terms' AND lang='de'"));
        kernel.stop();
        doc("terms.de.md", "Terms de\r\nmehr");
        start("legaltest");
        assertEquals(List.of("1", "2"),
                query("SELECT version FROM legal.documents WHERE kind='terms' AND lang='de' ORDER BY version"));
    }

    @Test
    void emptyRequiredDocumentFailsStart() throws Exception {
        allDocs("");
        doc("privacy.de.md", "\uFEFF \r\n\t\n");
        ModuleException e = assertThrows(ModuleException.class, () -> start("legaltest"));
        assertTrue(e.getMessage().contains("privacy.de.md"), e.getMessage());
    }

    @Test
    void symlinkOrDirectoryDocumentFailsStartEvenForImprint() throws Exception {
        allDocs("");
        Path target = dir.resolve("elsewhere.md");
        Files.writeString(target, "geheim");
        Files.createSymbolicLink(dir.resolve("legal/imprint.de.md"), target);
        ModuleException e = assertThrows(ModuleException.class, () -> start("legaltest"));
        assertTrue(e.getMessage().contains("imprint.de.md") && e.getMessage().contains("keine normale Datei"), e.getMessage());
        Files.delete(dir.resolve("legal/imprint.de.md"));
        Files.createDirectory(dir.resolve("legal/imprint.en.md"));
        e = assertThrows(ModuleException.class, () -> start("legaltest"));
        assertTrue(e.getMessage().contains("imprint.en.md"), e.getMessage());
    }

    @Test
    void devPlaceholderNeverOverwritesOrFollowsLinks() throws Exception {
        allDocs("");
        Files.delete(dir.resolve("legal/terms.de.md"));
        Path target = dir.resolve("victim.md");
        Files.writeString(target, "unberührt");
        Files.createSymbolicLink(dir.resolve("legal/terms.de.md"), target);
        assertThrows(ModuleException.class, () -> start("dev"));
        assertEquals("unberührt", Files.readString(target));
    }

    @Test
    void parallelStartsCreateEachVersionOnce() throws Exception {
        allDocs(" v1");
        start("legaltest");
        Kernel first = kernel;
        doc("terms.de.md", "Terms de v2");
        List<Kernel> started = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Thread t = Thread.ofPlatform().start(() -> started.add(
                    TestKernel.start(tenant("legaltest", List.of("legal")), secrets(), crypto(), dir,
                            List.of(new LegalModule()))));
            threads.add(t);
        }
        for (Thread t : threads) {
            t.join();
        }
        started.forEach(Kernel::stop);
        assertEquals(3, started.size());
        assertEquals(List.of("1", "2"),
                query("SELECT version FROM legal.documents WHERE kind='terms' AND lang='de' ORDER BY version"));
        first.stop();
        kernel = null;
    }

    @Test
    void moduleSeesOnlyItsOwnDirectory() throws Exception {
        allDocs("");
        java.util.concurrent.atomic.AtomicReference<java.util.Optional<Path>> seen = new java.util.concurrent.atomic.AtomicReference<>();
        Module peek = new Module() {
            @Override
            public String name() {
                return "peek";
            }

            @Override
            public void start(ModuleContext ctx) {
                seen.set(ctx.tenant().moduleDir());
            }
        };
        start("legaltest", peek);
        assertEquals(Path.of(dir.toString(), "peek"), seen.get().orElseThrow());
    }
}
