package io.github.luckylca.bilienhance.data.catalog;

import android.os.CancellationSignal;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Anonymous, read-only Animeko catalog adapter; it never sends Bilibili or Animeko credentials. */
public final class AnimekoCatalogSource {
    private static final String TAG = "BiliCacheFixAnimekoCatalog";
    private static final String BASE = "https://api.animeko.org";
    private static final String USER_AGENT = "BiliCacheFix/1.32 (Android; open-source catalog integration research)";
    private static final int SEARCH_PAGE_SIZE = 20;
    // The public API accepts at most 200 items. Reserve one for the look-ahead.
    private static final int IDENTITY_SEARCH_PAGE_SIZE = 199;
    private static final int EPISODE_PAGE_SIZE = 100;
    private static final int MAX_OFFSET = 100_000;
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_CACHE_ENTRIES = 24;
    private static final long MAX_CACHE_CHARS = 512L * 1024L;
    private static final long SEARCH_TTL_MS = 2 * 60 * 1000L;
    private static final long DETAIL_TTL_MS = 15 * 60 * 1000L;
    private static final int MAX_TRANSIENT_CONNECT_RETRIES = 1;
    private static final long TRANSIENT_CONNECT_RETRY_DELAY_MS = 1000L;
    private static final Map<String, CacheEntry> CACHE = new LinkedHashMap<>(16, .75f, true);
    private static long cacheChars;

    private AnimekoCatalogSource() {}

    public static CatalogModels.Page<CatalogModels.Subject> search(
            String keyword, int offset, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        return search(keyword, offset, SEARCH_PAGE_SIZE, cancellationSignal);
    }

    /** Larger, still bounded pages for exhaustive identity matching, not UI pagination. */
    static CatalogModels.Page<CatalogModels.Subject> searchForIdentity(
            String keyword, int offset, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        return search(keyword, offset, IDENTITY_SEARCH_PAGE_SIZE, cancellationSignal);
    }

    private static CatalogModels.Page<CatalogModels.Subject> search(
            String keyword, int offset, int pageSize, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        String normalized = keyword == null ? "" : keyword.trim();
        if (normalized.isEmpty() || normalized.length() > 100)
            throw new IllegalArgumentException("keyword length must be 1–100");
        validateOffset(offset);
        boolean identityLookup = pageSize == IDENTITY_SEARCH_PAGE_SIZE;
        String path = "/v2/subjects/search?q=" + URLEncoder.encode(normalized, "UTF-8")
                + "&offset=" + offset + "&limit=" + (identityLookup ? pageSize + 1 : pageSize)
                + "&include_nsfw=exclude&sortBy=relevance";
        JSONObject response = request(path, SEARCH_TTL_MS, cancellationSignal);
        return parseSearchPage(offset, pageSize, response, identityLookup);
    }

    static CatalogModels.Page<CatalogModels.Subject> parseSearchPage(
            int offset, int pageSize, JSONObject response, boolean identityLookup)
            throws JSONException {
        JSONArray items = response.getJSONArray("items");
        int visibleCount = Math.min(items.length(), pageSize);
        List<CatalogModels.Subject> result = new ArrayList<>(visibleCount);
        for (int i = 0; i < visibleCount; i++) {
            JSONObject item = items.optJSONObject(i);
            CatalogModels.Subject subject = item == null ? null : toSearchSubject(item);
            if (subject != null) result.add(subject);
        }
        boolean hasMore = identityLookup ? items.length() > pageSize : items.length() != 0;
        return new CatalogModels.Page<>(result, offset, pageSize, -1, hasMore);
    }

    public static CatalogModels.Subject detail(
            CatalogIdentity subject, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        long id = requireAnimekoSubject(subject);
        JSONObject response = loadSubject(id, cancellationSignal);
        if (response.optLong("id", -1) != id)
            throw new IOException("Animeko subject response identity mismatch");
        return toDetailSubject(response);
    }

