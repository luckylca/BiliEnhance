package io.github.luckylca.bilienhance.data.media;

import java.net.URI;
import java.util.Arrays;
import java.util.Collections;
import java.util.Set;
import java.util.HashSet;

/**
 * Source allowlist for third-party media resolution.
 *
 * The project owner reported approval from relevant contacts for local use of Animeko's bundled
 * CSS1 source set. The bundled custom DM84 definition has its own grant and provider identity.
 * Remote source subscriptions cannot add or replace grants. The resolver still has to match one
 * exact subject and selected episode before reaching the source play API.
 */
public final class MediaPlaybackAuthorization {
    public static final String CUSTOM_DM84_KEY = "custom-source:dm84";
    private static final String CUSTOM_DM84_PROVIDER = "animeko_src_custom_dm84";
    private static final String UPSTREAM_KEY_PREFIX = "animeko-source:css1:";
    private static final String SITE_PROVIDER_PREFIX = "animeko_src_";
    private static final Set<String> AUTHORIZED_SOURCE_KEYS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "animeko-source:css1:xifan-dongman",
                    "animeko-source:css1:girigiri-ai-dongman",
                    "animeko-source:css1:xifan-dongman-next",
                    "animeko-source:css1:2k-dongman",
                    "animeko-source:css1:dida-yingshi",
                    "animeko-source:css1:ciyuan-fangzhou",
                    "animeko-source:css1:mifun",
                    "animeko-source:css1:aniwatch",
                    "animeko-source:css1:jibi-dongman",
                    "animeko-source:css1:e-acg",
                    "animeko-source:css1:senzhiwu-dongman",
                    "animeko-source:css1:qisefan",
                    "animeko-source:css1:lumanman",
                    "animeko-source:css1:qukanba",
                    "animeko-source:css1:haixing-dongman",
                    "animeko-source:css1:yinghua-dongman",
                    "animeko-source:css1:dilidili",
                    "animeko-source:css1:xinyouku",
                    "animeko-source:css1:fanqie-dongman",
                    "animeko-source:css1:hanime1-1080p",
                    "animeko-source:css1:hanime1-720p",
                    "animeko-source:css1:anime7",
                    "animeko-source:css1:dongman-gongheguo",
                    "animeko-source:css1:yingshi-senlin",
                    "animeko-source:css1:rebo-zhijia")));

    private MediaPlaybackAuthorization() {}

    public static boolean isAuthorized(String sourceKey, String subjectRemoteId,
                                       String episodeRemoteId) {
        if (isBlank(sourceKey) || isBlank(subjectRemoteId) || isBlank(episodeRemoteId))
            return false;
        // Authorization is fixed to the bundled upstream and custom IDs. Remote
        // subscriptions cannot introduce a new key; every candidate still needs exact
        // subject/episode matching in its adapter before a play-stage request is made.
        return isKnownSourceKey(sourceKey);
    }

    public static boolean isKnownSourceKey(String sourceKey) {
        return CUSTOM_DM84_KEY.equals(sourceKey) || AUTHORIZED_SOURCE_KEYS.contains(sourceKey);
    }

    public static String providerForSourceKey(String sourceKey) {
        if (CUSTOM_DM84_KEY.equals(sourceKey)) return CUSTOM_DM84_PROVIDER;
        if (!AUTHORIZED_SOURCE_KEYS.contains(sourceKey)) return "";
        return SITE_PROVIDER_PREFIX + sourceKey.substring(UPSTREAM_KEY_PREFIX.length());
    }

    public static String sourceKeyForProvider(String providerId) {
        if (CUSTOM_DM84_PROVIDER.equals(providerId)) return CUSTOM_DM84_KEY;
        if (providerId == null || !providerId.startsWith(SITE_PROVIDER_PREFIX)) return "";
        String key = UPSTREAM_KEY_PREFIX + providerId.substring(SITE_PROVIDER_PREFIX.length());
        return AUTHORIZED_SOURCE_KEYS.contains(key) ? key : "";
    }

    /** Check the IPC media URL before handing it to the official native player. */
    public static boolean isAuthorizedNativeStream(String sourceKey, String subjectRemoteId,
                                                   String episodeRemoteId, String format,
                                                   String mediaUrl) {
        if (!isAuthorized(sourceKey, subjectRemoteId, episodeRemoteId)
                || !("mp4".equals(format) || "m3u8".equals(format))
                || isBlank(mediaUrl)) return false;
        try {
            URI uri = URI.create(mediaUrl);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && uri.getHost() != null && !uri.getHost().isEmpty()
                    && uri.getUserInfo() == null && uri.getFragment() == null;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    public static int authorizedSourceCount() {
        return AUTHORIZED_SOURCE_KEYS.size();
    }

    /** Media3 runs in :catalog and supports the pinned sources' HTTP and HTTPS transports. */
    public static boolean isAuthorizedCatalogStream(String sourceKey, String subjectRemoteId,
            String episodeRemoteId, String format, String mediaUrl) {
        if (!isAuthorized(sourceKey, subjectRemoteId, episodeRemoteId)
                || !("mp4".equals(format) || "m3u8".equals(format)) || isBlank(mediaUrl)) return false;
        try {
            URI uri = URI.create(mediaUrl);
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && !uri.getHost().isEmpty()
                    && uri.getUserInfo() == null && uri.getFragment() == null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
