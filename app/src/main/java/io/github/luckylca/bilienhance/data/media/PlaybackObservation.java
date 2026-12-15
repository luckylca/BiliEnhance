package io.github.luckylca.bilienhance.data.media;

/** Evidence from one player session; URL probes and seek jumps are not playback. */
public final class PlaybackObservation {
    private static final long MIN_WALL_MS = 10_000L;
    private static final long MIN_MEDIA_MS = 5_000L;
    private static final long MAX_SAMPLE_GAP_MS = 3_000L;
    private boolean rendered;
    private long lastWall = -1;
    private long lastPosition = -1;
    private long wallProgress;
    private long mediaProgress;
    private int progressSamples;

    public void reset() {
        rendered = false;
        resetProgress();
    }

    public void renderedVideoFrame() { rendered = true; }

    /** Reset progress on pause, buffering, stalled clocks, seek, or missing observations. */
    public boolean sample(long wallMs, long positionMs, boolean playing, boolean buffering) {
        if (!rendered || !playing || buffering || wallMs < 0 || positionMs < 0) {
            resetProgress();
            return false;
        }
        if (lastWall < 0) {
            lastWall = wallMs;
            lastPosition = positionMs;
            return false;
        }
        long wallDelta = wallMs - lastWall;
        long mediaDelta = positionMs - lastPosition;
        if (wallDelta <= 0 || wallDelta > MAX_SAMPLE_GAP_MS || mediaDelta <= 0
                || mediaDelta > wallDelta * 3 + 1_000L) {
            resetProgress();
            lastWall = wallMs;
            lastPosition = positionMs;
            return false;
        }
        wallProgress += wallDelta;
        mediaProgress += mediaDelta;
        progressSamples++;
        lastWall = wallMs;
        lastPosition = positionMs;
        return progressSamples >= 3 && wallProgress >= MIN_WALL_MS
                && mediaProgress >= MIN_MEDIA_MS;
    }

    private void resetProgress() {
        lastWall = -1;
        lastPosition = -1;
        wallProgress = 0;
        mediaProgress = 0;
        progressSamples = 0;
    }
}
