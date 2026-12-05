package yb.mod.legal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yb.kernel.Kernel;
import yb.kernel.TestKernel;
import yb.kernel.PostgresTest;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.GdprService;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec-Tests für mod-legal.
 *
 * Annahmen zum Setup:
 * <ul>
 * <li>{@code PostgresTest} des Kernels ist für mod-legal-Tests verfügbar (Kernel-Test-Jar).</li>
 * <li>{@code Kernel} hat eine öffentliche Variante
 *     {@code start(TenantConfig, DbSecrets, Crypto, Path tenantDir, Iterable<Module>)}; das paketprivate
 *     6-Argument-{@code start(..., JobSettings)} ist aus diesem Paket nicht erreichbar.</li>
 * <li>Zusätzlich zu {@code LegalModule} laufen zwei Test-Module: {@code legalcons} (requires legal, dbUses
 *     {@code legal.record_consent(uuid, text[])} und {@code legal.current_versions()}) und {@code legalnone} (requires legal, ohne dbUses). Sie
 *     haben keine eigenen Migrationen (Schema und Rolle legt der Migrator trotzdem an).</li>
 * <li>{@code ctx.port(GdprService.class)} ist aus einem Modul-Kontext nutzbar (wie in GdprTest). Die Löschung
 *     läuft über den echten Job {@code kernel.gdpr_delete} mit Standard-Intervallen, Wartezeit bis 90 s.</li>
 * <li>Standardsprache der Test-Mandanten ist {@code de}, Dateien also {@code legal/<kind>.de.md}.</li>
 * <li>Fehlendes Pflichtdokument führt zu einer {@code RuntimeException} aus {@code Kernel.start}.</li>
 * <li>Die Anzeige der Version auf der Seite hat kein festes Format: geprüft wird, dass die Ziffer als
 *     eigenes Wort außerhalb des Dokumenttexts vorkommt.</li>
 * </ul>
 */
class LegalSpecTest extends PostgresTest {

    private static final String RECORD = "legal.record_consent(uuid, text[])";

    @TempDir
    Path tenantDir;

    private Kernel kernel;
    private final AtomicReference<ModuleContext> cons = new AtomicReference<>();
    private final AtomicReference<ModuleContext> none = new AtomicReference<>();

    record M(String name, Set<String> requires, Set<String> dbUses, Consumer<ModuleContext> onStart)
            implements Module {
        @Override
        public void start(ModuleContext ctx) {
            onStart.accept(ctx);
        }
    }

    @BeforeEach
    void freshDb() throws SQLException {
        resetDb();
    }

    @AfterEach
    void stop() {
        if (kernel != null) {
            kernel.stop();
            kernel = null;
        }
    }

    private Kernel start(String slug) {
        Module consumer = new M("legalcons", Set.of("legal"), Set.of(RECORD, "legal.current_versions()"), cons::set);
        Module other = new M("legalnone", Set.of("legal"), Set.of(), none::set);
        List<Module> modules = List.of(new LegalModule(), consumer, other);
        return TestKernel.start(tenant(slug, List.of("legal", "legalcons", "legalnone")), secrets(), crypto(),
                tenantDir, modules);
    }

    private void startTenant() {
        kernel = start("legaltest");
    }

    private void restart() {
        kernel.stop();
        kernel = null;
        startTenant();
    }

