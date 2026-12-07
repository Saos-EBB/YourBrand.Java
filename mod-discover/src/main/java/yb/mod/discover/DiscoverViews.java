package yb.mod.discover;

import java.util.List;
import java.util.Set;

/** Modelle der Templates. Nur Werte, die auf der Seite stehen dürfen (nie Koordinaten, nie Geburtsdatum). */
public final class DiscoverViews {

    private DiscoverViews() {
    }

    /** Eine Karte im Deck: Id, Name, Alter, gestufte Entfernung, Foto (oder null), gemeinsame Interessen (Slugs). */
    public record Card(String userId, String name, int age, int distanceKm, String photoId, List<String> interests) {
    }

    /** Deck: {@code state} ist {@code card}, {@code empty} oder {@code no_profile}; {@code matchId} nur bei echtem Match. */
    public record Deck(String state, Card card, String matchId) {
    }

    /** Eine Kachel im Grid. */
    public record Tile(String userId, String name, int age, int distanceKm, String photoId) {
    }

    /** Grid mit den (geprüften) Filtern als Text für die Formularfelder. */
    public record Grid(String state, List<Tile> tiles, String ageMin, String ageMax, String radius,
                       Set<String> selected, List<String> allInterests) {
    }

    public record Prefs(int radiusKm, int ageMin, int ageMax, List<String> wants) {
    }
}
