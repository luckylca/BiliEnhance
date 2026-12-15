package io.github.luckylca.bilienhance.data.catalog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bounded, short-lived result snapshots for subsequent pages of one aggregate search. */
final class CatalogSearchSnapshotCache<T> {
    private final int capacity;
    private final long ttlMs;
    private final LinkedHashMap<String, Entry<T>> entries = new LinkedHashMap<>(8, .75f, true);

    CatalogSearchSnapshotCache(int capacity, long ttlMs) {
        if (capacity < 1 || ttlMs < 1) throw new IllegalArgumentException();
        this.capacity = capacity;
        this.ttlMs = ttlMs;
    }

    synchronized void put(String key, List<T> rows, boolean partial, long nowMs) {
        entries.put(key, new Entry<>(rows, partial, nowMs));
        while (entries.size() > capacity) {
            Map.Entry<String, Entry<T>> oldest = entries.entrySet().iterator().next();
            entries.remove(oldest.getKey());
        }
    }

    synchronized Entry<T> get(String key, long nowMs) {
        Entry<T> result = entries.get(key);
        if (result == null) return null;
        if (nowMs < result.createdAt || nowMs - result.createdAt > ttlMs) {
            entries.remove(key);
            return null;
        }
        return result;
    }

    static final class Entry<T> {
        final List<T> rows;
        final boolean partial;
        final long createdAt;
        Entry(List<T> rows, boolean partial, long createdAt) {
            this.rows = Collections.unmodifiableList(new ArrayList<>(rows));
            this.partial = partial;
            this.createdAt = createdAt;
        }
    }
}
