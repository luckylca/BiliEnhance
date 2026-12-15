package io.github.luckylca.bilienhance.data.catalog;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;

/** Conservative, read-only identity matching; never manufactures provider IDs. */
final class CanonicalMatchPolicy {
    private CanonicalMatchPolicy() { }

    static CatalogModels.Subject uniqueSubject(CatalogModels.Subject source,
            List<CatalogModels.Subject> candidates, boolean complete) {
        if (!complete || source == null || !source.identity.provider.startsWith("animeko_src_"))
            return null;
        String year = year(source.airDate);
        if (year.isEmpty()) return null;
        CatalogModels.Subject match = null;
        for (CatalogModels.Subject candidate : candidates) {
            if (candidate == null || !"animeko".equals(candidate.identity.provider)
                    || candidate.type != source.type || !year.equals(year(candidate.airDate))
                    || !titlesMatch(source, candidate)) continue;
            if (match != null && !match.identity.equals(candidate.identity)) return null;
            match = candidate;
        }
        return match;
    }

    static CatalogModels.Episode uniqueEpisode(CatalogModels.Episode source,
            CatalogIdentity standardParent, List<CatalogModels.Episode> candidates,
            boolean complete) {
        if (!complete || source == null || standardParent == null
                || !source.identity.provider.startsWith("animeko_src_")
                || !"animeko".equals(standardParent.provider)
                || !"subject".equals(standardParent.kind)
                || source.sort <= 0 || !Double.isFinite(source.sort)) return null;
        CatalogModels.Episode match = null;
        for (CatalogModels.Episode candidate : candidates) {
            if (candidate == null || !standardParent.equals(candidate.subjectIdentity)
                    || !"animeko".equals(candidate.identity.provider)
                    || candidate.type != source.type
                    || Math.abs(candidate.sort - source.sort) > 0.0001) continue;
            if (match != null && !match.identity.equals(candidate.identity)) return null;
            match = candidate;
        }
        return match;
    }

    /** Cross-source fallback is safe only after both records independently map to the same IDs. */
    static boolean sameStandardEpisode(String expectedStatus, String expectedSubject,
            String expectedEpisode, String actualStatus, String actualSubject, String actualEpisode) {
        return "matched".equals(expectedStatus) && "matched".equals(actualStatus)
                && positiveNumericId(expectedSubject) && positiveNumericId(expectedEpisode)
                && expectedSubject.equals(actualSubject) && expectedEpisode.equals(actualEpisode);
    }

    private static boolean positiveNumericId(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) return false;
        try { return Long.parseLong(value) > 0; }
        catch (NumberFormatException invalid) { return false; }
    }

    static boolean matchesExpectedEpisode(String expected, String actual) {
        return expected != null && (expected.isEmpty()
                || positiveNumericId(expected) && expected.equals(actual));
    }

    static String year(String value) {
        if (value == null || !value.matches("(?:19|20|21)[0-9]{2}(?:[-/].*)?")) return "";
        return value.substring(0, 4);
    }

    /**
     * Match when the site publishes no air date.
     *
     * <p>Many sites simply do not carry a year, and requiring one made every such entry permanently unmatchable -
     * which is what the device showed: {@code yearPresent=false}, and 88 year-less twins rejected before their
     * titles were ever compared. Without a year the title has to carry the whole decision, so the match must be
     * unique: two candidates whose titles agree with the site's is an ambiguity, not a match.
     */
    static CatalogModels.Subject uniqueSubjectWithoutYear(CatalogModels.Subject source,
            List<CatalogModels.Subject> candidates, boolean complete) {
        if (!complete || source == null || !source.identity.provider.startsWith("animeko_src_"))
            return null;
        CatalogModels.Subject match = null;
        for (CatalogModels.Subject candidate : candidates) {
            if (candidate == null || !"animeko".equals(candidate.identity.provider)
                    || candidate.type != source.type || !titlesMatch(source, candidate)) continue;
            if (match != null && !match.identity.equals(candidate.identity)) return null;
            match = candidate;
        }
        return match;
    }

    /** Exposed for diagnostics that must not log third-party titles. */
    static boolean titleAgrees(CatalogModels.Subject source, CatalogModels.Subject candidate) {
        return titlesMatch(source, candidate);
    }

    /** Short, content-free form of a title, for counting how close candidates come. */
    static String diagnosticKey(String title) { return normalize(title); }

    private static boolean titlesMatch(CatalogModels.Subject source, CatalogModels.Subject candidate) {
        String a = normalize(source.title), b = normalize(source.originalTitle);
        String c = normalize(candidate.title), d = normalize(candidate.originalTitle);
        return !a.isEmpty() && (a.equals(c) || a.equals(d))
                || !b.isEmpty() && (b.equals(c) || b.equals(d));
    }

    private static String normalize(String value) {
        // Sites decorate titles with counts and quality tags; the standard catalog does not. Strip that before
        // comparing, or an entry with the right work in it can never match exactly.
        String text = Normalizer.normalize(SiteTitlePolicy.strip(value),
                Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        StringBuilder result = new StringBuilder();
        text.codePoints().filter(Character::isLetterOrDigit).forEach(result::appendCodePoint);
        return result.toString();
    }
}
