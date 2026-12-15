package io.github.luckylca.bilienhance.data.media;

import java.util.List;

/** Bridge to the vendored Animeko title kernel; identity checks stay with the request. */
final class SourceTitleMatch {
    static final int NONE = 0, SIMILAR = 1, CONTAINS = 2, EXACT = 3;
    private static final java.util.regex.Pattern FORMAT = java.util.regex.Pattern.compile(
            "剧场版|劇場版|电影|電影|总集篇|總集篇|特别篇|特別篇|(?<![a-z0-9])(?:movie|film|ova|oad)(?![a-z0-9])",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    static java.util.Set<String> formats(String title) {
        java.util.Set<String> result = new java.util.HashSet<>();
        java.util.regex.Matcher matcher = FORMAT.matcher(title);
        while (matcher.find()) {
            String marker = matcher.group().toLowerCase(java.util.Locale.ROOT);
            result.add(marker.equals("ova") || marker.equals("oad") ? marker
                    : marker.contains("集篇") ? "recap" : marker.contains("别篇") || marker.contains("別篇") ? "special" : "movie");
        }
        return result;
    }

    static int strength(List<String> aliases, String candidate) {
        String actual = key(candidate);
        if (actual.isEmpty() || actual.length() > 256) return NONE;
        int result = NONE;
        for (String alias : aliases) {
            String expected = key(alias);
            if (expected.isEmpty() || expected.length() > 256) continue;
            if (actual.equals(expected)) return EXACT;
            if (actual.contains(expected)) result = Math.max(result, CONTAINS);
            else if (similarity(actual, expected) >= 80) result = Math.max(result, SIMILAR);
        }
        return result;
    }

    private static String key(String title) {
        return me.him188.ani.app.domain.mediasource.MediaListFilters.INSTANCE
                .normalizeForCompare(title).toLowerCase(java.util.Locale.ROOT);
    }

    static int similarity(String actual, String expected) {
        return me.him188.ani.app.domain.mediasource.StringMatcher.INSTANCE
                .calculateMatchRate(actual, expected);
    }
}