    public static CatalogModels.Page<CatalogModels.Episode> episodePage(
            CatalogIdentity subject, int offset, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        long subjectId = requireAnimekoSubject(subject);
        validateOffset(offset);
        JSONObject root = loadSubject(subjectId, cancellationSignal);
        long responseSubjectId = root.optLong("id", -1);
        if (responseSubjectId != subjectId)
            throw new IOException("Animeko subject response identity mismatch");
        JSONArray items = root.optJSONArray("episodes");
        if (items == null) throw new IOException("Animeko subject has no episode list");
        int start = Math.min(offset, items.length());
        int end = Math.min(items.length(), start + EPISODE_PAGE_SIZE);
        CatalogIdentity parent = CatalogIdentity.fromSource("animeko", "subject", Long.toString(subjectId));
        List<CatalogModels.Episode> result = new ArrayList<>(end - start);
        for (int i = start; i < end; i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || item.optLong("subjectId", -1) != subjectId) continue;
            long episodeId = item.optLong("episodeId", -1);
            if (episodeId <= 0) continue;
            result.add(new CatalogModels.Episode(
                    CatalogIdentity.fromSource("animeko", "episode", Long.toString(episodeId)),
                    parent,
                    episodeType(item.optString("type", "")),
                    parseSort(item.optString("sort", "0")),
                    item.optString("nameCn", ""), item.optString("name", ""),
                    item.optString("duration", ""), item.optString("airdate", ""),
                    item.optString("description", ""), item.optInt("disc", 0)));
        }
        return new CatalogModels.Page<>(result, offset, EPISODE_PAGE_SIZE, items.length());
    }

    private static JSONObject loadSubject(long subjectId, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        return request("/v2/subjects/" + subjectId, DETAIL_TTL_MS, cancellationSignal);
    }

    static int localEpisodeNumber(CatalogModels.Episode episode, CancellationSignal signal)
            throws IOException, JSONException {
        long subjectId = requireAnimekoSubject(episode.subjectIdentity);
        JSONObject root = loadSubject(subjectId, signal);
        JSONArray items = root.optJSONArray("episodes");
        if (root.optLong("id", -1) != subjectId || items == null) return 0;
        int matched = 0;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || item.optLong("subjectId", -1) != subjectId
                    || !"MAIN".equals(item.optString("type"))
                    || !episode.identity.remoteKey.equals(item.optString("episodeId"))) continue;
            int number = item.optInt("ep", 0);
            if (number < 1 || number > 9999) return 0;
            if (matched != 0) return 0;
            matched = number;
        }
        if (matched == 0) return 0;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || item.optLong("subjectId", -1) != subjectId
                    || !"MAIN".equals(item.optString("type"))
                    || episode.identity.remoteKey.equals(item.optString("episodeId"))) continue;
            if (item.optInt("ep", 0) == matched) return 0;
        }
        return matched;
    }

    static io.github.luckylca.bilienhance.data.media.SourceEpisodeRequest sourceRequest(
            CatalogModels.Subject subject, CatalogModels.Episode episode,
            List<CatalogModels.Episode> episodes, CancellationSignal signal)
            throws IOException, JSONException {
        JSONObject root = loadSubject(requireAnimekoSubject(subject.identity), signal);
        java.util.Set<String> aliases = new java.util.LinkedHashSet<>();
        if (!subject.title.isEmpty()) aliases.add(subject.title);
        if (!subject.originalTitle.isEmpty()) aliases.add(subject.originalTitle);
        addBtAliases(subject.identity, aliases, signal);
        JSONObject relations = root.optJSONObject("relations");
        JSONArray series = relations == null ? null : relations.optJSONArray("seriesMainSubjectIds");
        boolean firstSeason = series != null && series.length() > 1
                && series.optLong(0, -1) == subject.identity.remoteId;
        Set<String> seriesNames = new java.util.LinkedHashSet<>();
        if (relations != null) {
            JSONArray names = relations.optJSONArray("seriesMainSubjectNames");
            if (names != null) for (int index = 0; index < names.length();
                    index++) {
                String name = names.optString(index, "").trim();
                if (!name.isEmpty()) seriesNames.add(name);
            }
        }
        java.util.Map<String, Integer> localNumbers = new java.util.HashMap<>();
        JSONArray rows = root.optJSONArray("episodes");
        if (rows != null) for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || row.optLong("subjectId", -1) != subject.identity.remoteId
                    || !"MAIN".equals(row.optString("type"))) continue;
            int number = row.optInt("ep", 0);
            if (number > 0) localNumbers.put(row.optString("episodeId"), number);
        }
        return new io.github.luckylca.bilienhance.data.media.SourceEpisodeRequest(subject, episode,
                localEpisodeNumber(episode, signal), episodes, localNumbers, aliases, firstSeason,
                seriesNames,
                io.github.luckylca.bilienhance.data.media.AnimekoSplitSeason.fromCatalog(
                        relations == null ? null : relations.optJSONObject("splitSeason"),
                        subject.identity.remoteId), seriesNames);
    }

    static void addBtAliases(CatalogIdentity subject, java.util.Set<String> titles,
            CancellationSignal signal) throws IOException, JSONException {
        long id = requireAnimekoSubject(subject);
        JSONObject detail = loadSubject(id, signal);
        if (detail.optLong("id", -1) != id) return;
        JSONArray aliases = detail.optJSONArray("aliases");
        if (aliases == null) return;
        for (int i = 0; i < aliases.length(); i++) {
            String alias = aliases.optString(i, "").trim();
            if (!alias.isEmpty()) titles.add(alias);
        }
    }

    private static long requireAnimekoSubject(CatalogIdentity identity) {
        if (identity == null || !"animeko".equals(identity.provider)
                || !"subject".equals(identity.kind) || identity.remoteId <= 0)
            throw new IllegalArgumentException("Animeko subject identity required");
        return identity.remoteId;
    }

    private static CatalogModels.Subject toSearchSubject(JSONObject item) {
        long id = item.optLong("id", -1);
        if (id <= 0) return null;
        String original = item.optString("name", "");
        String chinese = item.optString("nameCn", "");
        return new CatalogModels.Subject(
                CatalogIdentity.fromSource("animeko", "subject", Long.toString(id)),
                chinese.isEmpty() ? original : chinese, original,
                item.optString("summary", ""), item.optString("imageLarge", ""),
                item.optString("airDate", ""), "", 2,
                item.optInt("mainEpisodeCount", -1), -1);
    }

    private static CatalogModels.Subject toDetailSubject(JSONObject item) throws IOException {
        long id = item.optLong("id", -1);
        if (id <= 0) throw new IOException("Animeko subject response missing ID");
        String type = item.optString("type", "");
        if (!"ANIME".equalsIgnoreCase(type))
            throw new IOException("Animeko returned unsupported subject type");
        String original = item.optString("name", "");
        String chinese = item.optString("nameCn", "");
        JSONArray episodes = item.optJSONArray("episodes");
        int episodeCount = episodes == null ? -1 : episodes.length();
        CatalogIdentity identity = CatalogIdentity.fromSource("animeko", "subject", Long.toString(id));
        return new CatalogModels.Subject(
                identity,
                chinese.isEmpty() ? original : chinese, original,
                item.optString("summary", ""), item.optString("imageLarge", ""), "",
                item.optString("airDate", ""), item.optString("platform", ""),
                2, episodeCount, -1);
    }

    private static int episodeType(String type) {
        if ("MAIN".equalsIgnoreCase(type)) return 0;
        if ("SPECIAL".equalsIgnoreCase(type)) return 1;
        if ("OP".equalsIgnoreCase(type)) return 2;
        if ("ED".equalsIgnoreCase(type)) return 3;
        if ("TRAILER".equalsIgnoreCase(type)) return 4;
        if ("MAD".equalsIgnoreCase(type)) return 5;
        if ("OTHER".equalsIgnoreCase(type)) return 6;
        return -1;
    }

    private static double parseSort(String value) {
        try { return Double.parseDouble(value); }
        catch (NumberFormatException ignored) { return 0.0; }
    }

    private static void validateOffset(int offset) {
        if (offset < 0 || offset > MAX_OFFSET) throw new IllegalArgumentException("invalid page offset");
    }

    private static JSONObject request(String path, long ttlMs, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        return new JSONObject(requestBody(path, ttlMs, cancellationSignal));
    }

    static ProfileDocument profileDocument(CatalogIdentity identity, String section,
            CancellationSignal signal) throws IOException, JSONException {
        long id = requireAnimekoSubject(identity);
        String base = "/v2/subjects/" + id;
        switch (section) {
            case "overview":
                JSONObject subject = loadSubject(id, signal);
                if (subject.optLong("id", -1) != id
                        || !"ANIME".equals(subject.optString("type")))
                    throw new IOException("Animeko profile identity mismatch");
                return new ProfileDocument(subject, null);
            case "characters":
                return new ProfileDocument(null, new JSONArray(requestBody(
                        base + "/characters?withActors=true", DETAIL_TTL_MS, signal)));
            case "staff":
            case "related-subjects":
                return new ProfileDocument(null, new JSONArray(requestBody(
                        base + "/" + section, DETAIL_TTL_MS, signal)));
            case "relation-graph":
                JSONObject graph = request(base + "/relation-graph", DETAIL_TTL_MS, signal);
                if (graph.optLong("subjectId", -1) != id)
                    throw new IOException("Animeko relation graph identity mismatch");
                return new ProfileDocument(graph, null);
            default:
                throw new IllegalArgumentException("unsupported Animeko profile section");
        }
    }

    static final class ProfileDocument {
        final JSONObject object;
        final JSONArray array;

        ProfileDocument(JSONObject object, JSONArray array) {
            this.object = object;
            this.array = array;
        }
    }

    private static String requestBody(String path, long ttlMs, CancellationSignal cancellationSignal)
            throws IOException {
        if (cancellationSignal != null) cancellationSignal.throwIfCanceled();
        String cacheKey = "GET " + path;
        String cached = getCached(cacheKey);
        if (cached != null) {
            if (cancellationSignal != null) cancellationSignal.throwIfCanceled();
            return cached;
        }

        for (int attempt = 0; ; attempt++) {
            if (cancellationSignal != null) cancellationSignal.throwIfCanceled();
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(BASE + path).openConnection();
                if (cancellationSignal != null)
                    cancellationSignal.setOnCancelListener(connection::disconnect);
                if (cancellationSignal != null) cancellationSignal.throwIfCanceled();
                connection.setConnectTimeout(30000);
                connection.setReadTimeout(30000);
                connection.setRequestMethod("GET");
                connection.setRequestProperty("Accept", "application/json");
                connection.setRequestProperty("User-Agent", USER_AGENT);
                connection.setUseCaches(false);
                int code = connection.getResponseCode();
                if (code < 200 || code >= 300) throw new CatalogHttpException(code);
                byte[] body;
                try (InputStream input = connection.getInputStream()) {
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    byte[] buffer = new byte[8192];
                    int count, total = 0;
                    while ((count = input.read(buffer)) != -1) {
                        if (cancellationSignal != null) cancellationSignal.throwIfCanceled();
                        total += count;
                        if (total > MAX_BYTES)
                            throw new IOException("Animeko catalog response too large");
                        output.write(buffer, 0, count);
                    }
                    body = output.toByteArray();
                }
                String text = new String(body, StandardCharsets.UTF_8);
                putCached(cacheKey, text, ttlMs);
                return text;
            } catch (IOException failure) {
                if (attempt >= MAX_TRANSIENT_CONNECT_RETRIES
                        || !isRetryableConnectFailure(failure)) throw failure;
                if (cancellationSignal != null) cancellationSignal.throwIfCanceled();
                Log.w(TAG, "catalogRetry operation=read error="
                        + firstRetryableCause(failure).getClass().getSimpleName());
                try {
                    Thread.sleep(TRANSIENT_CONNECT_RETRY_DELAY_MS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Animeko catalog retry interrupted", interrupted);
                }
            } finally {
                if (cancellationSignal != null)
                    cancellationSignal.setOnCancelListener(null);
                if (connection != null) connection.disconnect();
            }
        }
    }

    static boolean isRetryableConnectFailure(IOException failure) {
        return firstRetryableCause(failure) != null;
    }

    private static Throwable firstRetryableCause(IOException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof UnknownHostException || cause instanceof ConnectException
                    || cause instanceof NoRouteToHostException || cause instanceof java.net.SocketTimeoutException
                    || cause instanceof java.net.SocketException || cause instanceof javax.net.ssl.SSLException
                    || cause instanceof java.io.EOFException) return cause;
        }
        return null;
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
        CatalogHttpException(int statusCode) {
            super("Animeko catalog HTTP status " + statusCode);
            this.statusCode = statusCode;
        }
    }
}
