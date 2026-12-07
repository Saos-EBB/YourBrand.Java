package yb.mod.discover;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import yb.kernel.db.DbException;
import yb.kernel.db.ModuleDb;
import yb.kernel.http.ApiError;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Rangliste, Präferenzen, Like und Skip. Die Rangliste kommt aus {@code discover.rank} (DB) und liegt pro Viewer
 * 2 Minuten in Caffeine. Jeder Eintrag wird beim Abholen in einer Abfrage neu geprüft (Skip, Verbindung, Block,
 * Karte), die Caches sind also nur eine Vorauswahl, nie die Entscheidung. Koordinaten kennt dieses Modul nicht:
 * die Entfernung kommt gestuft aus {@code profile.nearby}.
 */
final class Discovery {

    static final int LIST_SIZE = 100;
    static final int MAX_NEXT = 100;

    /** Ein Eintrag der gecachten Rangliste: Entfernung in Stufen und die gemeinsamen Interessen-Ids. */
    record Ranked(UUID userId, int distanceKm, int[] shared, int[] all) {
    }

    private final ModuleDb db;
    private final DiscoverConfig cfg;
    private final boolean security;
    private final Cache<UUID, List<Ranked>> lists = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(2)).maximumSize(10_000).build();
    /** Viewer mit leerer Rangliste (10 s), damit ein User ohne Treffer nicht bei jedem Request neu rankt. */
    private final Cache<UUID, Boolean> empties = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(10)).maximumSize(10_000).build();
    /** Aktionen pro User und Stunde, pro JVM. Caffeine kann bei Last verdrängen (dann beginnt das Fenster neu). */
    private final Cache<UUID, AtomicInteger> actions = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofHours(1)).maximumSize(100_000).build();

    /** Treffer-Marker (me > other) nach einem Like mit Ergebnis accepted, 10 min. */
    private final Cache<String, Boolean> matches = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(10)).maximumSize(100_000).build();

    Discovery(ModuleDb db, DiscoverConfig cfg, boolean security) {
        this.db = db;
        this.cfg = cfg;
        this.security = security;
    }

    // ---- Rangliste ----

    /**
     * Die ersten {@code n} gültigen Vorschläge (höchstens 100) in Rangfolge. Ändert nichts, Like und Skip entfernen sie.
     * Ohne eigene Karte des Viewers ist die Liste leer. Leere Ranglisten werden 10 s gemerkt (kein Ranking pro Request),
     * danach wird neu gerankt. Hat die Neuprüfung eine gecachte, nicht leere Liste ganz geleert, wird einmal frisch gerankt.
     */
    List<Candidate> next(UUID viewer, int n) {
        if (viewer == null) {
            throw new IllegalArgumentException("viewer fehlt");
        }
        if (n < 1) {
            return List.of();
        }
        int want = Math.min(n, MAX_NEXT);
        if (empties.getIfPresent(viewer) != null) {
            return List.of();
        }
        List<Ranked> list = lists.getIfPresent(viewer);
        boolean fromCache = list != null;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (list == null) {
                list = rank(viewer);
                if (list.isEmpty()) {
                    empties.put(viewer, Boolean.TRUE);
                    return List.of();
                }
                lists.put(viewer, list);
            }
            List<Ranked> cached = list;
            Map<UUID, Card> valid = db.tx(viewer, c -> revalidate(c, viewer, cached));
            List<Candidate> out = new ArrayList<>();
            for (Ranked r : cached) {
                Card card = valid.get(r.userId());
                if (card != null && out.size() < want) {
                    out.add(new Candidate(r.userId(), card.name(), card.age(), r.distanceKm(), card.photo(),
                            Interests.slugs(r.shared()), Interests.slugs(r.all())));
                }
            }
            if (valid.size() < cached.size()) {
                lists.asMap().computeIfPresent(viewer, (k, l) -> {
                    List<Ranked> keep = l.stream().filter(r -> valid.containsKey(r.userId())).toList();
                    return keep.isEmpty() ? null : keep;
                });
            }
            if (!out.isEmpty() || !fromCache) {
                return List.copyOf(out);
            }
            fromCache = false;   // alles ungültig geworden: einmal frisch ranken
            lists.invalidate(viewer);
            list = null;
        }
        return List.of();
    }

    private record Card(String name, int age, UUID photo) {
    }

    private List<Ranked> rank(UUID viewer) {
        return db.tx(viewer, c -> {
            List<Ranked> out = new ArrayList<>();
            if (!hasCard(c, viewer)) {
                return List.<Ranked>of();
            }
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT user_id, distance_km, shared, interests FROM discover.rank(?, ?, ?, ?)")) {
                p.setObject(1, viewer);
                p.setInt(2, LIST_SIZE);
                p.setInt(3, cfg.wInterest());
                p.setInt(4, cfg.wDistance());
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        out.add(new Ranked(rs.getObject(1, UUID.class), rs.getInt(2), ids(rs.getArray(3)),
                                ids(rs.getArray(4))));
                    }
                }
            }
            return List.copyOf(out);
        });
    }

    private static int[] ids(Array a) throws SQLException {
        if (a == null) {
            return new int[0];
        }
        Object[] raw = (Object[]) a.getArray();
        return Arrays.stream(raw).mapToInt(o -> ((Number) o).intValue()).toArray();
    }

    /**
     * Eine Abfrage für alle Einträge: noch eine Karte (veröffentlicht, nicht gesperrt), nicht geskippt (< 30 Tage),
     * nicht verbunden (related_ids) und nicht blockiert. Alles, was fehlt, ist ungültig.
     */
    private Map<UUID, Card> revalidate(Connection c, UUID viewer, List<Ranked> list) throws SQLException {
        Object[] ids = list.stream().map(Ranked::userId).toArray();
        String sql = "SELECT k.user_id, k.display_name, k.age, k.main_photo_id FROM profile.card k "
                + "WHERE k.user_id = ANY (?) AND k.user_id <> ? "
                + "AND EXISTS (SELECT 1 FROM profile.card v WHERE v.user_id = ?) "
                + "AND NOT EXISTS (SELECT 1 FROM discover.skips s WHERE s.viewer_id = ? AND s.target_id = k.user_id "
                + "AND s.skipped_at > now() - interval '30 days') "
                + "AND k.user_id <> ALL (ARRAY(SELECT connections.related_ids(?)))"
                + (security ? " AND NOT security.is_blocked(?, k.user_id)" : "");
        Map<UUID, Card> out = new LinkedHashMap<>();
        Array arr = c.createArrayOf("uuid", ids);
        try (PreparedStatement p = c.prepareStatement(sql)) {
            p.setArray(1, arr);
            p.setObject(2, viewer);
            p.setObject(3, viewer);
            p.setObject(4, viewer);
            p.setObject(5, viewer);
            if (security) {
                p.setObject(6, viewer);
            }
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getObject(1, UUID.class),
                            new Card(rs.getString(2), rs.getInt(3), rs.getObject(4, UUID.class)));
                }
            }
        } finally {
            arr.free();
        }
        return out;
    }

    /** Nimmt einen Eintrag aus der Rangliste des Viewers (nach Like und Skip). */
    private void forget(UUID viewer, UUID target) {
        lists.asMap().computeIfPresent(viewer, (k, l) -> {
            List<Ranked> keep = l.stream().filter(r -> !r.userId().equals(target)).toList();
            return keep.isEmpty() ? null : keep;
        });
    }

    /** Hat der Viewer eine veröffentlichte Karte? Ohne sie gibt es kein Deck (Hinweis auf /profile/edit). */
    boolean hasProfile(UUID viewer) {
        return db.tx(viewer, c -> hasCard(c, viewer));
    }

    /**
     * Einmaliger Treffer-Hinweis: nur wenn {@code like} für genau dieses Paar {@code accepted} lieferte (10 min), und er
     * wird beim ersten Abfragen verbraucht. Eine gefälschte oder fremde Id findet nichts. Pro JVM (Caffeine).
     */
    boolean consumeMatch(UUID me, UUID other) {
        return matches.asMap().remove(me + ">" + other) != null;
    }

    /** Zählt eine Aktion ins Stundenlimit (auch für das Speichern der Präferenzen). */
    void countAction(UUID user) {
        limit(user);
    }

    // ---- Präferenzen ----

    Preferences get(UUID user) {
        return db.tx(user, c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT radius_km, age_min, age_max, wants FROM discover.preferences WHERE user_id = ?")) {
                p.setObject(1, user);
                try (ResultSet rs = p.executeQuery()) {
                    if (!rs.next()) {
                        return Preferences.DEFAULTS;
                    }
                    Array w = rs.getArray(4);
                    List<String> wants = w == null ? List.of()
                            : Arrays.stream((Object[]) w.getArray()).map(String::valueOf).toList();
                    return new Preferences(rs.getInt(1), rs.getInt(2), rs.getInt(3), wants);
                }
            }
        });
    }

    /** Prüft und speichert (Upsert). Ungültig: 400 {@code discover.invalid}. Verwirft die gecachte Rangliste. */
    void save(UUID user, Preferences prefs) {
        if (prefs == null || !prefs.valid()) {
            throw new ApiError(400, "discover.invalid");
        }
        db.tx(user, c -> {
            Array wants = prefs.wants().isEmpty() ? null : c.createArrayOf("text", prefs.wants().toArray());
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO discover.preferences (user_id, radius_km, age_min, age_max, wants) "
                            + "VALUES (?, ?, ?, ?, ?) ON CONFLICT (user_id) DO UPDATE SET radius_km = excluded.radius_km, "
                            + "age_min = excluded.age_min, age_max = excluded.age_max, wants = excluded.wants")) {
                p.setObject(1, user);
                p.setInt(2, prefs.radiusKm());
                p.setInt(3, prefs.ageMin());
                p.setInt(4, prefs.ageMax());
                if (wants == null) {
                    p.setNull(5, java.sql.Types.ARRAY);
                } else {
                    p.setArray(5, wants);
                }
                p.executeUpdate();
            }
            return null;
        });
        lists.invalidate(user);
        empties.invalidate(user);
    }

    // ---- Aktionen ----

    private void limit(UUID user) {
        if (actions.get(user, k -> new AtomicInteger()).incrementAndGet() > cfg.actionsPerHour()) {
            throw new ApiError(429, "discover.rate_limited");
        }
    }

    private static boolean hasCard(Connection c, UUID user) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT 1 FROM profile.card WHERE user_id = ?")) {
            p.setObject(1, user);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Gemeinsame Prüfung für Like und Skip, in der tx des Users: der Viewer braucht eine Karte (sonst 409
     * {@code discover.no_profile}, nur er selbst erfährt das), das Ziel muss eine Karte haben und darf nicht in
     * beiden Richtungen blockiert sein (sonst 404 {@code discover.not_found}, nicht von "unbekannt" zu unterscheiden).
     */
    private void visible(Connection c, UUID me, UUID target) throws SQLException {
        if (!hasCard(c, me)) {
            throw new ApiError(409, "discover.no_profile");
        }
        if (!hasCard(c, target)) {
            throw new ApiError(404, "discover.not_found");
        }
        if (security) {
            try (PreparedStatement p = c.prepareStatement("SELECT security.is_blocked(?, ?)")) {
                p.setObject(1, me);
                p.setObject(2, target);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    if (rs.getBoolean(1)) {
                        throw new ApiError(404, "discover.not_found");
                    }
                }
            }
        }
    }

    /**
     * Like = {@code connections.request}. Ziel ohne Karte, unbekannt oder blockiert: gleiches 404 (kein Orakel für
     * Blockierungen). Rückgabe {@code pending} oder {@code accepted}.
     */
    String like(UUID me, UUID target) {
        return likeOutcome(me, target).result();
    }

    /** Ergebnis eines Likes. {@code freshMatch}: {@code accepted} und die beiden waren vorher nicht verbunden. */
    record Liked(String result, boolean freshMatch) {
    }

    /**
     * Wie {@link #like}, sagt aber, ob das Match neu ist. War das Ziel schon in {@code related_ids(me)} (angenommen
     * oder von mir offen angefragt), ist ein {@code accepted} nur eine Wiederholung.
     */
    Liked likeOutcome(UUID me, UUID target) {
        limit(me);
        if (me.equals(target)) {
            throw new ApiError(400, "discover.self");
        }
        Liked out = db.tx(me, c -> {
            visible(c, me, target);
            boolean known;
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT 1 FROM connections.related_ids(?) AS r(id) WHERE r.id = ?")) {
                p.setObject(1, me);
                p.setObject(2, target);
                try (ResultSet rs = p.executeQuery()) {
                    known = rs.next();
                }
            }
            try (PreparedStatement p = c.prepareStatement("SELECT connections.request(?, ?)")) {
                p.setObject(1, me);
                p.setObject(2, target);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    String result = rs.getString(1);
                    return new Liked(result, "accepted".equals(result) && !known);
                }
            } catch (SQLException e) {
                String state = e.getSQLState();
                if ("YB021".equals(state) || "YB022".equals(state)) {
                    throw new ApiError(404, "discover.not_found");
                }
                if ("YB023".equals(state) || "YB024".equals(state)) {
                    throw new ApiError(429, "discover.rate_limited");
                }
                throw new DbException("connections.request fehlgeschlagen (SQLState " + state + ")", e);
            }
        });
        if (!"pending".equals(out.result()) && !"accepted".equals(out.result())) {
            throw new ApiError(404, "discover.not_found");   // blocked
        }
        forget(me, target);
        if ("accepted".equals(out.result())) {
            matches.put(me + ">" + target, Boolean.TRUE);
        }
        return out;
    }

    /** Skip: Zeile mit {@code skipped_at = now()} (Upsert), die Person verschwindet 30 Tage. */
    void skip(UUID me, UUID target) {
        limit(me);
        if (me.equals(target)) {
            throw new ApiError(400, "discover.self");
        }
        db.tx(me, c -> {
            visible(c, me, target);
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO discover.skips (viewer_id, target_id) VALUES (?, ?) "
                            + "ON CONFLICT (viewer_id, target_id) DO UPDATE SET skipped_at = now()")) {
                p.setObject(1, me);
                p.setObject(2, target);
                p.executeUpdate();
            }
            return null;
        });
        forget(me, target);
    }
}
