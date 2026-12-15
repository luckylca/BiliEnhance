package io.github.luckylca.bilienhance.data.media;

/** Core progress, startup readiness and sustained stalls, independent of the IJK item clock. */
public final class NativeStartupClock {
    public static final long STALL_RECOVERY_MS = 30_000L;
    private final PlaybackProgressTracker progress = new PlaybackProgressTracker();
    private long atMs = -1L;
    private long positionMs = -1L;
    private int state = -1;
    private boolean started;
    private boolean confirmed;
    private boolean remoteStarted;
    private long stationarySinceMs = -1L;
    private long revision;

    /** Actual remote engine advancement is evidence even if the host reports BUFFERING (2). */
    public synchronized void noteRemotePlaybackStarted() {
        if (!remoteStarted) { remoteStarted = true; started = true; revision++; }
    }

    public synchronized void observe(int state, long positionMs, long nowMs) {
        if (positionMs < 0L || nowMs < 0L) return;
        if (this.state != state || this.positionMs != positionMs || atMs < 0L
                || nowMs < atMs || nowMs - atMs > 2500L) {
            stationarySinceMs = nowMs;
            revision++;
        }
        if (this.state == 4 && state == 4 && atMs >= 0L && nowMs > atMs
                && positionMs > this.positionMs) started = true;
        confirmed |= progress.observe(state == 4, positionMs);
        this.state = state;
        this.positionMs = positionMs;
        this.atMs = nowMs;
    }

    public synchronized Snapshot snapshot(long nowMs) {
        return snapshot(nowMs, false);
    }

    public synchronized Snapshot snapshot(long nowMs, boolean fatalError) {
        return new Snapshot(this, revision, atMs >= 0L && nowMs >= atMs && nowMs - atMs <= 2500L,
                started, confirmed, positionMs, state,
                stationarySinceMs < 0L ? 0L : Math.max(0L, nowMs - stationarySinceMs), fatalError, remoteStarted);
    }

    /** A background period is not a buffering interval and invalidates pending recovery. */
    public synchronized void breakContinuity() {
        atMs = -1L;
        stationarySinceMs = -1L;
        revision++;
    }

    public static final class Snapshot {
        public final boolean fresh, started, confirmed;
        public final long positionMs, stationaryMs;
        public final int state;
        private final NativeStartupClock owner;
        private final long revision;
        private final boolean fatalError;
        private final boolean remoteStarted;
        Snapshot(NativeStartupClock owner, long revision, boolean fresh, boolean started,
                boolean confirmed, long positionMs, int state, long stationaryMs, boolean fatalError, boolean remoteStarted) {
            this.owner = owner;
            this.revision = revision;
            this.fresh = fresh;
            this.started = started;
            this.confirmed = confirmed;
            this.positionMs = positionMs;
            this.state = state;
            this.stationaryMs = stationaryMs;
            this.fatalError = fatalError;
            this.remoteStarted = remoteStarted;
        }
        // 2 is preparing and 4 is playing in the pinned native client. A paused,
        // stopped or unknown core must never be resumed by automatic recovery.
        public boolean mayRecover() {
            return fresh && !started && (state == 2 || (state == 4 && stationaryMs >= 8_000L));
        }
        public boolean mayRecoverAfterStall() {
            return fresh && started && (state == 4 || (remoteStarted && state == 2))
                    && stationaryMs >= STALL_RECOVERY_MS;
        }
        public boolean mayRecoverAfterError() {
            // IJK can retain an error code after the core has resumed. A moving core
            // wins over that stale field; require a stationary interval as well.
            return fresh && fatalError && stationaryMs >= 5_000L && (state == 2 || state == 4);
        }

        /** Media3 owns buffering/retries. Its real error is the recovery trigger, as in
         * upstream's player-error selection path; an IJK shell clock is not that evidence. */
        public boolean allowsRecoveryForEngine(boolean media3OwnsItem) {
            return !media3OwnsItem || fatalError;
        }

        /** Recheck on main after replacement resolution: progress or user control wins. */
        public boolean canReplace(int currentState, long currentPositionMs, long nowMs) {
            synchronized (owner) {
                return owner.snapshot(nowMs).fresh && owner.revision == revision
                        && (mayRecover() || mayRecoverAfterStall() || mayRecoverAfterError())
                        && currentState == state && currentPositionMs == positionMs;
            }
        }
    }
}
