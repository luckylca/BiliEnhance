package io.github.luckylca.bilienhance.data.media;

/** Detects stalls using the official player clock, without inspecting media or network data. */
public final class PlaybackClockStallTracker {
    public static final long STALL_THRESHOLD_MS = 8_000L;
    private static final long SEEK_RESET_MS = 5_000L;
    private static final long END_GUARD_MS = 1_500L;

    private boolean active;
    private boolean stallReported;
    private long lastProgressAtMs = -1L;
    private long lastPositionMs = -1L;

    /**
     * Observe one official PlayerCore sample. A buffering/paused state resets the watch; a
     * position near the known media end is excluded so normal completion is not called a stall.
     */
    public synchronized Event observe(boolean playing, long positionMs,
                                      long durationMs, long nowMs) {
        if (!playing || positionMs < 0L || nowMs < 0L) {
            reset();
            return Event.NONE;
        }
        if (durationMs > 0L && positionMs >= Math.max(0L, durationMs - END_GUARD_MS)) {
            reset();
            return Event.NONE;
        }
        if (!active) {
            active = true;
            lastPositionMs = positionMs;
            lastProgressAtMs = nowMs;
            stallReported = false;
            return Event.NONE;
        }

        long deltaMs = positionMs - lastPositionMs;
        if (deltaMs > 0L && deltaMs <= SEEK_RESET_MS) {
            lastPositionMs = positionMs;
            lastProgressAtMs = nowMs;
            if (stallReported) {
                stallReported = false;
                return Event.RECOVERED;
            }
            return Event.NONE;
        }
        if (deltaMs > SEEK_RESET_MS || deltaMs < -SEEK_RESET_MS) {
            // A seek establishes a new baseline; do not call the jump a resumed render.
            lastPositionMs = positionMs;
            lastProgressAtMs = nowMs;
            stallReported = false;
            return Event.NONE;
        }

        if (!stallReported && nowMs - lastProgressAtMs >= STALL_THRESHOLD_MS) {
            stallReported = true;
            return Event.STALLED;
        }
        return Event.NONE;
    }

    public synchronized long stalledForMs(long nowMs) {
        return active && stallReported && nowMs >= lastProgressAtMs
                ? nowMs - lastProgressAtMs : 0L;
    }

    private void reset() {
        active = false;
        stallReported = false;
        lastProgressAtMs = -1L;
        lastPositionMs = -1L;
    }

    public enum Event { NONE, STALLED, RECOVERED }
}
