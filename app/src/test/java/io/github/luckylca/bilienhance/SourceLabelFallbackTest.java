package io.github.luckylca.bilienhance;

import static org.junit.Assert.assertEquals;

import io.github.luckylca.bilienhance.data.catalog.SourceLabelPolicy;

import org.junit.Test;

/**
 * The header used to fall back to a hardcoded "Animeko" when no playback option identified a source, which labelled
 * a licensed test fixture as a third-party anime site. The fallback must name the route's own provider.
 */
public class SourceLabelFallbackTest {

    @Test
    public void animekoAndEmptyProvidersReadAsAnimeko() {
        assertEquals("Animeko", SourceLabelPolicy.fallback("animeko"));
        assertEquals("Animeko", SourceLabelPolicy.fallback(""));
        assertEquals("Animeko", SourceLabelPolicy.fallback(null));
    }

    @Test
    public void theLicensedFixtureIsNotCalledAnAnimekoSource() {
        assertEquals("授权测试片", SourceLabelPolicy.fallback("testmedia"));
    }

    @Test
    public void aSiteProviderLosesItsPrefixButKeepsItsOwnName() {
        assertEquals("wedm", SourceLabelPolicy.fallback("animeko_src_wedm"));
        assertEquals("senzhiwu-dongman", SourceLabelPolicy.fallback("animeko_src_senzhiwu-dongman"));
    }

    @Test
    public void otherProvidersAreNamedAsThemselves() {
        assertEquals("Bangumi", SourceLabelPolicy.fallback("bangumi"));
        assertEquals("bilibili", SourceLabelPolicy.fallback("bilibili"));
    }

    @Test
    public void aPrefixedNameThatIsNotASiteIsNotTruncated() {
        assertEquals("animeko_jp", SourceLabelPolicy.fallback("animeko_jp"));
    }
}
