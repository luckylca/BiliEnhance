package io.github.luckylca.bilienhance.data.media;

import io.github.luckylca.bilienhance.data.catalog.CatalogModels;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Catalog identity and numbering supplied to source adapters inside :catalog. */
public final class SourceEpisodeRequest {
    private static final java.util.regex.Pattern SEASON_SUFFIX =
            java.util.regex.Pattern.compile("第([一二三四五六七八九十]|[0-9]+)[季期]$");
    private static final java.util.regex.Pattern CONTINUING_PART_SUFFIX =
            java.util.regex.Pattern.compile("^(.+?)(?:\\s*第\\s*[一二三四五六七八九十0-9]+\\s*[季期部](?:年番)?|\\s+(?:新)?年番(?:\\s*[0-9]+)?)$");
    private static final java.util.regex.Pattern NAMED_CONTINUING_PART =
            java.util.regex.Pattern.compile("^(.+?)\\s+\\S+(?:篇|章)(?:\\s+(?:序章|前篇|后篇|後篇|前半|后半|後半))?$");
    public final CatalogModels.Subject subject;
    public final CatalogModels.Episode episode;
    public final int localNumber;
    public final List<CatalogModels.Episode> episodes;
    public final List<String> aliases;
    final List<String> seriesBases;
    final AnimekoSplitSeason splitSeason;
    final List<String> primaryNames;
    private final Set<String> otherSeriesTitles;
    private final Set<String> otherSeriesNames;
    private final Set<String> combinedPageTitles = new LinkedHashSet<>();
    private final Set<String> otherTorrentTitles = new LinkedHashSet<>();
    private final Set<Integer> torrentSeasonNumbers = new LinkedHashSet<>();
    private final java.util.Map<String, Integer> localNumbers;

    public SourceEpisodeRequest(CatalogModels.Subject subject, CatalogModels.Episode episode,
            int localNumber, List<CatalogModels.Episode> episodes,
            java.util.Map<String, Integer> localNumbers, Set<String> aliases,
            boolean firstSeason) {
        this(subject, episode, localNumber, episodes, localNumbers, aliases, firstSeason,
                java.util.Collections.emptySet(), null);
    }

    public SourceEpisodeRequest(CatalogModels.Subject subject, CatalogModels.Episode episode,
            int localNumber, List<CatalogModels.Episode> episodes,
            java.util.Map<String, Integer> localNumbers, Set<String> aliases,
            boolean firstSeason, Set<String> seriesNames, AnimekoSplitSeason splitSeason) {
        this(subject, episode, localNumber, episodes, localNumbers, aliases, firstSeason,
                seriesNames, splitSeason, seriesNames);
    }

