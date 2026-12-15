package io.github.luckylca.bilienhance.data.catalog;

/**
 * When a multi-source search may paint its results.
 *
 * <p>Sources answer at wildly different speeds: the standard catalog replies in a few hundred milliseconds while a
 * site fan-out takes seconds. Painting each arrival reorders the list under the user's finger - the standard rows
 * first, then the site rows inserted above them a moment later. Holding the first paint until the batch settles
 * trades that jump for a short wait; if a source never answers, the deadline paints what has arrived anyway so
 * the page can never hang on one slow site.
 */
public final class SearchRenderPolicy {
    private SearchRenderPolicy() {}

    /** How long the first paint waits for the whole batch once any source has answered. */
    public static final long SETTLE_DEADLINE_MS = 1_200L;

    /**
     * @param pendingSources how many sources are still in flight
     * @param waitedMs       how long ago the first source answered, or -1 when none has
     * @param hasRows        whether anything is ready to paint
     */
    public static boolean shouldPaint(int pendingSources, long waitedMs, boolean hasRows) {
        if (!hasRows) return pendingSources == 0;      // nothing to show: only paint the empty state at the end
        if (pendingSources <= 0) return true;          // the batch settled
        if (waitedMs < 0) return true;                 // a caller that never recorded a start must not be blocked
        return waitedMs >= SETTLE_DEADLINE_MS;         // a slow source may not hold the page forever
    }
}
