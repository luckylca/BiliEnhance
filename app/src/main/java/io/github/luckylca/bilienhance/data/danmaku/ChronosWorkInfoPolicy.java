package io.github.luckylca.bilienhance.data.danmaku;

/**
 * What the synthetic Chronos {@code GetWorkInfo} reply says about the work.
 *
 * <p>The official renderer schedules every row against the duration in this reply, so a zero duration does not
 * merely look wrong - it leaves the timeline with no span, and a site-source episode frequently has no duration
 * at all (the site's detail page omits it, or the route reports it as unknown). Passing that zero through is
 * what this class exists to stop, and it substitutes a documented default instead of pretending the value was
 * measured.
 *
 * <p>The row count is clamped because the reply is contract-shaped: the installed renderer reads it as a short
 * caption-side number, and a site source can legitimately hand over thousands of rows.
 */
public final class ChronosWorkInfoPolicy {
    /** Used only when no positive duration is known; 24 minutes is a mid-length television episode. */
    public static final long DEFAULT_DURATION_MS = 24L * 60L * 1_000L;

    /** The renderer reads this as a small number beside the work title. */
    public static final int MAX_DM_COUNT = 600;

    private ChronosWorkInfoPolicy() {}

    /** Rows to advertise: never negative, never above the contract's small-number range. */
    public static int dmCount(int rows) {
        if (rows <= 0) return 0;
        return Math.min(rows, MAX_DM_COUNT);
    }

    /**
     * Duration for the reply: the first positive candidate wins, else {@link #DEFAULT_DURATION_MS}.
     *
     * <p>Candidates are ordered by how directly they describe the thing being played - the playing route's own
     * duration, then the standard episode's - because a site's duration and the standard episode's duration can
     * disagree, and the route is what the user is watching.
     */
    public static long durationMs(long... candidates) {
        if (candidates != null)
            for (long candidate : candidates)
                if (candidate > 0) return candidate;
        return DEFAULT_DURATION_MS;
    }

    /** True when {@link #durationMs} had to substitute the default, so the caller can log it. */
    public static boolean durationWasDefaulted(long... candidates) {
        if (candidates != null)
            for (long candidate : candidates)
                if (candidate > 0) return false;
        return true;
    }

    /** Title for the reply: trimmed, or the fallback when the selection carries nothing usable. */
    public static String title(String candidate, String fallback) {
        if (candidate != null) {
            String trimmed = candidate.trim();
            if (!trimmed.isEmpty()) return trimmed;
        }
        return fallback;
    }
}
