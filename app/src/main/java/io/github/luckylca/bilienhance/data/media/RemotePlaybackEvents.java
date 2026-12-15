package io.github.luckylca.bilienhance.data.media;

/** Reconcile durable remote state; one missing Binder notification must not strand host controls. */
public final class RemotePlaybackEvents {
    public static final int PREPARED = 1, FRAME = 2, BUFFER_START = 4, BUFFER_END = 8, SEEK = 16;
    private boolean prepared;
    private int bufferingState;
    private long frameRevision, seekIssued, seekDelivered;

    public long requestSeek() { return ++seekIssued; }
    public boolean accepts(long appliedSeek) { return appliedSeek >= seekIssued; }

    /** Official 8.98 PlayerCore consumes these via MEDIA_INFO_PLAYER_STATE_CHANGED (10105). */
    public static int officialState(boolean running, boolean prepared, int remoteState, boolean play) {
        if (!running) return 0;
        if (!prepared) return 2;
        if (remoteState == 4) return 6;
        return play ? 4 : 5; // Buffering has a separate observer; it does not undo play/pause intent.
    }

    public int observe(boolean remotePrepared, long remoteFrameRevision, int state, long completedSeek) {
        int events = 0;
        if (remotePrepared && !prepared) { prepared = true; events |= PREPARED; }
        if (state == 2 && bufferingState != 2) { bufferingState = 2; events |= BUFFER_START; }
        else if ((state == 3 || state == 4) && bufferingState != 3) {
            bufferingState = 3; events |= BUFFER_END;
        }
        if (prepared && remoteFrameRevision > frameRevision) {
            frameRevision = remoteFrameRevision; events |= FRAME;
        }
        if (seekIssued > seekDelivered && completedSeek >= seekIssued) {
            seekDelivered = seekIssued; events |= SEEK;
        }
        return events;
    }
}
