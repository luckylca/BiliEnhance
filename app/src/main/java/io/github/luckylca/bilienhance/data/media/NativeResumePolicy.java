package io.github.luckylca.bilienhance.data.media;

/** Preserve a pending resume when an unopened native item reports zero during source replacement. */
public final class NativeResumePolicy {
    private NativeResumePolicy() {}
    public static long switchPosition(long actual, long initial, boolean observedPosition, long duration) {
        return switchPosition(actual, initial, observedPosition, duration, false, 0L);
    }

    public static long switchPosition(long actual, long initial, boolean observedPosition, long duration,
            boolean opening, long savedPosition) {
        long position = Math.max(0, actual);
        if (position == 0 && opening && savedPosition > 0L) position = savedPosition;
        else if (position == 0 && !observedPosition) position = Math.max(0, initial);
        return duration > 0 && position >= Math.max(0, duration - 1_000L) ? 0 : position;
    }
}
