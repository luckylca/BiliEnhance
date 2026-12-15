package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class SiteTitlePolicyTest {

    @Test public void episodeCountInBracketsIsDecoration() {
        assertEquals("葬送的芙莉莲", SiteTitlePolicy.strip("葬送的芙莉莲【全28集】"));
    }

    @Test public void qualityTagsInBracketsAreDecoration() {
        assertEquals("铃芽之旅", SiteTitlePolicy.strip("铃芽之旅 [BD1080P] 中字"));
    }

    @Test public void aTrailingCountInParenthesesIsDecoration() {
        assertEquals("葬送的芙莉莲", SiteTitlePolicy.strip("葬送的芙莉莲（全28集）"));
    }

    @Test public void seasonMarkersOutsideBracketsSurvive() {
        assertEquals("葬送的芙莉莲 第二季", SiteTitlePolicy.strip("葬送的芙莉莲 第二季【全12集】"));
        assertEquals("SPY×FAMILY 第2季", SiteTitlePolicy.strip("SPY×FAMILY 第2季"));
    }

    @Test public void aPlainTitleIsUnchanged() {
        assertEquals("葬送的芙莉莲", SiteTitlePolicy.strip("葬送的芙莉莲"));
        assertEquals("", SiteTitlePolicy.strip(null));
    }

    @Test public void anUnbalancedBracketDoesNotSwallowTheTitle() {
        assertEquals("某作品", SiteTitlePolicy.strip("某作品【全12集"));
    }
}
