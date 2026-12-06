package yb.mod.discover;

import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import yb.kernel.http.Access;
import yb.kernel.http.ApiError;
import yb.kernel.http.Http;
import yb.kernel.http.RouteClass;
import yb.kernel.module.ModuleContext;
import yb.kernel.web.Web;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Seiten: Deck, Grid und Präferenzen. Die User-Id kommt immer aus dem Principal (ein mitgeschicktes {@code user_id}
 * wird nie gelesen). Alle Seiten sind {@code no-store}. Koordinaten und Geburtsdatum kennt das Modul nicht.
 */
final class DiscoverPages {

    private static final Pattern UUID_FORM =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern INT = Pattern.compile("^[0-9]{1,4}$");
    static final int GRID_MAX = 60;

    private final ModuleContext ctx;
    private final Discovery discovery;

    DiscoverPages(ModuleContext ctx, Discovery discovery) {
        this.ctx = ctx;
        this.discovery = discovery;
    }

    void register() {
        ctx.nav("discover.nav", "/discover", Access.USER, 200);
        ctx.route(HandlerType.GET, "/discover", RouteClass.NORMAL, Access.USER, this::deck);
        ctx.route(HandlerType.GET, "/discover/grid", RouteClass.NORMAL, Access.USER, this::grid);
        ctx.route(HandlerType.GET, "/discover/preferences", RouteClass.NORMAL, Access.USER, this::prefsPage);
        ctx.route(HandlerType.POST, "/discover/preferences", RouteClass.NORMAL, Access.USER, this::prefsSave);
    }

    private static UUID me(Context c) {
        return Http.requirePrincipal(c).userId();
    }

    private static ApiError invalid() {
        return new ApiError(400, "discover.invalid");
    }

    private static void render(Context c, String template, Object model) {
        Web.render(c, template, model);
        c.header("Cache-Control", "no-store");
    }

    // ---- Deck ----

    private void deck(Context c) {
        UUID me = me(c);
        if (!discovery.hasProfile(me)) {
            render(c, "discover/deck.jte", new DiscoverViews.Deck("no_profile", null, null));
            return;
        }
        String matchId = null;
        String raw = c.queryParam("match");
        if (raw != null && UUID_FORM.matcher(raw).matches()) {
            UUID other = UUID.fromString(raw);
            if (discovery.consumeMatch(me, other)) {
                matchId = other.toString();
            }
        }
        List<Candidate> next = discovery.next(me, 1);
        DiscoverViews.Card card = next.isEmpty() ? null : card(next.get(0));
        render(c, "discover/deck.jte", new DiscoverViews.Deck(card == null ? "empty" : "card", card, matchId));
    }

    private static DiscoverViews.Card card(Candidate k) {
        return new DiscoverViews.Card(k.userId().toString(), k.displayName(), k.age(), k.distanceKm(),
                k.mainPhotoId() == null ? null : k.mainPhotoId().toString(), k.sharedInterestSlugs());
    }

    // ---- Grid ----

    private void grid(Context c) {
        UUID me = me(c);
        String ageMin = blankToNull(c.queryParam("age_min"));
        String ageMax = blankToNull(c.queryParam("age_max"));
        String radius = blankToNull(c.queryParam("radius"));
        int minAge = ageMin == null ? 18 : number(ageMin, 18, 99);
        int maxAge = ageMax == null ? 99 : number(ageMax, 18, 99);
        int maxRadius = radius == null ? Integer.MAX_VALUE : number(radius, 5, 500);
        if (minAge > maxAge) {
            throw invalid();
        }
        Set<String> slugs = new LinkedHashSet<>();
        for (String s : c.queryParams("interest")) {
            if (s.isEmpty()) {
                continue;
            }
            if (!Interests.SLUGS.contains(s)) {
                throw invalid();
            }
            slugs.add(s);
        }
        List<DiscoverViews.Tile> tiles = new ArrayList<>();
        String state = "grid";
        if (!discovery.hasProfile(me)) {
            state = "no_profile";
        } else {
            for (Candidate k : discovery.next(me, Discovery.MAX_NEXT)) {
                if (tiles.size() >= GRID_MAX) {
                    break;
                }
                if (k.age() < minAge || k.age() > maxAge || k.distanceKm() > maxRadius) {
                    continue;
                }
                // Filter: der Kandidat hat mindestens eines der gewählten Interessen (egal, ob der Viewer es teilt).
                if (!slugs.isEmpty() && k.interestSlugs().stream().noneMatch(slugs::contains)) {
                    continue;
                }
                tiles.add(new DiscoverViews.Tile(k.userId().toString(), k.displayName(), k.age(), k.distanceKm(),
                        k.mainPhotoId() == null ? null : k.mainPhotoId().toString()));
            }
        }
        render(c, "discover/grid.jte", new DiscoverViews.Grid(state, tiles, ageMin == null ? "" : ageMin,
                ageMax == null ? "" : ageMax, radius == null ? "" : radius, slugs, Interests.SLUGS));
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static int number(String raw, int min, int max) {
        if (!INT.matcher(raw).matches()) {
            throw invalid();
        }
        int n = Integer.parseInt(raw);
        if (n < min || n > max) {
            throw invalid();
        }
        return n;
    }

    // ---- Präferenzen ----

    private void prefsPage(Context c) {
        Preferences p = discovery.get(me(c));
        render(c, "discover/preferences.jte", new DiscoverViews.Prefs(p.radiusKm(), p.ageMin(), p.ageMax(), p.wants()));
    }

    private void prefsSave(Context c) {
        UUID me = me(c);
        discovery.countAction(me);
        List<String> wants = new ArrayList<>();   // Doppelte bleiben: Preferences.valid() lehnt sie mit 400 ab (Spec-Test)
        for (String w : c.formParams("wants")) {
            if (!w.isBlank()) {
                wants.add(w.strip());
            }
        }
        discovery.save(me, new Preferences(prefInt(c.formParam("radius_km")), prefInt(c.formParam("age_min")),
                prefInt(c.formParam("age_max")), List.copyOf(wants)));
        c.status(303).header("Location", "/discover/preferences");
    }

    private static int prefInt(String raw) {
        if (raw == null || !INT.matcher(raw.strip()).matches()) {
            throw invalid();
        }
        return Integer.parseInt(raw.strip());
    }
}
