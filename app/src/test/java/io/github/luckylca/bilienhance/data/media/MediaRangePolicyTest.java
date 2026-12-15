package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class MediaRangePolicyTest {

    @Test public void acceptsOnlyTheSupportedRangeSyntax() {
        assertTrue(MediaRangePolicy.isWellFormed("bytes=0-"));
        assertTrue(MediaRangePolicy.isWellFormed("bytes=0-1023"));
        assertTrue(MediaRangePolicy.isWellFormed(" BYTES=0- "));
        assertFalse(MediaRangePolicy.isWellFormed("bytes=-1023"));
        assertFalse(MediaRangePolicy.isWellFormed("bytes=abc"));
        assertFalse(MediaRangePolicy.isWellFormed("bytes=0-1023,2048-3071"));
        assertFalse(MediaRangePolicy.isWellFormed("items=0-"));
        assertFalse(MediaRangePolicy.isWellFormed(""));
        assertFalse(MediaRangePolicy.isWellFormed(null));
    }

    @Test public void clampsAnOpenRangeToTheUpstreamBudget() throws IOException {
        assertEquals("bytes=0-4194303", MediaRangePolicy.boundedRange("bytes=0-"));
        assertEquals("bytes=4096-4198399", MediaRangePolicy.boundedRange("bytes=4096-"));
    }

    @Test public void neverAsksTheOriginForMoreThanTheBudget() throws IOException {
        assertEquals("bytes=0-4194303", MediaRangePolicy.boundedRange("bytes=0-99999999"));
        assertEquals("bytes=10-19", MediaRangePolicy.boundedRange("bytes=10-19"));
    }

    /** A start close to Long.MAX_VALUE must clamp, not wrap into a negative end. */
    @Test public void clampsWithoutOverflowing() throws IOException {
        String clamped = MediaRangePolicy.boundedRange("bytes=9223372036854775800-");
        assertEquals("bytes=9223372036854775800-9223372036854775807", clamped);
        assertTrue(MediaRangePolicy.rangeEnd(clamped) >= MediaRangePolicy.rangeStart(clamped));
    }

    @Test public void rejectsInvertedAndMalformedRanges() {
        for (String bad : new String[]{"bytes=100-50", "bytes=-1", "bytes=abc-def", "bytes="}) {
            try {
                MediaRangePolicy.boundedRange(bad);
                fail("expected rejection of " + bad);
            } catch (IOException expected) {
                // The proxy must refuse to forward a range it cannot honour.
            }
        }
    }

    @Test public void parsesTheEndpoints() throws IOException {
        assertEquals(0L, MediaRangePolicy.rangeStart("bytes=0-1023"));
        assertEquals(1023L, MediaRangePolicy.rangeEnd("bytes=0-1023"));
    }

    @Test public void preservesTheOpenEndOnlyForManifestsAndMedia() {
        assertTrue(MediaRangePolicy.shouldPreserveOpenRange("mp4", "bytes=0-"));
        assertTrue(MediaRangePolicy.shouldPreserveOpenRange("m3u8", "bytes=0-"));
        assertFalse(MediaRangePolicy.shouldPreserveOpenRange("ts", "bytes=0-"));
        assertFalse(MediaRangePolicy.shouldPreserveOpenRange("mp4", "bytes=0-1023"));
        assertFalse(MediaRangePolicy.shouldPreserveOpenRange("mp4", null));
    }

    @Test public void toleratesOnlyTheZeroOpenHlsGetAnsweredWith200() {
        assertTrue(MediaRangePolicy.mayAcceptIgnoredHlsOpenRange("m3u8", "bytes=0-", 200, "GET"));
        assertFalse(MediaRangePolicy.mayAcceptIgnoredHlsOpenRange("m3u8", "bytes=4096-", 200, "GET"));
        assertFalse(MediaRangePolicy.mayAcceptIgnoredHlsOpenRange("m3u8", "bytes=0-", 206, "GET"));
        assertFalse(MediaRangePolicy.mayAcceptIgnoredHlsOpenRange("m3u8", "bytes=0-", 200, "POST"));
        assertFalse(MediaRangePolicy.mayAcceptIgnoredHlsOpenRange("mp4", "bytes=0-", 200, "GET"));
    }

    @Test public void upstreamRangeHonoursThePreserveFlag() throws IOException {
        assertEquals("bytes=0-", MediaRangePolicy.upstreamRange("bytes=0-", true));
        assertEquals("bytes=4096-", MediaRangePolicy.upstreamRange("bytes=4096-", true));
        assertEquals("bytes=0-4194303", MediaRangePolicy.upstreamRange("bytes=0-", false));
        assertEquals("bytes=4096-4198399", MediaRangePolicy.upstreamRange("bytes=4096-", false));
    }
}
