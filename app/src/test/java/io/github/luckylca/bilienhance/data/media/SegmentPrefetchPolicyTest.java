package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SegmentPrefetchPolicyTest {

    @Test public void rejectsTheObservedSixteenBytePlaceholder() {
        // The regression: this body was cached as segment 1, the player read it as the segment and
        // reported itemError=-262144 before any real media arrived.
        assertFalse(SegmentPrefetchPolicy.isCacheable(16));
    }

    @Test public void rejectsAnEmptyBody() {
        assertFalse(SegmentPrefetchPolicy.isCacheable(0));
        assertFalse(SegmentPrefetchPolicy.isCacheable(-1));
    }

    @Test public void rejectsJustBelowTheFloor() {
        assertFalse(SegmentPrefetchPolicy.isCacheable(
                SegmentPrefetchPolicy.MIN_CACHEABLE_SEGMENT_BYTES - 1));
    }

    @Test public void acceptsTheFloorAndAbove() {
        assertTrue(SegmentPrefetchPolicy.isCacheable(
                SegmentPrefetchPolicy.MIN_CACHEABLE_SEGMENT_BYTES));
        assertTrue(SegmentPrefetchPolicy.isCacheable(523_887));
    }

    @Test public void acceptsACiphertextSegmentBecauseLengthNotSignatureDecides() {
        // An AES-128 segment is ciphertext and never matches a container signature, but it is real
        // media of segment size, so it must still be cached.
        assertTrue(SegmentPrefetchPolicy.isCacheable(180_000));
    }

    @Test public void acceptsBothBodyCarryingStatuses() {
        assertTrue(SegmentPrefetchPolicy.isAcceptableStatus(200));
        assertTrue(SegmentPrefetchPolicy.isAcceptableStatus(206));
    }

    @Test public void rejectsStatusesThatCarryNoSegment() {
        assertFalse(SegmentPrefetchPolicy.isAcceptableStatus(204));
        assertFalse(SegmentPrefetchPolicy.isAcceptableStatus(301));
        assertFalse(SegmentPrefetchPolicy.isAcceptableStatus(403));
        assertFalse(SegmentPrefetchPolicy.isAcceptableStatus(404));
        assertFalse(SegmentPrefetchPolicy.isAcceptableStatus(500));
    }
}
