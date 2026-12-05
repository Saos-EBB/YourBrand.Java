package yb.mod.security;

import java.util.List;

/** Models der Templates. */
public final class SecurityViews {

    private SecurityViews() {
    }

    /** Die Ids der blockierten User, neueste zuerst. */
    public record Blocks(List<String> blocked) {
    }
}
