package yb.mod.profile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.GdprService;
import yb.kernel.http.ApiError;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.io.ByteArrayInputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Schema, RLS, Ports, Standort-Limit, Art.-9-Einwilligung und DSGVO des Moduls profile (PR A, Handoff 15). */
class ProfileSchemaTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** Mittelpunkt einer Rasterzelle (0,05 Grad), damit Kilometer-Versätze nicht über eine Zellgrenze laufen. */
    private static final double LAT = 48.025;
    private static final double LON = 16.0;
    /** Grad Breite pro Kilometer. */
    private static final double DEG_PER_KM = 1 / 111.195;

    /** Hält den ModuleContext, damit der Test an den GdprService kommt. */
    static final class Probe implements Module {
        final AtomicReference<ModuleContext> ctx = new AtomicReference<>();

        @Override
        public String name() {
            return "probe";
        }

        @Override
        public Set<String> requires() {
            return Set.of("profile");
        }

        @Override
        public Set<String> dbUses() {
            return Set.of("profile.card", "profile.nearby(uuid, integer)", "profile.interests_of(uuid)");
        }

        @Override
        public void start(ModuleContext c) {
            ctx.set(c);
        }
    }

    Kernel kernel;
    ProfileModule module;
    Probe probe;
    Profiles profiles;

    @BeforeEach
    void setUp() throws Exception {
        resetDb();
        module = new ProfileModule();
        probe = new Probe();
        kernel = TestKernel.start(tenant("dev", List.of("auth", "media", "legal", "profile", "probe")), secrets(),
                crypto(), null, List.<Module>of(new StubAuth(), new StubMedia(), new StubLegal(), new StubSecurity(), module, probe));
        profiles = module.profiles();
    }

    @AfterEach
    void tearDown() {
        if (kernel != null) {
            kernel.stop();
        }
    }

    // ---- Helfer ----

    private static void exec(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String one(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static UUID user() throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO auth.users (id, handle) VALUES ('" + id + "', 'u" + id.toString().substring(0, 8) + "')");
        return id;
    }

    private static ProfileInput input(String name, boolean published) {
        return new ProfileInput(name, "Wien", "bio", "about", "music", "movies", "quote", published);
    }

    private void createProfile(UUID u) {
        profiles.save(u, input("Name", false));
    }

    /** Ein User mit Profil, Geburtsdatum (30 Jahre), Standort, optional veröffentlicht. */
    private UUID person(double lat, double lon, boolean published) throws Exception {
        UUID u = user();
        createProfile(u);
        profiles.saveBirthDate(u, TODAY().minusYears(30));
        profiles.saveLocation(u, lat, lon);
        if (published) {
            profiles.save(u, input("P" + u.toString().substring(0, 4), true));
        }
        return u;
    }

    private UUID north(double km, boolean published) throws Exception {
        return person(LAT + km * DEG_PER_KM, LON, published);
    }

    private static LocalDate TODAY() {
        // pgjdbc setzt die Session-Zeitzone aus der JVM-Zone: current_date der DB ist das lokale Datum, nicht UTC.
        return LocalDate.now();
    }

    private static ApiError api(Runnable r) {
        return assertThrows(ApiError.class, r::run);
    }

    private static void assertApi(int status, String code, Runnable r) {
        ApiError e = api(r);
        assertEquals(status, e.status());
        assertEquals(code, e.code());
    }

    private record Near(UUID user, int km, int age, List<Integer> interests) {
    }

    private static List<Near> nearby(UUID viewer, int radius) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement("SELECT * FROM profile.nearby(?, ?)")) {
            p.setObject(1, viewer);
            p.setInt(2, radius);
            try (ResultSet rs = p.executeQuery()) {
                List<Near> out = new ArrayList<>();
                while (rs.next()) {
                    List<Integer> ints = new ArrayList<>();
                    for (Object o : (Object[]) rs.getArray("interests").getArray()) {
                        ints.add(((Number) o).intValue());
                    }
                    out.add(new Near(rs.getObject("user_id", UUID.class), rs.getInt("distance_km"), rs.getInt("age"), ints));
                }
                return out;
            }
        }
    }

    private static List<UUID> ids(List<Near> l) {
        return l.stream().map(Near::user).toList();
    }

    // ---- Schema ----

    @Test
    void seedsFortyInterestsWithTextsInBothLanguages() throws Exception {
        assertEquals("40", one("SELECT count(*) FROM profile.interests"));
        for (String lang : List.of("de", "en")) {
            Properties p = new Properties();
            try (var in = ProfileModule.class.getResourceAsStream("/texts/profile/" + lang + ".properties")) {
                p.load(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
            }
            try (Connection c = superuser(); Statement s = c.createStatement();
                 ResultSet rs = s.executeQuery("SELECT slug FROM profile.interests")) {
                while (rs.next()) {
                    assertNotNull(p.getProperty("profile.interest." + rs.getString(1)), lang + ": " + rs.getString(1));
                }
            }
        }
    }

    @Test
    void sqlConstraintsRejectBadData() throws Exception {
        UUID u = user();
        createProfile(u);
        assertThrows(SQLException.class, () -> exec("UPDATE profile.profiles SET display_name = '' WHERE user_id = '" + u + "'"));
        assertThrows(SQLException.class, () -> exec("UPDATE profile.profiles SET quote = repeat('x', 301) WHERE user_id = '" + u + "'"));
        assertThrows(SQLException.class, () -> exec("INSERT INTO profile.sensitive (user_id, lat) VALUES ('" + u + "', 1)"));
        assertThrows(SQLException.class, () -> exec("INSERT INTO profile.sensitive (user_id, lat, lon) VALUES ('" + u + "', 91, 1)"));
        // Veröffentlichen ohne Geburtsdatum verhindert auch der Trigger, nicht nur die Java-Prüfung.
        assertThrows(SQLException.class, () -> exec("UPDATE profile.profiles SET is_published = true WHERE user_id = '" + u + "'"));
    }

    // ---- RLS ----

    private static Connection asProfile(UUID appUser) throws SQLException {
        Connection c = module("profile");
        c.setAutoCommit(false);
        if (appUser != null) {
            try (PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', ?, true)")) {
                p.setString(1, appUser.toString());
                p.execute();
            }
        }
        return c;
    }

    private static long count(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    void rlsHidesAndProtectsForeignRowsEvenForDirectSql() throws Exception {
        UUID a = person(LAT, LON, false);
        UUID b = person(LAT, LON, false);
        profiles.setInterests(a, Set.of("music"));
        profiles.setInterests(b, Set.of("books"));
        profiles.saveSensitive(b, "health", "x", false);
        try (Connection c = asProfile(a)) {
            assertEquals(1, count(c, "SELECT count(*) FROM profile.sensitive"));
            assertEquals(0, count(c, "SELECT count(*) FROM profile.sensitive WHERE user_id = '" + b + "'"));
            assertEquals(1, count(c, "SELECT count(*) FROM profile.user_interests"));
            // Fremdes Profil ist unveröffentlicht: unsichtbar und nicht änderbar.
            assertEquals(0, count(c, "SELECT count(*) FROM profile.profiles WHERE user_id = '" + b + "'"));
            try (Statement s = c.createStatement()) {
                assertEquals(0, s.executeUpdate("UPDATE profile.sensitive SET lat = 0, lon = 0 WHERE user_id = '" + b + "'"));
                assertEquals(0, s.executeUpdate("UPDATE profile.profiles SET display_name = 'x' WHERE user_id = '" + b + "'"));
                assertEquals(0, s.executeUpdate("DELETE FROM profile.user_interests WHERE user_id = '" + b + "'"));
            }
            try (Statement s = c.createStatement()) {
                assertThrows(SQLException.class, () -> s.executeUpdate(
                        "INSERT INTO profile.user_interests (user_id, interest_id) VALUES ('" + b + "', 1)"));
            }
        }
        try (Connection c = asProfile(a); Statement s = c.createStatement()) {
            assertThrows(SQLException.class, () -> s.executeUpdate(
                    "INSERT INTO profile.sensitive (user_id) VALUES ('" + b + "')"));
        }
        // Eigene Zeile nicht auf einen anderen User umschreiben.
        try (Connection c = asProfile(a); Statement s = c.createStatement()) {
            assertThrows(SQLException.class, () -> s.executeUpdate(
                    "UPDATE profile.sensitive SET user_id = '" + b + "' WHERE user_id = '" + a + "'"));
        }
        // Ohne app.user_id (z. B. Job) sieht die Rolle nichts Sensibles.
        try (Connection c = asProfile(null)) {
            assertEquals(0, count(c, "SELECT count(*) FROM profile.sensitive"));
            assertEquals(0, count(c, "SELECT count(*) FROM profile.user_interests"));
        }
        assertEquals("1", one("SELECT count(*) FROM profile.sensitive WHERE user_id = '" + b + "' AND lat IS NOT NULL"));
    }

    @Test
    void publishedProfilesAreReadableForOthersButNotWritable() throws Exception {
        UUID a = person(LAT, LON, false);
        UUID b = person(LAT, LON, true);
        try (Connection c = asProfile(a); Statement s = c.createStatement()) {
            assertEquals(1, count(c, "SELECT count(*) FROM profile.profiles WHERE user_id = '" + b + "'"));
            assertEquals(0, s.executeUpdate("UPDATE profile.profiles SET bio = 'hacked' WHERE user_id = '" + b + "'"));
        }
        assertEquals("bio", one("SELECT bio FROM profile.profiles WHERE user_id = '" + b + "'"));
    }

    // ---- nearby ----

    @Test
    void nearbyReturnsNoCoordinatesAndSteppedDistance() throws Exception {
        UUID viewer = person(LAT, LON, true);
        UUID d1 = north(1, true);
        UUID d7 = north(7, true);
        UUID d9 = north(9.9, true);
        UUID d12 = north(12, true);

        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement("SELECT * FROM profile.nearby(?, 50)")) {
            p.setObject(1, viewer);
            try (ResultSet rs = p.executeQuery()) {
                ResultSetMetaData md = rs.getMetaData();
                List<String> cols = new ArrayList<>();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    cols.add(md.getColumnName(i));
                }
                assertEquals(List.of("user_id", "distance_km", "age", "interests"), cols);
            }
        }
        Map<UUID, Integer> got = new HashMap<>();
        for (Near n : nearby(viewer, 50)) {
            got.put(n.user(), n.km());
            assertEquals(30, n.age());
        }
        // Raster: 1 km bleibt in der Zelle (5), 7 km eine Zelle weiter (5,6 km -> 10), 9,9 und 12 km zwei Zellen (11,1 km -> 15).
        assertEquals(Map.of(d1, 5, d7, 10, d9, 15, d12, 15), got);
        // Sortiert nach Stufe, dann user_id.
        List<Near> list = nearby(viewer, 50);
        for (int i = 1; i < list.size(); i++) {
            Near x = list.get(i - 1);
            Near y = list.get(i);
            assertTrue(x.km() < y.km() || (x.km() == y.km() && x.user().toString().compareTo(y.user().toString()) < 0));
        }
    }

    @Test
    void nearbyFiltersOnSteppedDistanceNotOnExactDistance() throws Exception {
        UUID viewer = person(LAT, LON, true);
        UUID d7 = north(7, true);
        // 7 km liegen in der Stufe 10: Radius 9 enthält es nicht, auch wenn 7 < 9 gilt.
        assertEquals(List.of(), nearby(viewer, 9));
        assertEquals(List.of(d7), ids(nearby(viewer, 10)));
        assertEquals(List.of(d7), ids(nearby(viewer, 500)));
    }

    @Test
    void nearbyExcludesViewerUnderageUnpublishedDeletedAndFarAway() throws Exception {
        UUID viewer = person(LAT, LON, true);
        UUID ok = north(2, true);
        UUID unpublished = north(2, false);
        UUID young = north(2, true);
        // Altbestand: minderjährig und veröffentlicht, nur ohne Trigger herstellbar.
        try (Connection c = superuser(); Statement st = c.createStatement()) {
            st.execute("SET session_replication_role = replica");
            st.execute("UPDATE profile.sensitive SET birth_date = current_date - interval '17 years' WHERE user_id = '" + young + "'");
        }
        UUID deleted = north(2, true);
        exec("UPDATE auth.users SET deleted_at = now() WHERE id = '" + deleted + "'");
        UUID requested = north(2, true);
        exec("UPDATE auth.users SET delete_requested_at = now() WHERE id = '" + requested + "'");
        UUID far = north(300, true);
        UUID noLocation = user();
        createProfile(noLocation);
        profiles.saveBirthDate(noLocation, TODAY().minusYears(30));
        profiles.save(noLocation, input("NoLoc", true));

        assertEquals(List.of(ok), ids(nearby(viewer, 100)));
        assertTrue(ids(nearby(viewer, 500)).contains(far));
        assertFalse(ids(nearby(viewer, 500)).contains(unpublished));
    }

    @Test
    void nearbyNeedsViewerLocationAndValidRadius() throws Exception {
        UUID noLoc = user();
        createProfile(noLoc);
        north(1, true);
        assertEquals(List.of(), nearby(noLoc, 50));
        assertEquals(List.of(), nearby(UUID.randomUUID(), 50));
        UUID viewer = person(LAT, LON, true);
        for (int bad : new int[] {0, 1, 4, -1, 501}) {
            assertThrows(SQLException.class, () -> nearby(viewer, bad), "Radius " + bad);
        }
        nearby(viewer, 5);
        nearby(viewer, 500);
    }

    @Test
    void nearbyListsInterestsOfOthers() throws Exception {
        UUID viewer = person(LAT, LON, true);
        UUID other = north(1, true);
        profiles.setInterests(other, Set.of("music", "books"));
        List<Near> n = nearby(viewer, 10);
        assertEquals(1, n.size());
        assertEquals(2, n.get(0).interests().size());
        assertTrue(n.get(0).interests().stream().allMatch(i -> i >= 1 && i <= 40));
    }

    @Test
    void consumerModuleUsesPortsButCannotReadProfileTables() throws Exception {
        UUID viewer = person(LAT, LON, true);
        UUID other = north(2, true);
        profiles.setInterests(other, Set.of("music"));
        probe.ctx.get().db().tx(viewer, c -> {
            try (Statement s = c.createStatement()) {
                try (ResultSet rs = s.executeQuery("SELECT user_id, distance_km FROM profile.nearby('" + viewer + "', 10)")) {
                    assertTrue(rs.next());
                    assertEquals(other, rs.getObject(1, UUID.class));
                    assertEquals(5, rs.getInt(2));
                    assertFalse(rs.next());
                }
                try (ResultSet rs = s.executeQuery("SELECT display_name FROM profile.card WHERE user_id = '" + other + "'")) {
                    assertTrue(rs.next());
                }
                try (ResultSet rs = s.executeQuery("SELECT cardinality(profile.interests_of('" + other + "'))")) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getInt(1));
                }
            }
            for (String table : List.of("profile.sensitive", "profile.profiles", "profile.user_interests")) {
                try (Statement s = c.createStatement()) {
                    // Fehler vergiftet die tx, darum Savepoint.
                    var sp = c.setSavepoint();
                    assertThrows(SQLException.class, () -> s.executeQuery("SELECT * FROM " + table), table);
                    c.rollback(sp);
                }
            }
            return null;
        });
    }

    // ---- Standort ----

    @Test
    void locationChangeWithinTenMinutesIs429() throws Exception {
        UUID u = person(LAT, LON, false);
        assertApi(429, "profile.location_rate_limited", () -> profiles.saveLocation(u, 10, 10));
        assertEquals(LAT, Double.parseDouble(one("SELECT lat FROM profile.sensitive WHERE user_id = '" + u + "'")));
        exec("UPDATE profile.sensitive SET location_changed_at = now() - interval '11 minutes' WHERE user_id = '" + u + "'");
        profiles.saveLocation(u, 10.123456789, -20.987654321);
        // Ungerundet gespeichert.
        assertEquals(10.123456789, Double.parseDouble(one("SELECT lat FROM profile.sensitive WHERE user_id = '" + u + "'")));
        assertEquals(-20.987654321, Double.parseDouble(one("SELECT lon FROM profile.sensitive WHERE user_id = '" + u + "'")));
        assertApi(429, "profile.location_rate_limited", () -> profiles.saveLocation(u, 1, 1));
    }

    @Test
    void locationRangeIsChecked() throws Exception {
        UUID u = user();
        createProfile(u);
        for (double[] bad : new double[][] {{91, 0}, {-91, 0}, {0, 181}, {0, -181}, {Double.NaN, 0}, {0, Double.POSITIVE_INFINITY}}) {
            assertApi(400, "profile.invalid", () -> profiles.saveLocation(u, bad[0], bad[1]));
        }
        profiles.saveLocation(u, 90, 180);
    }

    // ---- Geburtsdatum, Profil ----

    @Test
    void birthDateAndPublishRules() throws Exception {
        UUID u = user();
        assertApi(409, "profile.no_profile", () -> profiles.saveBirthDate(u, TODAY().minusYears(30)));
        createProfile(u);
        assertApi(400, "profile.birth_date_required", () -> profiles.save(u, input("N", true)));
        assertApi(400, "profile.too_young", () -> profiles.saveBirthDate(u, TODAY().minusYears(18).plusDays(1)));
        assertApi(400, "profile.invalid", () -> profiles.saveBirthDate(u, TODAY().plusDays(1)));
        assertApi(400, "profile.invalid", () -> profiles.saveBirthDate(u, LocalDate.of(1899, 1, 1)));
        profiles.saveBirthDate(u, TODAY().minusYears(18));
        profiles.save(u, input("N", true));
        assertEquals("t", one("SELECT is_published FROM profile.profiles WHERE user_id = '" + u + "'"));
    }

    @Test
    void textsAreValidatedAndNormalized() throws Exception {
        UUID u = user();
        assertApi(400, "profile.invalid", () -> profiles.save(u, input("", false)));
        assertApi(400, "profile.invalid", () -> profiles.save(u, input("  ", false)));
        assertApi(400, "profile.invalid", () -> profiles.save(u, input(null, false)));
        assertApi(400, "profile.invalid", () -> profiles.save(u, input("x".repeat(51), false)));
        assertApi(400, "profile.invalid", () -> profiles.save(u, input("a\u0000b", false)));
        assertApi(400, "profile.invalid", () -> profiles.save(u, input("a\tb", false)));
        assertApi(400, "profile.invalid", () -> profiles.save(u, input("a\nb", false)));
        assertApi(400, "profile.invalid", () -> profiles.save(u,
                new ProfileInput("N", null, "x".repeat(2001), null, null, null, null, false)));
        assertApi(400, "profile.invalid", () -> profiles.save(u,
                new ProfileInput("N", null, null, null, null, null, "q".repeat(301), false)));
        assertEquals("0", one("SELECT count(*) FROM profile.profiles WHERE user_id = '" + u + "'"));
        // 50 Code Points (Emoji = 1 Code Point) sind erlaubt, Zeilenumbruch in der Bio auch.
        profiles.save(u, new ProfileInput("😀".repeat(50), "  ", "a\r\nb", null, null, null, null, false));
        assertEquals("a\nb", one("SELECT bio FROM profile.profiles WHERE user_id = '" + u + "'"));
        assertNull(one("SELECT city FROM profile.profiles WHERE user_id = '" + u + "'"));
    }

    @Test
    void otherMethodsNeedAProfile() throws Exception {
        UUID u = user();
        assertApi(409, "profile.no_profile", () -> profiles.saveLocation(u, 1, 1));
        assertApi(409, "profile.no_profile", () -> profiles.setInterests(u, Set.of("music")));
        assertApi(409, "profile.no_profile", () -> profiles.setMainPhoto(u, null));
        assertApi(409, "profile.no_profile", () -> profiles.saveSensitive(u, "health", "x", false));
    }

    // ---- Art. 9 ----

    private String sensitiveColumn(UUID u, String col) throws Exception {
        if (Set.of("orientation", "religion", "health").contains(col)) {
            try (Connection c = superuser(); Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT " + col + " FROM profile.sensitive WHERE user_id = '" + u + "'")) {
                byte[] raw = rs.next() ? rs.getBytes(1) : null;
                return raw == null ? null
                        : new String(crypto().fields().decrypt(raw, "profile.sensitive." + col + ":" + u),
                                java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        return one("SELECT " + col + " FROM profile.sensitive WHERE user_id = '" + u + "'");
    }

    @Test
    void art9WithoutConsentIsClearedAndNotStored() throws Exception {
        UUID u = person(LAT, LON, false);
        exec("INSERT INTO legal.documents (kind) VALUES ('art9_religion')");
        profiles.saveSensitive(u, "religion", "etwas", true);
        assertEquals("etwas", sensitiveColumn(u, "religion"));
        profiles.saveSensitive(u, "religion", "anderes", false);
        assertNull(sensitiveColumn(u, "religion"));
        assertEquals("1", one("SELECT count(*) FROM legal.consents WHERE user_id = '" + u + "'"), "kein neuer Nachweis");
        // Noch nie Einwilligung: es entsteht nichts.
        UUID v = person(LAT, LON, false);
        profiles.saveSensitive(v, "orientation", "x", false);
        assertNull(sensitiveColumn(v, "orientation"));
        assertEquals("0", one("SELECT count(*) FROM legal.consents WHERE user_id = '" + v + "'"));
    }

    @Test
    void art9WithConsentIsStoredAndConsentRecordedPerField() throws Exception {
        UUID u = person(LAT, LON, false);
        exec("INSERT INTO legal.documents (kind) VALUES ('art9_orientation'), ('art9_health')");
        profiles.saveSensitive(u, "orientation", "  hetero ", true);
        assertEquals("hetero", sensitiveColumn(u, "orientation"));
        assertEquals("art9_orientation", one("SELECT string_agg(kind, ',') FROM legal.consents WHERE user_id = '" + u + "'"));
        profiles.saveSensitive(u, "health", "gesund", true);
        assertEquals("art9_health,art9_orientation",
                one("SELECT string_agg(kind, ',' ORDER BY kind) FROM legal.consents WHERE user_id = '" + u + "'"));
        // Andere Felder bleiben unberührt, Standort und Geburtsdatum auch.
        assertEquals("hetero", sensitiveColumn(u, "orientation"));
        assertNotNull(sensitiveColumn(u, "lat"));
        assertNotNull(sensitiveColumn(u, "birth_date"));
    }

    @Test
    void art9WithoutDocumentIs400AndStoresNothing() throws Exception {
        UUID u = person(LAT, LON, false);
        assertApi(400, "profile.consent_unavailable", () -> profiles.saveSensitive(u, "health", "x", true));
        assertNull(sensitiveColumn(u, "health"));
        assertEquals("0", one("SELECT count(*) FROM legal.consents WHERE user_id = '" + u + "'"));
        // Das Dokument eines anderen Felds reicht nicht.
        exec("INSERT INTO legal.documents (kind) VALUES ('art9_religion')");
        assertApi(400, "profile.consent_unavailable", () -> profiles.saveSensitive(u, "health", "x", true));
    }

    @Test
    void art9RejectsUnknownFieldAndTooLongValue() throws Exception {
        UUID u = person(LAT, LON, false);
        exec("INSERT INTO legal.documents (kind) VALUES ('art9_health')");
        for (String bad : new String[] {"lat", "birth_date", "health; DROP TABLE x", "", null, "Health"}) {
            assertApi(400, "profile.invalid", () -> profiles.saveSensitive(u, bad, "x", true));
        }
        assertApi(400, "profile.invalid", () -> profiles.saveSensitive(u, "health", "x".repeat(101), true));
        assertEquals("0", one("SELECT count(*) FROM legal.consents WHERE user_id = '" + u + "'"));
        assertNull(sensitiveColumn(u, "health"));
    }

    // ---- card, interests_of ----

    @Test
    void cardShowsOnlyPublishedUndeletedProfilesWithSlimColumns() throws Exception {
        UUID pub = person(LAT, LON, true);
        UUID unpub = person(LAT, LON, false);
        UUID del = person(LAT, LON, true);
        exec("UPDATE auth.users SET deleted_at = now() WHERE id = '" + del + "'");
        UUID req = person(LAT, LON, true);
        exec("UPDATE auth.users SET delete_requested_at = now() WHERE id = '" + req + "'");
        List<String> shown = new ArrayList<>();
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT * FROM profile.card")) {
            ResultSetMetaData md = rs.getMetaData();
            List<String> cols = new ArrayList<>();
            for (int i = 1; i <= md.getColumnCount(); i++) {
                cols.add(md.getColumnName(i));
            }
            assertEquals(List.of("user_id", "display_name", "city", "age", "main_photo_id"), cols);
            while (rs.next()) {
                shown.add(rs.getString("user_id"));
                assertEquals(30, rs.getInt("age"));
            }
        }
        assertEquals(List.of(pub.toString()), shown);
        assertFalse(shown.contains(unpub.toString()));
    }

    @Test
    void interestsOfOnlyForPublishedProfiles() throws Exception {
        UUID pub = person(LAT, LON, true);
        UUID unpub = person(LAT, LON, false);
        profiles.setInterests(pub, Set.of("music", "books"));
        profiles.setInterests(unpub, Set.of("music"));
        assertEquals(2, Integer.parseInt(one("SELECT cardinality(profile.interests_of('" + pub + "'))")));
        assertNull(one("SELECT profile.interests_of('" + unpub + "')"));
        assertNull(one("SELECT profile.interests_of('" + UUID.randomUUID() + "')"));
        UUID none = person(LAT, LON, true);
        assertEquals("0", one("SELECT cardinality(profile.interests_of('" + none + "'))"));
    }

    @Test
    void setInterestsValidatesAndReplaces() throws Exception {
        UUID u = user();
        createProfile(u);
        profiles.setInterests(u, Set.of("music", "books"));
        profiles.setInterests(u, Set.of("yoga"));
        assertEquals("yoga", one("SELECT string_agg(i.slug, ',') FROM profile.user_interests ui "
                + "JOIN profile.interests i ON i.id = ui.interest_id WHERE ui.user_id = '" + u + "'"));
        assertApi(400, "profile.invalid", () -> profiles.setInterests(u, Set.of("nonsense")));
        assertApi(400, "profile.invalid", () -> profiles.setInterests(u, Set.of("Music")));
        Set<String> many = new java.util.HashSet<>(List.of("music", "movies", "series", "books", "travel", "hiking",
                "cycling", "running", "swimming", "fitness", "yoga", "football", "tennis", "climbing", "skiing",
                "dancing", "cooking", "baking", "wine", "coffee"));
        profiles.setInterests(u, many);
        many.add("photography");
        assertApi(400, "profile.invalid", () -> profiles.setInterests(u, many));
        assertEquals("20", one("SELECT count(*) FROM profile.user_interests WHERE user_id = '" + u + "'"));
        profiles.setInterests(u, Set.of());
        assertEquals("0", one("SELECT count(*) FROM profile.user_interests WHERE user_id = '" + u + "'"));
    }

    // ---- Hauptfoto ----

    private UUID file(UUID owner, String purpose, String status) throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO media.files (id, owner_id, purpose, status) VALUES ('" + id + "', '" + owner + "', '" + purpose
                + "', '" + status + "')");
        return id;
    }

    @Test
    void mainPhotoNeedsOwnUsableFile() throws Exception {
        UUID a = user();
        UUID b = user();
        createProfile(a);
        createProfile(b);
        UUID own = file(a, "profile", "approved");
        UUID foreign = file(b, "profile", "approved");
        UUID chat = file(a, "chat", "approved");
        UUID rejected = file(a, "profile", "rejected");
        assertApi(400, "profile.photo_invalid", () -> profiles.setMainPhoto(a, foreign));
        assertApi(400, "profile.photo_invalid", () -> profiles.setMainPhoto(a, chat));
        assertApi(400, "profile.photo_invalid", () -> profiles.setMainPhoto(a, rejected));
        assertApi(400, "profile.photo_invalid", () -> profiles.setMainPhoto(a, UUID.randomUUID()));
        assertNull(one("SELECT main_photo_id FROM profile.profiles WHERE user_id = '" + a + "'"));
        profiles.setMainPhoto(a, own);
        assertEquals(own.toString(), one("SELECT main_photo_id FROM profile.profiles WHERE user_id = '" + a + "'"));
        // save() lässt das Foto stehen.
        profiles.save(a, input("Neu", false));
        assertEquals(own.toString(), one("SELECT main_photo_id FROM profile.profiles WHERE user_id = '" + a + "'"));
        profiles.setMainPhoto(a, null);
        assertNull(one("SELECT main_photo_id FROM profile.profiles WHERE user_id = '" + a + "'"));
        // Wird die Datei gelöscht, bleibt das Profil ohne Foto.
        profiles.setMainPhoto(a, own);
        exec("DELETE FROM media.files WHERE id = '" + own + "'");
        assertNull(one("SELECT main_photo_id FROM profile.profiles WHERE user_id = '" + a + "'"));
    }

    // ---- DSGVO ----

    private static Map<String, String> unzip(byte[] zip) throws Exception {
        Map<String, String> out = new HashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                out.put(e.getName(), new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    @Test
    void gdprExportContainsOwnDataOnly() throws Exception {
        UUID a = person(48.123456, 16.654321, true);
        UUID b = person(LAT, LON, true);
        exec("INSERT INTO legal.documents (kind) VALUES ('art9_health')");
        profiles.saveSensitive(a, "health", "Allergie", true);
        profiles.setInterests(a, Set.of("music"));
        GdprService gdpr = probe.ctx.get().port(GdprService.class);
        Map<String, String> zip = unzip(gdpr.export(a));
        assertTrue(zip.containsKey("profile.json"), zip.keySet().toString());
        JsonNode j = JSON.readTree(zip.get("profile.json"));
        assertEquals("P" + a.toString().substring(0, 4), j.get("profile").get("display_name").asText());
        assertEquals("Allergie", j.get("sensitive").get("health").asText());
        assertEquals(48.123456, j.get("sensitive").get("lat").asDouble());
        assertEquals(16.654321, j.get("sensitive").get("lon").asDouble());
        assertEquals(TODAY().minusYears(30).toString(), j.get("sensitive").get("birth_date").asText());
        assertEquals("music", j.get("interests").get(0).asText());
        assertFalse(zip.get("profile.json").contains(b.toString()));
        assertFalse(zip.get("profile.json").contains("P" + b.toString().substring(0, 4)));
    }

    private void deleteAndWait(UUID u) throws Exception {
        GdprService gdpr = probe.ctx.get().port(GdprService.class);
        UUID req = gdpr.requestDelete(u, DeleteOptions.defaults());
        assertNotNull(req);
        long end = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < end
                && !"done".equals(one("SELECT status FROM kernel.gdpr_requests WHERE id = '" + req + "'"))) {
            Thread.sleep(100);
        }
        assertEquals("done", one("SELECT status FROM kernel.gdpr_requests WHERE id = '" + req + "'"));
    }

    @Test
    void gdprDeleteAnonymizesIdempotentlyAndKeepsOthers() throws Exception {
        exec("INSERT INTO legal.documents (kind) VALUES ('art9_health')");
        UUID a = person(LAT, LON, true);
        UUID b = person(LAT, LON, true);
        profiles.saveSensitive(a, "health", "Allergie", true);
        profiles.setInterests(a, Set.of("music"));
        profiles.setInterests(b, Set.of("music"));
        deleteAndWait(a);
        // Hülle: Zeilen bleiben (Standort-Limit), alles Persönliche ist weg.
        assertEquals("-", one("SELECT display_name FROM profile.profiles WHERE user_id = '" + a + "'"));
        assertEquals("f", one("SELECT is_published FROM profile.profiles WHERE user_id = '" + a + "'"));
        assertNull(one("SELECT bio FROM profile.profiles WHERE user_id = '" + a + "'"));
        assertNull(one("SELECT city FROM profile.profiles WHERE user_id = '" + a + "'"));
        for (String col : List.of("birth_date", "lat", "lon", "orientation", "religion", "health")) {
            assertNull(sensitiveColumn(a, col), col);
        }
        assertNotNull(sensitiveColumn(a, "location_changed_at"), "Zeitstempel bleibt");
        assertEquals("0", one("SELECT count(*) FROM profile.user_interests WHERE user_id = '" + a + "'"));
        assertEquals("1", one("SELECT count(*) FROM profile.user_interests WHERE user_id = '" + b + "'"));
        assertEquals("1", one("SELECT count(*) FROM profile.sensitive WHERE user_id = '" + b + "' AND lat IS NOT NULL"));
        // Zweiter Lauf: kein Fehler, kein Unterschied.
        ProfileGdpr hook = new ProfileGdpr(crypto().fields());
        kernelTx(a, hook);
        kernelTx(a, hook);
        assertEquals("-", one("SELECT display_name FROM profile.profiles WHERE user_id = '" + a + "'"));
        assertEquals("Wien", one("SELECT city FROM profile.profiles WHERE user_id = '" + b + "'"));
    }

    @Test
    void roleProfileCanNeverDeleteProfilesOrSensitive() throws Exception {
        UUID a = person(LAT, LON, true);
        try (Connection c = asProfile(a); Statement s = c.createStatement()) {
            assertThrows(SQLException.class, () -> s.executeUpdate("DELETE FROM profile.profiles WHERE user_id = '" + a + "'"));
        }
        try (Connection c = asProfile(a); Statement s = c.createStatement()) {
            assertThrows(SQLException.class, () -> s.executeUpdate("DELETE FROM profile.sensitive WHERE user_id = '" + a + "'"));
        }
        try (Connection c = asProfile(a); Statement s = c.createStatement()) {
            assertThrows(SQLException.class, () -> s.executeUpdate(
                    "UPDATE profile.sensitive SET location_changed_at = now() - interval '1 day' WHERE user_id = '" + a + "'"));
        }
        assertEquals("1", one("SELECT count(*) FROM profile.sensitive WHERE user_id = '" + a + "'"));
    }

    @Test
    void locationLimitSurvivesGdprDelete() throws Exception {
        UUID a = person(LAT, LON, true);
        deleteAndWait(a);
        // Der Zeitstempel blieb stehen: ein neuer Standort innerhalb von 10 Minuten wird abgelehnt.
        assertApi(429, "profile.location_rate_limited", () -> profiles.saveLocation(a, 10, 10));
        exec("UPDATE profile.sensitive SET location_changed_at = now() - interval '11 minutes' WHERE user_id = '" + a + "'");
        profiles.saveLocation(a, 10, 10);
    }

    @Test
    void locationTriggerIgnoresCallerTimestampAndClearingKeepsIt() throws Exception {
        UUID a = person(LAT, LON, false);
        String t0 = one("SELECT location_changed_at FROM profile.sensitive WHERE user_id = '" + a + "'");
        assertNotNull(t0);
        // Auch per SQL (Superuser) bleibt das Limit: Standortwechsel innerhalb von 10 Minuten scheitert mit YB030.
        SQLException e = assertThrows(SQLException.class,
                () -> exec("UPDATE profile.sensitive SET lat = 1, lon = 1 WHERE user_id = '" + a + "'"));
        assertEquals("YB030", e.getSQLState());
        exec("UPDATE profile.sensitive SET location_changed_at = now() - interval '1 hour' WHERE user_id = '" + a + "'");
        // Der mitgeschickte Zeitstempel zählt nicht, der Trigger setzt now().
        exec("UPDATE profile.sensitive SET lat = 1, lon = 1, location_changed_at = now() - interval '1 year' WHERE user_id = '" + a + "'");
        assertEquals("1", one("SELECT count(*) FROM profile.sensitive WHERE user_id = '" + a
                + "' AND location_changed_at > now() - interval '1 minute'"));
        // Leeren ist erlaubt und ändert den Zeitstempel nicht, Neusetzen danach bleibt gesperrt.
        exec("UPDATE profile.sensitive SET lat = NULL, lon = NULL WHERE user_id = '" + a + "'");
        assertEquals("1", one("SELECT count(*) FROM profile.sensitive WHERE user_id = '" + a
                + "' AND location_changed_at > now() - interval '1 minute'"));
        assertApi(429, "profile.location_rate_limited", () -> profiles.saveLocation(a, 2, 2));
    }

    private void kernelTx(UUID user, ProfileGdpr hook) {
        try (Connection c = module("profile")) {
            c.setAutoCommit(false);
            try (PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', ?, true)")) {
                p.setString(1, user.toString());
                p.execute();
            }
            hook.delete(user, DeleteOptions.defaults(), c);
            c.commit();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- Raster, Viewer, Sperren, 18+, Verschlüsselung ----

    /** Standort per SQL setzen und das 10-Minuten-Limit vorher zurückdrehen (Test-Hilfe, Superuser). */
    private static void moveTo(UUID u, double lat, double lon) throws Exception {
        exec("UPDATE profile.sensitive SET location_changed_at = now() - interval '1 hour' WHERE user_id = '" + u + "'");
        exec("UPDATE profile.sensitive SET lat = " + lat + ", lon = " + lon + " WHERE user_id = '" + u + "'");
    }

    /** Länge einer Rasterzelle in Grad Länge auf der Breite {@code lat} (wie profile.snap). */
    private static double lonStep(double lat) {
        double slat = (Math.floor(lat / 0.05) + 0.5) * 0.05;
        return 0.05 / Math.cos(Math.toRadians(Math.min(Math.abs(slat), 89.9)));
    }

    private static double lonCenter(double lat, double lon) {
        double step = lonStep(lat);
        return (Math.floor(lon / step) + 0.5) * step;
    }

    @Test
    void nearbyDistanceDoesNotRefineBelowCellSize() throws Exception {
        // Ziel zwei Zellen nördlich des Viewers, jeweils im Zellmittelpunkt plus Versatz innerhalb der Zelle.
        double targetLat = LAT + 0.10;
        double targetLon = lonCenter(targetLat, LON);
        double viewerLon = lonCenter(LAT, LON);
        UUID target = person(targetLat, targetLon, true);
        List<UUID> viewers = new ArrayList<>();
        double[][] viewerOffsets = {{0, 0}, {0.02, 0.3}, {-0.02, -0.3}, {0.02, -0.3}, {-0.02, 0.3}, {0.01, 0}};
        for (double[] o : viewerOffsets) {
            viewers.add(person(LAT + o[0], viewerLon + o[1] * lonStep(LAT), true));
        }
        double[][] targetOffsets = {{0, 0}, {0.02, 0.3}, {-0.02, -0.3}, {1 * DEG_PER_KM, 0}, {0, 1 * DEG_PER_KM}};
        Set<Integer> seen = new java.util.HashSet<>();
        for (double[] t : targetOffsets) {
            moveTo(target, targetLat + t[0], targetLon + t[1] * (Math.abs(t[1]) > 0.1 ? lonStep(targetLat) : 1));
            for (UUID v : viewers) {
                List<Near> n = nearby(v, 100).stream().filter(x -> x.user().equals(target)).toList();
                assertEquals(1, n.size());
                seen.add(n.get(0).km());
            }
        }
        assertEquals(1, seen.size(), "gleiche Stufe für jede Position innerhalb der Zellen: " + seen);
        assertEquals(15, seen.iterator().next(), "zwei Zellen = 11,1 km = Stufe 15");
    }

    @Test
    void nearbyNeedsAQualifiedViewer() throws Exception {
        UUID other = north(2, true);
        assertEquals(List.of(other), ids(nearby(person(LAT, LON, true), 50)));
        // nicht veröffentlicht
        assertEquals(List.of(), nearby(person(LAT, LON, false), 50));
        // gelöscht, Löschung beantragt, gesperrt
        UUID deleted = person(LAT, LON, true);
        exec("UPDATE auth.users SET deleted_at = now() WHERE id = '" + deleted + "'");
        UUID requested = person(LAT, LON, true);
        exec("UPDATE auth.users SET delete_requested_at = now() WHERE id = '" + requested + "'");
        UUID banned = person(LAT, LON, true);
        exec("UPDATE auth.users SET banned_until = now() + interval '1 day' WHERE id = '" + banned + "'");
        for (UUID v : List.of(deleted, requested, banned)) {
            assertEquals(List.of(), nearby(v, 50), v.toString());
        }
        // Eine abgelaufene Sperre zählt nicht.
        UUID expired = person(LAT, LON, true);
        exec("UPDATE auth.users SET banned_until = now() - interval '1 day' WHERE id = '" + expired + "'");
        assertFalse(nearby(expired, 50).isEmpty());
        // Minderjähriger Viewer (Altbestand per SQL ohne Trigger).
        UUID minor = person(LAT, LON, true);
        try (Connection c = superuser(); Statement st = c.createStatement()) {
            st.execute("SET session_replication_role = replica");
            st.execute("UPDATE profile.sensitive SET birth_date = current_date - interval '17 years' WHERE user_id = '" + minor + "'");
        }
        assertEquals(List.of(), nearby(minor, 50));
    }

    @Test
    void bannedUsersAreHiddenInNearbyCardAndInterestsOf() throws Exception {
        UUID viewer = person(LAT, LON, true);
        UUID banned = north(1, true);
        UUID ok = north(1, true);
        profiles.setInterests(banned, Set.of("music"));
        profiles.setInterests(ok, Set.of("music"));
        exec("UPDATE auth.users SET banned_until = now() + interval '1 day' WHERE id = '" + banned + "'");
        assertEquals(List.of(ok), ids(nearby(viewer, 50)));
        assertEquals("0", one("SELECT count(*) FROM profile.card WHERE user_id = '" + banned + "'"));
        assertEquals("1", one("SELECT count(*) FROM profile.card WHERE user_id = '" + ok + "'"));
        assertNull(one("SELECT profile.interests_of('" + banned + "')"));
        assertNotNull(one("SELECT profile.interests_of('" + ok + "')"));
        exec("UPDATE auth.users SET banned_until = now() - interval '1 minute' WHERE id = '" + banned + "'");
        assertEquals("1", one("SELECT count(*) FROM profile.card WHERE user_id = '" + banned + "'"));
    }

    @Test
    void publishedProfileKeepsAnAdultBirthDate() throws Exception {
        UUID u = person(LAT, LON, true);
        assertThrows(SQLException.class, () -> exec(
                "UPDATE profile.sensitive SET birth_date = current_date - interval '17 years' WHERE user_id = '" + u + "'"));
        assertThrows(SQLException.class, () -> exec("UPDATE profile.sensitive SET birth_date = NULL WHERE user_id = '" + u + "'"));
        exec("UPDATE profile.sensitive SET birth_date = current_date - interval '19 years' WHERE user_id = '" + u + "'");
        // Unveröffentlicht ist es nicht die Aufgabe des Triggers (Java prüft trotzdem).
        UUID v = person(LAT, LON, false);
        exec("UPDATE profile.sensitive SET birth_date = NULL WHERE user_id = '" + v + "'");
    }

    @Test
    void cardHidesMinorsAndMissingBirthDates() throws Exception {
        UUID adult = person(LAT, LON, true);
        UUID minor = person(LAT, LON, true);
        UUID noBirth = person(LAT, LON, true);
        try (Connection c = superuser(); Statement st = c.createStatement()) {
            st.execute("SET session_replication_role = replica");
            st.execute("UPDATE profile.sensitive SET birth_date = current_date - interval '17 years' WHERE user_id = '" + minor + "'");
            st.execute("UPDATE profile.sensitive SET birth_date = NULL WHERE user_id = '" + noBirth + "'");
        }
        assertEquals("1", one("SELECT count(*) FROM profile.card WHERE user_id = '" + adult + "'"));
        assertEquals("0", one("SELECT count(*) FROM profile.card WHERE user_id IN ('" + minor + "', '" + noBirth + "')"));
    }

    @Test
    void art9ColumnsHoldNoPlaintext() throws Exception {
        UUID u = person(LAT, LON, false);
        exec("INSERT INTO legal.documents (kind) VALUES ('art9_orientation'), ('art9_religion'), ('art9_health')");
        for (String f : List.of("orientation", "religion", "health")) {
            profiles.saveSensitive(u, f, "KLARTEXT-" + f, true);
        }
        try (Connection c = superuser(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT orientation, religion, health, sensitive::text FROM profile.sensitive sensitive WHERE user_id = '" + u + "'")) {
            assertTrue(rs.next());
            for (int i = 1; i <= 3; i++) {
                String raw = new String(rs.getBytes(i), java.nio.charset.StandardCharsets.ISO_8859_1);
                assertFalse(raw.contains("KLARTEXT"), "Spalte " + i);
            }
            assertFalse(rs.getString(4).contains("KLARTEXT"));
        }
        // Falsche AAD (anderes Feld, anderer User) entschlüsselt nicht.
        byte[] raw;
        try (Connection c = superuser(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT health FROM profile.sensitive WHERE user_id = '" + u + "'")) {
            rs.next();
            raw = rs.getBytes(1);
        }
        assertThrows(RuntimeException.class, () -> crypto().fields().decrypt(raw, "profile.sensitive.religion:" + u));
        assertEquals("KLARTEXT-health", sensitiveColumn(u, "health"));
    }
}
