package yb.mod.profile;

import yb.ports.devseed.SeedProfiles;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/**
 * {@link SeedProfiles} für das Modul devseed. Wird nur im Mandanten dev registriert und benutzt die normale
 * Schreib-API {@link Profiles} (Prüfungen, Trigger und das Standort-Limit gelten unverändert).
 */
final class ProfileSeed implements SeedProfiles {

    private final Profiles profiles;

    ProfileSeed(Profiles profiles) {
        this.profiles = profiles;
    }

    @Override
    public void publish(UUID user, String displayName, LocalDate birthDate, double lat, double lon,
                        List<String> interestSlugs, UUID photoIdOrNull) {
        // Reihenfolge wie im Formular: Profil (unveröffentlicht), Geburtsdatum, Standort, Interessen, dann veröffentlichen.
        profiles.save(user, new ProfileInput(displayName, null, null, null, null, null, null, false));
        profiles.saveBirthDate(user, birthDate);
        profiles.saveLocation(user, lat, lon);
        profiles.setInterests(user, new HashSet<>(interestSlugs));
        if (photoIdOrNull != null) {
            profiles.setMainPhoto(user, photoIdOrNull);
        }
        profiles.save(user, new ProfileInput(displayName, null, null, null, null, null, null, true));
    }

    @Override
    public void setPhoto(UUID user, UUID photoId) {
        profiles.setMainPhoto(user, photoId);
    }
}
