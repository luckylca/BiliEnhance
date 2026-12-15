package io.github.luckylca.bilienhance.data.catalog;

/**
 * Shapes a provider review into the text a native comment row should carry.
 *
 * <p>AniList and Kitsu reviews are long-form articles - the sample that exposed this was 3117
 * characters over seven paragraphs. A native Bilibili comment row shows a short body and folds the
 * rest behind an expand affordance. Handing the full article to a row that has no fold produces the
 * state that was measured on device: one item 1745px tall filling a 1758px list, so nothing else is
 * reachable.
 *
 * <p>The policy keeps the opening of the review, cuts on a word boundary, and marks the cut. It
 * never invents a continuation and never drops the author's opening, which is the part a reader
 * needs to decide whether to expand.
 */
public final class ReviewBodyPolicy {

    /**
     * Characters kept before folding. A native comment row shows roughly six lines at this width;
     * 240 characters covers that without leaving a one-line row for a short review.
     */
    public static final int PREVIEW_CHARS = 240;

    /** Appended when the body was cut, so a truncated row never reads as a complete one. */
    public static final String ELLIPSIS = "…";

    private ReviewBodyPolicy() {
    }

    /**
     * The body text for a comment row.
     *
     * <p>Whitespace is normalised first: provider bodies arrive with hard-wrapped lines and runs of
     * blank lines, which render as uneven gaps inside a single TextView. Newlines collapse to a
     * space, runs of spaces collapse to one, and the result is trimmed.
     */
    public static String preview(String body) {
        String normalised = normalise(body);
        if (normalised.isEmpty()) return "";
        if (normalised.length() <= PREVIEW_CHARS) return normalised;
        return cut(normalised, PREVIEW_CHARS);
    }

    /** Whether {@link #preview} would shorten this body, i.e. whether the row should offer a fold. */
    public static boolean isTruncated(String body) {
        return normalise(body).length() > PREVIEW_CHARS;
    }

    /** Collapses newlines and repeated spaces to single spaces, then trims. */
    public static String normalise(String body) {
        if (body == null) return "";
        String flattened = body.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
        StringBuilder out = new StringBuilder(flattened.length());
        boolean lastWasSpace = false;
        for (int index = 0; index < flattened.length(); index++) {
            char ch = flattened.charAt(index);
            if (ch == ' ') {
                if (!lastWasSpace) out.append(ch);
                lastWasSpace = true;
            } else {
                out.append(ch);
                lastWasSpace = false;
            }
        }
        return out.toString().trim();
    }

    /**
     * Cuts at {@code limit} on a word boundary where one is close enough, so a row never ends
     * mid-word, and appends the ellipsis.
     */
    private static String cut(String text, int limit) {
        int end = limit;
        int lastSpace = text.lastIndexOf(' ', limit);
        // Only honour a word boundary if it does not cut the preview drastically short.
        if (lastSpace >= limit - 40 && lastSpace > 0) end = lastSpace;
        return text.substring(0, end).trim() + ELLIPSIS;
    }
}
