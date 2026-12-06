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

    static final int MAX_ATTEMPTS = 40;
    static final Duration MAX_DELAY = Duration.ofSeconds(15);
    /** Erster Abstand der Versuche, verdoppelt sich bis {@link #MAX_DELAY} (nur für Tests änderbar). */
    static volatile Duration baseDelay = Duration.ofSeconds(1);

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
            Optional<UUID> existing = accounts.findByHandle(handle);
            // Fertig ist, wer ein veröffentlichtes Profil und ein Foto hat. Sonst werden die fehlenden Schritte nachgeholt.
            if (existing.isPresent() && profiles.isPublished(existing.get())) {
                if (!profiles.hasPhoto(existing.get())) {
                    attachPhoto(handle, existing.get(), null);
                }
                continue;
            }
            SeedData.Person p = SeedData.person(i, cfg, today);
            UUID user = existing.orElseGet(() -> accounts.createVerified(handle, handle + "@seed.invalid", password));
            profiles.publish(user, p.name(), p.birthDate(), p.lat(), p.lon(), p.interests(), null);
            attachPhoto(handle, user, p);
            created++;
        }
        LOG.info("devseed: {} Seed-User neu oder vervollständigt (von {})", created, cfg.users());
    }

    /** Importiert das Foto nur, wenn der User noch keins (auch kein wartendes) hat, und plant das Setzen. */
    private void attachPhoto(String handle, UUID user, SeedData.Person person) {
        UUID photo = media.findProfilePhoto(user).orElseGet(() -> media.importPhoto(user,
                person != null ? person.photo() : SeedData.photo(handle, java.awt.Color.DARK_GRAY)));
        scheduleAttach(new Attach(handle, user, photo, 0), Instant.now());
    }

    private void scheduleAttach(Attach a, Instant when) {
        ctx.db().tx(null, c -> {
            ctx.jobs().schedule("devseed.attach_photos", a.handle() + "-" + a.attempt(), a, when);
            return null;
        });
    }

    /** Setzt das Foto, wenn es freigegeben ist, sonst ein neuer Versuch mit wachsendem Abstand (bis {@link #MAX_DELAY}). */
    void attach(Attach a) {
        if (profiles.hasPhoto(a.user())) {
            return;
        }
        if (media.isApproved(a.photo())) {
            profiles.setPhoto(a.user(), a.photo());
            return;
        }
        if (a.attempt() + 1 >= MAX_ATTEMPTS) {
            LOG.warn("devseed: Foto von {} nach {} Versuchen nicht freigegeben, der nächste stündliche Lauf plant neu", a.handle(), MAX_ATTEMPTS);
            return;
        }
        long ms = Math.min(MAX_DELAY.toMillis(), baseDelay.toMillis() << Math.min(a.attempt(), 10));
        scheduleAttach(new Attach(a.handle(), a.user(), a.photo(), a.attempt() + 1), Instant.now().plusMillis(ms));
    }

    Optional<UUID> find(String handle) {
        return accounts.findByHandle(handle);
    }
}
