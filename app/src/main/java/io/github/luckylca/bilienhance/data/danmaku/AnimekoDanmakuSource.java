package io.github.luckylca.bilienhance.data.danmaku;

import android.os.CancellationSignal;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Anonymous, read-only adapter for Animeko's documented danmaku response.
 * Call from the module app process only; this client has no access to Bilibili credentials.
 */
public final class AnimekoDanmakuSource {
    private static final String BASE_URL = "https://danmaku-cn.myani.org/v1/danmaku/";
    private static final String USER_AGENT = "BiliCacheFix/1.54 (Android; anonymous danmaku read)";
    private static final int MAX_COUNT = 2000;
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;

    private AnimekoDanmakuSource() {}

    public static List<ThirdPartyDanmaku> fetch(long episodeId) throws IOException, JSONException {
        return fetch(episodeId, null);
    }

    public static List<ThirdPartyDanmaku> fetch(
            CatalogIdentity episode, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        if (episode == null || !"animeko".equals(episode.provider)
                || !"episode".equals(episode.kind) || episode.remoteId <= 0)
            throw new IllegalArgumentException("Animeko episode identity required");
        return fetch(episode.remoteId, cancellationSignal);
    }

    public static List<ThirdPartyDanmaku> fetch(long episodeId, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        return fetchWindow(episodeId, 0, -1, cancellationSignal).items;
    }

    /** Fetch one bounded time window; saturation is reported rather than silently hidden. */
    public static Window fetchWindow(long episodeId, long fromMs, long toMs,
                                     CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        if (episodeId <= 0) throw new IllegalArgumentException("episodeId must be positive");
        if (fromMs < 0 || fromMs > 24L * 60 * 60 * 1000
                || (toMs != -1 && (toMs < fromMs || toMs > 24L * 60 * 60 * 1000)))
            throw new IllegalArgumentException("invalid danmaku time window");
        if (cancellationSignal != null) cancellationSignal.throwIfCanceled();

        HttpURLConnection connection = (HttpURLConnection)
                new URL(BASE_URL + episodeId + "?maxCount=" + MAX_COUNT + "&fromTime=" + fromMs
                        + (toMs < 0 ? "" : "&toTime=" + toMs)).openConnection();
        try {
            if (cancellationSignal != null)
                cancellationSignal.setOnCancelListener(connection::disconnect);
            if (cancellationSignal != null) cancellationSignal.throwIfCanceled();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(12000);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", USER_AGENT);
            connection.setUseCaches(false);
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IOException("Animeko danmaku HTTP status " + status);
            }
            byte[] body;
            try (InputStream input = connection.getInputStream()) {
                body = readBounded(input, MAX_RESPONSE_BYTES, cancellationSignal);
            }
            return parseWindow(new String(body, java.nio.charset.StandardCharsets.UTF_8));
        } finally {
            if (cancellationSignal != null) cancellationSignal.setOnCancelListener(null);
            connection.disconnect();
        }
    }

    static List<ThirdPartyDanmaku> parse(String json) throws JSONException {
        return parseWindow(json).items;
    }

    static Window parseWindow(String json) throws JSONException {
        JSONArray items = new JSONObject(json).getJSONArray("danmakuList");
        List<ThirdPartyDanmaku> result = new ArrayList<>(Math.min(items.length(), MAX_COUNT));
        for (int index = 0; index < items.length() && index < MAX_COUNT; index++) {
            JSONObject item = items.optJSONObject(index);
            if (item == null) continue;
            JSONObject info = item.optJSONObject("danmakuInfo");
            if (info == null) continue;

            String id = item.optString("id", "");
            String senderId = item.optString("senderId", "");
            String text = info.optString("text", "").trim();
            long playTime = info.optLong("playTime", -1L);
            if (id.isEmpty() || text.isEmpty() || text.length() > 5000 || playTime < 0) continue;

            ThirdPartyDanmaku.Location location = parseLocation(info.optString("location", ""));
            if (location == null) continue;
            result.add(new ThirdPartyDanmaku(id, senderId, playTime,
                    info.optInt("color", -1), text, location));
        }
        Collections.sort(result, Comparator.comparingLong(item -> item.playTimeMillis));
        return new Window(result, items.length(), items.length() >= MAX_COUNT);
    }

    public static final class Window {
        public final List<ThirdPartyDanmaku> items;
        public final int receivedCount;
        public final boolean mayBeTruncated;
        private Window(List<ThirdPartyDanmaku> items, int receivedCount, boolean mayBeTruncated) {
            this.items = Collections.unmodifiableList(new ArrayList<>(items));
            this.receivedCount = receivedCount;
            this.mayBeTruncated = mayBeTruncated;
        }
    }

    private static ThirdPartyDanmaku.Location parseLocation(String value) {
        switch (value) {
            case "NORMAL": return ThirdPartyDanmaku.Location.NORMAL;
            case "TOP": return ThirdPartyDanmaku.Location.TOP;
            case "BOTTOM": return ThirdPartyDanmaku.Location.BOTTOM;
            default: return null;
        }
    }

    private static byte[] readBounded(InputStream input, int limit,
                                      CancellationSignal cancellationSignal) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (cancellationSignal != null) cancellationSignal.throwIfCanceled();
            total += count;
            if (total > limit) throw new IOException("Animeko danmaku response exceeds size limit");
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }
}
