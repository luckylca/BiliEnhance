package io.github.luckylca.bilienhance.data.comments;

import android.os.CancellationSignal;
import android.util.Log;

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
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Anonymous, read-only Kitsu media-reaction access for an exactly mapped anime. */
public final class KitsuMediaReactionsSource {
    private static final String TAG = "BiliCacheFixPublicReview";
    private static final String API = "https://kitsu.io/api/edge";
    private static final String USER_AGENT = "BiliCacheFix/1.249 (read-only public review adapter)";
    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int READ_TIMEOUT_MS = 12_000;
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_PAGE_SIZE = 20;

    private KitsuMediaReactionsSource() {}

    public static MediaMatch findExactAnime(List<String> catalogTitles, int catalogYear,
                                             CancellationSignal signal) throws IOException {
        LinkedHashSet<String> queries = new LinkedHashSet<>();
        if (catalogTitles != null) {
            for (String title : catalogTitles) {
                if (title != null && !title.trim().isEmpty()) queries.add(title.trim());
                if (queries.size() >= 3) break;
            }
        }
        if (queries.isEmpty()) throw new IOException("Kitsu catalog title missing");

        LinkedHashMap<String, MediaMatch> exact = new LinkedHashMap<>();
        for (String query : queries) {
            throwIfCanceled(signal);
            JSONObject root = get("/anime?filter%5Btext%5D=" + encode(query)
                    + "&page%5Blimit%5D=20&page%5Boffset%5D=0", signal);
            JSONArray rows = root.optJSONArray("data");
            if (rows == null) continue;
            for (int i = 0; i < rows.length(); i++) {
                MediaMatch candidate = parseMedia(rows.optJSONObject(i));
                if (candidate == null || !titleMatches(catalogTitles, candidate.titles)
                        || !yearMatches(catalogYear, candidate.year)) continue;
                exact.put(candidate.id, candidate);
                if (exact.size() > 1)
                    throw new IOException("ambiguous exact Kitsu anime mapping");
            }
        }
        if (exact.size() != 1) throw new IOException("no unique exact Kitsu anime mapping");
        return exact.values().iterator().next();
    }

    public static ReviewPage mediaReactions(MediaMatch match, int page,
            CancellationSignal signal) throws IOException {
        if (match == null || !isNumericId(match.id))
            throw new IOException("Kitsu anime identity missing");
        if (page < 1 || page > 100) throw new IOException("Kitsu review page out of range");
        int offset = (page - 1) * MAX_PAGE_SIZE;
        JSONObject root = get("/media-reactions?filter%5BanimeId%5D=" + match.id
                + "&page%5Blimit%5D=" + MAX_PAGE_SIZE + "&page%5Boffset%5D=" + offset
                + "&include=user%2Canime", signal);
        JSONArray rows = root.optJSONArray("data");
        if (rows == null) throw new IOException("Kitsu media-reactions list missing");

        Map<String, JSONObject> users = includedUsers(root.optJSONArray("included"));
        ArrayList<Review> reviews = new ArrayList<>();
        int exactIdentityRows = 0;
        int mismatchedIdentityRows = 0;
        int unmappedRows = 0;
        for (int i = 0; i < rows.length() && reviews.size() < MAX_PAGE_SIZE; i++) {
            JSONObject row = rows.optJSONObject(i);
            JSONObject relationships = row == null ? null : row.optJSONObject("relationships");
            JSONObject anime = relationships == null ? null : relationships.optJSONObject("anime");
            JSONObject animeData = anime == null ? null : anime.optJSONObject("data");
            if (animeData == null) unmappedRows++;
            else if (match.id.equals(animeData.optString("id", ""))) exactIdentityRows++;
            else mismatchedIdentityRows++;
            Review review = parseReaction(row, match, users);
            if (review != null) reviews.add(review);
        }
        Log.i(TAG, "kitsuReviewPageParsed page=" + page + " responseRows=" + rows.length()
                + " exactIdentityRows=" + exactIdentityRows
                + " mismatchedIdentityRows=" + mismatchedIdentityRows
                + " unmappedRows=" + unmappedRows + " renderableRows=" + reviews.size());
        JSONObject links = root.optJSONObject("links");
        return new ReviewPage(match, reviews,
                links != null && hasSafeNextLink(links.optString("next", "")), page);
    }

    static MediaMatch parseMedia(JSONObject row) {
        if (row == null || !"anime".equals(row.optString("type", ""))) return null;
        String id = row.optString("id", "");
        if (!isNumericId(id)) return null;
        JSONObject attributes = row.optJSONObject("attributes");
        if (attributes == null) return null;
        ArrayList<String> titles = new ArrayList<>();
        addTitle(titles, attributes.optString("canonicalTitle", ""));
        JSONObject localized = attributes.optJSONObject("titles");
        if (localized != null) {
            JSONArray names = localized.names();
            for (int i = 0; names != null && i < names.length() && titles.size() < 40; i++)
                addTitle(titles, localized.optString(names.optString(i), ""));
        }
        JSONArray synonyms = attributes.optJSONArray("abbreviatedTitles");
        for (int i = 0; synonyms != null && i < synonyms.length() && titles.size() < 48; i++)
            addTitle(titles, synonyms.optString(i, ""));
        if (titles.isEmpty()) return null;
        int year = parseYear(attributes.optString("startDate", ""));
        String slug = attributes.optString("slug", "");
        String url = slug.matches("[A-Za-z0-9-]{1,128}")
                ? "https://kitsu.app/anime/" + slug : "https://kitsu.app/";
        return new MediaMatch(id, titles, year, url);
    }

