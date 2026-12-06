package yb.ports.security;

import java.util.UUID;

/** {@code blocker} hat {@code blocked} neu blockiert. Kommt per {@code later}, nur bei einem neuen Block. */
public record UserBlocked(UUID blocker, UUID blocked) {
}
