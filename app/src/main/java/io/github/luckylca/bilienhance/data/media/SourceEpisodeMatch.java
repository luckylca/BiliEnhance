package io.github.luckylca.bilienhance.data.media;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;

/** Maps the selected catalog episode within each previously matched source channel. */
final class SourceEpisodeMatch<T> {
    private final double sort;
    private final int localNumber;
    private final String title;
    private final int type;
    private final Map<String, Pick<T>> picks = new LinkedHashMap<>();
    private final Map<String, LinkedHashMap<String, T>> alternatives = new LinkedHashMap<>();
    private final LinkedHashMap<String, T> matchingResources = new LinkedHashMap<>();

    SourceEpisodeMatch(double sort, int localNumber, String title, int type) {
        this.sort = sort;
        this.localNumber = localNumber;
        this.title = AnimekoJsonApiAdapter.normalizeName(title);
        this.type = type;
    }

    boolean consider(String channel, String id, double number, String name, T value) {
        boolean sameTitle = !title.isEmpty()
                && title.equals(AnimekoJsonApiAdapter.normalizeName(name));
        boolean numberMatches = sort > 0 && sameNumber(sort, number)
                || localNumber > 0 && sameNumber(localNumber, number);
        boolean titleOnly = sort <= 0 && sameTitle || type != 0 && title.length() >= 4
                && me.him188.ani.app.domain.mediasource.MediaListFilters.INSTANCE.specialContains(name, title);
        if (!numberMatches && !titleOnly) return false;
        matchingResources.putIfAbsent(channel + "\u0000" + id, value);
        int confidence = sameTitle && numberMatches ? 3
                : numberMatches && hasDescriptorEvidence(title, name) ? 2 : 1;
        pick(channel, id, value, confidence);
        return true;
    }

    private void pick(String channel, String id, T value, int confidence) {
        Pick<T> previous = picks.get(channel);
        if (previous == null || previous.confidence < confidence) {
            picks.put(channel, new Pick<>(id, value, confidence));
            LinkedHashMap<String, T> rows = new LinkedHashMap<>();
            rows.put(id, value);
            alternatives.put(channel, rows);
        } else if (previous.confidence == confidence && !previous.id.equals(id)) {
            previous.ambiguous = true;
            alternatives.get(channel).putIfAbsent(id, value);
        }
    }

    /** Upstream preserves resources, even when their channel and parsed number are equal.
     * Keep every equally ranked resource instead of dropping the entire channel. Stronger
     * episode-label evidence still takes precedence over a bare duplicate local number. */
    LinkedHashMap<String, T> allBestCandidates() { return allCandidates(false); }
    /** Resource filtering retains every passing resource; channel is not a unique key. */
    LinkedHashMap<String, T> allMatchingResources() { return new LinkedHashMap<>(matchingResources); }
    LinkedHashMap<String, T> allNamedCandidates() { return allCandidates(true); }

    private LinkedHashMap<String, T> allCandidates(boolean namedOnly) {
        LinkedHashMap<String, T> result = new LinkedHashMap<>();
        for (Map.Entry<String, Pick<T>> entry : picks.entrySet()) {
            if (namedOnly && entry.getValue().confidence <= 1) continue;
            boolean first = true;
            for (Map.Entry<String, T> row : alternatives.get(entry.getKey()).entrySet()) {
                result.put(first ? entry.getKey() : entry.getKey() + "\u0000" + row.getKey(), row.getValue());
                first = false;
            }
        }
        return result;
    }

    boolean hasAmbiguity() {
        for (Pick<T> pick : picks.values()) if (pick.ambiguous) return true;
        return false;
    }

    LinkedHashMap<String, T> uniqueChannels() {
        LinkedHashMap<String, T> result = new LinkedHashMap<>();
        for (Map.Entry<String, Pick<T>> entry : picks.entrySet())
            if (!entry.getValue().ambiguous) result.put(entry.getKey(), entry.getValue().value);
        return result;
    }
    /** Compare meaningful episode text after removing its displayed number. A bare #1 is
     * not evidence for either "#1 prologue" or "#1 regular" on a mixed page. */
    private static boolean hasDescriptorEvidence(String catalogName, String sourceName) {
        String expected=descriptor(catalogName), actual=descriptor(sourceName);
        return Math.min(expected.codePointCount(0,expected.length()),actual.codePointCount(0,actual.length()))>=2
                && (expected.endsWith(actual)||actual.endsWith(expected));
    }
    private static String descriptor(String name) {
        String text=java.text.Normalizer.normalize(name==null?"":name,java.text.Normalizer.Form.NFKC)
                .replaceAll("第\\s*[0-9零〇一二三四五六七八九十百]+\\s*[集话話回]", "")
                .replaceAll("(?i)\\b(?:episode|ep)\\.?\\s*[0-9]+(?:\\.[0-9]+)?", "");
        return AnimekoJsonApiAdapter.normalizeName(text).replaceAll("^[0-9]+|[0-9]+$", "");
    }

