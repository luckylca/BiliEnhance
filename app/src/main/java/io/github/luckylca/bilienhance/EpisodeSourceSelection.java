package io.github.luckylca.bilienhance;

/** A response-local source index bound to the exact synthetic episode that produced it. */
final class EpisodeSourceSelection {
    final long syntheticEpisodeId;
    final int sourceIndex;

    EpisodeSourceSelection(long syntheticEpisodeId, int sourceIndex) {
        if (syntheticEpisodeId <= 0L) throw new IllegalArgumentException("invalid episode id");
        if (sourceIndex < 0) throw new IllegalArgumentException("invalid source index");
        this.syntheticEpisodeId = syntheticEpisodeId;
        this.sourceIndex = sourceIndex;
    }

    Integer sourceIndexFor(long currentSyntheticEpisodeId) {
        return currentSyntheticEpisodeId == syntheticEpisodeId ? sourceIndex : null;
    }
}
