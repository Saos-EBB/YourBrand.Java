package yb.kernel.http;

import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.HandlerType;
import yb.kernel.module.ModuleException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Sammelt Routen und den PrincipalResolver der Module, während sie starten, und prüft die Regeln.
 * Danach hängt {@link #install} jede Route eingewickelt in Javalin ein: Principal → Access → Handler.
 */
public final class ModuleRoutes {

    public static final String HEALTH = "/health";

    private record Route(String module, HandlerType method, String path, RouteClass routeClass, Access access,
                         Handler handler) {
    }

    private final List<Route> routes = new ArrayList<>();
    private final Map<String, String> owners = new HashMap<>();
    private String resolverModule;
    private PrincipalResolver resolver;

    public void add(String module, HandlerType method, String path, RouteClass routeClass, Access access,
                    Handler handler) {
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(routeClass, "routeClass");
        Objects.requireNonNull(access, "access");
        Objects.requireNonNull(handler, "handler");
        if (!method.isHttpMethod()) {
            throw new ModuleException("Modul '" + module + "': " + method.name()
                    + " ist keine HTTP-Methode, Module registrieren nur Routen");
        }
        if (path == null || !path.startsWith("/")) {
            throw new ModuleException("Modul '" + module + "': Pfad muss mit / beginnen, ist '" + path + "'");
        }
        // Javalin kann / am Ende und // ignorieren. Solche Pfade würden den Text-Vergleich unten umgehen.
        if ((path.length() > 1 && path.endsWith("/")) || path.contains("//")) {
            throw new ModuleException("Modul '" + module + "': Pfad darf nicht auf / enden und kein // enthalten, ist '"
                    + path + "'");
        }
        if (path.equals(HEALTH)) {
            throw new ModuleException("Modul '" + module + "': " + HEALTH + " ist für den Kernel reserviert");
        }
        String key = method.name() + " " + path;
        String owner = owners.putIfAbsent(key, module);
        if (owner != null) {
            throw new ModuleException("Route " + key + " ist doppelt: Module '" + owner + "' und '" + module + "'");
        }
        routes.add(new Route(module, method, path, routeClass, access, handler));
    }

    public void principalResolver(String module, PrincipalResolver r) {
        Objects.requireNonNull(r, "resolver");
        if (resolver != null) {
            throw new ModuleException("PrincipalResolver ist doppelt: Module '" + resolverModule + "' und '" + module + "'");
        }
        resolverModule = module;
        resolver = r;
    }

    public void install(RoutesConfig config) {
        for (Route r : routes) {
            config.addHttpHandler(r.method(), r.path(), ctx -> handle(r, ctx));
        }
    }

    private void handle(Route r, Context ctx) throws Exception {
        if (resolver != null) {
            Optional<Principal> principal = resolver.resolve(ctx);
            principal.ifPresent(p -> ctx.attribute(Http.PRINCIPAL, p));
        }
        checkAccess(r.access(), Http.principal(ctx));
        r.handler().handle(ctx);
    }

    private static void checkAccess(Access access, Optional<Principal> principal) {
        switch (access) {
            case Access.Public p -> {
            }
            case Access.User u -> {
                if (principal.isEmpty()) {
                    throw new ApiError(401, "http.unauthorized");
                }
            }
            case Access.Role role -> {
                if (principal.isEmpty()) {
                    throw new ApiError(401, "http.unauthorized");
                }
                if (!principal.get().roles().contains(role.name())) {
                    throw new ApiError(403, "http.forbidden");
                }
            }
        }
    }
}