    static <T> LinkedHashMap<String, T> combinedSeriesMatches(List<T> episodes,
            SourceEpisodeRequest request, Function<T, String> channel,
            Function<T, String> id, ToDoubleFunction<T> number) {
        int target = (int) request.episode.sort;
        int firstInPart = target - request.localNumber + 1;
        Map<String, Set<Integer>> numbers = new LinkedHashMap<>();
        for (T row : episodes) {
            double value = number.applyAsDouble(row);
            if (value >= 1 && value <= 9999 && value == Math.rint(value))
                numbers.computeIfAbsent(channel.apply(row), key -> new HashSet<>()).add((int) value);
        }
        SourceEpisodeMatch<T> matcher = new SourceEpisodeMatch<>(0, 0, "", 0);
        for (T row : episodes) {
            if (!sameNumber(target, number.applyAsDouble(row))) continue;
            String key = channel.apply(row);
            Set<Integer> listed = numbers.get(key);
            if (listed != null && listed.contains(1) && listed.contains(firstInPart - 1)
                    && listed.contains(firstInPart)) matcher.pick(key, id.apply(row), row, 1);
        }
        return matcher.allBestCandidates();
    }

    static <T> LinkedHashMap<String, T> splitSeasonMatches(List<T> episodes,
            SourceEpisodeRequest request, String pageName, Function<T, String> channel,
            Function<T, String> id, ToDoubleFunction<T> number) {
        Map<String, List<T>> channels = new LinkedHashMap<>();
        for (T episode : episodes)
            channels.computeIfAbsent(channel.apply(episode), key -> new ArrayList<>()).add(episode);
        SourceEpisodeMatch<T> matcher = new SourceEpisodeMatch<>(0, 0, "", 0);
        AnimekoSplitSeason.Page page = request.splitSeason.classify(pageName, request.aliases);
        for (Map.Entry<String, List<T>> entry : channels.entrySet()) {
            Set<Integer> numbers = new HashSet<>();
            int min = Integer.MAX_VALUE;
            for (T candidate : entry.getValue()) {
                double value = number.applyAsDouble(candidate);
                if (value < 0 || value > 9999 || value != Math.rint(value)) continue;
                int episodeNumber = (int) value;
                numbers.add(episodeNumber);
                min = Math.min(min, episodeNumber);
            }
            for (T candidate : entry.getValue()) {
                double value = number.applyAsDouble(candidate);
                if (value != Math.rint(value)) continue;
                int priority = request.splitSeason.priority(page, min, numbers.size(),
                        (int) request.episode.sort, request.localNumber, (int) value);
                if (priority > 0) matcher.pick(entry.getKey(), id.apply(candidate), candidate, priority);
            }
        }
        return matcher.allBestCandidates();
    }

    /** Decide numbering from each complete channel's extent, not from one matching number. */
    static <T> LinkedHashMap<String, T> numberedPartMatches(List<T> episodes,
            SourceEpisodeRequest request, Function<T, String> channel,
            Function<T, String> id, ToDoubleFunction<T> number, boolean continuousOnly) {
        Map<String, Set<Integer>> listed = new LinkedHashMap<>();
        for (T row : episodes) {
            double value = number.applyAsDouble(row);
            if (value >= 1 && value <= 9999 && value == Math.rint(value))
                listed.computeIfAbsent(channel.apply(row), ignored -> new HashSet<>()).add((int) value);
        }
        int localEnd = request.maximumLocalNumber();
        int first = (int) request.episode.sort - request.localNumber + 1;
        int seriesEnd = first + localEnd - 1;
        SourceEpisodeMatch<T> matcher = new SourceEpisodeMatch<>(0, 0, "", 0);
        for (T row : episodes) {
            Set<Integer> numbers = listed.get(channel.apply(row));
            if (numbers == null) continue;
            int maximum = java.util.Collections.max(numbers);
            int minimum = java.util.Collections.min(numbers);
            boolean continuous = numbers.contains(1) && maximum > localEnd && maximum >= seriesEnd
                    && numbers.contains(first - 1) && numbers.contains(first);
            boolean slicedContinuous = minimum == first && maximum == seriesEnd && numbers.size() >= 2;
            continuous |= slicedContinuous;
            boolean local = !continuousOnly && numbers.contains(1) && maximum <= localEnd;
            double target = continuous ? request.episode.sort : local ? request.localNumber : -1;
            if (sameNumber(target, number.applyAsDouble(row)))
                matcher.pick(channel.apply(row), id.apply(row), row, 1);
        }
        return matcher.allBestCandidates();
    }

    private static boolean sameNumber(double first, double second) {
        return Math.abs(first - second) < 0.0001;
    }

    private static final class Pick<T> {
        final String id;
        final T value;
        final int confidence;
        boolean ambiguous;

        Pick(String id, T value, int confidence) {
            this.id = id;
            this.value = value;
            this.confidence = confidence;
        }
    }
}
