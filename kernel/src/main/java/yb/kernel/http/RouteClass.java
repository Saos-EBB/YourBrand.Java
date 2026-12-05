package yb.kernel.http;

/**
 * Lastklasse einer Route. Pro Klasse begrenzt der LoadGuard die gleichzeitigen Requests
 * ({@code http.limits} in tenant.json). Ist die Klasse voll, gibt es sofort 503.
 */
public enum RouteClass {
    LIGHT, NORMAL, HEAVY
}
