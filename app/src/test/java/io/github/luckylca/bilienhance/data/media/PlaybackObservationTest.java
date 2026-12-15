package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

public final class PlaybackObservationTest {
    @Test public void requiresRenderedVideoAndContinuousRealProgress() {
        PlaybackObservation observation = new PlaybackObservation();
        for (int t = 0; t <= 12_000; t += 1000)
            assertFalse(observation.sample(t, t, true, false));
        observation.renderedVideoFrame();
        for (int t = 20_000; t < 30_000; t += 1000)
            assertFalse(observation.sample(t, t, true, false));
        assertTrue(observation.sample(30_000, 30_000, true, false));
    }

    @Test public void halfSpeedStillNeedsTenSecondsOfWallTime() {
        PlaybackObservation observation = new PlaybackObservation();
        observation.renderedVideoFrame();
        for (int t = 0; t < 10_000; t += 1000)
            assertFalse(observation.sample(t, t / 2, true, false));
        assertTrue(observation.sample(10_000, 5_000, true, false));
    }

    @Test public void pauseBufferingStallAndSeekRestartTheObservation() {
        PlaybackObservation observation = new PlaybackObservation();
        observation.renderedVideoFrame();
        observation.sample(0, 0, true, false);
        observation.sample(1000, 1000, true, false);
        assertFalse(observation.sample(2000, 1000, false, false));
        observation.sample(3000, 1000, true, false);
        assertFalse(observation.sample(4000, 2000, true, true));
        observation.sample(5000, 2000, true, false);
        assertFalse(observation.sample(6000, 2000, true, false));
        assertFalse(observation.sample(7000, 500_000, true, false));
        for (int t = 8000; t < 17_000; t += 1000)
            assertFalse(observation.sample(t, 500_000 + t - 7000, true, false));
        assertTrue(observation.sample(17_000, 510_000, true, false));
        observation.reset();
        assertFalse(observation.sample(18_000, 511_000, true, false));
    }

    @Test public void longGapsAndBackwardClocksCannotCountAsPlayback() {
        PlaybackObservation observation = new PlaybackObservation();
        observation.renderedVideoFrame();
        observation.sample(0, 0, true, false);
        assertFalse(observation.sample(10_000, 10_000, true, false));
        assertFalse(observation.sample(9000, 9000, true, false));
        assertFalse(observation.sample(10_000, 2000, true, false));
    }
}
