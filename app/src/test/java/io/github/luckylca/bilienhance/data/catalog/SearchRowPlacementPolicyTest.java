package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class SearchRowPlacementPolicyTest {

    @Test public void beforeAnyPaintSiteRowsSitNextToTheStandardOnes() {
        assertEquals(0, SearchRowPlacementPolicy.insertIndex(false, 20, 0));
        assertEquals(3, SearchRowPlacementPolicy.insertIndex(false, 20, 3));
    }

    @Test public void afterAPaintTheyGoToTheEndSoNothingMoves() {
        assertEquals(20, SearchRowPlacementPolicy.insertIndex(true, 20, 0));
        assertEquals(20, SearchRowPlacementPolicy.insertIndex(true, 20, 3));
    }

    @Test public void nonsenseCountsDoNotThrow() {
        assertEquals(0, SearchRowPlacementPolicy.insertIndex(true, -1, 5));
        assertEquals(10, SearchRowPlacementPolicy.insertIndex(false, 10, 99));
    }
}
