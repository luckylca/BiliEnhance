package io.github.luckylca.bilienhance.data.media;

/** Provider keys whose media resolver is implemented and safe to route to native playback. */
public final class CatalogPlaybackCapabilities {
    private CatalogPlaybackCapabilities() {}

    /** Animeko has an exact subject/episode resolver; other catalog adapters are metadata-only. */
    public static boolean hasNativeResolver(String providerId) {
        if ("animeko".equals(providerId)) return true;
        return !MediaPlaybackAuthorization.sourceKeyForProvider(providerId).isEmpty();
    }
}
