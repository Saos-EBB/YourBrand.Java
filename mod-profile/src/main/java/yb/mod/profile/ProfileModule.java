package yb.mod.profile;

import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.util.Set;

/**
 * Profile: Anzeigename, Texte, Interessen und sensible Angaben (Geburtsdatum, Standort, Art.-9-Felder, mit RLS).
 * Der Standort verlässt das Modul nie, andere Module sehen nur die Ports {@code card}, {@code nearby} (gestufte
 * Entfernung) und {@code interests_of}. Die Seiten kommen mit dem nächsten PR.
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
    public Set<String> dbPorts() {
        return Set.of("profile.card", "profile.nearby(uuid, integer)", "profile.interests_of(uuid)");
    }

    /**
     * {@code record_consent} nur für {@code art9_*} (die Prüfung steckt in {@link Profiles#saveSensitive}, neue Aufrufer
     * gehören in den Review) und {@code claim} für das Hauptfoto.
     */
    @Override
    public Set<String> dbUses() {
        return Set.of("legal.record_consent(uuid, text[])", "media.claim(uuid, uuid, text)");
    }

    @Override
    public void start(ModuleContext ctx) {
        this.profiles = new Profiles(ctx.db());
        ctx.gdpr(new ProfileGdpr());
    }

    /** Paket-privat: für die Seiten (nächster PR) und Tests, erst nach {@code start}. */
    Profiles profiles() {
        Profiles p = profiles;
        if (p == null) {
            throw new IllegalStateException("Modul profile ist nicht gestartet");
        }
        return p;
    }
}
