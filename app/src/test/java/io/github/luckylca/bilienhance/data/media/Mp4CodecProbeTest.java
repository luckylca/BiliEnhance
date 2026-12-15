package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;

public final class Mp4CodecProbeTest {
    @Test public void detectsAvcSampleEntryInFrontLoadedMoov() throws Exception {
        assertEquals("h264", Mp4CodecProbe.detectVideoCodec(file("avc1")));
    }

    @Test public void detectsHevcAndAv1SampleEntries() throws Exception {
        assertEquals("h265", Mp4CodecProbe.detectVideoCodec(file("hvc1")));
        assertEquals("av1", Mp4CodecProbe.detectVideoCodec(file("av01")));
    }

    @Test public void detectsTrailingMoovInAFileTailRange() throws Exception {
        byte[] metadata = file("hev1");
        byte[] suffix = new byte[32 + metadata.length];
        suffix[0] = 0x20;
        suffix[3] = 0x40; // An unrelated partial mdat fragment at the beginning of a range.
        System.arraycopy(metadata, 0, suffix, 32, metadata.length);
        assertEquals("h265", Mp4CodecProbe.detectVideoCodec(suffix));
    }

    @Test public void rejectsUnknownOrTruncatedBoxes() {
        assertEquals("unknown", Mp4CodecProbe.detectVideoCodec(new byte[0]));
        assertEquals("unknown", Mp4CodecProbe.detectVideoCodec(new byte[] {
                0, 0, 0, 32, 'm', 'o', 'o', 'v', 0, 0, 0, 0
        }));
    }

    private static byte[] file(String sampleEntry) throws IOException {
        ByteArrayOutputStream stsd = new ByteArrayOutputStream();
        stsd.write(new byte[] {0, 0, 0, 0, 0, 0, 0, 1});
        stsd.write(box(sampleEntry, new byte[0]));
        byte[] sampleTable = box("stsd", stsd.toByteArray());
        return box("moov", box("trak", box("mdia", box("minf",
                box("stbl", sampleTable)))));
    }

    private static byte[] box(String type, byte[] payload) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int size = payload.length + 8;
        output.write(new byte[] {(byte) (size >>> 24), (byte) (size >>> 16),
                (byte) (size >>> 8), (byte) size});
        output.write(type.getBytes(StandardCharsets.US_ASCII));
        output.write(payload);
        return output.toByteArray();
    }
}
