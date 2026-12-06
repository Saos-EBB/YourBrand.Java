package yb.mod.devseed;

import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import io.javalin.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.http.Access;
import yb.kernel.http.Http;
import yb.kernel.http.RouteClass;
import yb.kernel.jobs.OneTimeJob;
import yb.kernel.jobs.RecurringJob;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;
import yb.kernel.web.Web;
import yb.ports.devseed.SeedAccounts;
import yb.ports.devseed.SeedChat;
import yb.ports.devseed.SeedMedia;
import yb.ports.devseed.SeedProfiles;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Testdaten für den Mandanten dev: Seed-User {@code seed_01} bis {@code seed_NN} mit veröffentlichtem Profil und Foto,
 * dazu die Seite {@code /devseed} (nur Owner) mit "alle Seed-User liken mich" und "3 Matches mit Nachricht".
 * <b>Jedes andere Mandanten-Slug ist ein Startfehler.</b> Das Passwort kommt nur aus der Env
 * {@code YB_DEVSEED_PASSWORD}, nie aus tenant.json. devseed speichert nichts Eigenes (kein DSGVO-Hook nötig).
 */
public final class DevseedModule implements Module {

    private static final Logger LOG = LoggerFactory.getLogger(DevseedModule.class);

    static final String ENV_PASSWORD = "YB_DEVSEED_PASSWORD";
    private static final int MATCHES = 3;

    private final Function<String, String> env;

    public DevseedModule() {
        this(System::getenv);
    }

    /** Für Tests: eigene Env. */
    DevseedModule(Function<String, String> env) {
        this.env = env;
    }

    @Override
    public String name() {
        return "devseed";
    }

    @Override
    public Set<String> requires() {
        return Set.of("auth", "profile", "media");
    }

    @Override
    public Set<String> uses() {
        return Set.of("connections", "discover", "chat");
    }

    /** {@code connections.request} nimmt nur den User der tx als Anfragenden: jeder Seed-User fragt als er selbst. */
    @Override
    public Set<String> dbUses() {
        return Set.of("connections.request(uuid, uuid)");
    }

    @Override
    public void start(ModuleContext ctx) {
        // Vor jeder Wirkung: außerhalb von dev gibt es devseed nicht (die Ports der anderen Module gibt es dort auch nicht).
        if (!ctx.tenant().seedPortsAllowed()) {
            throw new ModuleException("devseed ist nur im Mandanten dev erlaubt");
        }
        DevseedConfig cfg = DevseedConfig.parse(ctx.config());
        Seeder seeder = new Seeder(ctx, cfg, ctx.port(SeedAccounts.class), ctx.port(SeedProfiles.class),
                ctx.port(SeedMedia.class));
        Optional<SeedChat> chat = ctx.optionalPort(SeedChat.class);
        boolean connections = ctx.tenant().isModuleActive("connections");

        String password = env.apply(ENV_PASSWORD);
        boolean seeding = password != null && !password.isBlank();
        if (seeding) {
            int len = password.codePointCount(0, password.length());
            if (len < 12 || len > 128) {
                throw new ModuleException("devseed: " + ENV_PASSWORD + " muss 12 bis 128 Zeichen haben");
            }
        } else {
            LOG.info("devseed: {} fehlt, es werden keine Seed-User angelegt", ENV_PASSWORD);
        }

        // Ein wiederkehrender Job statt eines einmaligen beim Start: schedule geht erst nach dem Start aller Module.
        // Er ist idempotent (vorhandene User bleiben) und läuft ohne tx (Argon2, Foto, Prozesse).
        // Nur mit Passwort: Ein Lauf ohne Passwort würde den Termin verbrauchen, ein späterer Start mit Passwort
        // wartete dann bis zur nächsten Stunde.
        if (seeding) {
            ctx.job(RecurringJob.everyWithoutTx("devseed.seed", Duration.ofHours(1), c -> {
                String pw = env.apply(ENV_PASSWORD);
                if (pw != null && !pw.isBlank()) {
                    seeder.seed(pw);
                }
            }));
        }
        ctx.job(OneTimeJob.withoutTx("devseed.attach_photos", Seeder.Attach.class, (d, c) -> seeder.attach(d)));

        ctx.nav("devseed.nav", "/devseed", Access.role("owner"), 990);
        ctx.route(HandlerType.GET, "/devseed", RouteClass.NORMAL, Access.role("owner"), c -> {
            int found = 0;
            for (int i = 1; i <= cfg.users(); i++) {
                if (seeder.find(cfg.handle(i)).isPresent()) {
                    found++;
                }
            }
            Web.render(c, "devseed/page.jte", new DevseedView(found, cfg.users(), connections, chat.isPresent()));
            c.header("Cache-Control", "no-store");
        });
        ctx.route(HandlerType.POST, "/devseed/like-me", RouteClass.HEAVY, Access.role("owner"), c -> {
            requireConnections(connections);
            UUID owner = Http.requirePrincipal(c).userId();
            int n = 0;
            for (int i = 1; i <= cfg.users(); i++) {
                Optional<UUID> seed = seeder.find(cfg.handle(i));
                if (seed.isPresent() && !seed.get().equals(owner)) {
                    if (!"error".equals(request(ctx, seed.get(), owner))) {
                        n++;
                    }
                }
            }
            LOG.info("devseed: {} Seed-User liken den Owner", n);
            back(c);
        });
        ctx.route(HandlerType.POST, "/devseed/matches", RouteClass.HEAVY, Access.role("owner"), c -> {
            requireConnections(connections);
            UUID owner = Http.requirePrincipal(c).userId();
            for (int i = 1; i <= Math.min(MATCHES, cfg.users()); i++) {
                Optional<UUID> found = seeder.find(cfg.handle(i));
                if (found.isEmpty() || found.get().equals(owner)) {
                    continue;
                }
                UUID seed = found.get();
                // Nachricht nur beim ersten Mal (vorher noch nicht angenommen): ein zweiter Klick schickt keine zweite.
                boolean fresh = !"accepted".equals(request(ctx, seed, owner));
                request(ctx, owner, seed);
                if (fresh && chat.isPresent()) {
                    try {
                        chat.get().send(seed, owner, ctx.texts().get(ctx.tenant().defaultLanguage(), "devseed.hello", cfg.handle(i)));
                    } catch (RuntimeException e) {
                        LOG.warn("devseed: Nachricht von {} nicht gesendet ({})", cfg.handle(i), e.getClass().getSimpleName());
                    }
                }
            }
            back(c);
        });
    }

    private static void requireConnections(boolean active) {
        if (!active) {
            throw new yb.kernel.http.ApiError(404, "devseed.no_connections");
        }
    }

    private static void back(Context c) {
        c.redirect("/devseed", HttpStatus.SEE_OTHER);
    }

    /** {@code connections.request(from, to)} in der tx von {@code from}. Gibt das Ergebnis zurück, Fehler nur als WARN. */
    private static String request(ModuleContext ctx, UUID from, UUID to) {
        try {
            return ctx.db().tx(from, c -> {
                try (PreparedStatement p = c.prepareStatement("SELECT connections.request(?, ?)")) {
                    p.setObject(1, from);
                    p.setObject(2, to);
                    try (ResultSet rs = p.executeQuery()) {
                        rs.next();
                        return rs.getString(1);
                    }
                }
            });
        } catch (RuntimeException e) {
            LOG.warn("devseed: Anfrage von {} nicht möglich ({})", from, e.getClass().getSimpleName());
            return "error";
        }
    }
}