    public SourceEpisodeRequest(CatalogModels.Subject subject, CatalogModels.Episode episode,
            int localNumber, List<CatalogModels.Episode> episodes,
            java.util.Map<String, Integer> localNumbers, Set<String> aliases,
            boolean firstSeason, Set<String> seriesNames, AnimekoSplitSeason splitSeason,
            Set<String> combinedPageNames) {
        this.subject = subject;
        this.episode = episode;
        this.localNumber = localNumber;
        this.splitSeason = episode.type == 0 && localNumber > 0
                && episode.sort > 0 && episode.sort == Math.rint(episode.sort) ? splitSeason : null;
        this.episodes = java.util.Collections.unmodifiableList(new ArrayList<>(episodes));
        this.localNumbers = new java.util.HashMap<>(localNumbers);
        LinkedHashSet<String> titles = new LinkedHashSet<>();
        LinkedHashSet<String> primary = new LinkedHashSet<>();
        for (String title : new String[]{subject.title, subject.originalTitle}) {
            if (!title.isEmpty()) {
                titles.add(title);
                primary.add(title);
                if (firstSeason) {
                    titles.add(title + " 第一季");
                    titles.add(title + " 第1期");
                    titles.add(title + " Season 1");
                }
            }
        }
        titles.addAll(aliases);
        this.aliases = java.util.Collections.unmodifiableList(new ArrayList<>(titles));
        for (String name : combinedPageNames) {
            String key = comparableTitle(name);
            if (!key.isEmpty()) combinedPageTitles.add(key);
        }
        otherSeriesTitles = new LinkedHashSet<>();
        otherSeriesNames = new LinkedHashSet<>();
        for (String name : seriesNames) {
            if (!matchesTitle(this.aliases, name)) {
                otherSeriesTitles.add(comparableTitle(name));
                otherSeriesNames.add(name);
            }
            otherTorrentTitles.add(AnimekoBtSource.distinctTitleKey(name));
        }
        for (String title : titles) {
            otherTorrentTitles.remove(AnimekoBtSource.distinctTitleKey(title));
            torrentSeasonNumbers.addAll(AnimekoBtSource.explicitSeasons(title));
        }
        if (firstSeason && torrentSeasonNumbers.isEmpty()) torrentSeasonNumbers.add(1);
        primary.addAll(aliases);
        this.primaryNames = java.util.Collections.unmodifiableList(new ArrayList<>(primary));
        LinkedHashSet<String> fallback = new LinkedHashSet<>(
                me.him188.ani.app.domain.media.fetch.FallbackSearchKeywordsKt.computeFallbackSearchKeywords(
                        new ArrayList<>(titles), otherSeriesNames));
        // Some catalog relation graphs omit the current part entirely. Derive a search-only
        // series base from the part's own official season/yearly names, never from a fuzzy
        // title prefix. It can authorize only a combined page with proven series numbering.
        if (hasContinuousCatalogNumbering()) for (String name : titles) {
            java.util.regex.Matcher part = CONTINUING_PART_SUFFIX.matcher(name.trim());
            if (!part.matches()) {
                part=NAMED_CONTINUING_PART.matcher(name.trim());
                if(!part.matches())continue;
            }
            String base = part.group(1).trim();
            String key = comparableTitle(base);
            if (key.codePointCount(0, key.length()) < 2 || matchesTitle(this.aliases, base)) continue;
            fallback.add(base);
            combinedPageTitles.add(key);
        }
        seriesBases = java.util.Collections.unmodifiableList(new ArrayList<>(fallback));
    }

    boolean hasContinuousCatalogNumbering() {
        if (episode.type != 0 || localNumber < 1 || episode.sort <= localNumber
                || episode.sort != Math.rint(episode.sort)) return false;
        double offset = episode.sort - localNumber;
        Set<Integer> seenLocal = new LinkedHashSet<>();
        Set<Double> seenSort = new LinkedHashSet<>();
        for (CatalogModels.Episode item : episodes) {
            if (item.type != 0) continue;
            int local = localNumbers.getOrDefault(item.identity.remoteKey, 0);
            if (!subject.identity.equals(item.subjectIdentity) || local < 1
                    || item.sort - local != offset || !seenLocal.add(local)
                    || !seenSort.add(item.sort)) return false;
        }
        return seenLocal.size() >= 2 && seenLocal.contains(1) && seenLocal.contains(localNumber);
    }

    int maximumLocalNumber() {
        int maximum = 0;
        for (CatalogModels.Episode item : episodes) if (item.type == 0)
            maximum = Math.max(maximum, localNumbers.getOrDefault(item.identity.remoteKey, 0));
        return maximum;
    }
    int localNumberOf(CatalogModels.Episode episode) {
        return localNumbers.getOrDefault(episode.identity.remoteKey,0);
    }

    private SourceEpisodeRequest(SourceEpisodeRequest original, CatalogModels.Episode selected) {
        subject = original.subject;
        episode = selected;
        localNumbers = original.localNumbers;
        localNumber = localNumbers.getOrDefault(selected.identity.remoteKey, 0);
        episodes = original.episodes;
        aliases = original.aliases;
        seriesBases = original.seriesBases;
        primaryNames = original.primaryNames;
        splitSeason = selected.type == 0 ? original.splitSeason : null;
        otherSeriesTitles = original.otherSeriesTitles;
        otherSeriesNames = original.otherSeriesNames;
        combinedPageTitles.addAll(original.combinedPageTitles);
        otherTorrentTitles.addAll(original.otherTorrentTitles);
        torrentSeasonNumbers.addAll(original.torrentSeasonNumbers);
    }