    static Review parseReaction(JSONObject row, MediaMatch match,
                                Map<String, JSONObject> users) throws IOException {
        if (row == null || !"mediaReactions".equals(row.optString("type", ""))) return null;
        String id = row.optString("id", "");
        if (!isNumericId(id)) return null;
        JSONObject relationships = row.optJSONObject("relationships");
        JSONObject anime = relationships == null ? null : relationships.optJSONObject("anime");
        JSONObject animeData = anime == null ? null : anime.optJSONObject("data");
        if (animeData == null || !match.id.equals(animeData.optString("id", "")))
            return null;
        JSONObject attributes = row.optJSONObject("attributes");
        if (attributes == null) return null;
        String text = AniListReviewsSource.sanitizeReviewText(
                attributes.optString("reaction", ""));
        if (text.isEmpty()) return null;

        JSONObject userRelationship = relationships.optJSONObject("user");
        JSONObject userData = userRelationship == null ? null : userRelationship.optJSONObject("data");
        JSONObject user = userData == null ? null
                : users.get(userData.optString("type", "") + ":" + userData.optString("id", ""));
        JSONObject userAttributes = user == null ? null : user.optJSONObject("attributes");
        String authorName = userAttributes == null ? "匿名用户"
                : safeAuthor(userAttributes.optString("name", ""));
        JSONObject avatar = userAttributes == null ? null
                : userAttributes.optJSONObject("avatar");
        String avatarUrl = avatar == null ? "" : avatar.optString("large", "");
        if (!AniListReviewsSource.isAllowedAvatarUrl(avatarUrl)) avatarUrl = "";
        return new Review("kitsu:media-reaction:" + id, authorName, avatarUrl, text,
                attributes.optInt("upVotesCount", 0), parseCreatedAt(
                        attributes.optString("createdAt", "")));
    }

    static boolean titleMatches(List<String> catalogTitles, List<String> sourceTitles) {
        return AniListReviewsSource.titleMatches(catalogTitles, sourceTitles);
    }

    static boolean yearMatches(int catalogYear, int sourceYear) {
        return AniListReviewsSource.yearMatches(catalogYear, sourceYear);
    }

