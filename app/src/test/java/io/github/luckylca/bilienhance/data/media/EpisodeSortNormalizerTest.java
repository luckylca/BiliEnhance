package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class EpisodeSortNormalizerTest {

    @Test public void keepsARisingSequence() {
        assertArrayEquals(new double[] {1, 2, 3, 4},
                EpisodeSortNormalizer.normalize(new double[] {1, 2, 3, 4}), 0.0);
    }

    @Test public void keepsAFallingSequenceBecauseSomeSitesListNewestFirst() {
        // A long-running show whose source lists only the newest episodes, newest first.
        assertArrayEquals(new double[] {1179, 1178, 1177},
                EpisodeSortNormalizer.normalize(new double[] {1179, 1178, 1177}), 0.0);
    }

    @Test public void keepsRepeatedNumbersForSpecialsInterleavedWithMainEpisodes() {
        // A special and a main episode can legitimately share a number; the list still rises.
        assertArrayEquals(new double[] {1, 1, 2, 2, 3, 3},
                EpisodeSortNormalizer.normalize(new double[] {1, 1, 2, 2, 3, 3}), 0.0);
    }

    @Test public void replacesAListThatFallsAndThenRisesAgain() {
        // This shape means the scraped numbers do not describe the order the site presents. It
        // cannot survive deduplication (the repeated block is the same episodes on another
        // channel), but if it ever does, the list position is the safer answer.
        assertArrayEquals(new double[] {1, 2, 3, 4, 5, 6},
                EpisodeSortNormalizer.normalize(new double[] {1, 2, 3, 1, 2, 3}), 0.0);
    }

    @Test public void replacesNumbersScrapedOutOfFreeFormTitlesWithTheListPosition() {
        // The real hanime1 shape: the first number in each title, in no order at all.
        assertArrayEquals(new double[] {1, 2, 3, 4, 5, 6, 7, 8},
                EpisodeSortNormalizer.normalize(
                        new double[] {255, 256, 3, 4, 288, 2, 7, 8}), 0.0);
    }

    @Test public void replacesAWholeListOfZeroes() {
        assertArrayEquals(new double[] {1, 2, 3},
                EpisodeSortNormalizer.normalize(new double[] {0, 0, 0}), 0.0);
    }

    @Test public void replacesAListWhereOneRowHasNoNumber() {
        assertArrayEquals(new double[] {1, 2, 3, 4},
                EpisodeSortNormalizer.normalize(new double[] {1, 2, 0, 4}), 0.0);
    }

    @Test public void handlesAnEmptyList() {
        assertArrayEquals(new double[0], EpisodeSortNormalizer.normalize(new double[0]), 0.0);
    }

    @Test public void keepsASingleRow() {
        assertArrayEquals(new double[] {7}, EpisodeSortNormalizer.normalize(new double[] {7}), 0.0);
        assertArrayEquals(new double[] {1}, EpisodeSortNormalizer.normalize(new double[] {0}), 0.0);
    }

    @Test public void rejectsNonFiniteNumbers() {
        assertFalse(EpisodeSortNormalizer.isSequence(new double[] {1, Double.NaN}));
        assertFalse(EpisodeSortNormalizer.isSequence(new double[] {Double.POSITIVE_INFINITY}));
        assertTrue(EpisodeSortNormalizer.isSequence(new double[] {1, 1}));
    }

    @Test public void keepsFractionsBecauseSomeShowsUseThem() {
        assertArrayEquals(new double[] {1, 1.5, 2},
                EpisodeSortNormalizer.normalize(new double[] {1, 1.5, 2}), 0.0);
    }
}
