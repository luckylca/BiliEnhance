package io.github.luckylca.bilienhance.data.catalog;

import android.os.CancellationSignal;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Public Bangumi catalog adapter. Run from the module app process, never the Bilibili process. */
public final class BangumiCatalogSource {
    private static final String BASE = "https://api.bgm.tv";
    private static final String USER_AGENT = "BiliCacheFix/1.32 (Android; open-source catalog integration research)";
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int PAGE_SIZE = 20;
    private static final int EPISODE_PAGE_SIZE = 100;
    private static final int MAX_OFFSET = 100_000;
    private static final int MAX_CACHE_ENTRIES = 32;
    private static final long MAX_CACHE_CHARS = 512L * 1024L;
    private static final long SEARCH_TTL_MS = 2 * 60 * 1000L;
    private static final long METADATA_TTL_MS = 15 * 60 * 1000L;
    private static final Map<String, CacheEntry> CACHE = new LinkedHashMap<>(16, .75f, true);
    private static long cacheChars;

    private BangumiCatalogSource() {}

    public static CatalogModels.Page<CatalogModels.Subject> search(String keyword, int offset)
            throws IOException, JSONException {
        return search(keyword, offset, null);
    }

    public static CatalogModels.Page<CatalogModels.Subject> search(
            String keyword, int offset, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        String normalized = keyword == null ? "" : keyword.trim();
        if (normalized.isEmpty() || normalized.length() > 100)
            throw new IllegalArgumentException("keyword length must be 1–100");
        validateOffset(offset);
        JSONObject payload = new JSONObject();
        payload.put("keyword", normalized);
        payload.put("sort", "match");
        // Bangumi subject types: 2 anime, 6 live-action/real media.
        JSONObject filter = new JSONObject();
        filter.put("type", new JSONArray().put(2).put(6));
        payload.put("filter", filter);
        JSONObject response = request("/v0/search/subjects?limit=" + PAGE_SIZE + "&offset=" + offset,
                "POST", payload, SEARCH_TTL_MS, cancellationSignal);
        JSONArray items = response.getJSONArray("data");
        List<CatalogModels.Subject> result = new ArrayList<>();
        for (int i = 0; i < Math.min(items.length(), PAGE_SIZE); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null) addSubject(item, result);
        }
        int responseOffset = response.optInt("offset", offset);
        int responseLimit = response.optInt("limit", PAGE_SIZE);
        long total = response.optLong("total", -1);
        boolean hasMore = total >= 0
                ? (long) responseOffset + responseLimit < total
                : items.length() >= responseLimit;
        return new CatalogModels.Page<>(result, responseOffset, responseLimit, total, hasMore);
    }

    public static CatalogModels.Subject detail(long id) throws IOException, JSONException {
        return detail(id, null);
    }

    public static CatalogModels.Subject detail(long id, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        if (id <= 0) throw new IllegalArgumentException("subject id must be positive");
        JSONObject response = request("/v0/subjects/" + id, "GET", null,
                METADATA_TTL_MS, cancellationSignal);
        if (response.optLong("id", -1) != id)
            throw new IOException("Bangumi subject response identity mismatch");
        return toSubject(response);
    }

    public static CatalogModels.Page<CatalogModels.Episode> episodePage(long subjectId, int offset)
            throws IOException, JSONException {
        return episodePage(subjectId, offset, null);
    }

    public static CatalogModels.Page<CatalogModels.Episode> episodePage(
            long subjectId, int offset, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        if (subjectId <= 0) throw new IllegalArgumentException("subject id must be positive");
        validateOffset(offset);
        JSONObject response = request("/v0/episodes?subject_id=" + subjectId
                + "&limit=" + EPISODE_PAGE_SIZE + "&offset=" + offset,
                "GET", null, METADATA_TTL_MS, cancellationSignal);
        JSONArray items = response.getJSONArray("data");
        List<CatalogModels.Episode> result = new ArrayList<>();
        CatalogIdentity parent = CatalogIdentity.bangumiSubject(subjectId);
        for (int i = 0; i < Math.min(items.length(), EPISODE_PAGE_SIZE); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            // Do not attach a row to the requested parent if the API omitted its parent ID.
            // Bangumi subject/episode IDs are distinct namespaces and this check keeps a
            // malformed or mismatched page from silently mapping an episode to another work.
            long itemSubjectId = item.optLong("subject_id", -1);
            if (itemSubjectId != subjectId) continue;
            long id = item.optLong("id");
            if (id <= 0) continue;
            double sort = item.optDouble("sort", 0.0);
            result.add(new CatalogModels.Episode(
                    CatalogIdentity.bangumiEpisode(id), parent,
                    item.optInt("type", -1), sort,
                    item.optString("name_cn", ""), item.optString("name", ""),
                    item.optString("duration", ""), item.optString("airdate", ""),
                    item.optString("comment", ""), item.optInt("disc", 0)));
        }
        int responseOffset = response.optInt("offset", offset);
        int responseLimit = response.optInt("limit", EPISODE_PAGE_SIZE);
        long total = response.optLong("total", -1);
        boolean hasMore = total >= 0
                ? (long) responseOffset + responseLimit < total
                : items.length() >= responseLimit;
        return new CatalogModels.Page<>(result, responseOffset, responseLimit, total, hasMore);
    }

    private static void validateOffset(int offset) {
        if (offset < 0 || offset > MAX_OFFSET) throw new IllegalArgumentException("invalid page offset");
    }

    private static void addSubject(JSONObject item, List<CatalogModels.Subject> dest) {
        long id = item.optLong("id");
        if (id <= 0) return;
        dest.add(toSubject(item));
    }

    private static CatalogModels.Subject toSubject(JSONObject item) {
        long id = item.optLong("id");
        if (id <= 0) throw new IllegalArgumentException("Bangumi response missing subject ID");
        String original = item.optString("name", "");
        String chinese = item.optString("name_cn", "");
        JSONObject images = item.optJSONObject("images");
        String cover = "";
        if (images != null) {
            cover = images.optString("medium", "");
            if (cover.isEmpty()) cover = images.optString("large", "");
        }
        int episodeCount = item.optInt("total_episodes", item.optInt("eps", -1));
        return new CatalogModels.Subject(CatalogIdentity.bangumiSubject(id),
                chinese.isEmpty() ? original : chinese, original,
                item.optString("summary", ""), cover,
                item.optString("date", item.optString("air_date", "")),
                item.optString("platform", ""), item.optInt("type", -1),
                episodeCount, item.optInt("volumes", -1));
    }

    private static JSONObject request(String path, String method, JSONObject payload, long ttlMs,
                                      CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        if (cancellationSignal != null) cancellationSignal.throwIfCanceled();
        String payloadText = payload == null ? "" : payload.toString();
        String cacheKey = method + " " + path + " " + payloadText;
        String cached = getCached(cacheKey);
        if (cached != null) {
            if (cancellationSignal != null) cancellationSignal.throwIfCanceled();
            return new JSONObject(cached);
        }

        HttpURLConnection connection = (HttpURLConnection) new URL(BASE + path).openConnection();
        try {
            if (cancellationSignal != null)
                cancellationSignal.setOnCancelListener(connection::disconnect);
            if (cancellationSignal != null) cancellationSignal.throwIfCanceled();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(12000);
            connection.setRequestMethod(method);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", USER_AGENT);
            connection.setUseCaches(false);
            if (payload != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            }
            if (payload != null) {
                byte[] bytes = payloadText.getBytes(StandardCharsets.UTF_8);
                try (OutputStream out = connection.getOutputStream()) { out.write(bytes); }
            }
            if (cancellationSignal != null) cancellationSignal.throwIfCanceled();
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new CatalogHttpException(code, parseRetryAfter(connection.getHeaderField("Retry-After")));
            }
            byte[] body;
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int count, total = 0;
                while ((count = input.read(buffer)) != -1) {
                    if (cancellationSignal != null) cancellationSignal.throwIfCanceled();
                    total += count;
                    if (total > MAX_BYTES) throw new IOException("Bangumi catalog response too large");
                    out.write(buffer, 0, count);
                }
                body = out.toByteArray();
            }
            String text = new String(body, StandardCharsets.UTF_8);
            putCached(cacheKey, text, ttlMs);
            return new JSONObject(text);
        } finally {
            if (cancellationSignal != null) cancellationSignal.setOnCancelListener(null);
            connection.disconnect();
        }
    }

    private static long parseRetryAfter(String value) {
        if (value == null) return -1;
        try { return Math.max(0, Long.parseLong(value.trim())); }
        catch (NumberFormatException ignored) { return -1; }
    }

    private static String getCached(String key) {
        synchronized (CACHE) {
            CacheEntry entry = CACHE.get(key);
            if (entry == null) return null;
            if (entry.expiresAt < System.currentTimeMillis()) {
                CACHE.remove(key);
                cacheChars -= entry.body.length();
                return null;
            }
            return entry.body;
        }
    }

    private static void putCached(String key, String body, long ttlMs) {
        if (body.length() > MAX_CACHE_CHARS) return;
        synchronized (CACHE) {
            CacheEntry old = CACHE.remove(key);
            if (old != null) cacheChars -= old.body.length();
            CACHE.put(key, new CacheEntry(body, System.currentTimeMillis() + ttlMs));
            cacheChars += body.length();
            while (CACHE.size() > MAX_CACHE_ENTRIES || cacheChars > MAX_CACHE_CHARS) {
                String eldest = CACHE.keySet().iterator().next();
                CacheEntry removed = CACHE.remove(eldest);
                cacheChars -= removed.body.length();
            }
        }
    }

    private static final class CacheEntry {
        final String body;
        final long expiresAt;
        CacheEntry(String body, long expiresAt) { this.body = body; this.expiresAt = expiresAt; }
    }

    public static final class CatalogHttpException extends IOException {
        public final int statusCode;
        public final long retryAfterSeconds;

        CatalogHttpException(int statusCode, long retryAfterSeconds) {
            super("Bangumi catalog HTTP status " + statusCode
                    + (retryAfterSeconds >= 0 ? ", retry-after=" + retryAfterSeconds + "s" : ""));
            this.statusCode = statusCode;
            this.retryAfterSeconds = retryAfterSeconds;
        }
    }
}
