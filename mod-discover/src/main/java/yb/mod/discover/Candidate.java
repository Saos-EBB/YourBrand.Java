package yb.mod.discover;

import java.util.List;
import java.util.UUID;

/**
 * Ein Vorschlag fürs Deck. {@code distanceKm} kommt gestuft aus profile.nearby (nie Koordinaten),
 * {@code mainPhotoId} ist null ohne Foto, {@code sharedInterestSlugs} sind die gemeinsamen Interessen, {@code interestSlugs} alle Interessen des Kandidaten (nur fürs Filtern im Grid, das Deck zeigt nur die gemeinsamen).
 */
record Candidate(UUID userId, String displayName, int age, int distanceKm, UUID mainPhotoId,
                 List<String> sharedInterestSlugs, List<String> interestSlugs) {
}
