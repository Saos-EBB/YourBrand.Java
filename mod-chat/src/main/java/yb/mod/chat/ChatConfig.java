package yb.mod.chat;

import com.fasterxml.jackson.databind.JsonNode;
import yb.kernel.module.ModuleException;

import java.util.Iterator;
import java.util.Set;

/** Config-Block {@code config.chat}: {@code maxLength} (Code Points), {@code ratePerMinute} und {@code editMinutes} (Frist zum Bearbeiten). Alles optional. */
record ChatConfig(int maxLength, int ratePerMinute, int editMinutes) {

    private static final Set<String> KEYS = Set.of("maxLength", "ratePerMinute", "editMinutes");

    static ChatConfig parse(JsonNode cfg) {
        if (cfg != null && !cfg.isNull() && !cfg.isMissingNode()) {
            if (!cfg.isObject()) {
                throw new ModuleException("chat: Config muss ein Objekt sein");
            }
            for (Iterator<String> it = cfg.fieldNames(); it.hasNext(); ) {
                String key = it.next();
                if (!KEYS.contains(key)) {
                    throw new ModuleException("chat: unbekannter Config-Schlüssel '" + key + "'");
                }
            }
        }
        return new ChatConfig(number(cfg, "maxLength", 2000), number(cfg, "ratePerMinute", 30),
                number(cfg, "editMinutes", 15));
    }

    private static int number(JsonNode cfg, String key, int def) {
        JsonNode n = cfg == null ? null : cfg.get(key);
        if (n == null || n.isNull()) {
            return def;
        }
        if (!n.isIntegralNumber() || !n.canConvertToInt() || n.asInt() < 1) {
            throw new ModuleException("chat." + key + " muss eine ganze Zahl >= 1 sein");
        }
        return n.asInt();
    }
}
