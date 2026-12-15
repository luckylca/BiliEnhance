package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class AnimekoBtSourceTest {
    @Test public void releaseRequiresExactSubjectAndEpisode() {
        var aliases = Arrays.asList("葬送的芙莉莲", "葬送のフリーレン");
        assertTrue(AnimekoBtSource.matchesRelease("[Team] 葬送的芙莉莲 - 01v2 [1080p]", aliases, 1));
        assertTrue(AnimekoBtSource.matchesRelease("【Team】[葬送のフリーレン][01][HEVC]", aliases, 1));
        assertTrue(AnimekoBtSource.matchesRelease("[Team] 葬送的芙莉莲 / Frieren [第01话]", aliases, 1));
        assertFalse(AnimekoBtSource.matchesRelease("[Team] 葬送的芙莉莲 第二季 - 01 [1080p]", aliases, 1));
        assertFalse(AnimekoBtSource.matchesRelease("[Team] 葬送的芙莉莲 - 10 [1080p]", aliases, 1));
        assertFalse(AnimekoBtSource.matchesRelease("[Team] 葬送的芙莉莲 [01-28]", aliases, 1));
        assertFalse(AnimekoBtSource.matchesRelease("[Team] 葬送的芙莉莲 [01.5]", aliases, 1));
    }

    @Test public void onlyPinnedTorrentEndpointsAndRealMagnetIdsAreAccepted() {
        assertTrue(AnimekoBtSource.validResource("animegarden",
                "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567"));
        assertTrue(AnimekoBtSource.validResource("nyaa-land", "https://nyaa.land/download/123.torrent"));
        assertFalse(AnimekoBtSource.validResource("animegarden", "magnet:?xt=urn:btih:123"));
        assertFalse(AnimekoBtSource.validResource("animegarden", "https://nyaa.land/download/123.torrent"));
        assertFalse(AnimekoBtSource.validResource("nyaa-land", "https://nyaa.land.other/download/123.torrent"));
    }

    @Test public void batchMatchesOnlyExactTitleAndEpisodeWithinItsRange() {
        var aliases = Arrays.asList("葬送的芙莉莲", "葬送のフリーレン");
        String batch = "[Team][葬送のフリーレン][01-28][1080p]";
        assertTrue(AnimekoBtSource.matchesBatch(batch, aliases, 1));
        assertTrue(AnimekoBtSource.matchesBatch(batch, aliases, 28));
        assertFalse(AnimekoBtSource.matchesBatch(batch, aliases, 29));
        assertFalse(AnimekoBtSource.matchesBatch("[Team] 葬送的芙莉莲 第二季 [01-12]", aliases, 1));
    }
}
