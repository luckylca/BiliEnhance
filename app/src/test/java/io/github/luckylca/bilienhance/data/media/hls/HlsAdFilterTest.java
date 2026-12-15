package io.github.luckylca.bilienhance.data.media.hls;

import org.junit.Test;
import java.util.HashMap;
import java.util.Map;
import static org.junit.Assert.*;

public final class HlsAdFilterTest {
    private static final String BASE = "https://fixture.invalid/final/index.m3u8";
    private static String playlist(int adDuration) {
        return "#EXTM3U\n#EXT-X-TARGETDURATION:400\n#EXT-X-MEDIA-SEQUENCE:7\n"
                + "#EXTINF:100,\na.ts\n#EXT-X-DISCONTINUITY\n#EXT-X-PROGRAM-DATE-TIME:2026-12-08T00:00:00Z\n"
                + "#EXTINF:" + adDuration + ",\nb.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:300,\nc.ts\n#EXT-X-ENDLIST\n";
    }
    private static Map<String, Long> pts(long b) {
        Map<String, Long> values = new HashMap<>();
        values.put("https://fixture.invalid/final/a.ts", 1400L);
        values.put("https://fixture.invalid/final/b.ts", b);
        values.put("https://fixture.invalid/final/c.ts", 101400L);
        return values;
    }
    @Test public void removesOnlyTheTimestampConfirmedGroupAndItsAttachedTags() {
        HlsAdFilter.Result result = HlsAdFilter.filter(HlsAdFilter.analyze(playlist(19), BASE), pts(1500));
        assertEquals(1, result.removedGroups);
        assertEquals(19000, result.removedMs);
        assertTrue(result.content.contains("#EXT-X-MEDIA-SEQUENCE:7"));
        assertTrue(result.content.contains("a.ts"));
        assertTrue(result.content.contains("c.ts"));
        assertFalse(result.content.contains("b.ts"));
        assertFalse(result.content.contains("PROGRAM-DATE-TIME"));
        assertTrue(result.content.endsWith("#EXT-X-ENDLIST\n"));
    }
    @Test public void aShortGroupOnTheMainTimelineIsRetainedByteForByte() {
        Map<String, Long> values = pts(101400); values.put("https://fixture.invalid/final/c.ts", 120400L);
        String original = playlist(19);
        assertEquals(original, HlsAdFilter.filter(HlsAdFilter.analyze(original, BASE), values).content);
    }
    @Test public void unknownTimestampKeepsTheEntireUnknownGroup() {
        Map<String, Long> values = pts(1500); values.remove("https://fixture.invalid/final/b.ts");
        String original = playlist(19);
        assertEquals(original, HlsAdFilter.filter(HlsAdFilter.analyze(original, BASE), values).content);
    }
    @Test public void aLongIndependentGroupIsNotDeleted() {
        String original = playlist(61);
        assertEquals(original, HlsAdFilter.filter(HlsAdFilter.analyze(original, BASE), pts(1500)).content);
    }
    @Test public void adjacentIndependentGroupsShareTheSixtySecondCeiling() {
        String original = playlist(40).replace("#EXTINF:300,", "#EXTINF:40,\nd.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:300,");
        Map<String, Long> values = pts(1500); values.put("https://fixture.invalid/final/d.ts", 41500L);
        assertEquals(original, HlsAdFilter.filter(HlsAdFilter.analyze(original, BASE), values).content);
    }
    @Test public void encryptionAndByteRangesNeverReachTimestampProbing() {
        assertEquals("encrypted", HlsAdFilter.analyze(playlist(19).replace("#EXTINF:100,", "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n#EXTINF:100,"), BASE).reason);
        assertEquals("byterange", HlsAdFilter.analyze(playlist(19).replace("a.ts", "#EXT-X-BYTERANGE:200@0\na.ts"), BASE).reason);
    }
    @Test public void clearedEncryptionIsNotMistakenForAnEncryptedStream() {
        String original = playlist(19).replace("#EXTINF:100,", "#EXT-X-KEY:METHOD=NONE\n#EXTINF:100,");
        assertEquals(1, HlsAdFilter.filter(HlsAdFilter.analyze(original, BASE), pts(1500)).removedGroups);
    }
    @Test public void mastersAndLiveStreamsArePassedThrough() {
        assertEquals("master_playlist", HlsAdFilter.analyze("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=500000\nlow.m3u8\n", BASE).reason);
        assertEquals("live_or_incomplete", HlsAdFilter.analyze(playlist(19).replace("#EXT-X-ENDLIST\n", ""), BASE).reason);
    }
    @Test public void initializationSegmentsAndVariablesAreNotGuessed() {
        assertEquals("unsupported_layout", HlsAdFilter.analyze(playlist(19).replace("#EXTINF:100,", "#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:100,"), BASE).reason);
        assertEquals("unsupported_layout", HlsAdFilter.analyze(playlist(19).replace("#EXTINF:100,", "#EXT-X-DEFINE:NAME=\"a\",VALUE=\"b\"\n#EXTINF:100,"), BASE).reason);
    }
    @Test public void relativeAddressesUseTheFinalPlaylistBase() {
        HlsAdFilter.Analysis analysis = HlsAdFilter.analyze(playlist(19), BASE);
        assertEquals("https://fixture.invalid/final/b.ts", analysis.groups.get(1).firstUri);
    }
    @Test public void invalidDurationOrMissingUriPreservesOriginal() {
        assertNotNull(HlsAdFilter.analyze(playlist(19).replace("#EXTINF:100,", "#EXTINF:NaN,"), BASE).reason);
        assertNotNull(HlsAdFilter.analyze(playlist(19).replace("a.ts\n", ""), BASE).reason);
    }
    @Test public void discontinuitySequenceHeaderDoesNotCreateAGroup() {
        HlsAdFilter.Analysis analysis = HlsAdFilter.analyze(playlist(19).replace("#EXTM3U", "#EXTM3U\n#EXT-X-DISCONTINUITY-SEQUENCE:50"), BASE);
        assertEquals(3, analysis.groups.size());
    }
}
