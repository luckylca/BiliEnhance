package io.github.luckylca.bilienhance.data.media;

/** Counts consecutive active playback-clock advances without treating item creation as playback. */
public final class PlaybackProgressTracker {
    public static final int REQUIRED_ADVANCES = 4;

    private long lastPositionMs = -1L;
    private int advancingSamples;

    /**
     * Observe a clock sample. Inactive, invalid, stationary, or rewound samples break the
     * consecutive-advance run. The first active sample after a pause/seek establishes a baseline.
     */
    public boolean observe(boolean active, long positionMs) {
        if (!active || positionMs < 0L) {
            lastPositionMs = -1L;
            advancingSamples = 0;
            return false;
        }
        if (lastPositionMs >= 0L) {
            if (positionMs > lastPositionMs) {
                advancingSamples++;
            } else {
                // A stationary sample or seek breaks the run; the next sample is a new baseline.
                advancingSamples = 0;
            }
        }
        lastPositionMs = positionMs;
        return isConfirmed();
    }

    public int advancingSamples() {
        return advancingSamples;
    }

    public boolean isConfirmed() {
        return advancingSamples >= REQUIRED_ADVANCES;
    }
}
