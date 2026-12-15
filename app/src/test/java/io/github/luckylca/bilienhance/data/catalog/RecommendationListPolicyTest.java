package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

public final class RecommendationListPolicyTest {

    @Test public void repeatedTitlesCollapseToOneChip() {
        List<String> labels = RecommendationListPolicy.labels(
                Arrays.asList("Frieren", "Frieren", " frieren "), 6);
        assertEquals(Collections.singletonList("frieren"), lower(labels));
    }

    @Test public void theRowStopsAtTheCapEvenWhenMoreAreOffered() {
        List<String> labels = RecommendationListPolicy.labels(
                Arrays.asList("a", "b", "c", "d", "e", "f", "g", "h"), 6);
        assertEquals(6, labels.size());
    }

    @Test public void aCallerCapCannotExceedTheHeaderCap() {
        List<String> labels = RecommendationListPolicy.labels(
                Arrays.asList("a", "b", "c", "d", "e", "f", "g"), 50);
        assertEquals(RecommendationListPolicy.MAX_ITEMS, labels.size());
    }

    @Test public void longTitlesAreShortenedRatherThanWrappingTheRow() {
        List<String> labels = RecommendationListPolicy.labels(
                Collections.singletonList("That Time I Got Reincarnated as a Slime Season Two"), 6);
        assertTrue(labels.get(0).length() <= 18);
        assertTrue(labels.get(0).endsWith("…"));
    }

    @Test public void blankEntriesAreDropped() {
        assertTrue(RecommendationListPolicy.labels(
                Arrays.asList("", "   ", "\n"), 6).isEmpty());
    }

    private static List<String> lower(List<String> values) {
        java.util.ArrayList<String> lowered = new java.util.ArrayList<>();
        for (String value : values) lowered.add(value.toLowerCase(java.util.Locale.US));
        return lowered;
    }
}
