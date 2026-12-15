package io.github.luckylca.bilienhance.data.media;

import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

public final class OfflinePlanCodecTest {
    @Test public void thousandsOfSegmentsFitTheBinderBudgetAndRoundTrip() throws Exception {
        StringBuilder text = new StringBuilder("{\"title\":\"第三方缓存\",\"assets\":[");
        for (int i = 0; i < 4096; i++) text.append("{\"url\":\"http://127.0.0.1:18765/0123456789abcdef0123456789abcdef/r/").append(i).append(".ts\",\"bytes\":0},");
        text.append("]}"); String original = text.toString();
        String packed = OfflinePlanCodec.pack(original);
        assertTrue(packed.length() < 100000); assertEquals(original, OfflinePlanCodec.unpack(packed));
    }
    @Test public void smallRecordsRemainReadable() throws Exception {
        String json = "{\"key\":\"fixture\"}"; assertEquals(json, OfflinePlanCodec.pack(json));
        assertEquals(json, OfflinePlanCodec.unpack(json));
    }
    @Test public void malformedAndOversizedDescriptionsFailClosed() throws Exception {
        try { OfflinePlanCodec.unpack("bcf-gzip-v1:not_base64"); fail(); } catch (IOException expected) { }
        try { OfflinePlanCodec.pack("x".repeat(3 * 1024 * 1024 + 1)); fail(); } catch (IOException expected) { }
    }
}
