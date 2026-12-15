package io.github.luckylca.bilienhance.data.catalog;

import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;
import static org.junit.Assert.*;

public final class AutomaticSourceSelectionTest {
    private static AutomaticSourceSelection.Source<String> matched(String key, int tier, boolean exact,
            boolean settled) {
        return new AutomaticSourceSelection.Source<>(key, true, settled, Collections.singletonList(
                new AutomaticSourceSelection.Candidate<>(tier, key, "", Collections.emptyList(), exact)));
    }

    @Test public void fuzzyResourceWaitsFifteenSecondsEvenAtInstantTier() {
        AutomaticSourceSelection<String> selection = new AutomaticSourceSelection<>();
        java.util.List<AutomaticSourceSelection.Source<String>> sources = Arrays.asList(
                matched("fuzzy", 0, false, true), source("pending", true, false, 0, null));
        assertNull(selection.choose(sources, "", 0));
        assertNull(selection.choose(sources, "", 5000));
        assertNull(selection.choose(sources, "", 14999));
        assertEquals("fuzzy", selection.choose(sources, "", 15000));
    }

    @Test public void exactMatchOutranksAFuzzyResourceWithABetterTier() {
        assertEquals("exact", new AutomaticSourceSelection<String>().choose(Arrays.asList(
                matched("fuzzy", 0, false, true), matched("exact", 3, true, true)), "", 0));
    }

    @Test public void resourcesFromAnUnfinishedSourceDoNotWin() {
        AutomaticSourceSelection<String> selection = new AutomaticSourceSelection<>();
        assertNull(selection.choose(Collections.singletonList(matched("inflight", 0, true, false)), "", 0));
        assertEquals("inflight", selection.choose(Collections.singletonList(matched("inflight", 0, true, true)), "", 1));
    }

    @Test public void rememberedSourceFinishingEmptyStartsBothStageDeadlines() {
        AutomaticSourceSelection<String> selection = new AutomaticSourceSelection<>();
        assertNull(selection.choose(Arrays.asList(source("remembered", true, false, 0, null),
                matched("fuzzy", 0, false, true)), "remembered", 0));
        java.util.List<AutomaticSourceSelection.Source<String>> finished = Arrays.asList(
                source("remembered", true, true, 0, null), matched("fuzzy", 0, false, true),
                source("pending", true, false, 0, null));
        assertNull(selection.choose(finished, "remembered", 40000));
        assertNull(selection.choose(finished, "remembered", 54999));
        assertEquals("fuzzy", selection.choose(finished, "remembered", 55000));
    }
    private static AutomaticSourceSelection.Source<String> source(String key, boolean web,
            boolean settled, int tier, String value) {
        return new AutomaticSourceSelection.Source<>(key, web, settled, value == null
                ? Collections.emptyList() : Collections.singletonList(
                        new AutomaticSourceSelection.Candidate<>(tier, value)));
    }

    @Test public void instantCandidateDoesNotWaitForOtherSourceNetwork() {
        AutomaticSourceSelection<String> selection = new AutomaticSourceSelection<>();
        assertEquals("ready", selection.choose(Arrays.asList(source("slow", true, false, 0, null),
                source("fast", true, true, 0, "ready")), "", 0));
    }

    @Test public void rememberedSourceWinsOverFasterUnrememberedSource() {
        AutomaticSourceSelection<String> selection = new AutomaticSourceSelection<>();
        assertNull(selection.choose(Arrays.asList(source("remembered", true, false, 0, null),
                source("fast", true, true, 0, "fast")), "remembered", 0));
        assertEquals("remembered", selection.choose(Arrays.asList(source("remembered", true, true, 3, "remembered"),
                source("fast", true, true, 0, "fast")), "remembered", 1));
    }

    @Test public void exactDeadlineStartsAfterRememberedSourceSettles() {
        AutomaticSourceSelection<String> selection = new AutomaticSourceSelection<>();
        assertNull(selection.choose(Arrays.asList(source("remembered", true, false, 0, null),
                source("candidate", true, true, 2, "candidate")), "remembered", 0));
        assertNull(selection.choose(Arrays.asList(source("remembered", true, true, 0, null),
                source("slow", true, false, 0, null), source("candidate", true, true, 2, "candidate")), "remembered", 30000));
        assertNull(selection.choose(Arrays.asList(source("slow", true, false, 0, null),
                source("candidate", true, true, 2, "candidate")), "remembered", 34999));
        assertEquals("candidate", selection.choose(Arrays.asList(source("slow", true, false, 0, null),
                source("candidate", true, true, 2, "candidate")), "remembered", 35000));
    }

    @Test public void settledWebSourcesDoNotWaitForUnusedDeadline() {
        assertEquals("candidate", new AutomaticSourceSelection<String>().choose(
                Collections.singletonList(source("web", true, true, 2, "candidate")), "", 0));
    }

    @Test public void btCannotWinWhileAnOnlineSourceIsStillWorking() {
        AutomaticSourceSelection<String> selection = new AutomaticSourceSelection<>();
        assertNull(selection.choose(Arrays.asList(source("web", true, false, 0, null),
                source("bt", false, true, 0, "torrent")), "", 0));
        assertEquals("torrent", selection.choose(Arrays.asList(source("web", true, true, 0, null),
                source("bt", false, true, 0, "torrent")), "", 1));
    }

