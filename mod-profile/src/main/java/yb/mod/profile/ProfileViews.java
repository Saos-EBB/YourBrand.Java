package yb.mod.profile;

import java.util.List;
import java.util.Set;

/** Modelle der Templates. Nur Werte, die auf der jeweiligen Seite stehen dürfen (nie Koordinaten). */
public final class ProfileViews {

    private ProfileViews() {
    }

    /** Eine Mediendatei des eigenen Profils: Id (oder null) und Status laut media ({@code pending}, {@code approved} …). */
    public record Media(String id, String status) {
        public boolean present() {
            return id != null;
        }
    }

    /** Die eigene Bearbeitungsseite: alle eigenen Daten, Standort nur als Ja/Nein. */
    public record Edit(String displayName, String city, String bio, String aboutMe, String music, String movies, String quote,
                boolean published, String birthDate, boolean hasLocation, String orientation, String religion,
                String health, Set<String> selected, List<String> interests, Media photo, Media audio, Media video) {
    }

    /** Die Ansicht fremder Profile (und des eigenen veröffentlichten): kein Geburtsdatum, keine Koordinaten, keine Art.-9-Werte. */
    public record Public(String userId, String displayName, int age, String city, String bio, String aboutMe, String music,
                  String movies, String quote, List<String> interests, String photoId, String audioId, String videoId,
                  Integer distanceKm, boolean self, String category, boolean securityActive) {
    }
}
