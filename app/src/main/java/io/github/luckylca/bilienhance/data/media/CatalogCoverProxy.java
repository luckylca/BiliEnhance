package io.github.luckylca.bilienhance.data.media;

import java.io.IOException;
import java.net.URI;
import java.util.List;

/**
 * Unified cover pipeline for third-party catalog artwork.
 *
 * <p>Flow: source cover URL -> URL normalization -> validation -> loopback proxy fetch (with the
 * source page as {@code Referer}) -> native Bilibili image component.
 *
 * <p>All fetching happens in the isolated {@code :catalog} process through
 * {@link LoopbackImageServer}; the Bilibili process only ever sees an opaque
 * {@code http://127.0.0.1:port/<token>/cover} URL.
 */
public final class CatalogCoverProxy {
    public static final String KIND = "cover";

    /** Covers are routinely larger than avatars; 4 MiB covers every poster seen so far. */
    private static final int MAX_COVER_BYTES = 4 * 1024 * 1024;
    private static final int MAX_REDIRECTS = 4;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 16; BiliCacheFix/1.288) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36";

    private static final LoopbackImageServer.Policy POLICY = new LoopbackImageServer.Policy() {
        @Override public String kind() {
            return KIND;
        }

        @Override public boolean isAllowedUrl(String url) {
            return isHttpImageUrl(url);
        }

        @Override public String refererFor(String url) {
            return originOf(url);
        }

        @Override public String userAgent() {
            return USER_AGENT;
        }

        @Override public int maxBytes() {
            return MAX_COVER_BYTES;
        }

        @Override public int maxRedirects() {
            return MAX_REDIRECTS;
        }
    };

    private CatalogCoverProxy() {}

    /** True when the value is a usable absolute http(s) image URL. */
    public static boolean isHttpImageUrl(String value) {
        if (value == null || value.isEmpty() || value.length() > 2048) return false;
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && uri.getHost() != null && !uri.getHost().isEmpty()
                    && uri.getUserInfo() == null;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    /**
     * Create (or reuse) a loopback route for a source cover.
     *
     * @param pageUrl page the cover was extracted from, used as {@code Referer}; may be empty.
     */
    public static String createCoverLoopbackUrl(String upstreamUrl, String pageUrl)
            throws IOException {
        return createCoverLoopbackUrl(upstreamUrl, pageUrl, "");
    }

    /**
     * @param label content-free source label (for example {@code wedm}) recorded in diagnostics so
     *              a failing cover can be attributed without logging its URL.
     */
    public static String createCoverLoopbackUrl(String upstreamUrl, String pageUrl, String label)
            throws IOException {
        return LoopbackImageServer.register(upstreamUrl, POLICY, normalizeReferer(pageUrl),
                label);
    }

    /** Create a route without a known page URL; the image origin is used as {@code Referer}. */
    public static String createCoverLoopbackUrl(String upstreamUrl) throws IOException {
        return createCoverLoopbackUrl(upstreamUrl, null);
    }

    public static boolean isCoverLoopbackUrl(String value) {
        return LoopbackImageServer.isLoopbackUrl(value, KIND);
    }

    /** Accept an already-proxied cover or a plain https URL the native loader can try itself. */
    public static String displayUrl(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 2048) return null;
        if (LoopbackImageServer.isLoopbackUrl(raw)) return raw;
        if (!isHttpImageUrl(raw)) return null;
        try {
            URI uri = URI.create(raw);
            // The native Bilibili loader is only asked for https URLs; cleartext remote hosts are
            // always proxied instead so the source Referer and error handling stay under our
            // control.
            return "https".equalsIgnoreCase(uri.getScheme()) ? uri.toString() : null;
        } catch (IllegalArgumentException error) {
            return null;
        }
    }

    /** Release a route once the owning UI is destroyed. */
    public static void release(String loopbackUrl) {
        LoopbackImageServer.release(loopbackUrl);
    }

    /** Content-free per-image diagnostics for device tests and bug reports. */
    public static List<String> diagnostics() {
        return LoopbackImageServer.diagnostics();
    }

    private static String normalizeReferer(String pageUrl) {
        if (pageUrl == null) return null;
        String origin = originOf(pageUrl);
        return origin == null || origin.isEmpty() ? null : pageUrl.trim();
    }

    private static String originOf(String value) {
        if (value == null || value.length() > 2048) return null;
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isEmpty()) return null;
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return null;
            StringBuilder origin = new StringBuilder(scheme.toLowerCase(java.util.Locale.ROOT))
                    .append("://").append(host);
            if (uri.getPort() > 0) origin.append(':').append(uri.getPort());
            return origin.append('/').toString();
        } catch (IllegalArgumentException error) {
            return null;
        }
    }
}
