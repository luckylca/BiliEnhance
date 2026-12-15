package io.github.luckylca.bilienhance.data.comments;

import android.os.CancellationSignal;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Read-only client for Animeko's aggregated review and episode comment endpoints. */
public final class AnimekoCommentsSource {
    public static final int PAGE_SIZE = 20;
    private static final int MAX_BYTES = 1024 * 1024;
    private static final String API = "https://api.animeko.org";
    private static final String MIRROR = "https://danmaku-cn.myani.org";
    private static final Pattern BBCODE = Pattern.compile(
            "(?i)\\[/?(?:b|i|u|s|quote|spoiler|color|size|url|img|code|mask)(?:=[^]\\r\\n]{0,300})?]");
    private static final Pattern EMBEDDED_IMAGE = Pattern.compile("(?is)\\[img(?:=[^]]{0,300})?].*?\\[/img]");

    private AnimekoCommentsSource() {}

    public static Page reviews(long subjectId, int page, CancellationSignal signal) throws IOException {
        int offset = (page - 1) * PAGE_SIZE;
        return parse(get("/v2/subjects/" + subjectId + "/reviews?offset=" + offset
                + "&limit=" + PAGE_SIZE, signal), subjectId, false, offset);
    }

    public static Page episodeComments(long episodeId, String cursor, CancellationSignal signal)
            throws IOException {
        String path = "/v2/episodes/" + episodeId + "/comments?limit=" + PAGE_SIZE + "&includeBangumi=true";
        return parse(get(withCursor(path, cursor), signal), episodeId, true, 0);
    }

    public static Page episodeReplies(long episodeId, String parent, String cursor,
            CancellationSignal signal) throws IOException {
        String source;
        String rawId;
        if (parent.startsWith("animeko:comment:bangumi:bangumi:")) {
            source = "bangumi";
            rawId = parent.substring("animeko:comment:bangumi:".length());
        } else if (parent.startsWith("animeko:comment:animeko:ani:")) {
            source = "animeko";
            rawId = parent.substring("animeko:comment:animeko:".length());
        } else {
            throw new IOException("invalid Animeko root comment");
        }
        if (!rawId.matches("[A-Za-z0-9:_-]{1,120}")) throw new IOException("invalid Animeko root comment");
        String path = "/v2/episodes/" + episodeId + "/comments/" + rawId + "/replies?limit=" + PAGE_SIZE;
        return parse(get(withCursor(path, cursor), signal), episodeId, true, 0, source);
    }

    private static String withCursor(String path, String cursor) throws IOException {
        if (cursor != null && !cursor.isEmpty()) {
            if (!validCursor(cursor)) throw new IOException("invalid Animeko comment cursor");
            return path + "&after=" + URLEncoder.encode(cursor, "UTF-8");
        }
        return path;
    }

    private static JSONObject get(String path, CancellationSignal signal) throws IOException {
        try {
            return getFrom(API + path, signal);
        } catch (IOException unavailable) {
            if (signal != null) signal.throwIfCanceled();
            return getFrom(MIRROR + path, signal);
        }
    }