    private void doc(String kind, String text) throws Exception {
        Path dir = tenantDir.resolve("legal");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(kind + ".de.md"), text, StandardCharsets.UTF_8);
    }

    private void baseDocs() throws Exception {
        doc("terms", "Nutzungsbedingungen Text");
        doc("privacy", "Datenschutz Text");
    }

    private static List<Integer> versions(String kind) throws SQLException {
        List<Integer> r = new ArrayList<>();
        try (Connection c = superuser(); PreparedStatement ps = c.prepareStatement(
                "SELECT version FROM legal.documents WHERE kind = ? AND lang = 'de' ORDER BY version")) {
            ps.setString(1, kind);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    r.add(rs.getInt(1));
                }
            }
        }
        return r;
    }

    private static Map<String, Integer> consents(UUID user) throws SQLException {
        Map<String, Integer> r = new HashMap<>();
        try (Connection c = superuser(); PreparedStatement ps = c.prepareStatement(
                "SELECT kind, version FROM legal.consents WHERE user_id = ?")) {
            ps.setObject(1, user);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    r.put(rs.getString(1), rs.getInt(2));
                }
            }
        }
        return r;
    }

    private static void record(ModuleContext ctx, UUID user, String... kinds) {
        ctx.db().tx(user, c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT legal.record_consent(?, ?)")) {
                ps.setObject(1, user);
                ps.setArray(2, c.createArrayOf("text", kinds));
                ps.execute();
            }
            return null;
        });
    }

    private static String sqlState(Throwable t) {
        for (Throwable e = t; e != null; e = e.getCause()) {
            if (e instanceof SQLException s) {
                return s.getSQLState();
            }
        }
        return null;
    }

    // 1
    @Test
    void importCreatesVersionOneSameContentKeepsItChangedContentCreatesTwo() throws Exception {
        baseDocs();
        startTenant();
        assertEquals(List.of(1), versions("terms"));
        assertEquals(List.of(1), versions("privacy"));

        restart();
        assertEquals(List.of(1), versions("terms"), "gleicher Inhalt: keine neue Version");
        assertEquals(List.of(1), versions("privacy"));

        doc("terms", "Nutzungsbedingungen geändert");
        restart();
        assertEquals(List.of(1, 2), versions("terms"));
        assertEquals(List.of(1), versions("privacy"), "unveränderte Datei bleibt bei 1");

        try (Connection c = superuser(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT sha256, body FROM legal.documents WHERE kind = 'terms' AND version = 2")) {
            assertTrue(rs.next());
            assertEquals(32, rs.getBytes(1).length);
            assertEquals("Nutzungsbedingungen geändert", rs.getString(2).strip());
        }
    }

    // 2
    @Test
    void consentsAreAppendOnlyForSuperuserAndLegalRole() throws Exception {
        baseDocs();
        startTenant();
        UUID user = UUID.randomUUID();
        record(cons.get(), user, "terms");

        for (boolean asSuperuser : new boolean[]{true, false}) {
            for (String sql : List.of(
                    "UPDATE legal.consents SET version = 99",
                    "DELETE FROM legal.consents",
                    "TRUNCATE legal.consents")) {
                try (Connection c = asSuperuser ? superuser() : module("legal"); Statement s = c.createStatement()) {
                    assertThrows(SQLException.class, () -> s.execute(sql),
                            (asSuperuser ? "superuser: " : "legal: ") + sql);
                }
            }
        }
        assertEquals(Map.of("terms", 1), consents(user));
    }

    // 3
    @Test
    void recordConsentWritesCurrentVersionPerKindAndRejectsUnknownKind() throws Exception {
        baseDocs();
        doc("imprint", "Impressum Text");
        startTenant();
        doc("terms", "Nutzungsbedingungen neu");
        restart(); // terms ist jetzt Version 2

        UUID user = UUID.randomUUID();
        record(cons.get(), user, "terms", "privacy", "imprint");
        assertEquals(Map.of("terms", 2, "privacy", 1, "imprint", 1), consents(user));

        UUID other = UUID.randomUUID();
        assertThrows(RuntimeException.class, () -> record(cons.get(), other, "terms", "bogus"));
        assertEquals(Map.of(), consents(other), "bei unbekannter Art bleibt nichts zurück");
    }

    @Test
    void currentVersionsReturnsKindAndVersionForDefaultLanguage() throws Exception {
        baseDocs();
        startTenant();
        doc("privacy", "Datenschutz neu");
        restart();

        Map<String, Integer> got = new HashMap<>();
        cons.get().db().tx(UUID.randomUUID(), c -> {
            try (Statement s = c.createStatement();
                 ResultSet rs = s.executeQuery("SELECT kind, version FROM legal.current_versions()")) {
                while (rs.next()) {
                    got.put(rs.getString(1), rs.getInt(2));
                }
            }
            return null;
        });
        assertEquals(Map.of("terms", 1, "privacy", 2), got);
    }

    // 4
    @Test
    void pageEscapesBodyRendersParagraphsAndShowsVersion() throws Exception {
        doc("terms", "Erster Absatz\n\n<script>alert(1)</script>\nzweite Zeile");
        doc("privacy", "Datenschutz Text");
        startTenant();

        HttpResponse<String> res = get("/legal/terms");
        String body = res.body();
        assertEquals(200, res.statusCode());
        assertTrue(body.contains("id=\"legal-body\""), body);
        assertTrue(body.contains("&lt;script&gt;"), body);
        assertFalse(body.contains("<script>alert"), body);
        assertTrue(body.contains("Erster Absatz"), body);
        String inner = body.substring(body.indexOf("id=\"legal-body\""));
        int firstP = inner.indexOf("<p");
        assertTrue(firstP >= 0 && inner.indexOf("<p", firstP + 1) > 0, "zwei Absätze erwartet: " + body);
        String withoutBodyText = body.replace("&lt;script&gt;alert(1)&lt;/script&gt;", "");
        assertTrue(withoutBodyText.matches("(?s).*(?<![\\w.-])1(?![\\w.-]).*"), "Version 1 wird angezeigt: " + body);

        assertEquals(200, get("/legal/privacy").statusCode());
    }

    // 5
    @Test
    void missingPrivacyFileFailsStartForNonDevSlug() throws Exception {
        doc("terms", "Nutzungsbedingungen Text");
        assertThrows(RuntimeException.class, () -> start("legaltest"));
    }

    @Test
    void missingTermsFileFailsStartForNonDevSlug() throws Exception {
        doc("privacy", "Datenschutz Text");
        assertThrows(RuntimeException.class, () -> start("legaltest"));
    }

    @Test
    void devSlugCreatesPlaceholders() throws Exception {
        kernel = start("dev");

        assertTrue(Files.exists(tenantDir.resolve("legal/terms.de.md")));
        assertTrue(Files.exists(tenantDir.resolve("legal/privacy.de.md")));
        assertEquals(List.of(1), versions("terms"));
        assertEquals(List.of(1), versions("privacy"));
        assertEquals(200, get("/legal/terms").statusCode());
    }

    // 6
    @Test
    void portGrantOnlyForDeclaringModule() throws Exception {
        baseDocs();
        startTenant();
        UUID user = UUID.randomUUID();

        record(cons.get(), user, "terms");
        assertEquals(Map.of("terms", 1), consents(user));

        RuntimeException e = assertThrows(RuntimeException.class, () -> record(none.get(), user, "privacy"));
        assertEquals("42501", sqlState(e), String.valueOf(e));
        assertEquals(Map.of("terms", 1), consents(user));

        try (Connection c = module("legalnone"); Statement s = c.createStatement()) {
            SQLException direct = assertThrows(SQLException.class,
                    () -> s.executeQuery("SELECT legal.record_consent('" + user + "', ARRAY['terms'])"));
            assertEquals("42501", direct.getSQLState());
        }
    }

    // 7
    @Test
    void gdprExportListsConsentsAndDeleteKeepsThem() throws Exception {
        baseDocs();
        startTenant();
        UUID user = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        record(cons.get(), user, "terms", "privacy");
        record(cons.get(), other, "terms");

        GdprService gdpr = cons.get().port(GdprService.class);
        String json = legalJson(gdpr.export(user));
        assertTrue(json.contains("terms"), json);
        assertTrue(json.contains("privacy"), json);
        assertFalse(json.contains(other.toString()), "fremde Einwilligungen gehören nicht in den Export");

        UUID request = gdpr.requestDelete(user, DeleteOptions.defaults());
        awaitDone(request);

        assertEquals(Map.of("terms", 1, "privacy", 1), consents(user), "Löschen lässt Einwilligungen stehen");
        assertEquals(Map.of("terms", 1), consents(other));
    }

    private static String legalJson(byte[] zip) throws Exception {
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                if (e.getName().equals("legal.json")) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError("legal.json fehlt im Export");
    }

    private static void awaitDone(UUID id) throws Exception {
        String status = null;
        long end = System.nanoTime() + 90_000_000_000L;
        while (System.nanoTime() < end) {
            try (Connection c = superuser(); PreparedStatement ps = c.prepareStatement(
                    "SELECT status FROM kernel.gdpr_requests WHERE id = ?")) {
                ps.setObject(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    status = rs.next() ? rs.getString(1) : null;
                }
            }
            if ("done".equals(status)) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Löschanfrage nicht 'done', zuletzt: " + status);
    }

    private HttpResponse<String> get(String path) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + kernel.port() + path)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }
}
