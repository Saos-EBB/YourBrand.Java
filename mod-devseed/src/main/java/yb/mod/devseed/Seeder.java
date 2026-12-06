package yb.mod.devseed;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.module.ModuleContext;
import yb.ports.devseed.SeedAccounts;
import yb.ports.devseed.SeedMedia;
import yb.ports.devseed.SeedProfiles;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/** Legt die Seed-User an (Job {@code devseed.seed}) und setzt ihre Fotos, sobald media sie freigegeben hat. */
final class Seeder {

    private static final Logger LOG = LoggerFactory.getLogger(Seeder.class);

    static final int MAX_ATTEMPTS = 10;
    /** Abstand der Versuche (nur für Tests änderbar). */
    static volatile Duration retryDelay = Duration.ofSeconds(3);

    /** Daten des einmaligen Jobs {@code devseed.attach_photos}: ein Job pro User und Versuch. */
    record Attach(String handle, UUID user, UUID photo, int attempt) {
    }

    private final ModuleContext ctx;
    private final DevseedConfig cfg;
    private final SeedAccounts accounts;
    private final SeedProfiles profiles;
    private final SeedMedia media;

    Seeder(ModuleContext ctx, DevseedConfig cfg, SeedAccounts accounts, SeedProfiles profiles, SeedMedia media) {
        this.ctx = ctx;
        this.cfg = cfg;
        this.accounts = accounts;
        this.profiles = profiles;
        this.media = media;
    }

    /**
     * Legt fehlende User an, vorhandene (Handle schon da) bleiben unberührt. Das Passwort steht nie im Log.
     * Eine Exception heißt Retry des Jobs, der Rest ist dann idempotent.
     */
    void seed(String password) {
        LocalDate today = LocalDate.now();
        int created = 0;
        for (int i = 1; i <= cfg.users(); i++) {
            String handle = cfg.handle(i);
            if (accounts.findByHandle(handle).isPresent()) {
                continue;
            }
            SeedData.Person p = SeedData.person(i, cfg, today);
            UUID user = accounts.createVerified(handle, handle + "@seed.invalid", password);
            UUID photo = media.importPhoto(user, p.photo());
            profiles.publish(user, p.name(), p.birthDate(), p.lat(), p.lon(), p.interests(), null);
            scheduleAttach(new Attach(handle, user, photo, 0), Instant.now());
            created++;
        }
        LOG.info("devseed: {} neue Seed-User (von {})", created, cfg.users());
    }

    private void scheduleAttach(Attach a, Instant when) {
        ctx.db().tx(null, c -> {
            ctx.jobs().schedule("devseed.attach_photos", a.handle() + "-" + a.attempt(), a, when);
            return null;
        });
    }

    /** Setzt das Foto, wenn es freigegeben ist, sonst ein neuer Versuch (höchstens {@link #MAX_ATTEMPTS}). */
    void attach(Attach a) {
        if (media.isApproved(a.photo())) {
            profiles.setPhoto(a.user(), a.photo());
            return;
        }
        if (a.attempt() + 1 >= MAX_ATTEMPTS) {
            LOG.warn("devseed: Foto von {} nach {} Versuchen nicht freigegeben, ohne Foto", a.handle(), MAX_ATTEMPTS);
            return;
        }
        scheduleAttach(new Attach(a.handle(), a.user(), a.photo(), a.attempt() + 1), Instant.now().plus(retryDelay));
    }

    Optional<UUID> find(String handle) {
        return accounts.findByHandle(handle);
    }
}
