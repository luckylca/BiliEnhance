package io.github.luckylca.bilienhance.data.media.hls;

import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import static org.junit.Assert.*;

public final class HlsPtsContinuityTest {
    private static HlsPtsContinuity.Group g(int i, long duration, Long pts) {
        return new HlsPtsContinuity.Group(i, duration, pts);
    }
    private static Set<Integer> ads(HlsPtsContinuity.Group... groups) {
        return HlsPtsContinuity.ads(Arrays.asList(groups));
    }
    private static Set<Integer> set(Integer... values) { return new HashSet<>(Arrays.asList(values)); }

    @Test public void isolatedFreshTimelineIsRemovedBetweenContinuousContent() {
        assertEquals(set(1), ads(g(0, 100000, 1400L), g(1, 19000, 1500L), g(2, 300000, 101450L)));
    }
    @Test public void shortContentFragmentIsNotAnAdvertisement() {
        assertEquals(set(2), ads(g(0, 100000, 1400L), g(1, 2400, 101400L),
                g(2, 19000, 1500L), g(3, 300000, 103800L)));
    }
    @Test public void independentBreakCanSpanTwoDiscontinuityGroups() {
        assertEquals(set(1, 2), ads(g(0, 100000, 1400L), g(1, 12000, 1500L),
                g(2, 6000, 13500L), g(3, 300000, 101400L)));
    }
    @Test public void firstGroupIsAlwaysRetained() {
        assertEquals(Collections.emptySet(), ads(g(0, 19000, 1500L), g(1, 100000, 1400L), g(2, 300000, 101400L)));
    }
    @Test public void offChainPreviewStartingMidTimelineIsRetained() {
        assertEquals(set(1, 3), ads(g(0, 600000, 1400L), g(1, 19000, 1500L),
                g(2, 15000, 320000L), g(3, 19000, 1500L)));
    }
    @Test public void unknownGroupsNeverBecomeAdvertisements() {
        assertEquals(Collections.emptySet(), ads(g(0, 100000, 1400L), g(1, 19000, null), g(2, 300000, 101400L)));
    }
    @Test public void unknownContentCanAdvanceTheTimeline() {
        assertEquals(set(3), ads(g(0, 100000, 1400L), g(1, 50000, null),
                g(2, 300000, 151400L), g(3, 19000, 1500L)));
    }
    @Test public void anchorCanExtendBackwardsAcrossEarlierContent() {
        assertEquals(set(1), ads(g(0, 100000, 1400L), g(1, 19000, 1500L),
                g(2, 400000, 101400L), g(3, 500000, 501400L)));
    }
    @Test public void mixedUnknownGroupsUseAnIntervalRatherThanOnlyItsEndpoints() {
        assertEquals(set(4), ads(g(0, 100000, 1400L), g(1, 10000, null),
                g(2, 19000, null), g(3, 300000, 111400L), g(4, 19000, 1500L)));
    }
    @Test public void oneSuccessfulProbeIsInsufficientForDeletion() {
        assertEquals(Collections.emptySet(), ads(g(0, 100000, null), g(1, 19000, 1500L), g(2, 300000, null)));
    }
}