    /** Newest known aired regular episode, using the same numbering and season context. */
    SourceEpisodeRequest freshnessRequest(java.time.LocalDate today) {
        CatalogModels.Episode newest = null;
        for (CatalogModels.Episode item : episodes) {
            if (item.type != 0 || item.airDate.isEmpty()) continue;
            try {
                if (java.time.LocalDate.parse(item.airDate).isAfter(today)) continue;
            } catch (java.time.format.DateTimeParseException unknownDate) { continue; }
            if (newest == null || item.sort > newest.sort) newest = item;
        }
        return newest == null ? this : new SourceEpisodeRequest(this, newest);
    }

    boolean acceptsPage(String name) {
        if (splitSeason == null) return matchesTitle(aliases, name);
        return splitSeason.acceptsPage(name, aliases);
    }

    /** Discovery is broader than exact aliases; known different works/parts still fail closed. */
    boolean acceptsCandidatePage(String name) {
        if (splitSeason != null) return splitSeason.acceptsCandidatePage(name, aliases);
        // Upstream excludes a different series entry by an exact normalized name, after
        // allowing an exact own alias. It does not infer other seasons from fuzzy affinity,
        // a format word, or an unverified numeric suffix.
        me.him188.ani.app.domain.mediasource.MediaListFilters filters =
                me.him188.ani.app.domain.mediasource.MediaListFilters.INSTANCE;
        for (String own : aliases) if (filters.specialEquals(own, name)) return true;
        String simplified = name.replaceAll("第\\s*(.+)\\s*[部季]", "$1");
        for (String other : otherSeriesNames)
            if (filters.specialEquals(other, name) || filters.specialEquals(other, simplified)) return false;
        return SourceTitleMatch.strength(aliases, name) != SourceTitleMatch.NONE;
    }

    boolean canMatchCombinedPage(String name) {
        return splitSeason == null && episode.type == 0 && localNumber > 0
                && episode.sort == Math.rint(episode.sort) && episode.sort > localNumber
                && combinedPageTitles.contains(comparableTitle(name));
    }

    boolean isOtherSeriesPart(String name) {
        if (acceptsPage(name)) return false;
        if (splitSeason != null
                && splitSeason.classify(name, aliases) == AnimekoSplitSeason.Page.OTHER_SEASON)
            return true;
        String key = comparableTitle(name);
        if (otherSeriesTitles.contains(key)) return true;
        java.util.regex.Matcher season = SEASON_SUFFIX.matcher(key);
        return season.find() && otherSeriesTitles.contains(season.replaceFirst("$1"));
    }

    boolean conflictsWithTorrentTitle(String title) {
        if (otherTorrentTitles.contains(AnimekoBtSource.distinctTitleKey(title))) return true;
        if (torrentSeasonNumbers.size() != 1) return false;
        return !torrentSeasonNumbers.containsAll(AnimekoBtSource.explicitSeasons(title));
    }

    List<String> onlineQueries(int count, boolean fallback,
            java.util.function.Function<String, String> normalize) {
        LinkedHashSet<String> primary = new LinkedHashSet<>();
        for (String name : primaryNames.subList(0, Math.min(primaryNames.size(), Math.max(1, count)))) {
            String keyword = normalize.apply(name);
            if (!keyword.isEmpty()) primary.add(keyword);
        }
        if (!fallback) return new ArrayList<>(primary);
        LinkedHashSet<String> extra = new LinkedHashSet<>();
        for (String name : seriesBases) {
            String keyword = normalize.apply(name);
            if (!keyword.isEmpty() && !primary.contains(keyword)) extra.add(keyword);
        }
        return new ArrayList<>(extra);
    }

