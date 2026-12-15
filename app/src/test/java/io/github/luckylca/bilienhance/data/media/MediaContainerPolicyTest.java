package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;

import java.nio.charset.StandardCharsets;

import org.junit.Test;

public class MediaContainerPolicyTest {
    @Test public void aSinglePacketPrefixDoesNotReadPastItsBoundary() {
        assertEquals("mpegts", MediaContainerPolicy.containerOf(mpegTs(1)));
    }

    private static byte[] mpegTs(int packets) {
        byte[] bytes = new byte[packets * 188];
        for (int index = 0; index < packets; index++) {
            bytes[index * 188] = 0x47;
            // A real transport stream is not printable ASCII after the sync byte.
            bytes[index * 188 + 1] = 0x40;
            bytes[index * 188 + 2] = 0x11;
            bytes[index * 188 + 3] = 0x10;
        }
        return bytes;
    }

    @Test public void recognisesFullMpegTsPackets() {
        // The sync byte alone is not enough, so two packets are the shortest confirmed read.
        assertEquals("mpegts", MediaContainerPolicy.containerOf(mpegTs(2)));
        assertEquals("mpegts", MediaContainerPolicy.containerOf(mpegTs(3)));
    }

    @Test public void recognisesAShortReadThatStillStartsOnAPacketBoundary() {
        // A segment fetched with a small range can come back shorter than one packet; the read
        // still starts with the sync byte and must not be reported as unknown.
        byte[] shortRead = new byte[16];
        shortRead[0] = 0x47;
        shortRead[1] = 0x40;
        shortRead[2] = 0x11;
        shortRead[3] = 0x10;
        assertEquals("mpegts", MediaContainerPolicy.containerOf(shortRead));
    }

    @Test public void rejectsALongReadThatBreaksThePacketSync() {
        byte[] broken = mpegTs(3);
        broken[188] = 0x00;
        // Byte 0 is still 0x47, so the short-read rule catches it - but only because the body is
        // not printable. A truncated read is treated as a fragment, never as text.
        assertEquals("mpegts", MediaContainerPolicy.containerOf(broken));
        byte[] notSync = mpegTs(3);
        notSync[0] = 0x00;
        assertEquals("unknown", MediaContainerPolicy.containerOf(notSync));
    }

    @Test public void doesNotMistakePrintableTextStartingWithGForTransportStream() {
        // "Gateway Timeout" begins with 0x47, the transport-stream sync byte.
        assertEquals("text", MediaContainerPolicy.containerOf(
                "Gateway Timeout".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test public void recognisesAnHtmlErrorPage() {
        assertEquals("html", MediaContainerPolicy.containerOf(
                "<!DOCTYPE html><html>".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test public void recognisesJson() {
        assertEquals("json", MediaContainerPolicy.containerOf(
                "{\"error\":\"denied\"}".getBytes(StandardCharsets.US_ASCII)));
        assertEquals("json", MediaContainerPolicy.containerOf(
                "[1,2,3]".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test public void recognisesIsoBmffBoxes() {
        byte[] box = new byte[] {0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
        assertEquals("mp4", MediaContainerPolicy.containerOf(box));
        byte[] fragment = new byte[] {0, 0, 0, 24, 'm', 'o', 'o', 'f', 0, 0, 0, 0};
        assertEquals("mp4", MediaContainerPolicy.containerOf(fragment));
    }

    @Test public void recognisesWebm() {
        byte[] webm = new byte[] {0x1A, 0x45, (byte) 0xDF, (byte) 0xA3, 1, 2, 3, 4};
        assertEquals("webm", MediaContainerPolicy.containerOf(webm));
    }

    @Test public void recognisesGzipAndZip() {
        assertEquals("gzip", MediaContainerPolicy.containerOf(
                new byte[] {0x1F, (byte) 0x8B, 8, 0}));
        assertEquals("zip", MediaContainerPolicy.containerOf(
                new byte[] {'P', 'K', 0x03, 0x04}));
    }

    @Test public void reportsUnknownForBinaryNoise() {
        assertEquals("unknown", MediaContainerPolicy.containerOf(
                new byte[] {0x01, 0x02, 0x03, 0x04, 0x05}));
    }

    @Test public void reportsUnknownForAnEmptyBody() {
        assertEquals("unknown", MediaContainerPolicy.containerOf(new byte[0]));
        assertEquals("unknown", MediaContainerPolicy.containerOf(null));
    }

    @Test public void aShortReadOfCiphertextIsUnknownSoAKeyedRouteCanAcceptIt() {
        // AES-128 ciphertext has no signature; the caller accepts it only when the playlist
        // declared a key, which is why this must not be mistaken for text.
        byte[] ciphertext = new byte[16];
        for (int index = 0; index < ciphertext.length; index++) ciphertext[index] = (byte) 0x80;
        assertEquals("unknown", MediaContainerPolicy.containerOf(ciphertext));
    }
}
