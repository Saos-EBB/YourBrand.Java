package yb.mod.security;

import com.fasterxml.jackson.databind.JsonNode;
import yb.kernel.module.ModuleException;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** Strike-Regeln und Kategorien aus {@code config.security}. Fehler sind Startfehler. */
record Policy(int count, int days, int banDays, Map<String, Boolean> categories) {

    private static final Pattern NAME = Pattern.compile("^[a-z][a-z0-9_]{1,30}$");
    private static final int MAX_DAYS = 10_000;
    private static final int MAX_COUNT = 1_000;

    /** {@code categories}: Name zu "perma" (true) oder "normal" (false). */
    static Policy parse(JsonNode cfg) {
        unknownKeys(cfg, "security", "filters", "strikes", "categories");
        int count = 3;
        int days = 90;
        int banDays = 7;
        JsonNode s = cfg.get("strikes");
        if (s != null && !s.isNull()) {
            if (!s.isObject()) {
                throw new ModuleException("security.strikes muss ein Objekt sein");
            }
            unknownKeys(s, "security.strikes", "count", "days", "banDays");
            count = number(s, "count", count, MAX_COUNT);
            days = number(s, "days", days, MAX_DAYS);
            banDays = number(s, "banDays", banDays, MAX_DAYS);
        }
        Map<String, Boolean> cats = new LinkedHashMap<>();
        JsonNode c = cfg.get("categories");
        if (c == null || c.isNull()) {
            cats.put("spam", false);
        } else {
            if (!c.isObject() || c.isEmpty()) {
                throw new ModuleException("security.categories muss ein nicht leeres Objekt sein");
            }
            Iterator<Map.Entry<String, JsonNode>> it = c.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                if (!NAME.matcher(e.getKey()).matches()) {
                    throw new ModuleException("security.categories: Name '" + e.getKey() + "' passt nicht auf " + NAME.pattern());
                }
                JsonNode v = e.getValue();
                String sev = v.isTextual() ? v.asText() : null;
                if (!"normal".equals(sev) && !"perma".equals(sev)) {
                    throw new ModuleException("security.categories '" + e.getKey() + "': Wert muss \"normal\" oder \"perma\" sein");
                }
                cats.put(e.getKey(), "perma".equals(sev));
            }
        }
        return new Policy(count, days, banDays, Map.copyOf(cats));
    }

    private static void unknownKeys(JsonNode o, String where, String... allowed) {
        java.util.Set<String> ok = java.util.Set.of(allowed);
        for (Iterator<String> it = o.fieldNames(); it.hasNext(); ) {
            String k = it.next();
            if (!ok.contains(k)) {
                throw new ModuleException(where + ": unbekannter Schlüssel '" + k + "'");
            }
        }
    }

    private static int number(JsonNode o, String key, int def, int max) {
        JsonNode n = o.get(key);
        if (n == null || n.isNull()) {
            return def;
        }
        if (!n.isInt() || n.asInt() < 1 || n.asInt() > max) {
            throw new ModuleException("security.strikes." + key + " muss eine ganze Zahl von 1 bis " + max + " sein");
        }
        return n.asInt();
    }

    boolean knows(String category) {
        return category != null && categories.containsKey(category);
    }

    boolean isPerma(String category) {
        return Boolean.TRUE.equals(categories.get(category));
    }
}
