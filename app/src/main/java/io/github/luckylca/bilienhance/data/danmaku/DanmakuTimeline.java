package io.github.luckylca.bilienhance.data.danmaku;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Playback-clock scheduler for source items delivered through Chronos' live type-103 adapter. */
public final class DanmakuTimeline {
    public static final long MAX_LATENESS_MS = 1_500L;
    public static final long BACKWARD_SEEK_RESET_MS = 1_500L;
    public static final int MAX_ITEMS_PER_TICK = 16;
    public static final long MAX_MANUAL_OFFSET_MS = 600_000L;

    /** Translate the player clock to the chosen danmaku timeline after manual calibration. */
    public static long positionWithOffset(long playerPositionMs, long offsetMs) {
        if (playerPositionMs < 0 || offsetMs < -MAX_MANUAL_OFFSET_MS
                || offsetMs > MAX_MANUAL_OFFSET_MS)
            throw new IllegalArgumentException("invalid timeline position or offset");
        if (offsetMs > 0 && playerPositionMs > Long.MAX_VALUE - offsetMs) return Long.MAX_VALUE;
        return Math.max(0, playerPositionMs + offsetMs);
    }

    private String scope = "";
    private long lastPositionMs = -1L;
    private long generation;
    private final Set<String> emitted = new HashSet<>();

    /**
     * Select items due at this playback position. Stale items following a late initialization or
     * forward seek are dropped instead of being shown at the wrong time.
     */
    public synchronized Batch poll(String selectionScope,
                                   List<ThirdPartyDanmaku> items,
                                   long positionMs,
                                   float playbackRate) {
        if (selectionScope == null || selectionScope.isEmpty() || positionMs < 0L)
            return new Batch(scope, generation, Collections.emptyList(), 0);
        float safeRate = Float.isNaN(playbackRate) || Float.isInfinite(playbackRate)
                ? 1.0f : Math.max(0.0f, Math.min(4.0f, Math.abs(playbackRate)));
        long maximumLatenessMs = Math.max(MAX_LATENESS_MS,
                (long) (MAX_LATENESS_MS * safeRate));
        if (!selectionScope.equals(scope)) {
            scope = selectionScope;
            lastPositionMs = -1L;
            generation = 0L;
            emitted.clear();
        } else if (lastPositionMs >= 0L
                && positionMs + BACKWARD_SEEK_RESET_MS < lastPositionMs) {
            generation++;
            emitted.clear();
        }
        lastPositionMs = positionMs;

        ArrayList<ThirdPartyDanmaku> due = new ArrayList<>();
        int expired = 0;
        if (items != null) {
            for (ThirdPartyDanmaku item : items) {
                if (item == null || item.sourceId == null || item.sourceId.isEmpty()) continue;
                if (item.playTimeMillis > positionMs) continue;
                if (positionMs - item.playTimeMillis > maximumLatenessMs) {
                    if (emitted.add(item.sourceId)) expired++;
                    continue;
                }
                if (due.size() >= MAX_ITEMS_PER_TICK) continue;
                if (emitted.add(item.sourceId)) due.add(item);
            }
        }
        return new Batch(scope, generation, due, expired);
    }

    /** Restore due items for another attempt if the native bridge failed before sending them. */
    public synchronized void retry(Batch batch) {
        if (batch == null || !scope.equals(batch.scope) || generation != batch.generation) return;
        for (ThirdPartyDanmaku item : batch.items) {
            if (item != null && item.sourceId != null) emitted.remove(item.sourceId);
        }
    }

    public synchronized boolean hasRoute(String routeToken) {
        return routeToken != null && scope.startsWith(routeToken + "|");
    }

    public static final class Batch {
        public final String scope;
        public final long generation;
        public final List<ThirdPartyDanmaku> items;
        public final int expiredCount;

        private Batch(String scope, long generation, List<ThirdPartyDanmaku> items,
                      int expiredCount) {
            this.scope = scope;
            this.generation = generation;
            this.items = Collections.unmodifiableList(new ArrayList<>(items));
            this.expiredCount = expiredCount;
        }
    }
}
