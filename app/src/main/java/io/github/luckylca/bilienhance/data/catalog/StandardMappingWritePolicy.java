package io.github.luckylca.bilienhance.data.catalog;

/**
 * What a written standard-episode mapping is allowed to say.
 *
 * <p>The write arrives from the target process, so the provider cannot assume the caller means well: it accepts
 * exactly one shape - a site episode on the left, a standard Animeko episode on the right. Anything else is
 * refused rather than stored, because a wrong row here would hand the native player a danmaku timeline that
 * belongs to some other work.
 */
public final class StandardMappingWritePolicy {
    private StandardMappingWritePolicy() {}

    public static final String SITE_PREFIX = "animeko_src_";
    public static final String STANDARD_PROVIDER = "animeko";

    public static boolean isSiteEpisode(String provider, String kind, String key) {
        return provider != null && provider.startsWith(SITE_PREFIX)
                && "episode".equals(kind)
                && key != null && !key.isEmpty();
    }

    public static boolean isStandardEpisode(String provider, String kind, String key) {
        return STANDARD_PROVIDER.equals(provider)
                && "episode".equals(kind)
                && key != null && !key.isEmpty();
    }

    /** True only for a site episode that maps onto a standard episode with different providers. */
    public static boolean accepts(String siteProvider, String siteKind, String siteKey,
                                  String standardProvider, String standardKind, String standardKey) {
        if (!isSiteEpisode(siteProvider, siteKind, siteKey)) return false;
        if (!isStandardEpisode(standardProvider, standardKind, standardKey)) return false;
        return !siteProvider.equals(standardProvider);
    }
}
