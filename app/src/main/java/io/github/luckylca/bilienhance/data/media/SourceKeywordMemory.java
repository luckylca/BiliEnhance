package io.github.luckylca.bilienhance.data.media;

import org.json.JSONObject;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/** Successful search-keyword metadata only. Scoped by catalog identity and source revision. */
final class SourceKeywordMemory {
    private static final Object LOCK = new Object();
    private final File file;
    private final String scope;
    private final long ttl;

    SourceKeywordMemory(File directory, String scope, long ttl) {
        this.file = directory == null ? null : new File(directory, "source-keywords-v1.json");
        this.scope = digest(scope);
        this.ttl = Math.max(0, Math.min(ttl, 24L * 60 * 60 * 1000));
    }

    List<String> remembered(List<String> keywords, long now) {
        List<String> result = new ArrayList<>();
        if (ttl == 0) return result;
        synchronized (LOCK) {
            JSONObject record = read().optJSONObject(scope);
            if (record == null) return result;
            for (String keyword : keywords) {
                long time = record.optLong(digest(keyword), -1);
                if (time >= 0 && now >= time && now - time < ttl) result.add(keyword);
            }
        }
        return result;
    }

    void remember(String keyword, long now) {
        if (file == null || ttl == 0) return;
        synchronized (LOCK) {
            File temporary = null;
            try {
                JSONObject data = read();
                JSONObject record = data.optJSONObject(scope);
                if (record == null) record = new JSONObject();
                record.put(digest(keyword), now);
                record.put("updated", now);
                data.put(scope, record);
                while (data.length() > 256) {
                    String oldest = null;
                    long stamp = Long.MAX_VALUE;
                    for (java.util.Iterator<String> it = data.keys(); it.hasNext();) {
                        String key = it.next();
                        JSONObject row = data.optJSONObject(key);
                        long update = row == null ? 0 : row.optLong("updated", 0);
                        if (update < stamp) { oldest = key; stamp = update; }
                    }
                    if (oldest == null) break;
                    data.remove(oldest);
                }
                if (!file.getParentFile().isDirectory() && !file.getParentFile().mkdirs()) return;
                temporary = File.createTempFile("keywords", ".tmp", file.getParentFile());
                Files.write(temporary.toPath(), data.toString().getBytes(StandardCharsets.UTF_8));
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception ignored) {
                // Metadata failure cannot prevent online searching.
            } finally {
                if (temporary != null) temporary.delete();
            }
        }
    }

    private JSONObject read() {
        if (file == null || !file.isFile() || file.length() > 1024 * 1024) return new JSONObject();
        try { return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)); }
        catch (Exception unavailable) { return new JSONObject(); }
    }

    private static String digest(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder();
            for (byte item : bytes) result.append(String.format(java.util.Locale.ROOT, "%02x", item & 255));
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
