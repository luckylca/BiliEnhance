package io.github.luckylca.bilienhance;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class SyntheticCommentIdPolicyTest {

    private static final long OID_BASE = SyntheticCommentIdPolicy.OID_BASE;
    private static final long ROW_BASE = SyntheticCommentIdPolicy.ROW_BASE;

    @Test public void nothingIsSyntheticBeforeTheFirstMint() {
        assertFalse(SyntheticCommentIdPolicy.isSynthetic(OID_BASE, 0, 0));
        assertFalse(SyntheticCommentIdPolicy.isSynthetic(ROW_BASE, 0, 0));
    }

    @Test public void coversExactlyTheMintedRange() {
        // Three OIDs and two reply ids handed out.
        assertTrue(SyntheticCommentIdPolicy.isSynthetic(OID_BASE, 3, 2));
        assertTrue(SyntheticCommentIdPolicy.isSynthetic(OID_BASE + 2, 3, 2));
        assertFalse(SyntheticCommentIdPolicy.isSynthetic(OID_BASE + 3, 3, 2));
        assertTrue(SyntheticCommentIdPolicy.isSynthetic(ROW_BASE, 3, 2));
        assertTrue(SyntheticCommentIdPolicy.isSynthetic(ROW_BASE + 1, 3, 2));
        assertFalse(SyntheticCommentIdPolicy.isSynthetic(ROW_BASE + 2, 3, 2));
    }

    /**
     * The old bounded tombstone set evicted the oldest 2048 entries, so an identifier minted long
     * ago stopped being recognised and a write guard could fail open. The range test has no such
     * window.
     */
    @Test public void neverForgetsAnEarlyIdentifier() {
        long next = 1_000_000L;
        assertTrue(SyntheticCommentIdPolicy.isSynthetic(OID_BASE, next, next));
        assertTrue(SyntheticCommentIdPolicy.isSynthetic(ROW_BASE, next, next));
    }

    @Test public void replyIdsAreSyntheticToo() {
        // nextRowId() never fed the old tombstone set, so reply ids were not recognised at all.
        assertTrue(SyntheticCommentIdPolicy.isSynthetic(ROW_BASE + 41, 1, 42));
    }

    @Test public void realBilibiliIdentifiersStayWritable() {
        assertFalse(SyntheticCommentIdPolicy.isSynthetic(0L, 5, 5));
        assertFalse(SyntheticCommentIdPolicy.isSynthetic(-1L, 5, 5));
        assertFalse(SyntheticCommentIdPolicy.isSynthetic(123456789L, 5, 5));
        assertFalse(SyntheticCommentIdPolicy.isSynthetic(9_000_000_000_000_000_000L, 5, 5));
    }
}
