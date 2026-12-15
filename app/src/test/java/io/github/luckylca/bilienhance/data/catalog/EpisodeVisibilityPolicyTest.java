package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class EpisodeVisibilityPolicyTest {

    @Test public void keepsTheFirstChannelAndDropsTheSameEpisodeFromAnotherChannel() {
        EpisodeVisibilityPolicy policy = new EpisodeVisibilityPolicy();
        // Three channels each listing episodes 1..3: only the first channel's copy is listed.
        assertTrue(policy.shouldShow(0, 1.0, "第1话"));
        assertTrue(policy.shouldShow(0, 2.0, "第2话"));
        assertTrue(policy.shouldShow(0, 3.0, "第3话"));
        assertFalse(policy.shouldShow(0, 1.0, "第1话"));
        assertFalse(policy.shouldShow(0, 2.0, "第2话"));
        assertFalse(policy.shouldShow(0, 3.0, "第3话"));
    }

    @Test public void collapsesChannelsEvenWhenTheirTitlesDiffer() {
        EpisodeVisibilityPolicy policy = new EpisodeVisibilityPolicy();
        assertTrue(policy.shouldShow(0, 1.0, "第1话"));
        // A backup line spells the same episode differently; the number is what identifies it.
        assertFalse(policy.shouldShow(0, 1.0, "第01集"));
    }

    @Test public void neverCollapsesRowsThatHaveNoUsableNumber() {
        EpisodeVisibilityPolicy policy = new EpisodeVisibilityPolicy();
        // A source whose playlist titles carry no episode number must keep every distinct row.
        assertTrue(policy.shouldShow(0, 0.0, "第一话"));
        assertTrue(policy.shouldShow(0, 0.0, "第二话"));
        assertTrue(policy.shouldShow(0, 0.0, "第三话"));
        assertFalse(policy.shouldShow(0, 0.0, "第二话"));
    }

    @Test public void keepsSpecialsSeparateFromMainEpisodesWithTheSameNumber() {
        EpisodeVisibilityPolicy policy = new EpisodeVisibilityPolicy();
        assertTrue(policy.shouldShow(0, 1.0, "第1话"));
        assertTrue(policy.shouldShow(1, 1.0, "OVA 1"));
    }

    @Test public void treatsFractionalNumbersAsDistinctEpisodes() {
        EpisodeVisibilityPolicy policy = new EpisodeVisibilityPolicy();
        assertTrue(policy.shouldShow(0, 1.0, "第1话"));
        assertTrue(policy.shouldShow(0, 1.5, "第1.5话"));
    }

    @Test public void ignoresPunctuationAndWidthDifferencesInFallbackTitles() {
        EpisodeVisibilityPolicy policy = new EpisodeVisibilityPolicy();
        assertTrue(policy.shouldShow(0, 0.0, "第一話"));
        assertFalse(policy.shouldShow(0, 0.0, "第一話 "));
    }
}
