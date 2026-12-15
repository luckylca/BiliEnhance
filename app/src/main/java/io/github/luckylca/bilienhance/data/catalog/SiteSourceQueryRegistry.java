package io.github.luckylca.bilienhance.data.catalog;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Remembers the keyword that produced a site-source search row.
 *
 * <p>A CSS1 site identity ({@code animeko_src_<slug>}) is only resolvable through that site's own
 * search: {@code AnimekoMediaSourceCatalog.detail()} refuses an empty query outright
 * ({@code "source detail search query missing"}), because it re-finds the row by searching the
 * keywords that produced it. The host keeps the identity of the row the user tapped but never the
 * keyword, so the keyword is recorded here while the page is built and read back when that row's
 * episode needs its standard-episode match for danmaku.
 *
 * <p>Read-only and module-process only: the entry is the keyword the user typed plus the
 * provider-scoped subject key. No Bilibili identity, cookie, header, or account state is stored.
 */
public final class SiteSourceQueryRegistry {
    /** Enough for several search pages across sources without unbounded growth. */
    static final int CAPACITY = 64;

    private static final Map<String, String> QUERIES = Collections.synchronizedMap(
            new LinkedHashMap<String, String>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > CAPACITY;
                }
            });

    private SiteSourceQueryRegistry() { }

    /** Records the keyword behind one site-source subject; native providers are never recorded. */
    public static void remember(CatalogIdentity subject, String keyword) {
        if (subject == null || !"subject".equals(subject.kind)) return;
        if (!isSiteProvider(subject.provider)) return;
        String cleaned = clean(keyword);
        if (cleaned.isEmpty()) return;
        QUERIES.put(key(subject), cleaned);
    }

    /** The keyword recorded for this site-source subject, or an empty string when none is known. */
    public static String queryFor(CatalogIdentity subject) {
        if (subject == null || !isSiteProvider(subject.provider)) return "";
        String found = QUERIES.get(key(subject));
        return found == null ? "" : found;
    }

    /** Site sources are the pinned CSS1 hosts; a native provider has no keyword of its own. */
    public static boolean isSiteProvider(String provider) {
        return provider != null && provider.startsWith("animeko_src_");
    }

    /** Drops every recorded keyword; used by tests and by an explicit session teardown. */
    public static void clear() {
        QUERIES.clear();
    }

    private static String clean(String keyword) {
        if (keyword == null) return "";
        String trimmed = keyword.trim();
        return trimmed.length() > 100 ? "" : trimmed;
    }

    private static String key(CatalogIdentity subject) {
        return subject.provider + "|" + subject.remoteKey;
    }
}
