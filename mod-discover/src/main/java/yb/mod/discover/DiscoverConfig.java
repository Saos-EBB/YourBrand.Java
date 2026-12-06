package yb.mod.discover;

import com.fasterxml.jackson.databind.JsonNode;
import yb.kernel.module.ModuleException;

import java.util.Iterator;
import java.util.Map;

/**
 * Config-Block {@code config.discover}: {@code weights.interest} (>= 0), {@code weights.distance} (>= 0) und
 * {@code actionsPerHour} (>= 1). Alles optional, ganzzahlig, unbekannte Schlüssel sind ein Startfehler.
 */
record DiscoverConfig(int wInterest, int wDistance, int actionsPerHour) {

    static final int MAX_WEIGHT = 1_000_000;
    static final int MAX_ACTIONS = 100_000;

    static DiscoverConfig parse(JsonNode cfg) {
        int wi = 10;
        int wd = 1;
        int actions = 300;
        if (cfg != null && !cfg.isNull() && !cfg.isMissingNode()) {
            if (!cfg.isObject()) {
                throw new ModuleException("discover muss ein Objekt sein");
            }
            unknown(cfg, "discover", "weights", "actionsPerHour");
            JsonNode w = cfg.get("weights");
            if (w != null && !w.isNull()) {
                if (!w.isObject()) {
                    throw new ModuleException("discover.weights muss ein Objekt sein");
                }
                unknown(w, "discover.weights", "interest", "distance");
                wi = number(w, "discover.weights", "interest", wi, 0, MAX_WEIGHT);
                wd = number(w, "discover.weights", "distance", wd, 0, MAX_WEIGHT);
            }
            actions = number(cfg, "discover", "actionsPerHour", actions, 1, MAX_ACTIONS);
        }
        return new DiscoverConfig(wi, wd, actions);
    }

    private static void unknown(JsonNode obj, String where, String... allowed) {
        Iterator<Map.Entry<String, JsonNode>> it = obj.fields();
        outer:
        while (it.hasNext()) {
            String key = it.next().getKey();
            for (String a : allowed) {
                if (a.equals(key)) {
                    continue outer;
                }
            }
            throw new ModuleException(where + ": unbekannter Schlüssel '" + key + "'");
        }
    }

    private static int number(JsonNode obj, String where, String key, int def, int min, int max) {
        JsonNode n = obj.get(key);
        if (n == null || n.isNull()) {
            return def;
        }
        if (!n.isIntegralNumber() || !n.canConvertToInt() || n.asInt() < min || n.asInt() > max) {
            throw new ModuleException(where + "." + key + " muss eine ganze Zahl von " + min + " bis " + max + " sein");
        }
        return n.asInt();
    }
}
