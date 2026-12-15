package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class DefaultEpisodePolicyTest {

    @Test public void prefersTheMainEpisodeNumberedOne() {
        assertEquals(1, DefaultEpisodePolicy.indexOf(
                new int[] {0, 0, 0}, new double[] {2, 1, 3}));
    }

    @Test public void ignoresASpecialNumberedOne() {
        // The OVA is numbered one but is not the episode to open with.
        assertEquals(1, DefaultEpisodePolicy.indexOf(
                new int[] {1, 0, 0}, new double[] {1, 2, 3}));
    }

    @Test public void fallsBackToTheFirstMainEpisodeWhenEpisodeOneIsNotListed() {
        // A long-running show whose source lists only the newest episodes.
        assertEquals(0, DefaultEpisodePolicy.indexOf(
                new int[] {0, 0, 0}, new double[] {1179, 1178, 1177}));
    }

    @Test public void skipsLeadingSpecialsWhenFallingBack() {
        assertEquals(2, DefaultEpisodePolicy.indexOf(
                new int[] {1, 4, 0, 0}, new double[] {1, 2, 1116, 1117}));
    }

    @Test public void hasNoDefaultWhenTheListIsOnlySpecials() {
        assertEquals(-1, DefaultEpisodePolicy.indexOf(
                new int[] {1, 1, 4}, new double[] {1, 2, 3}));
    }

    @Test public void hasNoDefaultForAnEmptyList() {
        assertEquals(-1, DefaultEpisodePolicy.indexOf(new int[0], new double[0]));
        assertEquals(-1, DefaultEpisodePolicy.indexOf(null, null));
    }

    @Test public void toleratesFractionalEpisodeNumbers() {
        assertEquals(1, DefaultEpisodePolicy.indexOf(
                new int[] {0, 0}, new double[] {1.5, 1.0}));
    }
}
