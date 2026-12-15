package io.github.luckylca.bilienhance.data.danmaku;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class PlaybackRatePolicyTest {
    @Test public void acceptsOfficialPlaybackRatesWithinTheSupportedRange() {
        assertTrue(PlaybackRatePolicy.isValid(0.5f));
        assertTrue(PlaybackRatePolicy.isValid(1.0f));
        assertTrue(PlaybackRatePolicy.isValid(1.5f));
        assertTrue(PlaybackRatePolicy.isValid(0.125f));
        assertTrue(PlaybackRatePolicy.isValid(8.0f));
    }

    @Test public void rejectsInvalidRatesAndFallsBackToTheLastKnownRate() {
        assertFalse(PlaybackRatePolicy.isValid(0.0f));
        assertFalse(PlaybackRatePolicy.isValid(-1.0f));
        assertFalse(PlaybackRatePolicy.isValid(Float.NaN));
        assertFalse(PlaybackRatePolicy.isValid(Float.POSITIVE_INFINITY));

        assertEquals(1.5f, PlaybackRatePolicy.normalize(Float.NaN, 1.5f), 0.0001f);
        assertEquals(1.0f, PlaybackRatePolicy.normalize(Float.NaN, 0.0f), 0.0001f);
    }
}
