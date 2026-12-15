package io.github.luckylca.bilienhance.data.catalog;

/**
 * Where a source batch's rows go, and what the page shows while they are still on their way.
 *
 * <p>Site rows belong next to the standard catalog's rows, because that is where the user is looking. But inserting
 * them there after the list has been painted pushes everything already on screen downward - the jump the user sees.
 *
 * <p>There are three honest options rather than two. Hold the whole page until every source answers: no jump, but one
 * slow site decides when the user sees anything. Append whatever arrives: no jump, but the site rows the feature exists
 * for end up below a long list of Bilibili results where nobody scrolls. Reserve the space first and fill it in place:
 * no jump, the rows land where they belong, and the page paints as soon as the standard catalog answers. This policy
 * describes the third one, which is what the page now does.
 */
public final class SearchRowPlacementPolicy {
    private SearchRowPlacementPolicy() {}

    /**
     * Where a newly arrived source batch starts writing.
     *
     * @param painted          whether the list has already been painted for this search
     * @param subjectCount     how many rows the page holds right now
     * @param siteSubjectCount how many of those rows are already site rows
     * @return the index the first new site row takes
     */
    public static int insertIndex(boolean painted, int subjectCount, int siteSubjectCount) {
        if (subjectCount < 0) return 0;
        int site = Math.max(0, Math.min(siteSubjectCount, subjectCount));
        return painted ? subjectCount : site;
    }

    /**
     * Whether the page should reserve a row for a source that has not answered yet.
     *
     * <p>Only while something is genuinely in flight: a reserved row that nothing will ever fill is worse than no row,
     * because it claims a source exists and then quietly disappears.
     *
     * @param pendingSources how many sources are still in flight
     * @param arrivedRows    how many site rows have already arrived
     * @param painted        whether the list has already been painted
     */
    public static boolean reservePlaceholder(int pendingSources, int arrivedRows, boolean painted) {
        return pendingSources > 0 && arrivedRows <= 0 && !painted;
    }

    /**
     * How many placeholders to draw for {@code pendingSources} outstanding requests.
     *
     * <p>One per outstanding source would make the page jump by however many sources the fan-out happens to contain,
     * and that number is not known to the user. A single reserved row is enough to say "more is coming" and cannot
     * misrepresent how much.
     */
    public static int placeholderCount(int pendingSources, int arrivedRows, boolean painted) {
        return reservePlaceholder(pendingSources, arrivedRows, painted) ? 1 : 0;
    }

    /** Whether a reserved row may be dropped because the sources it stood for will never fill it. */
    public static boolean retirePlaceholder(int pendingSources) {
        return pendingSources <= 0;
    }
}
