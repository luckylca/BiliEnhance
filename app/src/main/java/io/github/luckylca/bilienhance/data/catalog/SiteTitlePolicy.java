package io.github.luckylca.bilienhance.data.catalog;

/**
 * Strips the decoration a third-party site hangs on a work's name.
 *
 * <p>Sites label rows like {@code 葬送的芙莉莲【全28集】} or {@code 铃芽之旅 [BD1080P] 中字}, while the standard
 * catalog holds {@code 葬送的芙莉莲}. Comparing those after stripping punctuation leaves the bracket contents
 * behind, so the exact match fails and the entry looks unmatchable even though the work is right there. Only
 * bracketed decoration is removed: season markers written outside brackets ({@code 第2季}) are NOT touched,
 * because they distinguish different works.
 */
public final class SiteTitlePolicy {
    private SiteTitlePolicy() {}

    private static final char[][] BRACKETS = {
            {'【', '】'}, {'[', ']'}, {'〔', '〕'}, {'〖', '〗'}, {'《', '》'},
    };

    /** The bare title with bracketed decoration removed and spacing collapsed. */
    public static String strip(String raw) {
        if (raw == null) return "";
        String text = raw;
        for (char[] pair : BRACKETS) {
            StringBuilder builder = new StringBuilder(text.length());
            int index = 0;
            while (index < text.length()) {
                char c = text.charAt(index);
                if (c == pair[0]) {
                    int close = text.indexOf(pair[1], index + 1);
                    if (close < 0) break;             // unbalanced: drop the tail, it was decoration
                    index = close + 1;
                    continue;
                }
                builder.append(c);
                index++;
            }
            text = builder.toString();
        }
        // A trailing parenthetical that is only a count or a quality tag is decoration as well.
        text = text.replaceAll("\\s*[(（]\\s*(全\\s*\\d+\\s*[集话話]|更新至\\s*\\d+\\s*[集话話]|"
                + "\\d+\\s*[集话話]全|HDTV?|BD|\\d{3,4}[pP]|中字|国语|日語|日语)\\s*[)）]\\s*$", "");
        // A bare subtitle/quality word at the very end is decoration too ("... 中字", "... 国语完結").
        text = text.replaceAll("\\s*(中字|简中|繁中|国语|粤语|日語|日语|高清|超清|蓝光|完结|完結|"
                + "HDTV?|BD|\\d{3,4}[pP])+\\s*$", "");
        text = text.replaceAll("\\s+", " ").trim();
        while (!text.isEmpty() && "·・—-|/".indexOf(text.charAt(text.length() - 1)) >= 0)
            text = text.substring(0, text.length() - 1).trim();
        return text;
    }
}
