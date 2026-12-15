package io.github.luckylca.bilienhance.data.media;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The loopback artwork request path shape: {@code /<32 hex token>/<kind>}.
 *
 * <p>The path may carry a trailing suffix. Bilibili's native search card hands an artwork URL to
 * {@code ThumbUrlTransformStrategyUtils.stylingStrategy} before the image library sees it, and a
 * CDN thumbnail transform is expressed as a suffix on the path ({@code @172w_97h_1c.webp}). The
 * route is identified by the token and the kind alone, so a suffix is tolerated rather than
 * answered with a 404 for a URL this module handed out itself.
 */
public final class ArtworkPathPolicy {

    /** Kinds this module serves over the loopback artwork server. */
    public static final String KIND_COVER = "cover";
    public static final String KIND_AVATAR = "avatar";

    private static final Pattern SHAPE =
            Pattern.compile("^/([0-9a-f]{32})/(avatar|cover)(.*)$");

    private ArtworkPathPolicy() {}

    /** The 32 hex route token, or null when the path is not an artwork path. */
    public static String token(String path) {
        Matcher shape = shape(path);
        return shape == null ? null : shape.group(1);
    }

    /** The requested kind, or null when the path is not an artwork path. */
    public static String kind(String path) {
        Matcher shape = shape(path);
        return shape == null ? null : shape.group(2);
    }

    /** Length of the trailing transform suffix; 0 when absent and -1 for a malformed path. */
    public static int suffixLength(String path) {
        Matcher shape = shape(path);
        return shape == null ? -1 : shape.group(3).length();
    }

    private static Matcher shape(String path) {
        if (path == null) return null;
        Matcher shape = SHAPE.matcher(path);
        return shape.matches() ? shape : null;
    }
}
