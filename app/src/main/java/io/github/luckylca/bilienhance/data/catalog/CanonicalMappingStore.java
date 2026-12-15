package io.github.luckylca.bilienhance.data.catalog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persisted site-episode to standard-episode mapping, owned by the {@code :catalog} process.
 *
 * <p>Resolving a site episode means a site search, a site detail read and a standard search - three
 * network round trips, each able to fail on a flaky source. The result never changes for a given
 * site episode unless the source republishes its episode list, so it is kept on disk and replayed
 * before the network path runs. A record is keyed by the full site episode identity
 * ({@code provider|kind|remoteKey}); a standard id is only ever reused for the exact site episode
 * it was derived from, and never for a different provider.
 *
 * <p>Read-only with respect to Bilibili: the stored values are provider-scoped source keys and
 * standard Animeko ids plus the search keyword the user typed. No account, cookie, or media URL is
 * kept, and nothing here can be read as a Bilibili identifier.
 */
public final class CanonicalMappingStore {
    private static final int VERSION = 1;
    /** Enough for many shows across many sources without unbounded growth. */
    static final int CAPACITY = 256;
    /** A mapping older than this is re-derived rather than trusted. */
    static final long TTL_MS = 30L * 24L * 60L * 60L * 1000L;

    /** One stored mapping. Field names are the JSON keys. */
    public static final class Entry {
        public final String siteProvider;
        public final String siteEpisodeKey;
        public final String query;
        public final String standardSubjectKey;
        public final String standardEpisodeKey;
        public final long matchedAtMs;
        long lastUsedAtMs;

        Entry(String siteProvider, String siteEpisodeKey, String query,
              String standardSubjectKey, String standardEpisodeKey,
              long matchedAtMs, long lastUsedAtMs) {
            this.siteProvider = siteProvider;
            this.siteEpisodeKey = siteEpisodeKey;
            this.query = query;
            this.standardSubjectKey = standardSubjectKey;
            this.standardEpisodeKey = standardEpisodeKey;
            this.matchedAtMs = matchedAtMs;
            this.lastUsedAtMs = lastUsedAtMs;
        }

        /** The standard episode identity this entry stands for. */
        public CatalogIdentity standardEpisode() {
            return CatalogIdentity.fromSource("animeko", "episode", standardEpisodeKey);
        }

        /** The standard subject identity this entry stands for. */
        public CatalogIdentity standardSubject() {
            return CatalogIdentity.fromSource("animeko", "subject", standardSubjectKey);
        }
    }

    private final File file;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private boolean loaded;
    private boolean dirty;

    public CanonicalMappingStore(File file) {
        this.file = file;
    }

    /**
     * The mapping for one site episode, or {@code null} when none was stored, it expired, or the
     * stored standard ids are not usable as identities.
     */
    public synchronized Entry lookup(CatalogIdentity siteEpisode, long nowMs) {
        if (siteEpisode == null || !"episode".equals(siteEpisode.kind)) return null;
        load();
        Entry entry = entries.get(key(siteEpisode));
        if (entry == null) return null;
        if (nowMs - entry.matchedAtMs > TTL_MS || nowMs < entry.matchedAtMs) {
            entries.remove(key(siteEpisode));
            dirty = true;
            save();
            return null;
        }
        if (!positiveId(entry.standardSubjectKey) || !positiveId(entry.standardEpisodeKey)) {
            entries.remove(key(siteEpisode));
            dirty = true;
            save();
            return null;
        }
        entry.lastUsedAtMs = nowMs;
        dirty = true;
        return entry;
    }

    /** Stores (or replaces) the mapping for one site episode and persists the table. */
    public synchronized void record(CatalogIdentity siteSubject, CatalogIdentity siteEpisode,
                                    String query, CatalogIdentity standardSubject,
                                    CatalogIdentity standardEpisode, long nowMs) {
        if (siteSubject == null || siteEpisode == null) return;
        if (standardSubject == null || standardEpisode == null) return;
        if (!"animeko".equals(standardSubject.provider)
                || !"animeko".equals(standardEpisode.provider)) return;
        if (!positiveId(standardSubject.remoteKey) || !positiveId(standardEpisode.remoteKey))
            return;
        if (!AnimekoMediaSourceCatalog.isSourceProvider(siteSubject.provider)) return;
        load();
        entries.put(key(siteEpisode), new Entry(siteSubject.provider, siteEpisode.remoteKey,
                cleanQuery(query), standardSubject.remoteKey, standardEpisode.remoteKey,
                nowMs, nowMs));
        prune();
        dirty = true;
        save();
    }

    /** Number of mappings currently held; a test and diagnostic aid. */
    public synchronized int size() {
        load();
        return entries.size();
    }

