package yb.kernel.crypto;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import yb.kernel.config.ConfigException;

/** Tests für Feldverschlüsselung (AES-256-GCM) und Suchhash (HMAC-SHA256). */
class CryptoTest {

    private static final SecureRandom RND = new SecureRandom();

    private static byte[] randomKey(int len) {
        byte[] k = new byte[len];
        RND.nextBytes(k);
        return k;
    }

    private static String b64(byte[] k) {
        return Base64.getEncoder().encodeToString(k);
    }

    private static Map<String, String> env(String keys, String active, String search) {
        return Map.of(Crypto.ENV_KEYS, keys, Crypto.ENV_ACTIVE, active, Crypto.ENV_SEARCH_KEY, search);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void roundtrip() {
        Crypto c = Crypto.fromEnv(env("1:" + b64(randomKey(32)), "1", b64(randomKey(32))));
        byte[] plain = bytes("Hallo Welt, äöü");
        byte[] enc = c.fields().encrypt(plain, "chat.message.body:42");
        assertArrayEquals(plain, c.fields().decrypt(enc, "chat.message.body:42"));
    }

    @Test
    void roundtripLeer() {
        Crypto c = Crypto.fromEnv(env("1:" + b64(randomKey(32)), "1", b64(randomKey(32))));
        byte[] enc = c.fields().encrypt(new byte[0], "a.b:1");
        assertEquals(1 + 12 + 16, enc.length);
        assertArrayEquals(new byte[0], c.fields().decrypt(enc, "a.b:1"));
    }

    @Test
    void formatLaengeUndKeyId() {
        Crypto c = Crypto.fromEnv(env("7:" + b64(randomKey(32)), "7", b64(randomKey(32))));
        byte[] plain = bytes("0123456789");
        byte[] enc = c.fields().encrypt(plain, "x.y:1");
        assertEquals(1 + 12 + plain.length + 16, enc.length);
        assertEquals(7, enc[0] & 0xff);
    }

    @Test
    void falscheAadFuehrtZuFehler() {
        Crypto c = Crypto.fromEnv(env("1:" + b64(randomKey(32)), "1", b64(randomKey(32))));
        byte[] enc = c.fields().encrypt(bytes("geheim"), "chat.message.body:1");
        assertThrows(CryptoException.class, () -> c.fields().decrypt(enc, "chat.message.body:2"));
    }

    @Test
    void aadPflicht() {
        Crypto c = Crypto.fromEnv(env("1:" + b64(randomKey(32)), "1", b64(randomKey(32))));
        assertThrows(IllegalArgumentException.class, () -> c.fields().encrypt(bytes("x"), null));
        assertThrows(IllegalArgumentException.class, () -> c.fields().encrypt(bytes("x"), ""));
        assertThrows(IllegalArgumentException.class, () -> c.fields().encrypt(bytes("x"), "   "));
    }

    @Test
    void gekipptesBitFuehrtZuFehler() {
        Crypto c = Crypto.fromEnv(env("1:" + b64(randomKey(32)), "1", b64(randomKey(32))));
        byte[] enc = c.fields().encrypt(bytes("geheim"), "a.b:1");
        // Nonce, Ciphertext und Tag: jedes Byte ab Index 1 einmal kippen
        for (int i = 1; i < enc.length; i++) {
            byte[] bad = enc.clone();
            bad[i] ^= 0x01;
            assertThrows(CryptoException.class, () -> c.fields().decrypt(bad, "a.b:1"), "Byte " + i);
        }
    }

    @Test
    void zuKurzFuehrtZuFehler() {
        Crypto c = Crypto.fromEnv(env("1:" + b64(randomKey(32)), "1", b64(randomKey(32))));
        assertThrows(CryptoException.class, () -> c.fields().decrypt(new byte[0], "a.b:1"));
        assertThrows(CryptoException.class, () -> c.fields().decrypt(new byte[] {1}, "a.b:1"));
        assertThrows(CryptoException.class, () -> c.fields().decrypt(new byte[1 + 12 + 15], "a.b:1"));
    }

    @Test
    void rotationAlterCiphertextLesbarNeueTragenNeueId() {
        String k1 = b64(randomKey(32));
        String k2 = b64(randomKey(32));
        String search = b64(randomKey(32));
        Crypto alt = Crypto.fromEnv(env("1:" + k1, "1", search));
        Crypto neu = Crypto.fromEnv(env("1:" + k1 + ",2:" + k2, "2", search));

        byte[] plain = bytes("rotation");
        byte[] encAlt = alt.fields().encrypt(plain, "a.b:1");
        byte[] encNeu = neu.fields().encrypt(plain, "a.b:1");

        assertEquals(1, encAlt[0] & 0xff);
        assertEquals(2, encNeu[0] & 0xff);
        assertArrayEquals(plain, neu.fields().decrypt(encAlt, "a.b:1"));
        assertArrayEquals(plain, neu.fields().decrypt(encNeu, "a.b:1"));
    }

    @Test
    void unbekannteKeyIdFuehrtZuFehler() {
        String k1 = b64(randomKey(32));
        String k2 = b64(randomKey(32));
        String search = b64(randomKey(32));
        Crypto nurEins = Crypto.fromEnv(env("1:" + k1, "1", search));
        Crypto zwei = Crypto.fromEnv(env("1:" + k1 + ",2:" + k2, "2", search));

        byte[] enc = zwei.fields().encrypt(bytes("x"), "a.b:1");
        assertThrows(CryptoException.class, () -> nurEins.fields().decrypt(enc, "a.b:1"));

        byte[] patched = nurEins.fields().encrypt(bytes("x"), "a.b:1");
        patched[0] = (byte) 200;
        assertThrows(CryptoException.class, () -> nurEins.fields().decrypt(patched, "a.b:1"));
    }

    @Test
    void tausendNoncesSindVerschieden() {
        Crypto c = Crypto.fromEnv(env("1:" + b64(randomKey(32)), "1", b64(randomKey(32))));
        Set<String> nonces = new HashSet<>();
        byte[] plain = bytes("gleich");
        for (int i = 0; i < 1000; i++) {
            byte[] enc = c.fields().encrypt(plain, "a.b:1");
            nonces.add(b64(Arrays.copyOfRange(enc, 1, 13)));
        }
        assertEquals(1000, nonces.size());
    }

    @Test
    void searchHashDeterministischUndPerContext() {
        Crypto c = Crypto.fromEnv(env("1:" + b64(randomKey(32)), "1", b64(randomKey(32))));
        SearchHash s = c.search();
        byte[] h1 = s.hash("user.email", "a@b.de");
        byte[] h2 = s.hash("user.email", "a@b.de");
        assertEquals(32, h1.length);
        assertArrayEquals(h1, h2);
        assertFalse(Arrays.equals(h1, s.hash("user.phone", "a@b.de")));
        assertFalse(Arrays.equals(h1, s.hash("user.email", "c@d.de")));
    }

    @Test
    void searchHashHaengtVomKeyAb() {
        String k = b64(randomKey(32));
        Crypto a = Crypto.fromEnv(env("1:" + k, "1", b64(randomKey(32))));
        Crypto b = Crypto.fromEnv(env("1:" + k, "1", b64(randomKey(32))));
        assertFalse(Arrays.equals(a.search().hash("c.x", "v"), b.search().hash("c.x", "v")));
    }

    @Test
    void falscheKeyLaengeIstStartfehler() {
        String search = b64(randomKey(32));
        String ok = b64(randomKey(32));
        for (int len : new int[] {16, 31, 33, 64}) {
            String bad = b64(randomKey(len));
            assertThrows(ConfigException.class,
                    () -> Crypto.fromEnv(env("1:" + bad, "1", search)), "Crypto-Key Länge " + len);
            assertThrows(ConfigException.class,
                    () -> Crypto.fromEnv(env("1:" + ok, "1", bad)), "Search-Key Länge " + len);
        }
    }

    @Test
    void fehlendeOderFalscheKonfigurationIstStartfehler() {
        String k1 = b64(randomKey(32));
        String k2 = b64(randomKey(32));
        String search = b64(randomKey(32));

        // fehlende Variablen
        assertThrows(ConfigException.class,
                () -> Crypto.fromEnv(Map.of(Crypto.ENV_ACTIVE, "1", Crypto.ENV_SEARCH_KEY, search)));
        assertThrows(ConfigException.class,
                () -> Crypto.fromEnv(Map.of(Crypto.ENV_KEYS, "1:" + k1, Crypto.ENV_SEARCH_KEY, search)));
        assertThrows(ConfigException.class,
                () -> Crypto.fromEnv(Map.of(Crypto.ENV_KEYS, "1:" + k1, Crypto.ENV_ACTIVE, "1")));
        // aktive ID nicht in Keys, keine Zahl, außerhalb 1..255
        assertThrows(ConfigException.class, () -> Crypto.fromEnv(env("1:" + k1, "2", search)));
        assertThrows(ConfigException.class, () -> Crypto.fromEnv(env("1:" + k1, "abc", search)));
        assertThrows(ConfigException.class, () -> Crypto.fromEnv(env("0:" + k1, "0", search)));
        assertThrows(ConfigException.class, () -> Crypto.fromEnv(env("256:" + k1, "256", search)));
        // doppelte ID
        assertThrows(ConfigException.class, () -> Crypto.fromEnv(env("1:" + k1 + ",1:" + k2, "1", search)));
        // kaputtes Base64 und kaputtes Format
        assertThrows(ConfigException.class, () -> Crypto.fromEnv(env("1:%%%nicht-base64%%%", "1", search)));
        assertThrows(ConfigException.class, () -> Crypto.fromEnv(env(k1, "1", search)));
        assertThrows(ConfigException.class, () -> Crypto.fromEnv(env("1:" + k1, "1", "%%%nicht-base64%%%")));
    }

    @Test
    void exceptionMessagesNennenVariableAberNieDenWert() {
        String k1 = b64(randomKey(32));
        String kurz = b64(randomKey(16));
        String lang = b64(randomKey(48));
        String search = b64(randomKey(32));

        ConfigException e1 = assertThrows(ConfigException.class,
                () -> Crypto.fromEnv(env("1:" + kurz, "1", search)));
        assertTrue(e1.getMessage().contains(Crypto.ENV_KEYS), e1.getMessage());
        assertNoKeyMaterial(e1.getMessage(), kurz);

        ConfigException e2 = assertThrows(ConfigException.class,
                () -> Crypto.fromEnv(env("1:" + k1, "1", lang)));
        assertTrue(e2.getMessage().contains(Crypto.ENV_SEARCH_KEY), e2.getMessage());
        assertNoKeyMaterial(e2.getMessage(), lang);

        ConfigException e3 = assertThrows(ConfigException.class,
                () -> Crypto.fromEnv(env("1:" + k1, "9", search)));
        assertTrue(e3.getMessage().contains(Crypto.ENV_ACTIVE), e3.getMessage());
        assertNoKeyMaterial(e3.getMessage(), k1);
        assertNoKeyMaterial(e3.getMessage(), search);

        ConfigException e4 = assertThrows(ConfigException.class,
                () -> Crypto.fromEnv(env("1:" + k1 + ",1:" + kurz, "1", search)));
        assertNoKeyMaterial(e4.getMessage(), k1);
        assertNoKeyMaterial(e4.getMessage(), kurz);
    }

    @Test
    void laufzeitExceptionsEnthaltenKeinKeyMaterial() {
        String k1 = b64(randomKey(32));
        String search = b64(randomKey(32));
        Crypto c = Crypto.fromEnv(env("1:" + k1, "1", search));
        byte[] enc = c.fields().encrypt(bytes("x"), "a.b:1");

        CryptoException e = assertThrows(CryptoException.class, () -> c.fields().decrypt(enc, "a.b:2"));
        String msg = String.valueOf(e.getMessage());
        assertNoKeyMaterial(msg, k1);
        assertNoKeyMaterial(msg, search);
    }

    @Test
    void toStringEnthaeltKeinKeyMaterial() {
        String k1 = b64(randomKey(32));
        String k2 = b64(randomKey(32));
        String search = b64(randomKey(32));
        Crypto c = Crypto.fromEnv(env("1:" + k1 + ",2:" + k2, "2", search));
        for (String s : new String[] {c.toString(), c.fields().toString(), c.search().toString()}) {
            assertNotNull(s);
            for (String key : new String[] {k1, k2, search}) {
                assertNoKeyMaterial(s, key);
            }
        }
    }

    // --- Nachträge nach dem Review ---

    /** Der context ist längenpräfixiert: ("a", "bc") und ("ab", "c") ergeben verschiedene Hashes. */
    @Test
    void searchHashContextIstEindeutigAbgegrenzt() {
        SearchHash s = Crypto.fromEnv(env("1:" + b64(randomKey(32)), "1", b64(randomKey(32)))).search();
        assertFalse(Arrays.equals(s.hash("a", "bc"), s.hash("ab", "c")));
        assertFalse(Arrays.equals(s.hash("user.email", ""), s.hash("user.emai", "l")));
    }

    @Test
    void suchKeyGleichCryptoKeyIstStartfehler() {
        String k = b64(randomKey(32));
        ConfigException e = assertThrows(ConfigException.class, () -> Crypto.fromEnv(env("1:" + k, "1", k)));
        assertTrue(e.getMessage().contains(Crypto.ENV_SEARCH_KEY), e.getMessage());
        assertNoKeyMaterial(e.getMessage(), k);
    }

    /** Kaputte Eingaben auf den Pfaden über NumberFormatException und Base64: kein Wert, keine Cause. */
    @Test
    void kaputteEingabenLeakenNichts() {
        String canary = "SECRETCANARY";
        String k = b64(randomKey(32));
        String s = b64(randomKey(32));
        for (Map<String, String> e : java.util.List.of(
                env(canary + ":" + k, "1", s),
                env("1:" + canary + "%%", "1", s),
                env("1:" + k, canary, s),
                env("1:" + k, "1", canary + "%%"),
                env(k, "1", s))) {
            ConfigException ex = assertThrows(ConfigException.class, () -> Crypto.fromEnv(e));
            assertFalse(ex.getMessage().contains(canary), ex.getMessage());
            assertNoKeyMaterial(ex.getMessage(), k);
            assertNull(ex.getCause(), ex.getMessage());
        }
        ConfigException ohneId = assertThrows(ConfigException.class, () -> Crypto.fromEnv(env(k, "1", s)));
        assertTrue(ohneId.getMessage().contains("<id>:<base64>"), ohneId.getMessage());
    }

    @Test
    void keyId255UndGleicheIdMitAnderemKey() {
        String s = b64(randomKey(32));
        Crypto c255 = Crypto.fromEnv(env("255:" + b64(randomKey(32)), "255", s));
        byte[] enc = c255.fields().encrypt(bytes("x"), "a.b:1");
        assertEquals(255, enc[0] & 0xff);
        assertArrayEquals(bytes("x"), c255.fields().decrypt(enc, "a.b:1"));

        Crypto andererKey = Crypto.fromEnv(env("255:" + b64(randomKey(32)), "255", s));
        assertThrows(CryptoException.class, () -> andererKey.fields().decrypt(enc, "a.b:1"));
    }

    /** Key-ID 1 → 2 gekippt, beide Keys vorhanden: der Tag passt nicht mehr. */
    @Test
    void gekippteKeyIdFuehrtZuFehler() {
        Crypto c = Crypto.fromEnv(env("1:" + b64(randomKey(32)) + ",2:" + b64(randomKey(32)), "1",
                b64(randomKey(32))));
        byte[] enc = c.fields().encrypt(bytes("x"), "a.b:1");
        enc[0] = 2;
        assertThrows(CryptoException.class, () -> c.fields().decrypt(enc, "a.b:1"));
    }

    /** Weder der volle Base64-Wert noch ein erkennbarer Teil davon darf vorkommen. */
    private static void assertNoKeyMaterial(String text, String base64Key) {
        assertFalse(text.contains(base64Key), "voller Key in: " + text);
        assertFalse(text.contains(base64Key.substring(0, 12)), "Key-Anfang in: " + text);
        assertFalse(text.contains(base64Key.substring(base64Key.length() / 2 - 6, base64Key.length() / 2 + 6)),
                "Key-Mitte in: " + text);
    }
}
