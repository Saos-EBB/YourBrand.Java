package yb.ports.security;

import java.util.UUID;

/** Entscheidung der Medienprüfung. Wird erst vom Admin-Teil von security ausgelöst. */
public record MediaReviewed(UUID fileId, boolean approved) {
}