    /** Forgets everything and removes the backing file. */
    public synchronized void clear() {
        entries.clear();
        loaded = true;
        dirty = false;
        if (file != null && file.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    private void prune() {
        if (entries.size() <= CAPACITY) return;
        List<Entry> ordered = new ArrayList<>(entries.values());
        Collections.sort(ordered, new Comparator<Entry>() {
            @Override public int compare(Entry left, Entry right) {
                return Long.compare(left.lastUsedAtMs, right.lastUsedAtMs);
            }
        });
        int excess = entries.size() - CAPACITY;
        for (int index = 0; index < excess && index < ordered.size(); index++) {
            Entry oldest = ordered.get(index);
            entries.remove(providerKey(oldest.siteProvider, oldest.siteEpisodeKey));
        }
    }

    private void load() {
        if (loaded) return;
        loaded = true;
        if (file == null || !file.isFile()) return;
        try {
            String text = readAll(file);
            if (text.isEmpty()) return;
            JSONObject root = new JSONObject(text);
            if (root.optInt("version", 0) != VERSION) return;
            JSONArray array = root.optJSONArray("entries");
            if (array == null) return;
            for (int index = 0; index < array.length(); index++) {
                JSONObject item = array.optJSONObject(index);
                if (item == null) continue;
                String provider = item.optString("siteProvider", "");
                String episodeKey = item.optString("siteEpisodeKey", "");
                String subjectKey = item.optString("standardSubjectKey", "");
                String standardEpisodeKey = item.optString("standardEpisodeKey", "");
                if (provider.isEmpty() || episodeKey.isEmpty()
                        || !positiveId(subjectKey) || !positiveId(standardEpisodeKey)) continue;
                String storedQuery = item.optString("query", "");
                long matchedAtMs = item.optLong("matchedAtMs", 0L);
                long lastUsedAtMs = item.optLong("lastUsedAtMs", matchedAtMs);
                entries.put(providerKey(provider, episodeKey), new Entry(provider, episodeKey,
                        storedQuery, subjectKey, standardEpisodeKey, matchedAtMs, lastUsedAtMs));
            }
            prune();
        } catch (Exception corrupt) {
            // A truncated or rewritten file is not a reason to fail a danmaku request: start empty
            // and let the network path rebuild the table.
            entries.clear();
        }
    }

    private void save() {
        if (file == null) return;
        if (!dirty) return;
        FileOutputStream stream = null;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return;
            JSONObject root = new JSONObject();
            root.put("version", VERSION);
            JSONArray array = new JSONArray();
            for (Entry entry : entries.values()) {
                JSONObject item = new JSONObject();
                item.put("siteProvider", entry.siteProvider);
                item.put("siteEpisodeKey", entry.siteEpisodeKey);
                item.put("query", entry.query);
                item.put("standardSubjectKey", entry.standardSubjectKey);
                item.put("standardEpisodeKey", entry.standardEpisodeKey);
                item.put("matchedAtMs", entry.matchedAtMs);
                item.put("lastUsedAtMs", entry.lastUsedAtMs);
                array.put(item);
            }
            root.put("entries", array);
            File temp = new File(file.getPath() + ".tmp");
            stream = new FileOutputStream(temp);
            OutputStreamWriter writer = new OutputStreamWriter(stream, StandardCharsets.UTF_8);
            writer.write(root.toString());
            writer.flush();
            stream.getFD().sync();
            stream.close();
            stream = null;
            try {
                Files.move(temp.toPath(), file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                if (!temp.renameTo(file)) return;
            }
            dirty = false;
        } catch (Exception written) {
            // Persisting is best effort; the in-memory table still serves this process.
        } finally {
            if (stream != null) try { stream.close(); } catch (IOException ignored) { }
        }
    }

    private static String readAll(File file) throws IOException {
        try (RandomAccessFile handle = new RandomAccessFile(file, "r")) {
            if (handle.length() > 4L * 1024L * 1024L) return "";
            byte[] raw = new byte[(int) handle.length()];
            handle.readFully(raw);
            return new String(raw, StandardCharsets.UTF_8);
        }
    }

    private static String key(CatalogIdentity episode) {
        return providerKey(episode.provider, episode.remoteKey);
    }

    private static String providerKey(String provider, String episodeKey) {
        return provider + "|" + episodeKey;
    }

    private static boolean positiveId(String value) {
        if (value == null || value.isEmpty() || value.length() > 19) return false;
        for (int index = 0; index < value.length(); index++) {
            char c = value.charAt(index);
            if (c < '0' || c > '9') return false;
        }
        try {
            return Long.parseLong(value) > 0L;
        } catch (NumberFormatException overflow) {
            return false;
        }
    }

    private static String cleanQuery(String query) {
        if (query == null) return "";
        String trimmed = query.trim();
        return trimmed.length() > 100 ? "" : trimmed;
    }
}
