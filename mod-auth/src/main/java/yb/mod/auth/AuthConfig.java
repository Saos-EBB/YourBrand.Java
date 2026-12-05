package yb.mod.auth;

import com.fasterxml.jackson.databind.JsonNode;
import yb.kernel.module.ModuleException;

import java.net.URI;
import java.util.Map;

/** Config-Block {@code config.auth}. Alles optional, Fehler sind Startfehler. */
record AuthConfig(int memoryKiB, int iterations, int parallelism, boolean leakCheck, String leakCheckUrl,
                  int maxParallelHashes, boolean devTrustNewDevices) {

    static final String DEFAULT_LEAK_URL = "https://api.pwnedpasswords.com/range/";

    /** Die Paare, die OWASP als gleich stark führt (memoryKiB, iterations), parallelism immer 1. */
    private static final Map<Integer, Integer> ALLOWED = Map.of(47104, 1, 19456, 2, 12288, 3, 9216, 4, 7168, 5);

    static AuthConfig parse(JsonNode cfg) {
        JsonNode a = cfg.path("argon2");
        int mem = intOf(a, "memoryKiB", 19456, "auth.argon2.memoryKiB");
        int it = intOf(a, "iterations", 2, "auth.argon2.iterations");
        int par = intOf(a, "parallelism", 1, "auth.argon2.parallelism");
        if (par != 1 || !Integer.valueOf(it).equals(ALLOWED.get(mem))) {
            throw new ModuleException("auth.argon2: erlaubt sind memoryKiB/iterations 47104/1, 19456/2, 12288/3, 9216/4, "
                    + "7168/5 mit parallelism 1 (gefunden " + mem + "/" + it + ", p=" + par + ")");
        }
        boolean leak = true;
        JsonNode l = cfg.get("leakCheck");
        if (l != null && !l.isNull()) {
            if (!l.isBoolean()) {
                throw new ModuleException("auth.leakCheck muss true oder false sein");
            }
            leak = l.asBoolean();
        }
        String url = DEFAULT_LEAK_URL;
        JsonNode u = cfg.get("leakCheckUrl");
        if (u != null && !u.isNull()) {
            if (!u.isTextual()) {
                throw new ModuleException("auth.leakCheckUrl muss ein Text sein");
            }
            url = u.asText();
        }
        try {
            URI uri = URI.create(url);
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException e) {
            throw new ModuleException("auth.leakCheckUrl ist keine gültige http(s)-URL");
        }
        int max = intOf(cfg, "maxParallelHashes", 4, "auth.maxParallelHashes");
        if (max < 1 || max > 64) {
            throw new ModuleException("auth.maxParallelHashes muss zwischen 1 und 64 liegen");
        }
        boolean trust = false;
        JsonNode t = cfg.get("devTrustNewDevices");
        if (t != null && !t.isNull()) {
            if (!t.isBoolean()) {
                throw new ModuleException("auth.devTrustNewDevices muss true oder false sein");
            }
            trust = t.asBoolean();
        }
        return new AuthConfig(mem, it, par, leak, url, max, trust);
    }

    /** {@code devTrustNewDevices} schaltet die Gerätebestätigung ab und ist deshalb nur im Mandanten {@code dev} erlaubt. */
    void checkTenant(String slug) {
        if (devTrustNewDevices && !"dev".equals(slug)) {
            throw new ModuleException("auth.devTrustNewDevices ist nur im Mandanten dev erlaubt (Gerätebestätigung entfällt)");
        }
    }

    /** Alle gleichzeitigen Hashes zusammen dürfen höchstens die Hälfte des Heaps belegen, sonst Startfehler. */
    void checkHeap(long maxMemoryBytes) {
        long need = (long) maxParallelHashes * memoryKiB * 1024L;
        if (need > maxMemoryBytes / 2) {
            throw new ModuleException("auth: maxParallelHashes (" + maxParallelHashes + ") x memoryKiB (" + memoryKiB
                    + ") braucht " + (need >> 20) + " MiB, mehr als die Hälfte des Heaps (" + (maxMemoryBytes >> 20)
                    + " MiB). Weniger parallele Hashes oder mehr Heap (-Xmx)");
        }
    }

    private static int intOf(JsonNode parent, String name, int def, String label) {
        JsonNode n = parent.get(name);
        if (n == null || n.isNull()) {
            return def;
        }
        if (!n.isIntegralNumber() || !n.canConvertToInt()) {
            throw new ModuleException(label + " muss eine ganze Zahl sein");
        }
        return n.asInt();
    }
}
