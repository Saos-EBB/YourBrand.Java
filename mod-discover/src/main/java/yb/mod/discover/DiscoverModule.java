package yb.mod.discover;

import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import io.javalin.http.HttpStatus;
import yb.kernel.http.Access;
import yb.kernel.http.ApiError;
import yb.kernel.http.Http;
import yb.kernel.http.Negotiation;
import yb.kernel.http.RouteClass;
import yb.kernel.jobs.RecurringJob;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Entdecken: Präferenzen, Skips, Ranking, Deck, Grid und Präferenzen-Seite. Das Ranking läuft in der DB
 * ({@code discover.rank}, INVOKER, mit RLS), Java cacht pro Viewer und prüft jeden Eintrag beim Abholen neu. Dieses
 * Modul sieht nie Koordinaten, nur die gestufte Entfernung aus {@code profile.nearby}.
 */
public final class DiscoverModule implements Module {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(DiscoverModule.class);

    private static final Pattern UUID_FORM =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private volatile Discovery discovery;

    @Override
    public String name() {
        return "discover";
    }

    @Override
    public Set<String> requires() {
        return Set.of("profile", "connections");
    }

    @Override
    public Set<String> uses() {
        return Set.of("security");
    }

    @Override
    public Set<String> dbUses() {
        return Set.of("profile.nearby(uuid, integer)", "profile.interests_of(uuid)", "profile.card",
                "connections.request(uuid, uuid)", "connections.related_ids(uuid)", "security.is_blocked(uuid, uuid)");
    }

    @Override
    public void start(ModuleContext ctx) {
        DiscoverConfig cfg = DiscoverConfig.parse(ctx.config());
        Discovery d = new Discovery(ctx.db(), cfg, ctx.tenant().isModuleActive("security"));
        this.discovery = d;
        ctx.gdpr(new DiscoverGdpr());
        ctx.job(RecurringJob.every("discover.skip_cleanup", Duration.ofDays(1), c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT discover.purge_skips()")) {
                p.execute();
            }
        }));
        // Formular-POST: ohne fetch-Header 303 auf /discover, mit X-Requested-With: fetch JSON.
        new DiscoverPages(ctx, d).register();
        ctx.route(HandlerType.POST, "/discover/like/{userId}", RouteClass.NORMAL, Access.USER, c -> {
            UUID me = Http.requirePrincipal(c).userId();
            UUID other = target(c);
            Discovery.Liked liked = d.likeOutcome(me, other);
            String result = liked.result();
            if (liked.freshMatch()) {   // nur ein neues Match, eine Wiederholung schickt nichts
                // Nach dem Commit: ein Fehler beim Benachrichtigen darf das erfolgreiche Like nicht zum Fehler machen.
                try {
                    ctx.wsHub().publish("user:" + me, "discover.match", Map.of("with", other.toString()));
                    ctx.wsHub().publish("user:" + other, "discover.match", Map.of("with", me.toString()));
                } catch (RuntimeException e) {
                    LOG.warn("discover: WebSocket-Hinweis fehlgeschlagen ({})", e.getClass().getSimpleName());
                }
            }
            // Gegenseitiges Like: ohne JS zeigt /discover?match=<id> den Treffer (die Seite prüft ihn erneut).
            answer(c, result, "accepted".equals(result) ? "/discover?match=" + other.toString() : "/discover");
        });
        ctx.route(HandlerType.POST, "/discover/skip/{userId}", RouteClass.NORMAL, Access.USER, c -> {
            UUID me = Http.requirePrincipal(c).userId();
            d.skip(me, target(c));
            answer(c, "skipped", "/discover");
        });
    }

    /** Keine UUID: 404, wie jede unbekannte Person (kein Unterschied zu "gibt es nicht"). */
    private static UUID target(Context c) {
        String raw = c.pathParam("userId");
        if (!UUID_FORM.matcher(raw).matches()) {
            throw new ApiError(404, "discover.not_found");
        }
        return UUID.fromString(raw);
    }

    private static void answer(Context c, String result, String location) {
        if (Negotiation.isFetch(c)) {
            c.header("Cache-Control", "no-store");
            c.json(Map.of("result", result));
        } else {
            c.redirect(location, HttpStatus.SEE_OTHER);
        }
    }

    /** Paket-privat: für die Seiten (nächster PR) und Tests, erst nach {@code start}. */
    Discovery discovery() {
        Discovery d = discovery;
        if (d == null) {
            throw new IllegalStateException("Modul discover ist nicht gestartet");
        }
        return d;
    }
}
