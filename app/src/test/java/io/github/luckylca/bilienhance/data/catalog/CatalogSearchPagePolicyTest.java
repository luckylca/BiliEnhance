package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CatalogSearchPagePolicyTest {
    @Test public void emptyPartialSearchIsAnErrorButOtherOutcomesRemainUsable() throws Exception {
        try {
            CatalogSearchPagePolicy.requireMeaningfulResult(0, true);
            org.junit.Assert.fail("partial failure must not be presented as no results");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("incomplete"));
        }
        CatalogSearchPagePolicy.requireMeaningfulResult(0, false);
        CatalogSearchPagePolicy.requireMeaningfulResult(1, true);
    }

    @Test public void offersANextPageWhenMoreRowsAreInHand() {
        CatalogSearchPagePolicy.Slice slice =
                CatalogSearchPagePolicy.slice(163, 0, 100, false);
        assertEquals(0, slice.from);
        assertEquals(100, slice.to);
        assertEquals(163L, slice.total);
        assertTrue(slice.hasMore);
    }

    @Test public void offersANextPageEvenWhenTheBatchWasPartial() {
        // The regression: a partial batch used to report hasMore=false whatever it had collected,
        // so the third-party tab could never page past its first hundred rows.
        CatalogSearchPagePolicy.Slice slice =
                CatalogSearchPagePolicy.slice(163, 0, 100, true);
        assertEquals(100, slice.to);
        assertTrue(slice.hasMore);
        assertEquals(-1L, slice.total);
    }

    @Test public void reportsNoNextPageOnTheLastPage() {
        CatalogSearchPagePolicy.Slice slice =
                CatalogSearchPagePolicy.slice(163, 100, 100, true);
        assertEquals(100, slice.from);
        assertEquals(163, slice.to);
        assertFalse(slice.hasMore);
    }

    @Test public void clampsAnOffsetPastTheEnd() {
        CatalogSearchPagePolicy.Slice slice =
                CatalogSearchPagePolicy.slice(20, 500, 100, false);
        assertEquals(20, slice.from);
        assertEquals(20, slice.to);
        assertFalse(slice.hasMore);
    }

    @Test public void handlesAnEmptyBatch() {
        CatalogSearchPagePolicy.Slice slice =
                CatalogSearchPagePolicy.slice(0, 0, 100, true);
        assertEquals(0, slice.to);
        assertFalse(slice.hasMore);
        assertEquals(-1L, slice.total);
    }

    @Test public void multipleDanmakuPagesCoverEveryRowOnce() {
        int offset = 0;
        java.util.ArrayList<Integer> indexes = new java.util.ArrayList<>();
        while (true) {
            CatalogSearchPagePolicy.Slice slice = CatalogSearchPagePolicy.slice(375, offset, 150, false);
            for (int i = slice.from; i < slice.to; i++) indexes.add(i);
            if (!slice.hasMore) break;
            offset = slice.to;
        }
        assertEquals(375, indexes.size());
        for (int i = 0; i < indexes.size(); i++) assertEquals(i, (int) indexes.get(i));
    }

    @Test public void handlesANegativeOffset() {
        CatalogSearchPagePolicy.Slice slice =
                CatalogSearchPagePolicy.slice(50, -7, 100, false);
        assertEquals(0, slice.from);
        assertEquals(50, slice.to);
    }

    @Test public void rejectsANonPositivePageSize() {
        try {
            CatalogSearchPagePolicy.slice(10, 0, 0, false);
            org.junit.Assert.fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }
}
