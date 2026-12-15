package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class MediaPlaybackAuthorizationTest {
    @Test public void modulePlayerSupportsHttpWithoutChangingLegacyNativeAdmission() {
        String source = "animeko-source:css1:haixing-dongman";
        assertTrue(MediaPlaybackAuthorization.isAuthorizedCatalogStream(source, "1", "2",
                "m3u8", "http://cdn.example/episode.m3u8"));
        assertFalse(MediaPlaybackAuthorization.isAuthorizedNativeStream(source, "1", "2",
                "m3u8", "http://cdn.example/episode.m3u8"));
        assertFalse(MediaPlaybackAuthorization.isAuthorizedCatalogStream("unknown", "1", "2",
                "m3u8", "http://cdn.example/episode.m3u8"));
        assertFalse(MediaPlaybackAuthorization.isAuthorizedCatalogStream(source, "1", "2",
                "m3u8", "file:///episode.m3u8"));
        assertFalse(MediaPlaybackAuthorization.isAuthorizedCatalogStream(source, "1", "2",
                "m3u8", "http://user:pass@cdn.example/episode.m3u8"));
    }
    @Test
    public void bundledSnapshotMatchesPlaybackAllowlistAndSupportedProtocols() throws Exception {
        byte[] snapshot = java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(
                "src/main/assets/animeko-default-sources/css1.json"));
        java.util.List<AnimekoDefaultMediaSources.SourceConfig> sources =
                AnimekoDefaultMediaSources.parseFeed("css1", snapshot);
        assertEquals(MediaPlaybackAuthorization.authorizedSourceCount(), sources.size());
        for (AnimekoDefaultMediaSources.SourceConfig source : sources) {
            assertTrue(source.stableKey(), MediaPlaybackAuthorization.isKnownSourceKey(source.stableKey()));
            assertEquals(source.stableKey(), null, SourceProtocolValidator.structuralIssue(source));
        }
        assertFalse(MediaPlaybackAuthorization.isKnownSourceKey("animeko-source:css1:wedm"));
        assertFalse(MediaPlaybackAuthorization.isKnownSourceKey("animeko-source:css1:fengche-yingshi"));
    }

    @Test
    public void ownerApprovedAnimekoSourceCanResolveOnlyCompleteEpisodeIdentities() {
        assertEquals(25, MediaPlaybackAuthorization.authorizedSourceCount());
        assertTrue(MediaPlaybackAuthorization.isAuthorized(
                "animeko-source:css1:xifan-dongman-next", "anime-123", "episode-456"));
        assertTrue(MediaPlaybackAuthorization.isAuthorized(
                "animeko-source:css1:girigiri-ai-dongman", "anime-123", "episode-456"));
        assertFalse(MediaPlaybackAuthorization.isAuthorized(
                "animeko-source:css1:some-other-source", "anime-123", "episode-456"));
        assertFalse(MediaPlaybackAuthorization.isAuthorized(
                "animeko-source:bt1:nyaa-land", "anime-123", "episode-456"));
    }

    @Test
    public void bundledDm84HasItsOwnGrantAndProvider() throws Exception {
        byte[] asset = java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(
                "src/main/assets/custom-media-sources/defaults.json"));
        AnimekoDefaultMediaSources.SourceConfig custom =
                AnimekoDefaultMediaSources.parseFeed("custom", asset).get(0);
        assertTrue(custom.isCustom());
        assertTrue(custom.isSiteSource());
        assertEquals(null, SourceProtocolValidator.structuralIssue(custom));
        assertEquals(MediaPlaybackAuthorization.CUSTOM_DM84_KEY, custom.stableKey());
        String provider = MediaPlaybackAuthorization.providerForSourceKey(custom.stableKey());
        assertEquals("animeko_src_custom_dm84", provider);
        assertEquals(custom.stableKey(), MediaPlaybackAuthorization.sourceKeyForProvider(provider));
        assertTrue(CatalogPlaybackCapabilities.hasNativeResolver(provider));
        assertTrue(MediaPlaybackAuthorization.isAuthorized(custom.stableKey(), "subject", "episode"));

        AnimekoDefaultMediaSources.SourceConfig upstream =
                AnimekoDefaultMediaSources.parseFeed("css1", asset).get(0);
        assertFalse(upstream.isCustom());
        assertFalse(MediaPlaybackAuthorization.isAuthorized(upstream.stableKey(), "subject", "episode"));
    }

    @Test
    public void emptyOrPartialMediaIdentityCannotAuthorizeResolution() {
        assertFalse(MediaPlaybackAuthorization.isAuthorized("source", "subject", ""));
        assertFalse(MediaPlaybackAuthorization.isAuthorized("source", null, "episode"));
        assertFalse(MediaPlaybackAuthorization.isAuthorized(" ", "subject", "episode"));
    }

    @Test
    public void nativeStreamRequiresPinnedSourceAndSafeHttpsUrl() {
        String source = "animeko-source:css1:xifan-dongman-next";
        assertTrue(MediaPlaybackAuthorization.isAuthorizedNativeStream(source, "subject",
                "episode", "mp4", "https://media.example/video.mp4"));
        assertTrue(MediaPlaybackAuthorization.isAuthorizedNativeStream(source, "subject",
                "episode", "m3u8", "https://media.example/video.m3u8"));
        assertFalse(MediaPlaybackAuthorization.isAuthorizedNativeStream("other", "subject",
                "episode", "mp4", "https://media.example/video.mp4"));
        assertFalse(MediaPlaybackAuthorization.isAuthorizedNativeStream(source, "subject",
                "episode", "mp4", "http://media.example/video.mp4"));
        assertFalse(MediaPlaybackAuthorization.isAuthorizedNativeStream(source, "subject",
                "episode", "mp4", "https://user:pass@media.example/video.mp4"));
        assertFalse(MediaPlaybackAuthorization.isAuthorizedNativeStream(source, "subject",
                "episode", "mp4", "https://media.example/video.mp4#fragment"));
    }
}
