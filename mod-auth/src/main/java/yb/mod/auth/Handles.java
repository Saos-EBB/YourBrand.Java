package yb.mod.auth;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Regeln für Login-Handles. */
final class Handles {

    static final Pattern FORMAT = Pattern.compile("^[a-zA-Z0-9_]{3,24}$");
    static final String TOMBSTONE_PREFIX = "deleted_";

    private static final Set<String> RESERVED = Set.of("admin", "administrator", "root", "system", "support", "owner",
            "moderator", "mod", "staff", "team", "auth", "legal", "api", "www", "mail", "help", "info", "null",
            "undefined", "deleted", "security", "abuse", "postmaster", "webmaster", "noreply", "me", "user");

    private Handles() {
    }

    /** Passt auf das Format und ist nicht reserviert (ohne Groß/Klein, Präfix {@code deleted_} gehört dem Grabstein). */
    static boolean valid(String handle) {
        if (handle == null || !FORMAT.matcher(handle).matches()) {
            return false;
        }
        String l = handle.toLowerCase(Locale.ROOT);
        return !RESERVED.contains(l) && !l.startsWith(TOMBSTONE_PREFIX);
    }
}
