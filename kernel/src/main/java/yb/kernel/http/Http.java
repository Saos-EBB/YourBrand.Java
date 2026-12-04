package yb.kernel.http;

import io.javalin.http.Context;

import java.util.Optional;

/** Helfer für Handler von Modulen. */
public final class Http {

    static final String PRINCIPAL = "yb.principal";

    private Http() {
    }

    /** Der Principal des Requests, leer ohne Anmeldung oder ohne Resolver. */
    public static Optional<Principal> principal(Context ctx) {
        return Optional.ofNullable(ctx.attribute(PRINCIPAL));
    }

    /** Der Principal des Requests, sonst {@code ApiError(401, "http.unauthorized")}. */
    public static Principal requirePrincipal(Context ctx) {
        return principal(ctx).orElseThrow(() -> new ApiError(401, "http.unauthorized"));
    }
}
