package yb.kernel.http;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Der angemeldete User eines Requests. Gefüllt wird er vom {@link PrincipalResolver} (später Modul auth). */
public record Principal(UUID userId, Set<String> roles) {

    public Principal {
        Objects.requireNonNull(userId, "userId");
        roles = Set.copyOf(roles);
    }
}
