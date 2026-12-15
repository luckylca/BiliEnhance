package io.github.luckylca.bilienhance.data.media;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Source page metadata, scoped to a catalog subject and the exact source revision.
 * Media URLs, cookies, headers and account state are never stored here. Matching and
 * freshness checks remain the caller's responsibility; a miss always falls back online.
 */
final class SelectorEpisodeCache {
    private static final int MAX_FILES = 512;
    private static final long MAX_BYTES = 4L * 1024 * 1024;
    private static final long MAX_TOTAL_BYTES = 32L * 1024 * 1024;
    private final File directory;

    SelectorEpisodeCache(File directory) { this.directory = directory; }

    static final class Page {
        final AnimekoWebSelectorAdapter.SourceSubject subject;
        final List<AnimekoWebSelectorAdapter.SourceEpisode> episodes;
        final boolean combined;
        final long createdAt;
        final long expiresAt;

        Page(AnimekoWebSelectorAdapter.SourceSubject subject,
                List<AnimekoWebSelectorAdapter.SourceEpisode> episodes, boolean combined) {
            this(subject, episodes, combined, 0, 0);
        }

        Page(AnimekoWebSelectorAdapter.SourceSubject subject,
                List<AnimekoWebSelectorAdapter.SourceEpisode> episodes, boolean combined,
                long createdAt, long expiresAt) {
            this.subject = subject;
            this.episodes = Collections.unmodifiableList(new ArrayList<>(episodes));
            this.combined = combined;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
        }
    }

    synchronized List<Page> get(String key, long now) {
        try {
            File file = file(key);
            if (!file.isFile() || file.length() > MAX_BYTES) return Collections.emptyList();
            JSONObject record = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            if (record.getInt("schema") != 1 || !key.equals(record.getString("scope"))
                    || now < record.getLong("created") || now >= record.getLong("expires"))
                return Collections.emptyList();
            JSONArray pages = record.getJSONArray("pages");
            List<Page> result = new ArrayList<>();
            for (int index = 0; index < pages.length(); index++) {
                JSONObject page = pages.getJSONObject(index);
                long created = page.optLong("created", record.getLong("created"));
                long expires = page.optLong("expires", record.getLong("expires"));
                if (now < created || now >= expires) continue;
                JSONObject subject = page.getJSONObject("subject");
                AnimekoWebSelectorAdapter.SourceSubject sourceSubject =
                        new AnimekoWebSelectorAdapter.SourceSubject(subject.getString("source"),
                                subject.getString("id"), subject.getString("name"),
                                subject.getString("url"), "", "", subject.getString("year"));
                JSONArray rows = page.getJSONArray("episodes");
                if (rows.length() > 8192) return Collections.emptyList();
                List<AnimekoWebSelectorAdapter.SourceEpisode> episodes = new ArrayList<>();
                for (int row = 0; row < rows.length(); row++) {
                    JSONObject item = rows.getJSONObject(row);
                    episodes.add(new AnimekoWebSelectorAdapter.SourceEpisode(sourceSubject.sourceKey,
                            sourceSubject.remoteId, item.getString("id"), item.getString("name"),
                            item.getString("url"), item.getDouble("sort"), item.getInt("type"),
                            item.getString("channel")));
                }
                result.add(new Page(sourceSubject, episodes, page.getBoolean("combined"), created, expires));
            }
            return result;
        } catch (Exception corruptOrUnavailable) {
            return Collections.emptyList();
        }
    }

    synchronized void put(String key, Page page, long now, long ttl) {
        if (ttl <= 0 || page.episodes.isEmpty() || page.episodes.size() > 8192) return;
        try {
            List<Page> pages = new ArrayList<>(get(key, now));
            pages.removeIf(existing -> existing.subject.remoteId.equals(page.subject.remoteId)
                    && existing.combined == page.combined);
            pages.add(new Page(page.subject, page.episodes, page.combined, now,
                    now + Math.min(ttl, 24L * 60 * 60 * 1000)));
            JSONArray serialized = new JSONArray();
            for (Page item : pages) {
                JSONObject subject = new JSONObject().put("source", item.subject.sourceKey)
                        .put("id", item.subject.remoteId).put("name", item.subject.name)
                        .put("url", item.subject.url).put("year", item.subject.releaseYear);
                JSONArray episodes = new JSONArray();
                for (AnimekoWebSelectorAdapter.SourceEpisode episode : item.episodes) {
                    if (!item.subject.sourceKey.equals(episode.sourceKey)
                            || !item.subject.remoteId.equals(episode.subjectRemoteId)) return;
                    episodes.put(new JSONObject().put("id", episode.remoteId).put("name", episode.name)
                            .put("url", episode.url).put("sort", episode.sort).put("type", episode.type)
                            .put("channel", episode.channelName));
                }
                serialized.put(new JSONObject().put("subject", subject).put("episodes", episodes)
                        .put("combined", item.combined).put("created", item.createdAt)
                        .put("expires", item.expiresAt));
            }
            byte[] data = new JSONObject().put("schema", 1).put("scope", key)
                    .put("created", pages.stream().mapToLong(item -> item.createdAt).min().orElse(now))
                    .put("expires", pages.stream().mapToLong(item -> item.expiresAt).max().orElse(now))
                    .put("pages", serialized).toString().getBytes(StandardCharsets.UTF_8);
            if (data.length > MAX_BYTES) return;
            if (!directory.isDirectory() && !directory.mkdirs()) return;
            File target = file(key);
            File temporary = File.createTempFile(target.getName(), ".tmp", directory);
            try {
                Files.write(temporary.toPath(), data);
                try {
                    Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            } finally { Files.deleteIfExists(temporary.toPath()); }
            File[] files = directory.listFiles((parent, name) -> name.matches("[a-f0-9]{64}\\.json"));
            if (files != null) {
                java.util.Arrays.sort(files, Comparator.comparingLong(File::lastModified));
                long bytes = 0;
                for (File cached : files) bytes += cached.length();
                for (int index = 0; index < files.length
                        && (files.length - index > MAX_FILES || bytes > MAX_TOTAL_BYTES); index++) {
                    bytes -= files[index].length();
                    Files.deleteIfExists(files[index].toPath());
                }
            }
        } catch (Exception unavailable) {
            // Cache failure cannot turn a successful source lookup into a playback failure.
        }
    }

    private File file(String key) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder name = new StringBuilder();
            for (byte value : digest) name.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
            return new File(directory, name + ".json");
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IOException(unavailable);
        }
    }
}
