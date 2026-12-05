package yb.kernel.crypto;

import yb.kernel.config.ConfigException;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * Feldverschlüsselung und Such-Hash, aus Env-Variablen. Fehler nennen immer die Variable, nie ihren Wert.
 * <ul>
 *   <li>{@value #ENV_KEYS}: {@code 1:<base64>,2:<base64>}, IDs 1–255, jeder Key genau 32 Bytes</li>
 *   <li>{@value #ENV_ACTIVE}: ID des Keys, mit dem verschlüsselt wird</li>
 *   <li>{@value #ENV_SEARCH_KEY}: base64, genau 32 Bytes, nur für {@link SearchHash}</li>
 * </ul>
 */
public final class Crypto {

    public static final String ENV_KEYS = "YB_CRYPTO_KEYS";
    public static final String ENV_ACTIVE = "YB_CRYPTO_ACTIVE";
    public static final String ENV_SEARCH_KEY = "YB_SEARCH_KEY";
    static final int KEY_BYTES = 32;

    private final FieldCrypto fields;
    private final SearchHash search;

    private Crypto(FieldCrypto fields, SearchHash search) {
        this.fields = fields;
        this.search = search;
    }

    public static Crypto fromEnv(Map<String, String> env) {
        String keysValue = require(env, ENV_KEYS);
        Map<Integer, SecretKey> keys = new HashMap<>();
        for (String entry : keysValue.split(",", -1)) {
            int colon = entry.indexOf(':');
            if (colon < 1) {
                throw new ConfigException("Env-Variable " + ENV_KEYS + ": jeder Eintrag muss <id>:<base64> sein");
            }
            int id = keyId(entry.substring(0, colon).strip(), ENV_KEYS);
            if (keys.put(id, aesKey(entry.substring(colon + 1).strip(), ENV_KEYS + " (Key " + id + ")")) != null) {
                throw new ConfigException("Env-Variable " + ENV_KEYS + ": Key-ID " + id + " ist doppelt");
            }
        }
        int active = keyId(require(env, ENV_ACTIVE).strip(), ENV_ACTIVE);
        if (!keys.containsKey(active)) {
            throw new ConfigException("Env-Variable " + ENV_ACTIVE + ": Key-ID " + active + " steht nicht in " + ENV_KEYS);
        }
        byte[] search = bytes(require(env, ENV_SEARCH_KEY).strip(), ENV_SEARCH_KEY);
        for (SecretKey k : keys.values()) {
            if (MessageDigest.isEqual(k.getEncoded(), search)) {
                throw new ConfigException("Env-Variable " + ENV_SEARCH_KEY + " muss ein eigener Key sein, nicht einer aus "
                        + ENV_KEYS);
            }
        }
        SecretKey searchKey = new SecretKeySpec(search, "HmacSHA256");
        return new Crypto(new FieldCrypto(keys, active), new SearchHash(searchKey));
    }

    private static String require(Map<String, String> env, String name) {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            throw new ConfigException("Env-Variable " + name + " fehlt oder ist leer");
        }
        return value;
    }

    private static int keyId(String text, String variable) {
        try {
            int id = Integer.parseInt(text);
            if (id >= 1 && id <= 255) {
                return id;
            }
        } catch (NumberFormatException e) {
            // unten
        }
        throw new ConfigException("Env-Variable " + variable + ": Key-ID muss eine Zahl von 1 bis 255 sein");
    }

    private static SecretKey aesKey(String base64, String what) {
        return new SecretKeySpec(bytes(base64, what), "AES");
    }

    /** base64 → genau 32 Bytes. Die Meldung nennt nur, was falsch ist, nie den Wert. */
    private static byte[] bytes(String base64, String what) {
        byte[] key;
        try {
            key = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            throw new ConfigException("Env-Variable " + what + ": kein gültiges base64");
        }
        if (key.length != KEY_BYTES) {
            throw new ConfigException("Env-Variable " + what + ": Key muss genau " + KEY_BYTES + " Bytes lang sein, ist "
                    + key.length);
        }
        return key;
    }

    /** AES-256-GCM mit Pflicht-AAD. */
    public FieldCrypto fields() {
        return fields;
    }

    /** HMAC-SHA256 für Suchfelder. */
    public SearchHash search() {
        return search;
    }

    @Override
    public String toString() {
        return "Crypto[" + fields + ", " + search + "]";
    }
}