    @Test public void channelTierOverridesArrivalAndSourceOrder() {
        assertEquals("better", new AutomaticSourceSelection<String>().choose(Arrays.asList(
                source("first", true, true, 2, "worse"), source("second", true, true, 0, "better")), "", 0));
    }

    @Test public void failedOnlinePlaybackDoesNotStartAnAvailableTorrent() {
        assertNull(AutomaticSourceSelection.chooseWebReplacement(Arrays.asList(
                source("web", true, true, 0, "failed"),
                source("bt", false, true, 0, "torrent")), value -> !"failed".equals(value)));
    }

    @Test public void replacementUsesEffectiveTierAndSkipsTriedCandidates() {
        assertEquals("better", AutomaticSourceSelection.chooseWebReplacement(Arrays.asList(
                source("first", true, true, 3, "worse"),
                source("failed", true, true, 0, "failed"),
                source("second", true, true, 1, "better")), value -> !"failed".equals(value)));
    }

    @Test public void replacementPreservesSourceOrderForEqualTiers() {
        assertEquals("first", AutomaticSourceSelection.chooseWebReplacement(Arrays.asList(
                source("first", true, true, 1, "first"),
                source("second", true, true, 1, "second")), value -> true));
    }

    private static AutomaticSourceSelection.Source<String> media(String key, int tier,
            String resolution, String... languages) {
        return new AutomaticSourceSelection.Source<>(key, true, true, Collections.singletonList(
                new AutomaticSourceSelection.Candidate<>(tier, key, resolution, Arrays.asList(languages))));
    }

    @Test public void sameTierUsesResolutionThenLanguageDefaults() {
        assertEquals("1080-simplified", new AutomaticSourceSelection<String>().choose(Arrays.asList(
                media("720", 0, "720P", "CHS"), media("1080-traditional", 0, "1080P", "CHT"),
                media("1080-simplified", 0, "1080P", "CHS")), "", 0));
    }

    @Test public void unwantedLanguageCannotWinJustBecauseResolutionIsHigher() {
        assertEquals("720", new AutomaticSourceSelection<String>().choose(Arrays.asList(
                media("4k-english", 0, "2160P", "ENG"), media("720", 0, "720P", "CHS")), "", 0));
    }

    @Test public void explicitPreferencesApplyInsideSameTier() {
        assertEquals("720", new AutomaticSourceSelection<String>().choose(Arrays.asList(
                media("1080", 0, "1080P", "CHS"), media("720", 0, "720P", "CHT")), "", 0,
                new AutomaticSourceSelection.Preference("720P", "CHT")));
    }

    @Test public void preferenceNeverPromotesALowerTierAboveAUsableHigherTier() {
        assertEquals("1080", new AutomaticSourceSelection<String>().choose(Arrays.asList(
                media("1080", 0, "1080P", "CHS"), media("720", 2, "720P", "CHT")), "", 0,
                new AutomaticSourceSelection.Preference("720P", "CHT")));
    }

    @Test public void rememberedSourceWithMismatchedExplicitPreferencesFallsBack() {
        assertEquals("720", new AutomaticSourceSelection<String>().choose(Arrays.asList(
                media("remembered", 0, "1080P", "CHS"), media("720", 0, "720P", "CHT")), "remembered", 0,
                new AutomaticSourceSelection.Preference("720P", "CHT")));
    }

    @Test public void rememberedSourceWaitsForItsOtherCandidatesBeforeApplyingPreferences() {
        AutomaticSourceSelection.Source<String> running = new AutomaticSourceSelection.Source<>("remembered", true,
                false, Collections.singletonList(new AutomaticSourceSelection.Candidate<>(0, "first", "720P", Arrays.asList("CHS"))));
        assertNull(new AutomaticSourceSelection<String>().choose(Arrays.asList(running), "remembered", 0));
    }

    @Test public void explicitAnyPreservesStableOrderAndUnknownValues() {
        assertEquals("first", new AutomaticSourceSelection<String>().choose(Arrays.asList(
                media("first", 0, ""), media("second", 0, "2160P", "CHS")), "", 0,
                new AutomaticSourceSelection.Preference("*", "*")));
    }

    @Test public void noPreferenceMatchRelaxesWithoutTurningAValidEpisodeIntoNoResults() {
        assertEquals("first", new AutomaticSourceSelection<String>().choose(Arrays.asList(
                media("first", 0, "1080P", "CHS"), media("second", 0, "720P", "CHT")), "", 0,
                new AutomaticSourceSelection.Preference("2160P", "ENG")));
    }

    @Test public void playerErrorReplacementAlsoAppliesPreferencesAndNeverChoosesTriedMedia() {
        assertEquals("720", AutomaticSourceSelection.chooseWebReplacement(Arrays.asList(
                media("tried", 0, "720P", "CHT"), media("1080", 0, "1080P", "CHS"),
                media("720", 0, "720P", "CHT")), value -> !value.equals("tried"),
                new AutomaticSourceSelection.Preference("720P", "CHT")));
    }
}
