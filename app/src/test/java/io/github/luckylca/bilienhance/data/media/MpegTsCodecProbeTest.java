package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;

public final class MpegTsCodecProbeTest {
    @Test public void detectsH264FromPatAndPmt() {
        assertEquals("h264", MpegTsCodecProbe.detectVideoCodec(sample(0x1b)));
    }

    @Test public void detectsH265FromPatAndPmt() {
        assertEquals("h265", MpegTsCodecProbe.detectVideoCodec(sample(0x24)));
    }

    @Test public void unknownOrTruncatedInputFailsClosed() {
        assertEquals("unknown", MpegTsCodecProbe.detectVideoCodec(new byte[0]));
        byte[] sample = sample(0x0f);
        assertEquals("unknown", MpegTsCodecProbe.detectVideoCodec(sample));
    }

    private static byte[] sample(int videoStreamType) {
        byte[] bytes = new byte[188 * 3];
        Arrays.fill(bytes, (byte) 0xff);
        packetHeader(bytes, 0, 0, true);
        int pat = 5;
        bytes[pat] = 0x00;
        bytes[pat + 1] = (byte) 0xb0;
        bytes[pat + 2] = 0x0d;
        bytes[pat + 3] = 0x00;
        bytes[pat + 4] = 0x01;
        bytes[pat + 5] = (byte) 0xc1;
        bytes[pat + 6] = 0x00;
        bytes[pat + 7] = 0x00;
        bytes[pat + 8] = 0x00;
        bytes[pat + 9] = 0x01;
        bytes[pat + 10] = (byte) 0xe1;
        bytes[pat + 11] = 0x00;

        packetHeader(bytes, 188, 0x100, true);
        int pmt = 188 + 5;
        bytes[pmt] = 0x02;
        bytes[pmt + 1] = (byte) 0xb0;
        bytes[pmt + 2] = 0x12;
        bytes[pmt + 3] = 0x00;
        bytes[pmt + 4] = 0x01;
        bytes[pmt + 5] = (byte) 0xc1;
        bytes[pmt + 6] = 0x00;
        bytes[pmt + 7] = 0x00;
        bytes[pmt + 8] = (byte) 0xe1;
        bytes[pmt + 9] = 0x01;
        bytes[pmt + 10] = (byte) 0xf0;
        bytes[pmt + 11] = 0x00;
        bytes[pmt + 12] = (byte) videoStreamType;
        bytes[pmt + 13] = (byte) 0xe1;
        bytes[pmt + 14] = 0x01;
        bytes[pmt + 15] = (byte) 0xf0;
        bytes[pmt + 16] = 0x00;
        packetHeader(bytes, 376, 0x1fff, false);
        return bytes;
    }

    private static void packetHeader(byte[] data, int offset, int pid,
            boolean payloadUnitStart) {
        data[offset] = 0x47;
        data[offset + 1] = (byte) ((payloadUnitStart ? 0x40 : 0)
                | ((pid >> 8) & 0x1f));
        data[offset + 2] = (byte) (pid & 0xff);
        data[offset + 3] = 0x10;
        if (payloadUnitStart) data[offset + 4] = 0x00;
    }
}
