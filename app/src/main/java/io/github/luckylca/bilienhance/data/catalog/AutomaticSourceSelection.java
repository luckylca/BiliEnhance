package io.github.luckylca.bilienhance.data.catalog;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Collections;
import java.util.Arrays;

/**
 * Blocking boundary port of Animeko MediaAutoSelector.decide/decideWeb at 5bc9006.
 * Upstream-derived decision order, Copyright (C) 2026 OpenAni and contributors, AGPL-3.0-only.
 * Provider identities, timers and cancellation remain owned by the host scan.
 */
public final class AutomaticSourceSelection<T> {
    static final long EXACT_WAIT_MS = 5_000L;
    static final long FUZZY_WAIT_MS = 15_000L;
    private long fallbackStartedAt = -1;

    public static final class Candidate<T> {
        final int tier;
        final T value;
        final String resolution;
        final List<String> languages;
        final boolean exact;

        public Candidate(int tier, T value) { this(tier, value, "", Collections.emptyList()); }

        public Candidate(int tier, T value, String resolution, List<String> languages) {
            this(tier, value, resolution, languages, true);
        }

        public Candidate(int tier, T value, String resolution, List<String> languages, boolean exact) {
            this.tier = Math.max(0, tier);
            this.value = value;
            this.resolution = resolution == null ? "" : resolution;
            this.languages = languages == null ? Collections.emptyList() : new ArrayList<>(languages);
            this.exact = exact;
        }
    }

    /** Empty means platform defaults; * explicitly permits any value. Metadata is source-declared. */
    public static final class Preference {
        public final String resolution, language;
        public Preference(String resolution, String language) {
            this.resolution = resolution == null ? "" : resolution;
            this.language = language == null ? "" : language;
        }

        private int rank(Candidate<?> candidate) {
            List<String> resolutions = resolution.isEmpty()
                    ? Arrays.asList("2160P", "1440P", "1080P", "720P")
                    : Collections.singletonList(resolution);
            List<String> languages = language.isEmpty()
                    ? Arrays.asList("CHS", "CHT") : Collections.singletonList(language);
            int r = "*".equals(resolution) ? 0 : resolutions.indexOf(candidate.resolution);
            int l = "*".equals(language) ? 0 : languages.size();
            for (String id : candidate.languages) {
                int found = languages.indexOf(id);
                if (found >= 0) l = Math.min(l, found);
            }
            return r < 0 || l == languages.size() ? Integer.MAX_VALUE : r * 100 + l;
        }

        private boolean matches(Candidate<?> candidate) {
            return (resolution.isEmpty() || "*".equals(resolution) || resolution.equals(candidate.resolution))
                    && (language.isEmpty() || "*".equals(language) || candidate.languages.contains(language));
        }
    }

    public static final class Source<T> {
        final String key;
        final boolean web;
        final boolean settled;
        final List<Candidate<T>> candidates;

        public Source(String key, boolean web, boolean settled, List<Candidate<T>> candidates) {
            this.key = key;
            this.web = web;
            this.settled = settled;
            this.candidates = candidates;
        }
    }

    /** Player-error replacement stays within online media; BT remains a startup/manual choice. */
    public static <T> T chooseWebReplacement(List<Source<T>> sources,
            java.util.function.Predicate<T> eligible) {
        return chooseWebReplacement(sources, eligible, new Preference("", ""));
    }

    public static <T> T chooseWebReplacement(List<Source<T>> sources,
            java.util.function.Predicate<T> eligible, Preference preference) {
        List<Candidate<T>> candidates = new ArrayList<>();
        for (Source<T> source : sources) {
            if (!source.web) continue;
            if (!source.settled) continue;
            for (Candidate<T> candidate : source.candidates) {
                if (eligible.test(candidate.value)) candidates.add(candidate);
            }
        }
        return best(candidates, preference, true);
    }

    T choose(List<Source<T>> sources, String remembered, long now) {
        return choose(sources, remembered, now, new Preference("", ""));
    }

    T choose(List<Source<T>> sources, String remembered, long now, Preference preference) {
        if (fallbackStartedAt < 0) {
            for (Source<T> source : sources) {
                if (!source.web || !source.key.equals(remembered)) continue;
                if (!source.settled) return null;
                T preferred = best(source.candidates, preference, false);
                if (preferred != null) return preferred;
            }
            fallbackStartedAt = now;
        }
        boolean webSettled = true;
        boolean allSettled = true;
        List<Candidate<T>> web = new ArrayList<>(), bt = new ArrayList<>();
        for (Source<T> source : sources) {
            allSettled &= source.settled;
            if (source.web) webSettled &= source.settled;
            (source.web ? web : bt).addAll(source.candidates);
        }
        // A final successful source publishes a coherent result set. In-flight resources
        // cannot win until that source finishes, as in upstream's succeededIds filter.
        final boolean exactStage = webSettled || now - fallbackStartedAt >= EXACT_WAIT_MS;
        final boolean fuzzyStage = webSettled || now - fallbackStartedAt >= FUZZY_WAIT_MS;
        List<Candidate<T>> eligible = new ArrayList<>();
        for (Source<T> source : sources) if (source.web && source.settled)
            for (Candidate<T> candidate : source.candidates)
                if (fuzzyStage || candidate.exact && (candidate.tier == 0 || exactStage)) eligible.add(candidate);
        T choice = best(eligible, preference, true);
        if (choice != null) return choice;
        return web.isEmpty() && allSettled ? best(bt, preference, true) : null;
    }

    private static <T> T best(List<Candidate<T>> candidates, Preference preference, boolean relax) {
        // Exact identity is already verified. Apply preferences inside each tier, then relax
        // that group before considering a lower tier, as in Animeko's WEB auto selector.
        List<Candidate<T>> ordered = new ArrayList<>(candidates);
        if (!relax) ordered.removeIf(candidate -> !preference.matches(candidate));
        ordered.sort(Comparator.<Candidate<T>, Boolean>comparing(candidate -> !candidate.exact)
                .thenComparingInt(candidate -> candidate.tier));
        if (ordered.isEmpty()) return null;
        Candidate<T> first = ordered.get(0), winner = first;
        int rank = Integer.MAX_VALUE;
        for (Candidate<T> candidate : ordered) {
            if (candidate.exact != first.exact || candidate.tier != first.tier) break;
            int score = preference.rank(candidate);
            if (score < rank) { rank = score; winner = candidate; }
        }
        return winner.value;
    }
}
