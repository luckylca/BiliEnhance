package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class OrdinalReusePolicyTest {

    @Test public void theSameLabelWrittenDifferentlyStillMatches() {
        assertTrue(OrdinalReusePolicy.labelCompatible("第01集 葬送的芙莉莲",
                "第01集  葬送的芙莉莲"));
    }

    @Test public void aShiftedOrdinalIsRefusedWhenTheLabelsDisagree() {
        assertFalse(OrdinalReusePolicy.labelCompatible("特别篇 冒险结束", "第05集"));
    }

    @Test public void aMissingLabelIsNotAContradiction() {
        assertTrue(OrdinalReusePolicy.labelCompatible("", "第05集"));
        assertTrue(OrdinalReusePolicy.labelCompatible(null, null));
    }

    @Test public void durationToleranceAllowsMinutesButNotADifferentInstalment() {
        assertTrue(OrdinalReusePolicy.durationCompatible(1_560_000L, 1_500_000L));
        assertFalse(OrdinalReusePolicy.durationCompatible(1_560_000L, 2_400_000L));
        assertTrue(OrdinalReusePolicy.durationCompatible(0L, 1_560_000L));
    }

    @Test public void aLabelDifferenceIsSurvivableWhenDurationsAgree() {
        // Two sources spell the same episode differently; the duration is what actually agrees.
        assertTrue(OrdinalReusePolicy.compatible("葬送的芙莉莲 第01集", "第01集", 1_560_000L, 1_500_000L));
        assertTrue(OrdinalReusePolicy.compatible("第01集", "第01集", 1_560_000L, 1_500_000L));
    }

    @Test public void aDifferentInstalmentIsRefusedByDuration() {
        assertFalse(OrdinalReusePolicy.compatible("葬送的芙莉莲 第01集", "第01集", 1_560_000L, 2_400_000L));
    }

    @Test public void disagreeingLabelsWithNoDurationToCheckAreRefused() {
        assertFalse(OrdinalReusePolicy.compatible("特别篇 冒险结束", "第05集", 0L, 0L));
        assertTrue(OrdinalReusePolicy.compatible("第01集", "第01集", 0L, 0L));
    }
}
