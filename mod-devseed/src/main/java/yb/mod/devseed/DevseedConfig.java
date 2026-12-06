package yb.mod.devseed;

import com.fasterxml.jackson.databind.JsonNode;
import yb.kernel.module.ModuleException;

import java.util.Iterator;
import java.util.Set;

/**
 * Config-Block {@code devseed}: {@code users} (1 bis 200), {@code center} ([Breite, Länge]) und {@code radiusKm}
 * (1 bis 500). Ein Passwort gehört nie in die Config ({@code password} ist ein Startfehler), es kommt nur aus der Env.
 */
record DevseedConfig(int users, double lat, double lon, int radiusKm) {

    static final int MAX_USERS = 200;
    private static final Set<String> KEYS = Set.of("users", "center", "radiusKm");

    static DevseedConfig parse(JsonNode cfg) {
        if (cfg != null && !cfg.isNull() && !cfg.isMissingNode()) {
            if (!cfg.isObject()) {
                throw new ModuleException("devseed: Config muss ein Objekt sein");
            }
            for (Iterator<String> it = cfg.fieldNames(); it.hasNext(); ) {
                String key = it.next();
                if ("password".equals(key)) {
                    throw new ModuleException("devseed: kein Passwort in tenant.json, nur in der Env YB_DEVSEED_PASSWORD");
                }
                if (!KEYS.contains(key)) {
                    throw new ModuleException("devseed: unbekannter Config-Schlüssel '" + key + "'");
                }
            }
        }
        JsonNode c = cfg == null ? null : cfg.get("center");
        double lat = 48.2082;
        double lon = 16.3738;
        if (c != null) {
            if (!c.isArray() || c.size() != 2 || !c.get(0).isNumber() || !c.get(1).isNumber()) {
                throw new ModuleException("devseed: center muss [Breite, Länge] sein");
            }
            lat = c.get(0).asDouble();
            lon = c.get(1).asDouble();
            if (lat < -80 || lat > 80 || lon < -180 || lon > 180) {
                throw new ModuleException("devseed: center außerhalb des gültigen Bereichs");
            }
        }
        return new DevseedConfig(number(cfg, "users", 30, MAX_USERS), lat, lon, number(cfg, "radiusKm", 30, 500));
    }

    private static int number(JsonNode cfg, String key, int dflt, int max) {
        JsonNode n = cfg == null ? null : cfg.get(key);
        if (n == null) {
            return dflt;
        }
        if (!n.isIntegralNumber() || n.asInt() < 1 || n.asInt() > max) {
            throw new ModuleException("devseed: " + key + " muss eine ganze Zahl von 1 bis " + max + " sein");
        }
        return n.asInt();
    }

    String handle(int index) {
        return String.format("seed_%02d", index);
    }
}
