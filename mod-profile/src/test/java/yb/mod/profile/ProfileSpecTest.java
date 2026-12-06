package yb.mod.profile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yb.kernel.Kernel;
import yb.kernel.PostgresTest;
import yb.kernel.TestKernel;
import yb.kernel.config.TenantConfig;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.GdprService;
import yb.kernel.http.ApiError;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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

/** Schema, RLS, nearby, card, Standort-Limit, Art. 9, Hauptfoto und DSGVO des Moduls profile (Vertrag PR A, Handoff 15). */
class ProfileSpecTest extends PostgresTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** Ein Breitengrad in km im Erdmodell von earthdistance (Radius 6378168 m). */
    private static final double KM_PER_DEG = 111.32;
    private static final double LAT0 = 48.0;
    private static final double LON0 = 16.0;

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
    ProfileModule profile;
    Profiles profiles;

    @BeforeEach
    void setUp() throws Exception {
        resetDb();
        probe = new Probe();
        profile = new ProfileModule();
        TenantConfig t = tenant("dev", List.of("auth", "media", "legal", "profile", "probe"));
        kernel = TestKernel.start(t, secrets(), crypto(), null,
                List.<Module>of(new StubAuth(), new StubMedia(), new StubLegal(), new StubSecurity(), profile, probe));
        profiles = profile.profiles();
        assertNotNull(profiles);
    }

    @AfterEach
    void tearDown() {
        if (kernel != null) {
            kernel.stop();
        }
    }

    // ---- Helfer (Superuser) ----

    private static void exec(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String one(String sql) throws Exception {
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            if (!rs.next()) {
                return null;
            }
            Object o = rs.getObject(1);
            return o == null ? null : o.toString();   // Boolean als "true"/"false", nicht pgjdbcs "t"/"f"
        }
    }

    private static long count(String sql) throws Exception {
        return Long.parseLong(one(sql));
    }

    private static UUID user() throws Exception {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO auth.users (id, handle) VALUES ('" + id + "', 'u" + id.toString().substring(0, 8) + "')");
        return id;
    }

    private static ProfileInput input(String name, boolean published) {
        return new ProfileInput(name, null, null, null, null, null, null, published);
    }

    private static String num(Double d) {
        return d == null ? "NULL" : d.toString();
    }

    /** Legt Profil und sensitive-Zeile per Superuser an (umgeht RLS und API-Prüfungen). */
    private static void seed(UUID u, boolean published, LocalDate birth, Double lat, Double lon) throws Exception {
        // Fixture als Superuser ohne Trigger: so lassen sich auch Altbestände (veröffentlicht, aber minderjährig
        // oder ohne Geburtsdatum) anlegen, die die API und der Trigger heute verhindern.
        try (Connection c = superuser(); Statement st = c.createStatement()) {
            st.execute("SET session_replication_role = replica");
            st.execute("INSERT INTO profile.profiles (user_id, display_name, is_published) VALUES ('" + u + "', 'N"
                    + u.toString().substring(0, 4) + "', " + published + ")");
            st.execute("INSERT INTO profile.sensitive (user_id, birth_date, lat, lon) VALUES ('" + u + "', "
                    + (birth == null ? "NULL" : "'" + birth + "'") + ", " + num(lat) + ", " + num(lon) + ")");
        }
    }

    private static LocalDate adult() {
        return LocalDate.now().minusYears(30);
    }

    private static double lat(double km) {
        return LAT0 + km / KM_PER_DEG;
    }

    private record Row(UUID user, int distance, int age, Integer[] interests) {}

    private static List<Row> nearby(UUID viewer, int radius) throws Exception {
        try (Connection c = superuser(); PreparedStatement p = c.prepareStatement(
                "SELECT * FROM profile.nearby(?::uuid, ?::integer)")) {
            p.setObject(1, viewer);
            p.setInt(2, radius);
            List<Row> rows = new ArrayList<>();
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    Integer[] ints = null;
                    if (rs.getArray(4) != null) {
                        Object[] arr = (Object[]) rs.getArray(4).getArray();
                        ints = new Integer[arr.length];
                        for (int i = 0; i < arr.length; i++) {
                            ints[i] = ((Number) arr[i]).intValue();
                        }
                    }
                    rows.add(new Row(rs.getObject(1, UUID.class), rs.getInt(2), rs.getInt(3), ints));
                }
            }
            return rows;
        }
    }

    private static Connection asProfile(UUID appUser) throws SQLException {
        Connection c = module("profile");
        try (PreparedStatement p = c.prepareStatement("SELECT set_config('app.user_id', ?, false)")) {
            p.setString(1, appUser.toString());
            p.execute();
        }
        return c;
    }

    private static void assertApi(int status, String code, org.junit.jupiter.api.function.Executable r) {
        ApiError e = assertThrows(ApiError.class, r);
        assertEquals(status, e.status());
        assertEquals(code, e.code());
    }

    // ---- RLS ----

    @Test
    void rlsHidesForeignSensitiveRows() throws Exception {
        UUID a = user();
        UUID b = user();
        seed(a, true, adult(), 48.0, 16.0);
        seed(b, true, adult(), 49.0, 17.0);
        exec("UPDATE profile.sensitive SET orientation = decode('0102', 'hex') WHERE user_id = '" + b + "'");
        try (Connection c = asProfile(a); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT count(*) FROM profile.sensitive WHERE user_id = '" + b + "'")) {
                rs.next();
                assertEquals(0, rs.getLong(1));
            }
            try (ResultSet rs = s.executeQuery("SELECT count(*) FROM profile.sensitive")) {
                rs.next();
                assertEquals(1, rs.getLong(1), "nur die eigene Zeile sichtbar");
            }
            assertEquals(0, s.executeUpdate("UPDATE profile.sensitive SET orientation = decode('0a0b', 'hex') WHERE user_id = '" + b + "'"));
            assertEquals(1, s.executeUpdate("UPDATE profile.sensitive SET orientation = decode('0a0b', 'hex') WHERE user_id = '" + a + "'"));
        }
        // Loeschen ist fuer die Rolle profile gar nicht erlaubt (Standort-Limit), also Fehler statt 0 Zeilen.
        try (Connection c = asProfile(a); Statement s = c.createStatement()) {
            assertThrows(SQLException.class, () -> s.executeUpdate("DELETE FROM profile.sensitive WHERE user_id = '" + b + "'"));
        }
        assertEquals("0102", one("SELECT encode(orientation, 'hex') FROM profile.sensitive WHERE user_id = '" + b + "'"));
        assertEquals("0a0b", one("SELECT encode(orientation, 'hex') FROM profile.sensitive WHERE user_id = '" + a + "'"));
    }

    @Test
    void rlsBlocksInsertForForeignUserId() throws Exception {
        UUID a = user();
        UUID c0 = user();
        seed(a, true, adult(), 48.0, 16.0);
        exec("INSERT INTO profile.profiles (user_id, display_name) VALUES ('" + c0 + "', 'C')");
        try (Connection c = asProfile(a); Statement s = c.createStatement()) {
            assertThrows(SQLException.class,
                    () -> s.executeUpdate("INSERT INTO profile.sensitive (user_id, lat, lon) VALUES ('" + c0 + "', 1, 1)"));
        }
        assertEquals(0, count("SELECT count(*) FROM profile.sensitive WHERE user_id = '" + c0 + "'"));
        UUID d = user();
        exec("INSERT INTO profile.profiles (user_id, display_name) VALUES ('" + d + "', 'D')");
        try (Connection c = asProfile(d); Statement s = c.createStatement()) {
            assertEquals(1, s.executeUpdate("INSERT INTO profile.sensitive (user_id, lat, lon) VALUES ('" + d + "', 1, 1)"));
        }
    }

    @Test
    void rlsIsForcedAndEnabled() throws Exception {
        assertEquals("true", one("SELECT relrowsecurity FROM pg_class WHERE oid = 'profile.sensitive'::regclass"));
        assertEquals("true", one("SELECT relforcerowsecurity FROM pg_class WHERE oid = 'profile.sensitive'::regclass"));
    }

    // ---- nearby ----

    @Test
    void nearbyColumnsExactlyAndNoCoordinates() throws Exception {
        UUID viewer = user();
        UUID other = user();
        seed(viewer, true, adult(), LAT0, LON0);
        seed(other, true, adult(), lat(1), LON0);
        try (Connection c = superuser(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT * FROM profile.nearby('" + viewer + "'::uuid, 50)")) {
            ResultSetMetaData m = rs.getMetaData();
            assertEquals(4, m.getColumnCount());
            assertEquals("user_id", m.getColumnName(1));
            assertEquals("distance_km", m.getColumnName(2));
            assertEquals("age", m.getColumnName(3));
            assertEquals("interests", m.getColumnName(4));
            assertEquals("int4", m.getColumnTypeName(2));
            assertEquals("int4", m.getColumnTypeName(3));
            assertEquals("_int2", m.getColumnTypeName(4));
        }
    }

    /** Mittelpunkt der Rasterzelle (0,05 Grad) um LAT0 = 48.0, die Zelle 48,00 bis 48,05. */
    private static final double CELL0 = 48.025;
    private static final double CELL = 0.05;

    @Test
    void nearbyDistanceSteps() throws Exception {
        // nearby rechnet mit Zellmittelpunkten (0,05 Grad = rund 5,57 km): Verschiebungen innerhalb der Zelle aendern
        // nichts, jede Zelle weiter nach Norden sind 5,57 km mehr (1 Zelle -> 10, 2 -> 15, 3 -> 20).
        UUID viewer = user();
        seed(viewer, true, adult(), CELL0, LON0);
        UUID same = user();
        UUID km1 = user();
        UUID inCell = user();
        UUID cell1 = user();
        UUID cell1b = user();
        UUID cell2 = user();
        UUID cell3 = user();
        seed(same, true, adult(), CELL0, LON0);
        seed(km1, true, adult(), CELL0 + 1 / KM_PER_DEG, LON0);
        seed(inCell, true, adult(), CELL0 + 0.02, LON0);
        seed(cell1, true, adult(), CELL0 + CELL, LON0);
        seed(cell1b, true, adult(), CELL0 + CELL + 0.02, LON0);
        seed(cell2, true, adult(), CELL0 + 2 * CELL, LON0);
        seed(cell3, true, adult(), CELL0 + 3 * CELL, LON0);

        Map<UUID, Integer> got = new HashMap<>();
        List<Row> rows = nearby(viewer, 100);
        for (Row r : rows) {
            got.put(r.user(), r.distance());
        }
        assertEquals(7, got.size());
        assertEquals(5, got.get(same), "0 km -> mindestens 5");
        assertEquals(5, got.get(km1), "1 km, gleiche Zelle -> 5");
        assertEquals(5, got.get(inCell), "gleiche Zelle -> 5");
        assertEquals(10, got.get(cell1), "1 Zelle = 5,6 km -> 10");
        assertEquals(10, got.get(cell1b), "1 Zelle, anderer Punkt in der Zelle -> 10");
        assertEquals(15, got.get(cell2), "2 Zellen = 11,1 km -> 15");
        assertEquals(20, got.get(cell3), "3 Zellen = 16,7 km -> 20");
        for (int i = 1; i < rows.size(); i++) {
            Row p = rows.get(i - 1);
            Row q = rows.get(i);
            assertTrue(p.distance() < q.distance()
                    || (p.distance() == q.distance() && p.user().toString().compareTo(q.user().toString()) <= 0), "Sortierung");   // Postgres ordnet uuid byteweise (= Hex-Text), Javas compareTo vorzeichenbehaftet
        }
    }

    @Test
    void nearbyRadiusLimitsResults() throws Exception {
        UUID viewer = user();
        UUID close = user();
        UUID far = user();
        seed(viewer, true, adult(), LAT0, LON0);
        seed(close, true, adult(), lat(3), LON0);
        seed(far, true, adult(), lat(30), LON0);
        List<Row> r = nearby(viewer, 10);
        assertEquals(1, r.size());
        assertEquals(close, r.get(0).user());
        assertEquals(2, nearby(viewer, 500).size());
    }

    @Test
    void nearbyExcludesViewerMinorsUnpublishedAndDeleted() throws Exception {
        UUID viewer = user();
        UUID ok = user();
        UUID minor = user();
        UUID unpublished = user();
        UUID deleted = user();
        UUID delRequested = user();
        UUID noLocation = user();
        UUID noBirth = user();
        seed(viewer, true, adult(), LAT0, LON0);
        seed(ok, true, adult(), lat(2), LON0);
        seed(minor, true, LocalDate.now().minusYears(17), lat(2), LON0);
        seed(unpublished, false, adult(), lat(2), LON0);
        seed(deleted, true, adult(), lat(2), LON0);
        seed(delRequested, true, adult(), lat(2), LON0);
        seed(noLocation, true, adult(), null, null);
        seed(noBirth, true, null, lat(2), LON0);
        exec("UPDATE auth.users SET deleted_at = now() WHERE id = '" + deleted + "'");
        exec("UPDATE auth.users SET delete_requested_at = now() WHERE id = '" + delRequested + "'");
        List<Row> rows = nearby(viewer, 50);
        assertEquals(1, rows.size(), rows.toString());
        assertEquals(ok, rows.get(0).user());
    }

    @Test
    void nearbyAgeIsFullYearsAndAtLeast18() throws Exception {
        UUID viewer = user();
        UUID exactly18 = user();
        UUID almost18 = user();
        seed(viewer, true, adult(), LAT0, LON0);
        seed(exactly18, true, LocalDate.now().minusYears(18), lat(2), LON0);
        seed(almost18, true, LocalDate.now().minusYears(18).plusDays(1), lat(2), LON0);
        List<Row> rows = nearby(viewer, 50);
        assertEquals(1, rows.size());
        assertEquals(exactly18, rows.get(0).user());
        assertEquals(18, rows.get(0).age());
    }

    @Test
    void nearbyEmptyWithoutViewerLocation() throws Exception {
        UUID viewer = user();
        UUID other = user();
        seed(viewer, true, adult(), null, null);
        seed(other, true, adult(), lat(1), LON0);
        assertTrue(nearby(viewer, 50).isEmpty());
        assertTrue(nearby(UUID.randomUUID(), 50).isEmpty());
    }

    @Test
    void nearbyRadiusBoundsAreChecked() throws Exception {
        UUID viewer = user();
        seed(viewer, true, adult(), LAT0, LON0);
        assertThrows(SQLException.class, () -> nearby(viewer, 0));
        assertThrows(SQLException.class, () -> nearby(viewer, 4), "kleinste Stufe ist 5");
        assertThrows(SQLException.class, () -> nearby(viewer, 501));
        assertThrows(SQLException.class, () -> nearby(viewer, -1));
        nearby(viewer, 5);
        nearby(viewer, 500);
    }

    @Test
    void nearbyReturnsInterestsOfListedUsers() throws Exception {
        UUID viewer = user();
        UUID other = user();
        seed(viewer, true, adult(), LAT0, LON0);
        seed(other, true, adult(), lat(2), LON0);
        List<String> slugs = slugs(2);
        profiles.setInterests(other, Set.copyOf(slugs));
        List<Row> rows = nearby(viewer, 50);
        assertEquals(1, rows.size());
        Set<Integer> expected = new HashSet<>();
        for (String s : slugs) {
            expected.add(Integer.parseInt(one("SELECT id FROM profile.interests WHERE slug = '" + s + "'")));
        }
        assertEquals(expected, Set.of(rows.get(0).interests()));
    }

    private static List<String> slugs(int n) throws Exception {
        List<String> out = new ArrayList<>();
        try (Connection c = superuser(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT slug FROM profile.interests ORDER BY id LIMIT " + n)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        assertEquals(n, out.size());
        return out;
    }

    // ---- Standort ----

    @Test
    void locationChangeIsRateLimitedAndStoredUnrounded() throws Exception {
        UUID a = user();
        profiles.save(a, input("Anna", false));
        profiles.saveLocation(a, 48.123456789, 16.987654321);
        assertEquals(48.123456789, Double.parseDouble(one("SELECT lat FROM profile.sensitive WHERE user_id = '" + a + "'")));
        assertEquals(16.987654321, Double.parseDouble(one("SELECT lon FROM profile.sensitive WHERE user_id = '" + a + "'")));
        assertNotNull(one("SELECT location_changed_at FROM profile.sensitive WHERE user_id = '" + a + "'"));
        assertApi(429, "profile.location_rate_limited", () -> profiles.saveLocation(a, 40.0, 10.0));
        assertEquals(48.123456789, Double.parseDouble(one("SELECT lat FROM profile.sensitive WHERE user_id = '" + a + "'")));
        exec("UPDATE profile.sensitive SET location_changed_at = now() - interval '11 minutes' WHERE user_id = '" + a + "'");
        profiles.saveLocation(a, 40.5, 10.5);
        assertEquals(40.5, Double.parseDouble(one("SELECT lat FROM profile.sensitive WHERE user_id = '" + a + "'")));
        assertApi(429, "profile.location_rate_limited", () -> profiles.saveLocation(a, 41.0, 11.0));
    }

    @Test
    void locationOutOfRangeIsRejected() throws Exception {
        UUID a = user();
        profiles.save(a, input("Anna", false));
        assertApi(400, "profile.invalid", () -> profiles.saveLocation(a, 90.5, 0));
        assertApi(400, "profile.invalid", () -> profiles.saveLocation(a, -91, 0));
        assertApi(400, "profile.invalid", () -> profiles.saveLocation(a, 0, 180.5));
        assertApi(400, "profile.invalid", () -> profiles.saveLocation(a, 0, -181));
    }

    // ---- Art. 9 ----

    /** Konfigurationstabelle des StubLegal: Tabelle im Schema legal mit Spalte kind und ohne User-Spalte. */
    private static String configTable() throws Exception {
        return one("""
                SELECT c.table_name FROM information_schema.columns c
                WHERE c.table_schema = 'legal' AND c.column_name = 'kind'
                  AND NOT EXISTS (SELECT 1 FROM information_schema.columns u WHERE u.table_schema = 'legal'
                      AND u.table_name = c.table_name AND u.column_name LIKE '%user%')
                  AND c.table_name IN (SELECT table_name FROM information_schema.tables WHERE table_schema = 'legal'
                      AND table_type = 'BASE TABLE')
                ORDER BY c.table_name LIMIT 1""");
    }

    private static void allowArt9(boolean allow) throws Exception {
        String t = configTable();
        assertNotNull(t, "StubLegal braucht eine Tabelle (Schema legal, Spalte kind) fuer die erlaubten Arten");
        exec("DELETE FROM legal." + t + " WHERE kind LIKE 'art9\\_%'");
        if (allow) {
            for (String k : List.of("art9_orientation", "art9_religion", "art9_health")) {
                exec("INSERT INTO legal." + t + " (kind) VALUES ('" + k + "')");
            }
        }
    }

    /** Zählt Zeilen in allen Tabellen des Schemas legal, die Art und User nennen (die Konfiguration nennt keinen User). */
    private static long consentRecords(UUID user, String kind) throws Exception {
        long n = 0;
        List<String> tables = new ArrayList<>();
        try (Connection c = superuser(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema = 'legal' "
                     + "AND table_type = 'BASE TABLE'")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        for (String t : tables) {
            n += count("SELECT count(*) FROM legal.\"" + t + "\" x WHERE x::text LIKE '%" + kind + "%' AND x::text LIKE '%"
                    + user + "%'");
        }
        return n;
    }

    private static String sens(UUID u, String field) throws Exception {
        if (Set.of("orientation", "religion", "health").contains(field)) {
            // Art.-9-Felder liegen als AES-GCM-Ciphertext (AAD profile.sensitive.<feld>:<user>) in der Spalte.
            try (Connection c = superuser(); Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT " + field + " FROM profile.sensitive WHERE user_id = '" + u + "'")) {
                byte[] raw = rs.next() ? rs.getBytes(1) : null;
                return raw == null ? null : new String(crypto().fields().decrypt(raw, "profile.sensitive." + field + ":" + u),
                        StandardCharsets.UTF_8);
            }
        }
        return one("SELECT " + field + " FROM profile.sensitive WHERE user_id = '" + u + "'");
    }

    @Test
    void art9WithoutConsentIsClearedAndNotStored() throws Exception {
        allowArt9(true);
        UUID a = user();
        profiles.save(a, input("Anna", false));
        profiles.saveSensitive(a, "orientation", "hetero", true);
        assertEquals("hetero", sens(a, "orientation"));
        profiles.saveSensitive(a, "orientation", "andere", false);
        assertNull(sens(a, "orientation"), "ohne Consent geleert");
        profiles.saveSensitive(a, "religion", "irgendwas", false);
        assertNull(sens(a, "religion"), "ohne Consent nie gespeichert");
        assertEquals(0, consentRecords(a, "art9_religion"));
    }

    @Test
    void art9WithConsentIsStoredAndRecorded() throws Exception {
        allowArt9(true);
        UUID a = user();
        profiles.save(a, input("Anna", false));
        for (String f : List.of("orientation", "religion", "health")) {
            assertEquals(0, consentRecords(a, "art9_" + f));
            profiles.saveSensitive(a, f, "wert-" + f, true);
            assertEquals("wert-" + f, sens(a, f));
            assertTrue(consentRecords(a, "art9_" + f) >= 1, "Einwilligung art9_" + f + " aufgezeichnet");
        }
    }

    @Test
    void art9WithoutDocumentIsRejected() throws Exception {
        allowArt9(false);
        UUID a = user();
        profiles.save(a, input("Anna", false));
        assertApi(400, "profile.consent_unavailable", () -> profiles.saveSensitive(a, "health", "x", true));
        assertNull(sens(a, "health"));
        assertEquals(0, consentRecords(a, "art9_health"));
    }

    @Test
    void art9RejectsUnknownFieldAndTooLongValue() throws Exception {
        allowArt9(true);
        UUID a = user();
        profiles.save(a, input("Anna", false));
        assertThrows(ApiError.class, () -> profiles.saveSensitive(a, "lat", "1", true));
        assertThrows(ApiError.class, () -> profiles.saveSensitive(a, "orientation", "x".repeat(101), true));
        profiles.saveSensitive(a, "orientation", "x".repeat(100), true);
        assertEquals(100, sens(a, "orientation").length());
    }

    // ---- card ----

    @Test
    void cardShowsOnlyPublishedAndNotDeleted() throws Exception {
        UUID pub = user();
        UUID unpub = user();
        UUID del = user();
        UUID req = user();
        seed(pub, true, adult(), 48.0, 16.0);
        seed(unpub, false, adult(), 48.0, 16.0);
        seed(del, true, adult(), 48.0, 16.0);
        seed(req, true, adult(), 48.0, 16.0);
        exec("UPDATE auth.users SET deleted_at = now() WHERE id = '" + del + "'");
        exec("UPDATE auth.users SET delete_requested_at = now() WHERE id = '" + req + "'");
        exec("UPDATE profile.profiles SET city = 'Wien' WHERE user_id = '" + pub + "'");
        try (Connection c = superuser(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT * FROM profile.card")) {
            ResultSetMetaData m = rs.getMetaData();
            List<String> cols = new ArrayList<>();
            for (int i = 1; i <= m.getColumnCount(); i++) {
                cols.add(m.getColumnName(i));
            }
            assertEquals(List.of("user_id", "display_name", "city", "age", "main_photo_id"), cols);
            assertTrue(rs.next());
            assertEquals(pub, rs.getObject("user_id", UUID.class));
            assertEquals("Wien", rs.getString("city"));
            assertEquals(30, rs.getInt("age"));
            assertFalse(rs.next(), "nur das veroeffentlichte, nicht geloeschte Profil");
        }
    }

    @Test
    void cardIsSecurityBarrier() throws Exception {
        String opts = one("SELECT array_to_string(reloptions, ',') FROM pg_class WHERE oid = 'profile.card'::regclass");
        assertNotNull(opts);
        assertTrue(opts.contains("security_barrier=true"), opts);
    }

    // ---- interests_of ----

    @Test
    void interestsOfOnlyForPublished() throws Exception {
        UUID pub = user();
        UUID unpub = user();
        seed(pub, true, adult(), 48.0, 16.0);
        seed(unpub, false, adult(), 48.0, 16.0);
        List<String> slugs = slugs(2);
        profiles.setInterests(pub, Set.copyOf(slugs));
        profiles.setInterests(unpub, Set.copyOf(slugs));
        try (Connection c = superuser(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT profile.interests_of('" + pub + "'::uuid)")) {
                rs.next();
                assertEquals(2, ((Object[]) rs.getArray(1).getArray()).length);
            }
            try (ResultSet rs = s.executeQuery("SELECT profile.interests_of('" + unpub + "'::uuid)")) {
                rs.next();
                assertNull(rs.getObject(1));
            }
            try (ResultSet rs = s.executeQuery("SELECT profile.interests_of('" + UUID.randomUUID() + "'::uuid)")) {
                rs.next();
                assertNull(rs.getObject(1));
            }
        }
    }

    @Test
    void setInterestsValidates() throws Exception {
        UUID a = user();
        profiles.save(a, input("Anna", false));
        assertThrows(ApiError.class, () -> profiles.setInterests(a, Set.of("gibt_es_nicht")));
        List<String> all = new ArrayList<>();
        try (Connection c = superuser(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT slug FROM profile.interests ORDER BY id")) {
            while (rs.next()) {
                all.add(rs.getString(1));
            }
        }
        assertTrue(all.size() >= 21, "etwa 40 feste Interessen, hier " + all.size());
        assertThrows(ApiError.class, () -> profiles.setInterests(a, new HashSet<>(all.subList(0, 21))));
        profiles.setInterests(a, new HashSet<>(all.subList(0, 20)));
        assertEquals(20, count("SELECT count(*) FROM profile.user_interests WHERE user_id = '" + a + "'"));
        profiles.setInterests(a, Set.of());
        assertEquals(0, count("SELECT count(*) FROM profile.user_interests WHERE user_id = '" + a + "'"));
    }

    // ---- Hauptfoto ----

    /** Legt eine Datei in media.files an; weitere Pflichtspalten des Stubs füllt der Helfer nach Name und Typ. */
    private static UUID file(UUID owner, String purpose) throws Exception {
        UUID id = UUID.randomUUID();
        List<String> cols = new ArrayList<>(List.of("id", "owner_id", "purpose"));
        List<String> vals = new ArrayList<>(List.of("'" + id + "'", "'" + owner + "'", "'" + purpose + "'"));
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery("""
                SELECT column_name, data_type FROM information_schema.columns
                WHERE table_schema = 'media' AND table_name = 'files' AND is_nullable = 'NO' AND column_default IS NULL
                  AND column_name NOT IN ('id', 'owner_id', 'purpose')""")) {
            while (rs.next()) {
                String n = rs.getString(1);
                String t = rs.getString(2);
                cols.add(n);
                vals.add(switch (n) {
                    case "kind" -> "'photo'";
                    case "status" -> "'approved'";
                    default -> t.equals("text") || t.startsWith("character") ? "'" + n + "-" + id + "'"
                            : t.contains("int") || t.equals("numeric") ? "1" : "now()";
                });
            }
        }
        exec("INSERT INTO media.files (" + String.join(", ", cols) + ") VALUES (" + String.join(", ", vals) + ")");
        return id;
    }

    @Test
    void mainPhotoNeedsOwnFileWithProfilePurpose() throws Exception {
        UUID a = user();
        UUID b = user();
        profiles.save(a, input("Anna", false));
        UUID own = file(a, "profile");
        UUID foreign = file(b, "profile");
        UUID wrongPurpose = file(a, "chat");
        assertApi(400, "profile.photo_invalid", () -> profiles.setMainPhoto(a, foreign));
        assertApi(400, "profile.photo_invalid", () -> profiles.setMainPhoto(a, wrongPurpose));
        assertApi(400, "profile.photo_invalid", () -> profiles.setMainPhoto(a, UUID.randomUUID()));
        assertNull(one("SELECT main_photo_id FROM profile.profiles WHERE user_id = '" + a + "'"));
        profiles.setMainPhoto(a, own);
        assertEquals(own.toString(), one("SELECT main_photo_id FROM profile.profiles WHERE user_id = '" + a + "'"));
        profiles.setMainPhoto(a, null);
        assertNull(one("SELECT main_photo_id FROM profile.profiles WHERE user_id = '" + a + "'"));
    }

    @Test
    void methodsOtherThanSaveRequireProfile() throws Exception {
        UUID a = user();
        UUID f = file(a, "profile");
        assertApi(409, "profile.no_profile", () -> profiles.setMainPhoto(a, f));
        assertApi(409, "profile.no_profile", () -> profiles.saveBirthDate(a, adult()));
        assertApi(409, "profile.no_profile", () -> profiles.saveLocation(a, 1, 1));
        assertApi(409, "profile.no_profile", () -> profiles.setInterests(a, Set.of()));
    }

    // ---- Geburtsdatum und Veröffentlichung ----

    @Test
    void birthDateUnder18AndFutureAreRejected() throws Exception {
        UUID a = user();
        profiles.save(a, input("Anna", false));
        assertApi(400, "profile.too_young", () -> profiles.saveBirthDate(a, LocalDate.now().minusYears(18).plusDays(1)));
        assertApi(400, "profile.too_young", () -> profiles.saveBirthDate(a, LocalDate.now().minusYears(10)));
        assertApi(400, "profile.invalid", () -> profiles.saveBirthDate(a, LocalDate.now().plusDays(1)));
        assertNull(sens(a, "birth_date"));
        profiles.saveBirthDate(a, LocalDate.now().minusYears(18));
        assertEquals(LocalDate.now().minusYears(18).toString(), sens(a, "birth_date"));
    }

    @Test
    void publishingNeedsBirthDate() throws Exception {
        UUID a = user();
        assertApi(400, "profile.birth_date_required", () -> profiles.save(a, input("Anna", true)));
        profiles.save(a, input("Anna", false));
        assertApi(400, "profile.birth_date_required", () -> profiles.save(a, input("Anna", true)));
        assertEquals("false", one("SELECT is_published FROM profile.profiles WHERE user_id = '" + a + "'"));
        profiles.saveBirthDate(a, adult());
        profiles.save(a, input("Anna", true));
        assertEquals("true", one("SELECT is_published FROM profile.profiles WHERE user_id = '" + a + "'"));
    }

    @Test
    void saveValidatesTextFields() throws Exception {
        UUID a = user();
        assertApi(400, "profile.invalid", () -> profiles.save(a, input("", false)));
        assertApi(400, "profile.invalid", () -> profiles.save(a, input("   ", false)));
        assertApi(400, "profile.invalid", () -> profiles.save(a, input("x".repeat(51), false)));
        assertApi(400, "profile.invalid", () -> profiles.save(a,
                new ProfileInput("Anna", "c".repeat(101), null, null, null, null, null, false)));
        assertApi(400, "profile.invalid", () -> profiles.save(a,
                new ProfileInput("Anna", null, "b".repeat(2001), null, null, null, null, false)));
        assertApi(400, "profile.invalid", () -> profiles.save(a,
                new ProfileInput("Anna", null, null, null, "m".repeat(501), null, null, false)));
        assertApi(400, "profile.invalid", () -> profiles.save(a,
                new ProfileInput("Anna", null, null, null, null, null, "q".repeat(301), false)));
        assertApi(400, "profile.invalid", () -> profiles.save(a, input("An\u0000na", false)));
        assertApi(400, "profile.invalid", () -> profiles.save(a, input("An\tna", false)));
        assertEquals(0, count("SELECT count(*) FROM profile.profiles WHERE user_id = '" + a + "'"));
        profiles.save(a, new ProfileInput("  " + "x".repeat(50) + "  ", "   ", "zeile1\nzeile2", null, null, null, null, false));
        assertEquals("x".repeat(50), one("SELECT display_name FROM profile.profiles WHERE user_id = '" + a + "'"));
        assertNull(one("SELECT city FROM profile.profiles WHERE user_id = '" + a + "'"));
        assertEquals("zeile1\nzeile2", one("SELECT bio FROM profile.profiles WHERE user_id = '" + a + "'"));
    }

    // ---- Schema ----

    @Test
    void schemaChecksRejectBadCoordinatesAndMismatchedPair() throws Exception {
        UUID a = user();
        exec("INSERT INTO profile.profiles (user_id, display_name) VALUES ('" + a + "', 'A')");
        assertThrows(SQLException.class, () -> exec("INSERT INTO profile.sensitive (user_id, lat, lon) VALUES ('" + a + "', 91, 0)"));
        assertThrows(SQLException.class, () -> exec("INSERT INTO profile.sensitive (user_id, lat, lon) VALUES ('" + a + "', 0, 181)"));
        assertThrows(SQLException.class, () -> exec("INSERT INTO profile.sensitive (user_id, lat, lon) VALUES ('" + a + "', 10, NULL)"));
        assertThrows(SQLException.class, () -> exec("INSERT INTO profile.sensitive (user_id, lat, lon) VALUES ('" + a + "', NULL, 10)"));
        assertThrows(SQLException.class, () -> exec("UPDATE profile.profiles SET display_name = '' WHERE user_id = '" + a + "'"));
    }

    @Test
    void portsAreDeclaredAndGrantedCorrectly() throws Exception {
        assertEquals(Set.of("profile.card", "profile.nearby(uuid, integer)", "profile.interests_of(uuid)", "profile.distance_between(uuid, uuid)"), profile.dbPorts());
        assertEquals("true", one("SELECT prosecdef FROM pg_proc WHERE oid = 'profile.nearby(uuid, integer)'::regprocedure"));
        assertEquals("false", one("SELECT has_function_privilege('public', 'profile.nearby(uuid, integer)', 'EXECUTE')"));
        assertEquals("false", one("SELECT has_function_privilege('public', 'profile.interests_of(uuid)', 'EXECUTE')"));
    }

    // ---- DSGVO ----

    private static Map<String, String> unzip(byte[] zip) throws Exception {
        Map<String, String> entries = new HashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                entries.put(e.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return entries;
    }

    @Test
    void gdprExportContainsOwnDataOnly() throws Exception {
        allowArt9(true);
        UUID a = user();
        UUID b = user();
        profiles.save(a, new ProfileInput("Anna Export", "Graz", "meine bio", null, null, null, null, false));
        profiles.saveBirthDate(a, LocalDate.of(1990, 5, 17));
        profiles.saveLocation(a, 47.0707, 15.4395);
        profiles.saveSensitive(a, "religion", "pastafari", true);
        List<String> slugs = slugs(2);
        profiles.setInterests(a, Set.copyOf(slugs));
        profiles.save(b, new ProfileInput("Bernd Fremd", "Linz", "fremde bio", null, null, null, null, false));
        profiles.saveSensitive(b, "health", "fremd-geheim", true);

        GdprService gdpr = probe.ctx.get().port(GdprService.class);
        Map<String, String> zip = unzip(gdpr.export(a));
        assertTrue(zip.containsKey("profile.json"), zip.keySet().toString());
        String j = zip.get("profile.json");
        JsonNode parsed = JSON.readTree(j);
        assertNotNull(parsed);
        for (String s : List.of("Anna Export", "Graz", "meine bio", "1990-05-17", "47.0707", "15.4395", "pastafari",
                slugs.get(0), slugs.get(1))) {
            assertTrue(j.contains(s), s + " fehlt im Export: " + j);
        }
        for (String s : List.of("Bernd Fremd", "Linz", "fremde bio", "fremd-geheim")) {
            assertFalse(j.contains(s), s + " darf nicht im Export stehen");
        }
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
    void gdprDeleteAnonymizesOwnDataAndIsIdempotent() throws Exception {
        allowArt9(true);
        UUID a = user();
        UUID b = user();
        for (UUID u : List.of(a, b)) {
            profiles.save(u, input("N" + u.toString().substring(0, 4), false));
            profiles.saveLocation(u, 48.0, 16.0);
            profiles.saveSensitive(u, "health", "h", true);
            profiles.setInterests(u, Set.copyOf(slugs(2)));
        }
        deleteAndWait(a);
        // Die Zeilen bleiben als leere Huelle (Schutz des Standort-Limits), alles Persoenliche ist weg.
        assertEquals("-", one("SELECT display_name FROM profile.profiles WHERE user_id = '" + a + "'"));
        assertEquals("false", one("SELECT is_published FROM profile.profiles WHERE user_id = '" + a + "'"));
        assertEquals(1, count("SELECT count(*) FROM profile.sensitive WHERE user_id = '" + a + "'"));
        for (String f : List.of("birth_date", "lat", "lon", "orientation", "religion", "health")) {
            assertNull(sens(a, f), f);
        }
        assertEquals(0, count("SELECT count(*) FROM profile.user_interests WHERE user_id = '" + a + "'"));
        assertEquals("N" + b.toString().substring(0, 4), one("SELECT display_name FROM profile.profiles WHERE user_id = '" + b + "'"));
        assertEquals(1, count("SELECT count(*) FROM profile.sensitive WHERE user_id = '" + b + "' AND lat IS NOT NULL"));
        assertEquals(2, count("SELECT count(*) FROM profile.user_interests WHERE user_id = '" + b + "'"));
        // zweiter Lauf: kein Fehler, keine Wirkung
        deleteAndWait(a);
        assertEquals("-", one("SELECT display_name FROM profile.profiles WHERE user_id = '" + a + "'"));
        assertEquals("N" + b.toString().substring(0, 4), one("SELECT display_name FROM profile.profiles WHERE user_id = '" + b + "'"));
    }
}
