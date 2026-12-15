package io.github.luckylca.bilienhance.data.danmaku;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bounded, provider-neutral window subdivision; the caller performs the actual IPC. */
public final class DanmakuWindowLoader {
    private static final int MAX_WINDOWS = 64;
    private static final int MAX_ITEMS = 10_000;
    private DanmakuWindowLoader() { }

    public interface Fetcher {
        Window fetch(long fromMs, long toMs) throws IOException;
    }
    public static final class Window {
        public final List<ThirdPartyDanmaku> items;
        public final boolean mayBeTruncated;
        public final int filteredCount;
        public Window(List<ThirdPartyDanmaku> items, boolean mayBeTruncated, int filteredCount) {
            this.items = items;
            this.mayBeTruncated = mayBeTruncated;
            this.filteredCount = filteredCount;
        }
    }
    public static final class Result {
        public final List<ThirdPartyDanmaku> items;
        public final boolean mayBeIncomplete, hadFilteredRows;
        public final int windowsFetched;
        Result(List<ThirdPartyDanmaku> items, boolean incomplete, boolean filtered, int windows) {
            this.items = Collections.unmodifiableList(new ArrayList<>(items));
            this.mayBeIncomplete = incomplete;
            this.hadFilteredRows = filtered;
            this.windowsFetched = windows;
        }
    }

    public static Result load(Fetcher fetcher, long durationMs) throws IOException {
        Window initial = fetcher.fetch(0, -1);
        Map<String, ThirdPartyDanmaku> unique = new LinkedHashMap<>();
        boolean incomplete = !merge(unique, initial.items);
        boolean filtered = initial.filteredCount > 0;
        int requests = 1;
        if (initial.mayBeTruncated) {
            if (durationMs <= 0 || durationMs > 86_399_999L) incomplete = true;
            else {
                ArrayDeque<long[]> pending = new ArrayDeque<>();
                pending.add(new long[]{0, durationMs});
                pending.add(new long[]{durationMs, -1});
                while (!pending.isEmpty() && requests < MAX_WINDOWS) {
                    long[] range = pending.removeFirst();
                    Window window = fetcher.fetch(range[0], range[1]);
                    requests++;
                    filtered |= window.filteredCount > 0;
                    if (!merge(unique, window.items)) incomplete = true;
                    if (!window.mayBeTruncated) continue;
                    if (range[1] < 0 || range[1] - range[0] < 4) {
                        incomplete = true;
                        continue;
                    }
                    long mid = range[0] + (range[1] - range[0]) / 2;
                    // One millisecond overlap protects the midpoint even if an API treats
                    // both boundaries as exclusive. Duplicates are removed by source ID.
                    pending.addFirst(new long[]{mid - 1, range[1]});
                    pending.addFirst(new long[]{range[0], mid + 1});
                }
                if (!pending.isEmpty()) incomplete = true;
            }
        }
        ArrayList<ThirdPartyDanmaku> result = new ArrayList<>(unique.values());
        result.sort(Comparator.comparingLong(item -> item.playTimeMillis));
        return new Result(result, incomplete, filtered, requests);
    }

    private static boolean merge(Map<String, ThirdPartyDanmaku> unique, List<ThirdPartyDanmaku> rows) {
        boolean complete = true;
        for (ThirdPartyDanmaku row : rows) {
            if (row == null || row.sourceId == null || row.sourceId.isEmpty()) {
                complete = false;
                continue;
            }
            ThirdPartyDanmaku prior = unique.get(row.sourceId);
            if (prior != null) {
                if (prior.playTimeMillis != row.playTimeMillis || !prior.text.equals(row.text)
                        || prior.rgbColor != row.rgbColor || prior.location != row.location) complete = false;
            } else if (unique.size() < MAX_ITEMS) unique.put(row.sourceId, row);
            else complete = false;
        }
        return complete;
    }
}
