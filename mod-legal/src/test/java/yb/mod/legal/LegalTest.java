package yb.mod.legal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yb.kernel.Kernel;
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
        kernel = Kernel.start(tenant(slug, names), secrets(), crypto(), dir, mods);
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
            s.execute("INSERT INTO legal.consents (user_id, kind, version) VALUES ('" + user + "', 'terms', 1)");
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
        assertTrue(body.contains("Version 1 vom "), body);
    }
}
