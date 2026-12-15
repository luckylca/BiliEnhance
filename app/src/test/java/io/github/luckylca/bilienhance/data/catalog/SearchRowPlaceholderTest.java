package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The reserved row is what lets the page paint as soon as the standard catalog answers without the site rows arriving
 * later and pushing everything down. It has to be reserved only while a source is really in flight, and it has to be
 * one row rather than one per source, because the fan-out width is not something the user asked to see.
 */
public final class SearchRowPlaceholderTest {

    @Test
    public void aPlaceholderIsReservedWhileASourceIsStillComing() {
        assertTrue(SearchRowPlacementPolicy.reservePlaceholder(2, 0, false));
        assertEquals(1, SearchRowPlacementPolicy.placeholderCount(2, 0, false));
    }

    @Test
    public void nothingIsReservedOnceARowHasArrived() {
        assertFalse(SearchRowPlacementPolicy.reservePlaceholder(2, 3, false));
        assertEquals(0, SearchRowPlacementPolicy.placeholderCount(2, 3, false));
    }

    @Test
    public void nothingIsReservedAfterThePageHasPainted() {
        assertFalse(SearchRowPlacementPolicy.reservePlaceholder(2, 0, true));
    }

    @Test
    public void nothingIsReservedWhenNoSourceIsInFlight() {
        assertFalse(SearchRowPlacementPolicy.reservePlaceholder(0, 0, false));
        assertEquals(0, SearchRowPlacementPolicy.placeholderCount(0, 0, false));
    }

    @Test
    public void onePlaceholderRegardlessOfHowWideTheFanOutIs() {
        assertEquals(1, SearchRowPlacementPolicy.placeholderCount(1, 0, false));
        assertEquals(1, SearchRowPlacementPolicy.placeholderCount(18, 0, false));
    }

    @Test
    public void aPlaceholderIsRetiredOnlyWhenNothingIsLeftToFillIt() {
        assertFalse(SearchRowPlacementPolicy.retirePlaceholder(1));
        assertTrue(SearchRowPlacementPolicy.retirePlaceholder(0));
    }

    @Test
    public void arrivedSiteRowsStillLandAtTheEndOnceThePageHasPainted() {
        assertEquals(20, SearchRowPlacementPolicy.insertIndex(true, 20, 3));
        assertEquals(3, SearchRowPlacementPolicy.insertIndex(false, 20, 3));
    }
}
