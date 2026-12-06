package yb.mod.discover;

import java.util.List;
import java.util.UUID;

/**
 * Ein Vorschlag fürs Deck. {@code distanceKm} kommt gestuft aus profile.nearby (nie Koordinaten),
 * {@code mainPhotoId} ist null ohne Foto, {@code sharedInterestSlugs} sind die gemeinsamen Interessen.
 */
record Candidate(UUID userId, String displayName, int age, int distanceKm, UUID mainPhotoId,
                 List<String> sharedInterestSlugs) {
}
