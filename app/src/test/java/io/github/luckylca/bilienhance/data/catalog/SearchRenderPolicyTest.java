package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class SearchRenderPolicyTest {

    @Test public void resultsWaitForTheSlowSourcesUntilTheDeadline() {
        assertFalse(SearchRenderPolicy.shouldPaint(2, 300L, true));
        assertTrue(SearchRenderPolicy.shouldPaint(2,
                SearchRenderPolicy.SETTLE_DEADLINE_MS, true));
    }

    @Test public void aSettledBatchPaintsImmediately() {
        assertTrue(SearchRenderPolicy.shouldPaint(0, 50L, true));
    }

    @Test public void anEmptyResultWaitsSoTheEmptyStateIsNotFlickered() {
        assertFalse(SearchRenderPolicy.shouldPaint(1, 900L, false));
        assertTrue(SearchRenderPolicy.shouldPaint(0, 900L, false));
    }

    @Test public void anUntrackedStartNeverBlocksAPaint() {
        assertTrue(SearchRenderPolicy.shouldPaint(3, -1L, true));
    }
}
