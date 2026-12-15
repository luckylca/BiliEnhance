package io.github.luckylca.bilienhance.data.catalog;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Trims a provider's recommendation list into the chips a detail header can actually show.
 *
 * <p>Duplicates are real: AniList happily recommends the same entry twice, and a row that shows the same title twice
 * looks like a bug to the reader. The cap keeps the injected header to one line so it cannot push the native
 * sections down.
 */
public final class RecommendationListPolicy {
    public static final int MAX_ITEMS = 6;
    private static final int MAX_TITLE_CHARS = 18;

    private RecommendationListPolicy() {}

    public static List<String> labels(List<String> titles, int maxItems) {
        ArrayList<String> labels = new ArrayList<>();
        if (titles == null) return labels;
        int limit = maxItems <= 0 ? MAX_ITEMS : Math.min(maxItems, MAX_ITEMS);
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String title : titles) {
            String cleaned = clean(title);
            if (cleaned.isEmpty()) continue;
            if (!seen.add(cleaned.toLowerCase(java.util.Locale.US))) continue;
            labels.add(cleaned);
            if (labels.size() >= limit) break;
        }
        return labels;
    }

    static String clean(String title) {
        if (title == null) return "";
        String value = title.replace('\n', ' ').replace('\r', ' ').trim();
        value = value.replaceAll("\\s{2,}", " ");
        if (value.length() > MAX_TITLE_CHARS)
            value = value.substring(0, MAX_TITLE_CHARS - 1) + "…";
        return value;
    }
}