    private static JSONObject getFrom(String url, CancellationSignal signal) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(4_000);
        connection.setReadTimeout(6_000);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("User-Agent", "BiliCacheFix (read-only Animeko comments)");
        if (signal != null) signal.setOnCancelListener(connection::disconnect);
        try {
            if (signal != null) signal.throwIfCanceled();
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("Animeko comments HTTP " + status);
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (signal != null) signal.throwIfCanceled();
                    if (output.size() + count > MAX_BYTES) throw new IOException("Animeko comments response too large");
                    output.write(buffer, 0, count);
                }
                return new JSONObject(new String(output.toByteArray(), StandardCharsets.UTF_8));
            }
        } catch (JSONException invalid) {
            throw new IOException("invalid Animeko comment JSON", invalid);
        } finally {
            if (signal != null) signal.setOnCancelListener(null);
            connection.disconnect();
        }
    }

    static Page parse(JSONObject root, long id, boolean episode, int offset) throws IOException {
        return parse(root, id, episode, offset, "");
    }

    private static Page parse(JSONObject root, long id, boolean episode, int offset,
            String inheritedSource) throws IOException {
        JSONArray items = root.optJSONArray("items");
        // Bangumi threads return their entire reply list in one response.
        int limit = "bangumi".equals(inheritedSource) ? 100 : PAGE_SIZE;
        if (items == null || items.length() > limit) throw new IOException("invalid Animeko comment page");
        List<Row> rows = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String scope = episode ? "episodeId" : "subjectId";
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || item.optLong(scope) != id) continue;
            String source = inheritedSource.isEmpty() ? item.optString("source") : inheritedSource;
            String rowId = item.optString("id");
            if (!("animeko".equals(source) || "bangumi".equals(source))
                    || !rowId.matches("[A-Za-z0-9:_-]{1,120}")) continue;
            String key = "animeko:" + (episode ? "comment:" : "review:") + source + ":" + rowId;
            String body = plainText(item.optString("contentBbcode"));
            if (body.isEmpty() || !seen.add(key)) continue;
            JSONObject author = item.optJSONObject("author");
            String name = author == null ? "" : plainText(author.optString("nickname"));
            String avatar = author == null ? "" : author.optString("avatarUrl");
            long time = episode ? Math.max(0, item.optLong("createdAtMillis") / 1000)
                    : epochSeconds(item.optString("updatedAt"));
            rows.add(new Row(key, "bangumi".equals(source) ? "Bangumi" : "Animeko",
                    name.length() > 80 ? name.substring(0, 80) : name, avatar, body,
                    Math.min(10, Math.max(0, item.optInt("rating"))) * 10,
                    Math.max(0, item.optInt("likeCount")), time,
                    inheritedSource.isEmpty() ? Math.max(0, item.optInt("replyCount")) : 0));
        }
        String cursor = episode ? root.optString("nextCursor", "") : "";
        if ("null".equals(cursor)) cursor = "";
        if (!cursor.isEmpty() && !validCursor(cursor)) throw new IOException("invalid Animeko comment cursor");
        boolean more = episode ? !cursor.isEmpty()
                : items.length() > 0 && offset + items.length() < root.optInt("total");
        return new Page(rows, more, cursor, episode && root.optBoolean("bangumiUnavailable"));
    }

    private static boolean validCursor(String cursor) {
        return cursor.length() <= 1024 && cursor.matches("[\\x21-\\x7e]+");
    }

    private static String plainText(String text) {
        String bounded = text.length() <= 12000 ? text : text.substring(0, 12000);
        return AniListReviewsSource.sanitizeReviewText(
                BBCODE.matcher(EMBEDDED_IMAGE.matcher(bounded).replaceAll("")).replaceAll(""));
    }

    private static long epochSeconds(String value) {
        try {
            return Math.max(0, Instant.parse(value).getEpochSecond());
        } catch (DateTimeParseException invalid) {
            return 0;
        }
    }

    static boolean isAllowedAvatarUrl(String value) {
        try {
            URI uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && "static.myani.org".equalsIgnoreCase(uri.getHost())
                    && uri.getUserInfo() == null && uri.getPort() == -1 && uri.getFragment() == null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    public static final class Page {
        public final List<Row> rows;
        public final boolean hasMore;
        public final String nextCursor;
        public final boolean bangumiUnavailable;

        Page(List<Row> rows, boolean hasMore, String nextCursor, boolean bangumiUnavailable) {
            this.rows = rows;
            this.hasMore = hasMore;
            this.nextCursor = nextCursor;
            this.bangumiUnavailable = bangumiUnavailable;
        }
    }

    public static final class Row {
        public final String id, sourceName, author, avatar, body;
        public final int rating, likes;
        public final int replyCount;
        public final long timestamp;

        Row(String id, String sourceName, String author, String avatar, String body,
                int rating, int likes, long timestamp, int replyCount) {
            this.id = id;
            this.sourceName = sourceName;
            this.author = author;
            this.avatar = avatar;
            this.body = body;
            this.rating = rating;
            this.likes = likes;
            this.timestamp = timestamp;
            this.replyCount = replyCount;
        }
    }
}