    static String onlineKeyword(String name, org.json.JSONObject config) {
        return me.him188.ani.app.domain.mediasource.MediaSourceEngineHelpers.INSTANCE.getSearchKeyword(
                name, config.optBoolean("searchRemoveSpecial", true),
                config.optBoolean("searchUseOnlyFirstWord", true));
    }

    static String plainTitle(String title) {
        String normalized = Normalizer.normalize(title, Normalizer.Form.NFKC);
        StringBuilder result = new StringBuilder(normalized.length());
        boolean separated = false;
        for (int index = 0; index < normalized.length();) {
            int character = normalized.codePointAt(index);
            index += Character.charCount(character);
            if (isDecoration(character) || Character.isWhitespace(character)
                    || Character.isSpaceChar(character)) {
                separated = true;
                continue;
            }
            if (separated && result.length() > 0) result.append(' ');
            result.appendCodePoint(character);
            separated = false;
        }
        return result.toString();
    }

    private static boolean isDecoration(int character) {
        switch (Character.getType(character)) {
            case Character.CONNECTOR_PUNCTUATION:
            case Character.DASH_PUNCTUATION:
            case Character.START_PUNCTUATION:
            case Character.END_PUNCTUATION:
            case Character.INITIAL_QUOTE_PUNCTUATION:
            case Character.FINAL_QUOTE_PUNCTUATION:
            case Character.OTHER_PUNCTUATION:
            case Character.OTHER_SYMBOL:
            case Character.FORMAT:
                return true;
            default:
                return character == 0xFE0E || character == 0xFE0F;
        }
    }

    /** For numbered packs, require the selected number and another main episode in the range. */
    boolean includesBatch(int low, int high, int selected) {
        if (selected < low || selected > high) return false;
        boolean local = selected == localNumber && selected != episode.sort;
        for (CatalogModels.Episode item : episodes) {
            if (item.type != 0 || item.identity.equals(episode.identity)) continue;
            double number = local ? localNumbers.getOrDefault(item.identity.remoteKey, 0) : item.sort;
            if (number >= low && number <= high) return true;
        }
        return false;
    }

    static boolean matchesTitle(List<String> aliases, String candidate) {
        String key = comparableTitle(candidate);
        if (key.isEmpty()) return false;
        for (String alias : aliases)
            if (key.equals(comparableTitle(alias))) return true;
        return false;
    }

    public boolean matchesSubjectExactly(String title) {
        String key = me.him188.ani.app.domain.mediasource.MediaListFilters.INSTANCE
                .removeSpecials(title == null ? "" : title, true, true, false).toLowerCase(java.util.Locale.ROOT);
        for (String alias : aliases)
            if (key.equals(me.him188.ani.app.domain.mediasource.MediaListFilters.INSTANCE
                    .removeSpecials(alias, true, true, false).toLowerCase(java.util.Locale.ROOT))) return true;
        if (splitSeason == null) return false;
        AnimekoSplitSeason.Page page = splitSeason.classify(title, aliases);
        return page == AnimekoSplitSeason.Page.OWN || page == AnimekoSplitSeason.Page.SEASON;
    }

    static String comparableTitle(String title) {
        String key = AnimekoJsonApiAdapter.normalizeName(title);
        java.util.regex.Matcher season = SEASON_SUFFIX.matcher(key);
        if (!season.find()) return key;
        String number = season.group(1);
        int chinese = "一二三四五六七八九十".indexOf(number);
        if (chinese >= 0) number = Integer.toString(chinese + 1);
        return key.substring(0, season.start()) + "第" + number + "季";
    }

    static boolean retryWithAlias(java.io.IOException error) {
        int status = error instanceof AnimekoWebSelectorAdapter.SourceHttpException
                ? ((AnimekoWebSelectorAdapter.SourceHttpException) error).statusCode
                : error instanceof AnimekoJsonApiAdapter.SourceHttpException
                        ? ((AnimekoJsonApiAdapter.SourceHttpException) error).statusCode : 0;
        return status == 400 || status == 404 || status == 422;
    }
}
