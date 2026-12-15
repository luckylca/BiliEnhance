package io.github.luckylca.bilienhance.data.catalog;

import java.io.IOException;

/**
 * How one page of an aggregate third-party search is cut out of the rows collected so far.
 *
 * <p>A batch is "partial" when not every source answered inside the deadline, which for this search
 * is the common case: the sources get a fixed deadline and the module keeps other searches in
 * flight. Partial therefore says one thing only - the total number of matching rows is unknown - and
 * it must not be read as "there is nothing more to show". Whether more rows are in hand is answered
 * by the rows themselves.
 */
public final class CatalogSearchPagePolicy {

    /** One page: the half-open row range plus what the caller should report. */
    public static final class Slice {
        public final int from;
        public final int to;
        public final long total;
        public final boolean hasMore;

        Slice(int from, int to, long total, boolean hasMore) {
            this.from = from;
            this.to = to;
            this.total = total;
            this.hasMore = hasMore;
        }
    }

    private CatalogSearchPagePolicy() {}

    /** A partial batch with no rows cannot establish that no source contains the work. */
    static void requireMeaningfulResult(int collected, boolean partial) throws IOException {
        if (collected == 0 && partial)
            throw new IncompleteSearchException();
    }

    public static final class IncompleteSearchException extends IOException {
        IncompleteSearchException() {
            super("Animeko source search incomplete; retry unavailable sources");
        }
    }

    /**
     * @param collected how many rows were collected in total
     * @param offset    requested offset; clamped into range
     * @param pageSize  rows per page
     * @param partial   true when some sources did not answer, so the total is unknown
     */
    public static Slice slice(int collected, int offset, int pageSize, boolean partial) {
        if (pageSize <= 0) throw new IllegalArgumentException("page size must be positive");
        int safeOffset = Math.min(Math.max(0, offset), collected);
        int end = Math.min(collected, safeOffset + pageSize);
        // More rows were collected than this page can hold, so there is a next page to serve.
        boolean hasMore = end < collected;
        return new Slice(safeOffset, end, partial ? -1L : collected, hasMore);
    }
}
