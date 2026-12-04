package yb.kernel.http;

import io.javalin.http.Context;

import java.util.Optional;

/** Ermittelt den Principal eines Requests. Höchstens ein Modul setzt einen, ohne gibt es nie einen Principal. */
@FunctionalInterface
public interface PrincipalResolver {

    Optional<Principal> resolve(Context ctx);
}
