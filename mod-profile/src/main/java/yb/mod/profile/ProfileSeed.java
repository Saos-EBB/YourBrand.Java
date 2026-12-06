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

    private final yb.kernel.db.ModuleDb db;

    ProfileSeed(Profiles profiles, yb.kernel.db.ModuleDb db) {
        this.profiles = profiles;
        this.db = db;
    }

    @Override
    public boolean isPublished(UUID user) {
        return flag(user, "is_published");
    }

    @Override
    public boolean hasPhoto(UUID user) {
        return flag(user, "main_photo_id IS NOT NULL");
    }

    /** Feste Ausdrücke, nie Eingaben. Eigene Zeile des Users (RLS). */
    private boolean flag(UUID user, String expr) {
        return db.tx(user, c -> {
            try (java.sql.PreparedStatement p = c.prepareStatement("SELECT " + expr + " FROM profile.profiles WHERE user_id = ?")) {
                p.setObject(1, user);
                try (java.sql.ResultSet rs = p.executeQuery()) {
                    return rs.next() && rs.getBoolean(1);
                }
            }
        });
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
