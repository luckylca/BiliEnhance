package io.github.luckylca.bilienhance;

/**
 * Recognises the synthetic identifiers this module mints for third-party CommentV3 rows.
 *
 * <p>Two monotonically increasing counters produce them: {@code OID_BASE + n} becomes a synthetic
 * subject OID and {@code ROW_BASE + n} becomes a synthetic reply id. Because both counters start at
 * zero and only ever increase, the minted set is exactly a half-open range per counter, so the test
 * is exact for every identifier the process has produced.
 *
 * <p>The previous implementation kept a bounded set of 2048 "tombstones" and evicted the oldest,
 * so a still-reachable identifier could stop being recognised and a write guard would silently fail
 * open. It also only recorded OID-counter values, never reply ids.
 */
final class SyntheticCommentIdPolicy {

    /** First value of the synthetic subject-OID counter. Real Bilibili OIDs are many orders below. */
    static final long OID_BASE = 9_200_000_000_000_000_000L;

    /** First value of the synthetic reply-id counter. */
    static final long ROW_BASE = 9_210_000_000_000_000_000L;

    private SyntheticCommentIdPolicy() {}

    /**
     * @param nextOid how many OID-counter values have been handed out (the counter's current value)
     * @param nextRow how many reply-id values have been handed out
     */
    static boolean isSynthetic(long id, long nextOid, long nextRow) {
        if (id <= 0) return false;
        // Subtract instead of adding so the comparison cannot overflow near Long.MAX_VALUE.
        if (id >= OID_BASE && id - OID_BASE < nextOid) return true;
        return id >= ROW_BASE && id - ROW_BASE < nextRow;
    }
}
