package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class PlaybackClockStallTrackerTest {
    @Test public void reportsOneStallAndRecoveryFromOfficialClockMovement() {
        PlaybackClockStallTracker tracker = new PlaybackClockStallTracker();
        assertEquals(PlaybackClockStallTracker.Event.NONE,
                tracker.observe(true, 1_000L, 1_000_000L, 0L));
        assertEquals(PlaybackClockStallTracker.Event.NONE,
                tracker.observe(true, 1_000L, 1_000_000L, 7_999L));
        assertEquals(PlaybackClockStallTracker.Event.STALLED,
                tracker.observe(true, 1_000L, 1_000_000L, 8_000L));
        assertEquals(8_000L, tracker.stalledForMs(8_000L));
        assertEquals(PlaybackClockStallTracker.Event.NONE,
                tracker.observe(true, 1_000L, 1_000_000L, 10_000L));
        assertEquals(PlaybackClockStallTracker.Event.RECOVERED,
                tracker.observe(true, 1_250L, 1_000_000L, 10_250L));
        assertEquals(0L, tracker.stalledForMs(10_250L));
    }

    @Test public void pauseAndBufferingResetTheStallClock() {
        PlaybackClockStallTracker tracker = new PlaybackClockStallTracker();
        tracker.observe(true, 2_000L, 1_000_000L, 0L);
        assertEquals(PlaybackClockStallTracker.Event.NONE,
                tracker.observe(false, 2_000L, 1_000_000L, 20_000L));
        assertEquals(PlaybackClockStallTracker.Event.NONE,
                tracker.observe(true, 2_000L, 1_000_000L, 30_000L));
        assertEquals(PlaybackClockStallTracker.Event.NONE,
                tracker.observe(true, 2_000L, 1_000_000L, 37_999L));
        assertEquals(PlaybackClockStallTracker.Event.STALLED,
                tracker.observe(true, 2_000L, 1_000_000L, 38_000L));
    }

    @Test public void seeksAndNormalEndDoNotTriggerFalseStallOrRecovery() {
        PlaybackClockStallTracker tracker = new PlaybackClockStallTracker();
        tracker.observe(true, 1_000L, 20_000L, 0L);
        assertEquals(PlaybackClockStallTracker.Event.NONE,
                tracker.observe(true, 8_000L, 20_000L, 8_000L));
        assertEquals(PlaybackClockStallTracker.Event.NONE,
                tracker.observe(true, 19_000L, 20_000L, 20_000L));
        assertEquals(0L, tracker.stalledForMs(30_000L));
    }
}
