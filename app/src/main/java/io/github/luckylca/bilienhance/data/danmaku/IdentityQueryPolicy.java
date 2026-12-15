package io.github.luckylca.bilienhance.data.danmaku;

/**
 * Which text to search with when a site episode needs its standard identity matched.
 *
 * <p>The recorded keyword - what the user actually typed in the catalog search - is the primary choice, because
 * it is the query whose results they saw. It is not always there: a route opened straight from Bilibili's own
 * third-party list never went through that search, and the registry then has nothing for the subject. Refusing
 * to match in that case is what kept a second source from ever reaching the danmaku layer, so the selection's
 * own title becomes the fallback - it names the work, which is exactly what the match needs - and the source of
 * the text is reported so the log says which one was used.
 */
public final class IdentityQueryPolicy {
    private IdentityQueryPolicy() {}

    /** Resolved query plus where it came from. */
    public static final class Query {
        public final String text;
        public final String source;

        Query(String text, String source) {
            this.text = text;
            this.source = source;
        }
    }

    public static Query resolve(String recordedKeyword, String selectionTitle) {
        String recorded = recordedKeyword == null ? "" : recordedKeyword.trim();
        if (!recorded.isEmpty()) return new Query(recorded, "recorded");
        String title = selectionTitle == null ? "" : selectionTitle.trim();
        if (!title.isEmpty()) return new Query(title, "title");
        return new Query("", "none");
    }
}