    public static boolean isAllowedAvatarUrl(String value) {
        if (value == null || value.length() > 512) return false;
        try {
            URI uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && "media.kitsu.app".equalsIgnoreCase(uri.getHost())
                    && (uri.getPort() == -1 || uri.getPort() == 443)
                    && uri.getUserInfo() == null && uri.getQuery() == null
                    && uri.getFragment() == null
                    && uri.getPath().matches("/user/[0-9]{1,12}/avatar/"
                            + "[A-Za-z0-9._-]{1,160}");
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    public static String safeFailureReason(IOException error) {
        if (error == null) return "io_error";
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 4) {
            String type = current.getClass().getSimpleName();
            if ("SocketTimeoutException".equals(type)) return "network_timeout";
            if ("UnknownHostException".equals(type) || "GaiException".equals(type))
                return "network_dns";
            if ("ConnectException".equals(type)) return "network_connect";
            if ("NoRouteToHostException".equals(type)) return "network_route";
            if ("SSLHandshakeException".equals(type)) return "network_tls";
            if ("SocketException".equals(type)) return "network_socket";
            current = current.getCause();
        }
        String message = error.getMessage();
        String prefix = "Kitsu API HTTP ";
        if (message != null && message.startsWith(prefix)) {
            String status = message.substring(prefix.length()).trim();
            if (status.matches("[1-5][0-9]{2}")) return "http_" + status;
        }
        if ("no unique exact Kitsu anime mapping".equals(message))
            return "exact_media_match_missing";
        if ("ambiguous exact Kitsu anime mapping".equals(message))
            return "ambiguous_media_match";
        if ("Kitsu media-reaction identity mismatch".equals(message))
            return "review_identity_mismatch";
        if ("Kitsu request cancelled".equals(message)) return "cancelled";
        if ("Kitsu request interrupted".equals(message)) return "interrupted";
        if ("Kitsu review page out of range".equals(message)) return "page_out_of_range";
        if ("invalid Kitsu JSON response".equals(message)) return "invalid_json";
        if ("Kitsu response exceeds byte limit".equals(message)) return "response_too_large";
        return "io_error";
    }

    private static JSONObject get(String path, CancellationSignal signal) throws IOException {
        throwIfCanceled(signal);
        HttpURLConnection connection = (HttpURLConnection) new URL(API + path).openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestMethod("GET");
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept", "application/vnd.api+json");
            connection.setRequestProperty("User-Agent", USER_AGENT);
            if (signal != null) signal.setOnCancelListener(connection::disconnect);
            throwIfCanceled(signal);
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300)
                throw new IOException("Kitsu API HTTP " + status);
            long length = connection.getContentLengthLong();
            if (length > MAX_RESPONSE_BYTES)
                throw new IOException("Kitsu response exceeds byte limit");
            byte[] response = readBounded(connection.getInputStream(), signal);
            try { return new JSONObject(new String(response, StandardCharsets.UTF_8)); }
            catch (JSONException error) {
                throw new IOException("invalid Kitsu JSON response", error);
            }
        } finally {
            if (signal != null) signal.setOnCancelListener(null);
            connection.disconnect();
        }
    }

    private static byte[] readBounded(InputStream input, CancellationSignal signal)
            throws IOException {
        try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                throwIfCanceled(signal);
                if (output.size() + count > MAX_RESPONSE_BYTES)
                    throw new IOException("Kitsu response exceeds byte limit");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static Map<String, JSONObject> includedUsers(JSONArray included) {
        LinkedHashMap<String, JSONObject> users = new LinkedHashMap<>();
        for (int i = 0; included != null && i < included.length(); i++) {
            JSONObject item = included.optJSONObject(i);
            if (item == null || !"users".equals(item.optString("type", ""))) continue;
            String id = item.optString("id", "");
            if (isNumericId(id)) users.put("users:" + id, item);
        }
        return users;
    }

    private static boolean hasSafeNextLink(String value) {
        if (value == null || value.isEmpty() || value.length() > 2048) return false;
        try {
            URI uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && "kitsu.io".equalsIgnoreCase(uri.getHost())
                    && (uri.getPort() == -1 || uri.getPort() == 443)
                    && "/api/edge/media-reactions".equals(uri.getPath())
                    && uri.getUserInfo() == null && uri.getFragment() == null;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private static long parseCreatedAt(String value) {
        try { return Instant.parse(value).getEpochSecond(); }
        catch (RuntimeException error) { return 0L; }
    }

    private static String safeAuthor(String value) {
        if (value == null || value.isEmpty()) return "匿名用户";
        StringBuilder output = new StringBuilder(Math.min(80, value.length()));
        for (int i = 0; i < value.length() && output.length() < 80; i++) {
            char c = value.charAt(i);
            if (!Character.isISOControl(c)) output.append(c);
        }
        String result = output.toString().trim();
        return result.isEmpty() ? "匿名用户" : result;
    }

    private static int parseYear(String date) {
        if (date == null || date.length() < 4) return 0;
        try {
            int year = Integer.parseInt(date.substring(0, 4));
            return year >= 1900 && year <= 2200 ? year : 0;
        } catch (NumberFormatException error) { return 0; }
    }

    private static void addTitle(List<String> titles, String value) {
        if (value != null && !value.trim().isEmpty() && titles.size() < 48
                && !titles.contains(value.trim())) titles.add(value.trim());
    }

    private static boolean isNumericId(String value) {
        return value != null && value.matches("[1-9][0-9]{0,17}");
    }

    private static String encode(String value) {
        try { return URLEncoder.encode(value, "UTF-8").replace("+", "%20"); }
        catch (java.io.UnsupportedEncodingException impossible) {
            throw new IllegalStateException("UTF-8 unavailable", impossible);
        }
    }

    private static void throwIfCanceled(CancellationSignal signal) throws IOException {
        if (signal != null && signal.isCanceled()) throw new IOException("Kitsu request cancelled");
    }

    public static final class MediaMatch {
        public final String id;
        public final List<String> titles;
        public final int year;
        public final String url;

        private MediaMatch(String id, List<String> titles, int year, String url) {
            this.id = id;
            this.titles = Collections.unmodifiableList(new ArrayList<>(titles));
            this.year = year;
            this.url = url;
        }
    }

    public static final class Review {
        public final String id;
        public final String authorName;
        public final String avatarUrl;
        public final String body;
        public final int likes;
        public final long createdAt;

        private Review(String id, String authorName, String avatarUrl, String body,
                       int likes, long createdAt) {
            this.id = id;
            this.authorName = authorName;
            this.avatarUrl = avatarUrl;
            this.body = body;
            this.likes = likes;
            this.createdAt = createdAt;
        }
    }

    public static final class ReviewPage {
        public final MediaMatch media;
        public final List<Review> reviews;
        public final boolean hasMore;
        public final int page;

        private ReviewPage(MediaMatch media, List<Review> reviews, boolean hasMore, int page) {
            this.media = media;
            this.reviews = Collections.unmodifiableList(new ArrayList<>(reviews));
            this.hasMore = hasMore;
            this.page = page;
        }
    }
}
