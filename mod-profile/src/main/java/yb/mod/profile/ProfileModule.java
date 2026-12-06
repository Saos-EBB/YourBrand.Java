package yb.mod.profile;

import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.util.Set;

/**
 * Profile: Anzeigename, Texte, Interessen und sensible Angaben (Geburtsdatum, Standort, Art.-9-Felder, mit RLS).
 * Der Standort verlässt das Modul nie, andere Module sehen nur die Ports {@code card}, {@code nearby} (gestufte
 * Entfernung) und {@code interests_of}. Seiten: {@link ProfilePages}.
 */
public final class ProfileModule implements Module {

    private volatile Profiles profiles;

    @Override
    public String name() {
        return "profile";
    }

    @Override
    public Set<String> requires() {
        return Set.of("auth", "media", "legal");
    }

    @Override
    public Set<String> uses() {
        return Set.of("security");
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of("profile.card", "profile.nearby(uuid, integer)", "profile.interests_of(uuid)",
                "profile.distance_between(uuid, uuid)");
    }

    /**
     * {@code record_own_consent} (nur eigener User, nur {@code art9_*}, erzwingt der Port) und {@code claim} für das Hauptfoto.
     */
    @Override
    public Set<String> dbUses() {
        return Set.of("legal.record_own_consent(text[])", "media.claim(uuid, uuid, text)",
                "media.file_info(uuid)", "security.is_blocked(uuid, uuid)");
    }

    @Override
    public void start(ModuleContext ctx) {
        this.profiles = new Profiles(ctx.db(), ctx.crypto().fields());
        if (ctx.tenant().seedPortsAllowed()) {
            // Nur dev: Profile für das Modul devseed (Review-Regel: nur devseed nutzt den Port).
            ctx.provide(yb.ports.devseed.SeedProfiles.class, new ProfileSeed(profiles, ctx.db()));
        }
        ctx.gdpr(new ProfileGdpr(ctx.crypto().fields()));
        new ProfilePages(ctx, profiles, ctx.crypto().fields()).register();
    }

    /** Paket-privat: für die Tests, erst nach {@code start}. */
    Profiles profiles() {
        Profiles p = profiles;
        if (p == null) {
            throw new IllegalStateException("Modul profile ist nicht gestartet");
        }
        return p;
    }
}
