package io.github.luckylca.bilienhance.data.media;

import java.security.GeneralSecurityException;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-128-CBC decryption for HLS media segments.
 *
 * <p>The player this module feeds never fetches an {@code #EXT-X-KEY} URI (measured: for three
 * keyed sources the proxy saw only the playlist and the same segment twice, with no key request and
 * no key cache hit), so it cannot decrypt and reports an item error. The proxy already fetches the
 * segments, so it fetches the key once and hands the player plaintext instead.
 */
public final class HlsAes128 {

    public static final int KEY_BYTES = 16;
    public static final int BLOCK_BYTES = 16;

    private HlsAes128() {}

    public static boolean isValidKey(byte[] key) {
        return key != null && key.length == KEY_BYTES;
    }

    /** The IV HLS derives when the key directive carries no explicit {@code IV} attribute. */
    public static byte[] ivForSequence(long sequence) {
        byte[] iv = new byte[BLOCK_BYTES];
        long value = sequence;
        for (int index = BLOCK_BYTES - 1; index >= 0 && value != 0; index--) {
            iv[index] = (byte) (value & 0xFF);
            value >>>= 8;
        }
        return iv;
    }

    /**
     * Decrypt one segment and strip the PKCS7 padding.
     *
     * @return the plaintext, or null when the key or ciphertext cannot produce one. A null result
     *         must be treated as "serve the original bytes" rather than as an empty segment.
     */
    public static byte[] decrypt(byte[] ciphertext, byte[] key, byte[] iv) {
        byte[] plain = decryptPrefix(ciphertext, key, iv);
        if (plain == null) return null;
        int unpadded = unpaddedLength(plain);
        if (unpadded < 0) return plain;
        byte[] trimmed = new byte[unpadded];
        System.arraycopy(plain, 0, trimmed, 0, unpadded);
        return trimmed;
    }

    /** Decrypt complete opening blocks for a container probe, without treating the prefix as EOF. */
    public static byte[] decryptPrefix(byte[] ciphertext, byte[] key, byte[] iv) {
        if (ciphertext == null || ciphertext.length == 0
                || ciphertext.length % BLOCK_BYTES != 0 || !isValidKey(key) || iv == null
                || iv.length != BLOCK_BYTES) {
            return null;
        }
        byte[] plain;
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new IvParameterSpec(iv));
            plain = cipher.doFinal(ciphertext);
        } catch (GeneralSecurityException failure) {
            return null;
        }
        return plain;
    }

    /** @return the length after a valid PKCS7 pad, or -1 when the pad is not well formed */
    private static int unpaddedLength(byte[] plain) {
        int pad = plain[plain.length - 1] & 0xFF;
        if (pad == 0 || pad > BLOCK_BYTES || pad > plain.length) return -1;
        for (int index = plain.length - pad; index < plain.length; index++) {
            if ((plain[index] & 0xFF) != pad) return -1;
        }
        return plain.length - pad;
    }
}
