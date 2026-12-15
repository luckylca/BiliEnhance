package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class PlaybackProgressTrackerTest {
    @Test public void inactiveAndStationarySamplesDoNotConfirmPlayback() {
        PlaybackProgressTracker tracker = new PlaybackProgressTracker();
        assertFalse(tracker.observe(true, 0L));
        assertFalse(tracker.observe(true, 0L));
        assertFalse(tracker.observe(false, 1_000L));
        assertEquals(0, tracker.advancingSamples());
    }

    @Test public void fourConnectedPositionAdvancesConfirmPlayback() {
        PlaybackProgressTracker tracker = new PlaybackProgressTracker();
        assertFalse(tracker.observe(true, 0L));
        assertFalse(tracker.observe(true, 1_000L));
        assertFalse(tracker.observe(true, 2_000L));
        assertFalse(tracker.observe(true, 3_000L));
        assertTrue(tracker.observe(true, 4_000L));
        assertEquals(PlaybackProgressTracker.REQUIRED_ADVANCES, tracker.advancingSamples());
    }

    @Test public void rewindAndPauseResetConsecutiveAdvances() {
        PlaybackProgressTracker tracker = new PlaybackProgressTracker();
        assertFalse(tracker.observe(true, 5_000L));
        assertFalse(tracker.observe(true, 6_000L));
        assertFalse(tracker.observe(true, 2_000L));
        assertFalse(tracker.observe(false, 3_000L));
        assertFalse(tracker.observe(true, 3_000L));
        assertEquals(0, tracker.advancingSamples());
    }

    @Test public void stationarySampleBreaksAnOtherwiseAdvancingRun() {
        PlaybackProgressTracker tracker = new PlaybackProgressTracker();
        assertFalse(tracker.observe(true, 0L));
        assertFalse(tracker.observe(true, 100L));
        assertFalse(tracker.observe(true, 200L));
        assertFalse(tracker.observe(true, 200L));
        assertEquals(0, tracker.advancingSamples());
        assertFalse(tracker.observe(true, 300L));
        assertFalse(tracker.observe(true, 400L));
        assertFalse(tracker.observe(true, 500L));
        assertTrue(tracker.observe(true, 600L));
    }
}
