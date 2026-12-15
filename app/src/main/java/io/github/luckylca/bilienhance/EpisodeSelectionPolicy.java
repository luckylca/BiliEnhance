package io.github.luckylca.bilienhance;

import java.util.concurrent.ConcurrentMap;
import java.util.function.LongPredicate;

/** Atomically chooses a route's default episode without overriding a valid user selection. */
final class EpisodeSelectionPolicy {
    static final class Result {
        final boolean changed;
        final Long previousEpisodeId;

        Result(boolean changed, Long previousEpisodeId) {
            this.changed = changed;
            this.previousEpisodeId = previousEpisodeId;
        }
    }

    private EpisodeSelectionPolicy() { }

    static Result selectDefaultIfUnselected(ConcurrentMap<String, Long> selections,
            String routeToken, long defaultEpisodeId, LongPredicate existingSelectionIsValid) {
        if (selections == null || routeToken == null || routeToken.isEmpty()
                || defaultEpisodeId <= 0L || existingSelectionIsValid == null) {
            throw new IllegalArgumentException("invalid default episode selection");
        }
        Long previous = selections.putIfAbsent(routeToken, defaultEpisodeId);
        if (previous == null) return new Result(true, null);
        if (existingSelectionIsValid.test(previous)) return new Result(false, previous);
        if (selections.replace(routeToken, previous, defaultEpisodeId))
            return new Result(true, previous);
        return new Result(false, selections.get(routeToken));
    }
}
