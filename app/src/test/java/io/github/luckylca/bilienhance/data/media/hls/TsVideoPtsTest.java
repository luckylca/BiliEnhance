package io.github.luckylca.bilienhance.data.media.hls;

import org.junit.Test;
import static org.junit.Assert.*;

public final class TsVideoPtsTest {
    private static byte[] packet(long ticks, int streamId) {
        byte[] bytes = new byte[188 * 4];
        for (int i = 0; i < bytes.length; i += 188) { bytes[i] = 0x47; bytes[i + 3] = 0x10; }
        bytes[1] = 0x40;
        int pes = 4; bytes[pes + 2] = 1; bytes[pes + 3] = (byte) streamId;
        bytes[pes + 6] = (byte) 0x80; bytes[pes + 7] = (byte) 0x80; bytes[pes + 8] = 5;
        int at = pes + 9;
        bytes[at] = (byte) (0x21 | ((ticks >>> 29) & 14));
        bytes[at + 1] = (byte) (ticks >>> 22);
        bytes[at + 2] = (byte) (((ticks >>> 14) & 254) | 1);
        bytes[at + 3] = (byte) (ticks >>> 7);
        bytes[at + 4] = (byte) (((ticks << 1) & 254) | 1);
        return bytes;
    }
    @Test public void readsTheFullThirtyThreeBitVideoPts() {
        byte[] bytes = packet(8000000000L, 0xe0);
        assertEquals(Long.valueOf(8000000000L / 90), TsVideoPts.firstMillis(bytes, bytes.length));
    }
    @Test public void imagePrefixDoesNotBecomeTheTsSyncByte() {
        byte[] ts = packet(135000, 0xe0), image = new byte[ts.length + 10];
        image[0] = (byte) 0x89; image[1] = 0x50; image[2] = 0x4e; image[3] = 0x47;
        System.arraycopy(ts, 0, image, 10, ts.length);
        assertEquals(Long.valueOf(1500), TsVideoPts.firstMillis(image, image.length));
    }
    @Test public void audioPtsCannotStandInForVideoPts() {
        byte[] bytes = packet(135000, 0xc0);
        assertNull(TsVideoPts.firstMillis(bytes, bytes.length));
    }
    @Test public void damagedOrScrambledPacketsProvideNoDeletionEvidence() {
        byte[] bytes = packet(135000, 0xe0); bytes[1] |= (byte) 0x80;
        assertNull(TsVideoPts.firstMillis(bytes, bytes.length));
        bytes = packet(135000, 0xe0); bytes[3] |= (byte) 0x80;
        assertNull(TsVideoPts.firstMillis(bytes, bytes.length));
    }
    @Test public void invalidPtsMarkerAndTruncatedPayloadAreRejected() {
        byte[] bytes = packet(135000, 0xe0); bytes[13] &= (byte) 0xfe;
        assertNull(TsVideoPts.firstMillis(bytes, bytes.length));
        assertNull(TsVideoPts.firstMillis(new byte[16], 16));
    }
    @Test public void unreasonableAdaptationLengthCannotReadIntoTheNextPacket() {
        byte[] bytes = packet(135000, 0xe0); bytes[3] = 0x30; bytes[4] = (byte) 255;
        assertNull(TsVideoPts.firstMillis(bytes, bytes.length));
    }
}
