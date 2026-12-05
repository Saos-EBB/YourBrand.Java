package yb.kernel.http;

/** Wer eine Route aufrufen darf. Jede Route gibt das explizit an, es gibt keinen Default. */
public sealed interface Access permits Access.Public, Access.User, Access.Role {

    /** Jeder, ohne Prüfung. */
    Access PUBLIC = new Public();

    /** Nur mit Principal, sonst 401. */
    Access USER = new User();

    /** Nur mit Principal (sonst 401) und dieser Rolle (sonst 403). */
    static Access role(String name) {
        return new Role(name);
    }

    record Public() implements Access {
    }

    record User() implements Access {
    }

    record Role(String name) implements Access {
        public Role {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Access.role: Name darf nicht leer sein");
            }
        }
    }
}
