package io.github.luckylca.bilienhance.data.media;

import java.net.URI;
import java.net.URISyntaxException;

/** Bounds source-owned headers and keeps source transport separate from native header admission. */
public final class MediaRequestHeaders {
    private static final int MAX_USER_AGENT_LENGTH = 512;
    private static final int MAX_REFERER_LENGTH = 2048;
    private static final int MAX_COOKIE_LENGTH = 1024;
    private static final int MAX_COOKIE_HEADER_LENGTH = 2048;

    private MediaRequestHeaders() {}

    public static String safeUserAgent(String value) {
        String candidate = trim(value);
        if (candidate.isEmpty() || candidate.length() > MAX_USER_AGENT_LENGTH
                || hasControlCharacters(candidate)) return "";
        return candidate;
    }

    public static String safeReferer(String value) {
        return validatedReferer(value, false);
    }

    /** A pinned source's own page may use HTTP; this is only for source-side transport. */
    public static String safeSourceReferer(String value) {
        return validatedReferer(value, true);
    }

    private static String validatedReferer(String value, boolean allowHttp) {
        String candidate = trim(value);
        if (candidate.isEmpty() || candidate.length() > MAX_REFERER_LENGTH
                || hasControlCharacters(candidate)) return "";
        try {
            URI uri = new URI(candidate);
            boolean supported = "https".equalsIgnoreCase(uri.getScheme())
                    || allowHttp && "http".equalsIgnoreCase(uri.getScheme());
            if (!supported || uri.getHost() == null
                    || uri.getHost().isEmpty() || uri.getUserInfo() != null
                    || uri.getFragment() != null) return "";
            return candidate;
        } catch (URISyntaxException ignored) {
            return "";
        }
    }

    /**
     * Accept the site preference cookie a source declares for its player (for example
     * {@code quality=1080}). Only a single short name=value list is allowed so a source can never
     * inject extra request headers or a second cookie attribute through this channel.
     */
    public static String safeCookie(String value) {
        String candidate = trim(value);
        if (candidate.isEmpty() || candidate.length() > MAX_COOKIE_LENGTH
                || hasControlCharacters(candidate)) return "";
        if (candidate.indexOf(';') >= 0 || candidate.indexOf(',') >= 0) return "";
        int equals = candidate.indexOf('=');
        if (equals <= 0 || equals == candidate.length() - 1) return "";
        for (int i = 0; i < equals; i++) {
            char ch = candidate.charAt(i);
            if (!(ch == '-' || ch == '_' || (ch >= '0' && ch <= '9')
                    || (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z'))) return "";
        }
        return candidate;
    }

    /**
     * Accept a cookie header the source site itself handed to its own page (for example a session
     * or anti-hotlink token). Only a plain {@code name=value} list is allowed, so a captured value
     * can never smuggle a header break or a cookie attribute into the media request.
     */
    public static String safeCookieHeader(String value) {
        String candidate = trim(value);
        if (candidate.isEmpty() || candidate.length() > MAX_COOKIE_HEADER_LENGTH
                || hasControlCharacters(candidate)) return "";
        StringBuilder normalized = new StringBuilder();
        for (String part : candidate.split(";")) {
            String pair = part.trim();
            if (pair.isEmpty()) continue;
            int equals = pair.indexOf('=');
            if (equals <= 0) return "";
            String name = pair.substring(0, equals).trim();
            String itemValue = pair.substring(equals + 1).trim();
            if (itemValue.isEmpty()) continue;
            for (int i = 0; i < name.length(); i++) {
                char ch = name.charAt(i);
                if (!(ch == '-' || ch == '_' || ch == '.' || (ch >= '0' && ch <= '9')
                        || (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z'))) return "";
            }
            if (normalized.length() > 0) normalized.append("; ");
            normalized.append(name).append('=').append(itemValue);
        }
        return normalized.toString();
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static boolean hasControlCharacters(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x20 || ch == 0x7f) return true;
        }
        return false;
    }
}
