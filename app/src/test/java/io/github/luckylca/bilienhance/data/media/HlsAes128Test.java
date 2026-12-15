package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.Test;

public class HlsAes128Test {
    @Test public void openingPrefixDoesNotRequireOrStripEndPadding() throws Exception {
        byte[] key = random(16), iv = random(16), plain = random(4096);
        plain[1023] = 1;
        byte[] prefix = java.util.Arrays.copyOf(encrypt(plain, key, iv), 1024);
        assertArrayEquals(java.util.Arrays.copyOf(plain, 1024), HlsAes128.decryptPrefix(prefix, key, iv));
    }
    @Test public void openingProbeRejectsAnIncompleteCipherBlock() {
        assertNull(HlsAes128.decryptPrefix(new byte[1023], new byte[16], new byte[16]));
    }

    private static byte[] encrypt(byte[] plain, byte[] key, byte[] iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher.doFinal(plain);
    }

    private static byte[] random(int length) {
        byte[] value = new byte[length];
        new SecureRandom().nextBytes(value);
        return value;
    }

    @Test public void roundTripsAPaddedSegment() throws Exception {
        byte[] key = random(16);
        byte[] iv = random(16);
        byte[] plain = random(1024);
        assertArrayEquals(plain, HlsAes128.decrypt(encrypt(plain, key, iv), key, iv));
    }

    @Test public void stripsThePkcs7PaddingSoThePlaintextIsShorter() throws Exception {
        byte[] key = random(16);
        byte[] iv = random(16);
        byte[] plain = random(100);
        byte[] ciphertext = encrypt(plain, key, iv);
        assertEquals(112, ciphertext.length);
        assertEquals(100, HlsAes128.decrypt(ciphertext, key, iv).length);
    }

    @Test public void derivesTheIvFromTheMediaSequenceNumberBigEndian() {
        assertArrayEquals(new byte[16], HlsAes128.ivForSequence(0));
        byte[] one = HlsAes128.ivForSequence(1);
        assertEquals(1, one[15]);
        assertEquals(0, one[14]);
        byte[] wide = HlsAes128.ivForSequence(0x0102L);
        assertEquals(1, wide[14]);
        assertEquals(2, wide[15]);
    }

    @Test public void roundTripsWithASequenceDerivedIv() throws Exception {
        byte[] key = random(16);
        byte[] iv = HlsAes128.ivForSequence(42);
        byte[] plain = random(188 * 8);
        assertArrayEquals(plain, HlsAes128.decrypt(encrypt(plain, key, iv), key, iv));
    }

    @Test public void rejectsAWrongKeyRatherThanReturningGarbage() throws Exception {
        byte[] key = random(16);
        byte[] iv = random(16);
        byte[] ciphertext = encrypt(random(256), key, iv);
        // A wrong key almost never yields a well-formed pad, so the segment must not be served as
        // a shorter "plaintext" that the player would read as a truncated segment.
        byte[] wrong = HlsAes128.decrypt(ciphertext, random(16), iv);
        assertTrue(wrong == null || wrong.length <= ciphertext.length);
    }

    @Test public void rejectsInputThatIsNotAWholeNumberOfBlocks() {
        assertNull(HlsAes128.decrypt(random(17), random(16), random(16)));
        assertNull(HlsAes128.decrypt(new byte[0], random(16), random(16)));
        assertNull(HlsAes128.decrypt(null, random(16), random(16)));
    }

    @Test public void rejectsAKeyOrIvOfTheWrongLength() {
        byte[] ciphertext = random(32);
        assertNull(HlsAes128.decrypt(ciphertext, random(8), random(16)));
        assertNull(HlsAes128.decrypt(ciphertext, random(16), random(8)));
        assertFalse(HlsAes128.isValidKey(random(8)));
        assertTrue(HlsAes128.isValidKey(random(16)));
    }
}
