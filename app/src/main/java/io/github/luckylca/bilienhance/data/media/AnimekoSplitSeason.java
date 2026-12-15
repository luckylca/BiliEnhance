package io.github.luckylca.bilienhance.data.media;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Numbering of a split season declared by the Animeko catalog. */
public final class AnimekoSplitSeason {
    enum Page { OWN, SEASON, OTHER, OTHER_SEASON }

    private static final Pattern SEASON_NUMBER = Pattern.compile(
            "第\\s*([0-9０-９一二三四五六七八九十]+)\\s*[季期]|"
            + "(?:season|シーズン)\\s*(\\d+)|(\\d+)(?:st|nd|rd|th)\\s*season|"
            + "(?<![a-z0-9])s(\\d+)(?![a-z0-9])|([ⅡⅢⅣⅤⅥⅦⅧⅨⅩ])|"
            + "(?<![a-z])(III|VIII|VII|VI|IV|II|IX|V|X)(?![a-z])",
            Pattern.CASE_INSENSITIVE);
    private static final List<String> ROMAN = java.util.Arrays.asList(
            "", "", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X");

    private final List<String> names;
    private final List<String> ownMarkers;
    private final List<String> siblingMarkers;
    private final List<String> specificMarkers;
    private final Set<Integer> ownSeasonNumbers;
    private final Set<Integer> siblingSeasonNumbers;
    private final Set<Integer> seasonNumbers;
    private final Set<Integer> otherSeasons;
    private final int seasonStart;
    private final int ownCount;
    private final int previousCountWithExtras;

    private AnimekoSplitSeason(List<String> names, List<String> ownMarkers,
            List<String> siblingMarkers, List<String> specificMarkers, Set<Integer> ownSeasonNumbers,
            Set<Integer> siblingSeasonNumbers, Set<Integer> seasonNumbers, Set<Integer> otherSeasons,
            int seasonStart, int ownCount, int previousCountWithExtras) {
        this.names = names;
        this.ownMarkers = ownMarkers;
        this.siblingMarkers = siblingMarkers;
        this.specificMarkers = specificMarkers;
        this.ownSeasonNumbers = ownSeasonNumbers;
        this.siblingSeasonNumbers = siblingSeasonNumbers;
        this.seasonNumbers = seasonNumbers;
        this.otherSeasons = otherSeasons;
        this.seasonStart = seasonStart;
        this.ownCount = ownCount;
        this.previousCountWithExtras = previousCountWithExtras;
    }

    public static AnimekoSplitSeason fromCatalog(JSONObject value, long subjectId) {
        if (value == null) return null;
        JSONArray parts = value.optJSONArray("parts");
        int self = value.optInt("selfIndex", -1);
        if (parts == null || parts.length() > 32 || self <= 0 || self >= parts.length()) return null;
        List<String> names = strings(value.optJSONArray("baseNames"));
        List<String> ownMarkers = new ArrayList<>();
        List<String> siblingMarkers = new ArrayList<>();
        List<String> specificMarkers = new ArrayList<>();
        Set<Integer> ownSeasons = new HashSet<>();
        Set<Integer> siblings = new HashSet<>();
        Set<Integer> relatedSeasons = new HashSet<>();
        Set<Integer> otherSeasons = new HashSet<>();
        int seasonStart = 0;
        int ownCount = 0;
        int previousCount = 0;
        for (int index = 0; index < parts.length(); index++) {
            JSONObject part = parts.optJSONObject(index);
            if (part == null || part.optLong("subjectId") <= 0) return null;
            if ((index == self) != (part.optLong("subjectId") == subjectId)) return null;
            int start = part.optInt("firstSort", -1);
            int count = part.optInt("episodeCount", -1);
            int extras = part.optInt("inlineSpecialCount", 0);
            if (start < 0 || start > 9999 || count < 1 || count > 9999 || extras < 0 || extras > 9999)
                return null;
            List<String> partNames = strings(part.optJSONArray("names"));
            Set<Integer> partSeasons = new HashSet<>();
            for (String name : partNames) partSeasons.addAll(seasonNumbers(name));
            relatedSeasons.addAll(partSeasons);
            if (index == 0) {
                seasonStart = Math.max(start, 1);
                if (partSeasons.isEmpty()) relatedSeasons.add(1);
            }
            List<String> markers = strings(part.optJSONArray("markers"));
            specificMarkers.addAll(markers);
            markers.addAll(genericMarkers(index));
            if (index == self) {
                ownMarkers.addAll(markers);
                ownSeasons.addAll(partSeasons);
                ownCount = count;
            } else {
                names.addAll(partNames);
                siblingMarkers.addAll(markers);
                siblings.addAll(partSeasons);
            }
            if (index < self) previousCount += count + extras + (start == 0 ? 1 : 0);
        }
        for (int i = 0; i < parts.length(); i++) {
            List<String> generic = genericMarkers(i);
            specificMarkers.removeIf(marker -> containsAnyMarker(marker, generic));
        }
        siblingMarkers.removeIf(marker -> SourceEpisodeRequest.matchesTitle(ownMarkers, marker));
        JSONArray other = value.optJSONArray("otherSeasonNumbers");
        if (other != null) for (int i = 0; i < other.length(); i++) {
            int season = other.optInt(i, 0);
            if (season > 0) otherSeasons.add(season);
        }
        return new AnimekoSplitSeason(names, ownMarkers, siblingMarkers, specificMarkers,
                ownSeasons, siblings, relatedSeasons, otherSeasons, seasonStart, ownCount,
                previousCount);
    }

    Page classify(String pageName, List<String> ownNames) {
        if (SourceEpisodeRequest.matchesTitle(ownNames, pageName)) return Page.OWN;
        if (SourceEpisodeRequest.matchesTitle(names, pageName)) return Page.SEASON;
        Set<Integer> numbered = seasonNumbers(pageName);
        boolean thisSeason = !Collections.disjoint(numbered, seasonNumbers);
        if (!thisSeason && (numbered.contains(1) || !Collections.disjoint(numbered, otherSeasons)))
            return Page.OTHER_SEASON;
        if (numbered.isEmpty() && !seasonNumbers.contains(1) && otherSeasons.contains(1)
                && !containsAnyMarker(pageName, specificMarkers)) return Page.OTHER_SEASON;
        if (containsAnyMarker(pageName, siblingMarkers)) return Page.SEASON;
        if (containsAnyMarker(pageName, ownMarkers)) return Page.OWN;
        if (thisSeason)
            return ownSeasonNumbers.containsAll(numbered) && Collections.disjoint(numbered,
                    siblingSeasonNumbers) ? Page.OWN : Page.SEASON;
        return Page.OTHER;
    }

    boolean acceptsPage(String name, List<String> ownNames) {
        Page page = classify(name, ownNames);
        if (page == Page.OTHER || page == Page.OTHER_SEASON) return false;
        if (exactPageName(name, ownNames)) return true;
        String stripped = AnimekoJsonApiAdapter.normalizeName(name);
        for (List<String> markers : java.util.Arrays.asList(ownMarkers, siblingMarkers)) {
            for (String marker : markers) {
                if (containsAnyMarker(name, Collections.singletonList(marker)))
                    stripped = stripped.replace(AnimekoJsonApiAdapter.normalizeName(marker), "");
            }
        }
        return SourceEpisodeRequest.matchesTitle(names, stripped);
    }

    boolean exactPageName(String name, List<String> ownNames) {
        return SourceEpisodeRequest.matchesTitle(ownNames, name)
                || SourceEpisodeRequest.matchesTitle(names, name);
    }

    boolean acceptsCandidatePage(String name, List<String> ownNames) {
        Page page = classify(name, ownNames);
        if (page == Page.OTHER || page == Page.OTHER_SEASON) return false;
        return acceptsPage(name, ownNames)
                || SourceTitleMatch.strength(ownNames, name) != SourceTitleMatch.NONE
                || SourceTitleMatch.strength(names, name) != SourceTitleMatch.NONE;
    }

    int priority(Page page, int min, int count, int sort, int local, int number) {
        if (page == Page.OTHER_SEASON) return 0;
        int seasonNumber = sort - seasonStart + 1;
        if (min > 1) return number == seasonNumber ? 2 : number == sort ? 1 : 0;
        if (page == Page.OWN && count <= ownCount + 2) return number == local ? 2 : 0;
        return count > previousCountWithExtras && number == seasonNumber ? 2 : 0;
    }

    private static List<String> strings(JSONArray values) {
        ArrayList<String> result = new ArrayList<>();
        if (values != null) for (int index = 0; index < values.length() && result.size() < 32; index++) {
            String value = values.optString(index, "").trim();
            if (!value.isEmpty() && value.length() <= 120) result.add(value);
        }
        return result;
    }

    private static List<String> genericMarkers(int index) {
        int part = index + 1;
        ArrayList<String> markers = new ArrayList<>(java.util.Arrays.asList(
                "第" + part + "部分", "Part " + part, "第" + part + "クール"));
        if (index == 0) Collections.addAll(markers, "前半", "上半", "上部", "前篇", "前編");
        if (index == 1) Collections.addAll(markers, "后半", "後半", "下半", "下部", "后篇", "後編");
        return markers;
    }

    private static boolean containsAnyMarker(String name, List<String> markers) {
        String normalized = AnimekoJsonApiAdapter.normalizeName(name);
        for (String marker : markers) {
            String key = AnimekoJsonApiAdapter.normalizeName(marker);
            if (key.length() < 2 ? name.contains(marker) : normalized.contains(key)) return true;
        }
        return false;
    }

    static Set<Integer> seasonNumbers(String name) {
        Set<Integer> numbers = new HashSet<>();
        Matcher matcher = SEASON_NUMBER.matcher(name);
        while (matcher.find()) for (int group = 1; group <= matcher.groupCount(); group++) {
            String value = matcher.group(group);
            if (value == null) continue;
            int chinese = "一二三四五六七八九十".indexOf(value);
            String normalized = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
                    .toUpperCase(java.util.Locale.ROOT);
            int roman = ROMAN.indexOf(normalized);
            if (chinese >= 0) numbers.add(chinese + 1);
            else if (roman >= 2) numbers.add(roman);
            else try { numbers.add(Integer.parseInt(normalized)); }
            catch (NumberFormatException ignored) { }
        }
        return numbers;
    }
}
