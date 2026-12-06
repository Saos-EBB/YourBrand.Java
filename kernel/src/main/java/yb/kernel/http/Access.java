package yb.kernel.http;

/** Wer eine Route aufrufen darf. Jede Route gibt das explizit an, es gibt keinen Default. */
public sealed interface Access permits Access.Public, Access.User, Access.Role, Access.Guest {

    /** Jeder, ohne Prüfung. */
    Access PUBLIC = new Public();

    /** Nur mit Principal, sonst 401. */
    Access USER = new User();

    /**
     * Nur für {@code ctx.nav}: der Eintrag ist sichtbar, wenn es keinen Principal gibt (z. B. "Anmelden").
     * Für eine Route ist {@code GUEST} ein Startfehler ({@code ModuleException}): Der Kernel sperrt Angemeldete nie aus.
     */
    Access GUEST = new Guest();

    /** Nur mit Principal (sonst 401) und dieser Rolle (sonst 403). {@code role("admin")} erfüllt auch die Rolle {@code owner}. */
    static Access role(String name) {
        return new Role(name);
    }

    record Public() implements Access {
    }

    record User() implements Access {
    }

    record Guest() implements Access {
    }

    record Role(String name) implements Access {
        public Role {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Access.role: Name darf nicht leer sein");
            }
        }

        /** Rolle vorhanden. Als einzige Ausnahme erfüllt {@code owner} auch {@code admin} (keine allgemeine Hierarchie). */
        public boolean allows(java.util.Set<String> roles) {
            return roles.contains(name) || ("admin".equals(name) && roles.contains("owner"));
        }
    }
}
