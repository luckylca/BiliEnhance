package io.github.luckylca.bilienhance.data.media;

import java.util.LinkedHashMap;
import java.util.Map;

/** Bounded in-memory metadata cache. Media URLs and request credentials never belong here. */
final class SourceMetadataCache<K, V> {
    private final int capacity;
    private final LinkedHashMap<K, Entry<V>> entries = new LinkedHashMap<>(16, 0.75f, true);

    SourceMetadataCache(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("invalid cache capacity");
        this.capacity = capacity;
    }

    synchronized V get(K key, long nowMs) {
        Entry<V> entry = entries.get(key);
        if (entry == null) return null;
        if (nowMs < entry.createdAtMs || nowMs - entry.createdAtMs >= entry.ttlMs) {
            entries.remove(key);
            return null;
        }
        return entry.value;
    }

    synchronized void put(K key, V value, long nowMs, long ttlMs) {
        if (key == null || value == null || ttlMs <= 0) return;
        entries.put(key, new Entry<>(value, nowMs, ttlMs));
        while (entries.size() > capacity) {
            java.util.Iterator<Map.Entry<K, Entry<V>>> iterator = entries.entrySet().iterator();
            iterator.next();
            iterator.remove();
        }
    }

    synchronized void removeMatching(java.util.function.Predicate<K> predicate) {
        entries.keySet().removeIf(predicate);
    }

    private static final class Entry<V> {
        final V value;
        final long createdAtMs, ttlMs;
        Entry(V value, long createdAtMs, long ttlMs) {
            this.value = value;
            this.createdAtMs = createdAtMs;
            this.ttlMs = ttlMs;
        }
    }
}
