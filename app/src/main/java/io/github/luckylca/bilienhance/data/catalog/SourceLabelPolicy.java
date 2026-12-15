package io.github.luckylca.bilienhance.data.catalog;

/**
 * What to call a playback source when no playback option identifies one.
 *
 * <p>The detail header used to fall back to a hardcoded {@code "Animeko"} here, which labelled a licensed
 * {@code testmedia} fixture as a third-party anime site - a claim about where the video came from that was simply
 * false. The fallback now names the route's own provider and nothing else.
 */
public final class SourceLabelPolicy {

    private SourceLabelPolicy() {
    }

    public static String fallback(String provider) {
        if (provider == null || provider.isEmpty() || "animeko".equals(provider)) return "Animeko";
        if ("testmedia".equals(provider)) return "授权测试片";
        if ("bangumi".equals(provider)) return "Bangumi";
        // A site provider is "animeko_src_<slug>"; the readable part is the slug.
        int separator = provider.indexOf("_src_");
        return separator >= 0 && separator + 5 < provider.length()
                ? provider.substring(separator + 5) : provider;
    }
}
