package yb.kernel.crypto;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/**
 * Feldverschlüsselung mit AES-256-GCM. Format für {@code bytea}: {@code [keyId 1 Byte][nonce 12][ciphertext+tag 16]}.
 * Verschlüsselt wird mit dem aktiven Key, entschlüsselt mit dem Key, dessen ID im Ciphertext steht (Rotation).
 * Die AAD ist Pflicht und bindet den Ciphertext an seinen Ort, z. B. {@code "chat.message.body:" + id}.
 */
public final class FieldCrypto {

    static final int NONCE_BYTES = 12;
    static final int TAG_BITS = 128;
    private static final String CIPHER = "AES/GCM/NoPadding";

    private final Map<Integer, SecretKey> keys;
    private final int activeId;
    private final SecureRandom random = new SecureRandom();

    FieldCrypto(Map<Integer, SecretKey> keys, int activeId) {
        this.keys = Map.copyOf(keys);
        this.activeId = activeId;
        if (!this.keys.containsKey(activeId)) {
            throw new IllegalArgumentException("aktiver Key " + activeId + " fehlt");
        }
    }

    /** Verschlüsselt {@code plain} mit dem aktiven Key. {@code aad} nennt Ort und ID, z. B. {@code "chat.message.body:42"}. */
    public byte[] encrypt(byte[] plain, String aad) {
        Objects.requireNonNull(plain, "plain");
        byte[] aadBytes = aad(aad);
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            Cipher c = Cipher.getInstance(CIPHER);
            c.init(Cipher.ENCRYPT_MODE, keys.get(activeId), new GCMParameterSpec(TAG_BITS, nonce));
            c.updateAAD(aadBytes);
            byte[] sealed = c.doFinal(plain);
            byte[] out = new byte[1 + NONCE_BYTES + sealed.length];
            out[0] = (byte) activeId;
            System.arraycopy(nonce, 0, out, 1, NONCE_BYTES);
            System.arraycopy(sealed, 0, out, 1 + NONCE_BYTES, sealed.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new CryptoException("Verschlüsselung fehlgeschlagen (" + e.getClass().getSimpleName() + ")");
        }
    }

    /**
     * Entschlüsselt mit dem Key aus dem ersten Byte. Falsche AAD, ein verändertes Bit oder ein unbekannter Key
     * sind eine {@link CryptoException}.
     */
    public byte[] decrypt(byte[] data, String aad) {
        Objects.requireNonNull(data, "data");
        byte[] aadBytes = aad(aad);
        if (data.length < 1 + NONCE_BYTES + TAG_BITS / 8) {
            throw new CryptoException("Ciphertext ist zu kurz");
        }
        int keyId = Byte.toUnsignedInt(data[0]);
        SecretKey key = keys.get(keyId);
        if (key == null) {
            throw new CryptoException("Ciphertext nutzt die unbekannte Key-ID " + keyId);
        }
        try {
            Cipher c = Cipher.getInstance(CIPHER);
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, data, 1, NONCE_BYTES));
            c.updateAAD(aadBytes);
            return c.doFinal(data, 1 + NONCE_BYTES, data.length - 1 - NONCE_BYTES);
        } catch (AEADBadTagException e) {
            throw new CryptoException("Entschlüsselung fehlgeschlagen: Ciphertext verändert oder falsche AAD");
        } catch (GeneralSecurityException e) {
            throw new CryptoException("Entschlüsselung fehlgeschlagen (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static byte[] aad(String aad) {
        if (aad == null || aad.isBlank()) {
            throw new IllegalArgumentException("AAD ist Pflicht, z. B. \"chat.message.body:\" + id");
        }
        return aad.getBytes(StandardCharsets.UTF_8);
    }

    /** Nur IDs, nie Key-Material. */
    @Override
    public String toString() {
        return "FieldCrypto[active=" + activeId + ", keys=" + new TreeSet<>(keys.keySet()) + "]";
    }
}
