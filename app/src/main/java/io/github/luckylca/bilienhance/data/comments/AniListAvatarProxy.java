package io.github.luckylca.bilienhance.data.comments;

import java.io.IOException;

import io.github.luckylca.bilienhance.data.media.CatalogCoverProxy;
import io.github.luckylca.bilienhance.data.media.LoopbackImageServer;

/**
 * Review-avatar front end for {@link LoopbackImageServer}.
 *
 * <p>Avatars keep the strict public-review host allowlist and the small 512 KiB budget. Source
 * covers were split into {@link CatalogCoverProxy}, which is what the unified cover pipeline uses;
 * {@link #createAnimekoCoverLoopbackUrl(String)} is retained as a compatibility shim for callers
 * and tests written before that split.
 */
public final class AniListAvatarProxy {
    private static final String KIND = "avatar";
    private static final int MAX_AVATAR_BYTES = 512 * 1024;
    private static final int MAX_REDIRECTS = 2;

    private static final LoopbackImageServer.Policy POLICY = new LoopbackImageServer.Policy() {
        @Override public String kind() {
            return KIND;
        }

        @Override public boolean isAllowedUrl(String url) {
            return AniListReviewsSource.isAllowedAvatarUrl(url)
                    || AnimekoCommentsSource.isAllowedAvatarUrl(url);
        }

        @Override public String refererFor(String url) {
            return null;
        }

        @Override public String userAgent() {
            return "BiliCacheFix/1.288 (catalog image proxy)";
        }

        @Override public int maxBytes() {
            return MAX_AVATAR_BYTES;
        }

        @Override public int maxRedirects() {
            return MAX_REDIRECTS;
        }
    };

    private AniListAvatarProxy() {}

    /** Create a route only for avatar URLs already validated by a public review adapter. */
    public static String createLoopbackUrl(String upstreamUrl) throws IOException {
        return LoopbackImageServer.register(upstreamUrl, POLICY, null);
    }

    /** Compatibility shim: source covers now use the dedicated cover policy. */
    public static String createAnimekoCoverLoopbackUrl(String upstreamUrl) throws IOException {
        return CatalogCoverProxy.createCoverLoopbackUrl(upstreamUrl);
    }

    /** True only for the opaque URL shape emitted by the loopback image server. */
    public static boolean isLoopbackUrl(String value) {
        return LoopbackImageServer.isLoopbackUrl(value);
    }
}
