package io.github.luckylca.bilienhance.data.comments;

import android.os.CancellationSignal;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Read-only, anonymous AniList review access for an exactly mapped anime. */
public final class AniListReviewsSource {
    private static final String ENDPOINT = "https://graphql.anilist.co";
    private static final String USER_AGENT = "BiliCacheFix/1.78 (read-only anime review adapter)";
    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int READ_TIMEOUT_MS = 12_000;
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_PAGE_SIZE = 20;
    private static final int MAX_BODY_CHARS = 3_000;
    private static final Map<String, RateLimiter> RATE_LIMITERS = new ConcurrentHashMap<>();
    private static final Pattern HTML_TAG = Pattern.compile("(?is)<[^>]{0,2048}>");
    private static final Pattern MARKDOWN_IMAGE = Pattern.compile("!\\[([^\\]]*)\\]\\([^)]{0,2048}\\)");
    private static final Pattern MARKDOWN_LINK = Pattern.compile("\\[([^\\]]+)\\]\\([^)]{0,2048}\\)");
    private static final Pattern RAW_WEB_LINK = Pattern.compile("(?i)\\b(?:https?://|www\\.)\\S+");
    private static final Pattern HTML_ENTITY = Pattern.compile(
            "&(#x[0-9a-fA-F]{1,6}|#\\d{1,7}|amp|lt|gt|quot|apos|nbsp);",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}&&[^\\n\\t]]");

    private static final String SEARCH_QUERY = "query BcfAnimeSearch($search: String!) {"
            + " Page(page: 1, perPage: 20) { media(search: $search, type: ANIME) {"
            + " id siteUrl seasonYear format synonyms averageScore"
            + " title { romaji english native userPreferred }"
            + " startDate { year }"
            + " } } }";
    private static final String RECOMMENDATIONS_QUERY =
            "query BcfAnimeRecommendations($id: Int!) {"
            + " Media(id: $id, type: ANIME) { id"
            + " recommendations(perPage: 12, sort: RATING_DESC) {"
            + " nodes { rating mediaRecommendation { id averageScore siteUrl"
            + " title { romaji english native userPreferred } } } } } }";
    private static final String REVIEWS_QUERY = "query BcfAnimeReviews($id: Int!, $page: Int!, $perPage: Int!) {"
            + " Media(id: $id, type: ANIME) { id siteUrl"
            + " reviews(page: $page, perPage: $perPage) {"
            + " nodes { id summary body rating score siteUrl createdAt"
            + " user { id name siteUrl avatar { large } }"
            + " } pageInfo { hasNextPage }"
            + " } } }";

    private AniListReviewsSource() {}

    public static MediaMatch findExactAnime(List<String> catalogTitles, int catalogYear,
                                             CancellationSignal signal) throws IOException {
        LinkedHashSet<String> queries = new LinkedHashSet<>();
        if (catalogTitles != null) {
            for (String title : catalogTitles) {
                if (title != null && !title.trim().isEmpty()) queries.add(title.trim());
                if (queries.size() >= 3) break;
            }
        }
        if (queries.isEmpty()) throw new IOException("catalog title is missing");

        LinkedHashMap<Integer, MediaMatch> exact = new LinkedHashMap<>();
        for (String query : queries) {
            throwIfCanceled(signal);
            JSONObject variables = new JSONObject();
            put(variables, "search", query);
            JSONObject root = execute(SEARCH_QUERY, variables, signal);
            JSONObject page = objectAt(root, "data", "Page");
            JSONArray media = page.optJSONArray("media");
            if (media == null) continue;
            for (int i = 0; i < media.length(); i++) {
                JSONObject candidate = media.optJSONObject(i);
                if (candidate == null) continue;
                MediaMatch parsed = parseMedia(candidate);
                if (parsed == null || !titleMatches(catalogTitles, parsed.titles)) continue;
                if (!yearMatches(catalogYear, parsed.year)) continue;
                exact.put(parsed.id, parsed);
                if (exact.size() > 1)
                    throw new IOException("ambiguous exact AniList title mapping");
            }
        }
        if (exact.size() != 1) throw new IOException("no unique exact AniList anime mapping");
        return exact.values().iterator().next();
    }

    public static ReviewPage reviews(MediaMatch match, int page, CancellationSignal signal)
            throws IOException {
        if (match == null || match.id <= 0) throw new IOException("AniList media identity missing");
        if (page < 1 || page > 100) throw new IOException("AniList review page out of range");
        JSONObject variables = new JSONObject();
        put(variables, "id", match.id);
        put(variables, "page", page);
        put(variables, "perPage", MAX_PAGE_SIZE);
        JSONObject root = execute(REVIEWS_QUERY, variables, signal);
        JSONObject media = objectAt(root, "data", "Media");
        if (media.optInt("id", -1) != match.id)
            throw new IOException("AniList review response identity mismatch");
        JSONObject connection = media.optJSONObject("reviews");
        if (connection == null) throw new IOException("AniList reviews connection missing");
        JSONArray rows = connection.optJSONArray("nodes");
        ArrayList<Review> items = new ArrayList<>();
        if (rows != null) {
            for (int i = 0; i < rows.length() && items.size() < MAX_PAGE_SIZE; i++) {
                JSONObject row = rows.optJSONObject(i);
                Review review = parseReview(row);
                if (review != null) items.add(review);
            }
        }
        JSONObject pageInfo = connection.optJSONObject("pageInfo");
        return new ReviewPage(match, items,
                pageInfo != null && pageInfo.optBoolean("hasNextPage", false), page);
    }

    /** One AniList recommendation, already sanitised and attributed to AniList. */
    public static final class Recommendation {
        public final int mediaId;
        public final String title;
        public final int averageScore;
        public final String url;

        Recommendation(int mediaId, String title, int averageScore, String url) {
            this.mediaId = mediaId;
            this.title = title;
            this.averageScore = averageScore;
            this.url = url;
        }
    }

    /**
     * Read-only recommendations for an exact AniList entry. The list is what other people recommend for this work,
     * not what the site serving the episode suggests, so the caller must keep the attribution.
     */
    public static List<Recommendation> recommendations(MediaMatch match, CancellationSignal signal)
            throws IOException {
        if (match == null || match.id <= 0) throw new IOException("AniList media identity missing");
        JSONObject variables = new JSONObject();
        put(variables, "id", match.id);
        JSONObject root = execute(RECOMMENDATIONS_QUERY, variables, signal);
        JSONObject media = objectAt(root, "data", "Media");
        if (media.optInt("id", -1) != match.id)
            throw new IOException("AniList recommendation response identity mismatch");
        JSONObject connection = media.optJSONObject("recommendations");
        ArrayList<Recommendation> items = new ArrayList<>();
        if (connection == null) return items;
        JSONArray rows = connection.optJSONArray("nodes");
        if (rows == null) return items;
        for (int i = 0; i < rows.length() && items.size() < 12; i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            JSONObject candidate = row.optJSONObject("mediaRecommendation");
            MediaMatch parsed = parseMedia(candidate);
            if (parsed == null || parsed.titles.isEmpty()) continue;
            items.add(new Recommendation(parsed.id, parsed.titles.get(0),
                    parsed.averageScore, parsed.url));
        }
        return items;
    }

    static MediaMatch parseMedia(JSONObject row) {
        if (row == null) return null;
        int id = row.optInt("id", -1);
        JSONObject title = row.optJSONObject("title");
        if (id <= 0 || title == null) return null;
        ArrayList<String> titles = new ArrayList<>();
        addTitle(titles, title.optString("romaji", ""));
        addTitle(titles, title.optString("english", ""));
        addTitle(titles, title.optString("native", ""));
        addTitle(titles, title.optString("userPreferred", ""));
        JSONArray synonyms = row.optJSONArray("synonyms");
        if (synonyms != null) {
            for (int i = 0; i < synonyms.length() && titles.size() < 32; i++)
                addTitle(titles, synonyms.optString(i, ""));
        }
        JSONObject startDate = row.optJSONObject("startDate");
        int year = row.optInt("seasonYear", 0);
        if (year <= 0 && startDate != null) year = startDate.optInt("year", 0);
        return new MediaMatch(id, titles, year, safeAniListUrl(row.optString("siteUrl", "")),
                row.optInt("averageScore", 0));
    }

    static Review parseReview(JSONObject row) {
        if (row == null) return null;
        String body = sanitizeReviewText(row.optString("body", ""));
        String summary = sanitizeReviewText(row.optString("summary", ""));
        if (body.isEmpty() && summary.isEmpty()) return null;
        JSONObject user = row.optJSONObject("user");
        String name = user == null ? "" : sanitizeAuthorName(user.optString("name", ""));
        int userId = user == null ? 0 : user.optInt("id", 0);
        JSONObject avatar = user == null ? null : user.optJSONObject("avatar");
        String avatarUrl = avatar == null ? "" : safeAvatarUrl(avatar.optString("large", ""));
        return new Review(row.optInt("id", 0), name, userId, avatarUrl,
                summary, body, row.optInt("rating", 0), row.optInt("score", 0),
                row.optLong("createdAt", 0L), safeAniListUrl(row.optString("siteUrl", "")));
    }

    static String normalizeTitle(String value) {
        if (value == null) return "";
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT);
        StringBuilder output = new StringBuilder(normalized.length());
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (Character.isLetterOrDigit(c)) output.append(c);
        }
        return output.toString();
    }

    static String sanitizeReviewText(String value) {
        if (value == null || value.isEmpty()) return "";
        String safe = MARKDOWN_IMAGE.matcher(value).replaceAll("$1");
        safe = MARKDOWN_LINK.matcher(safe).replaceAll("$1");
        safe = safe.replaceAll("(?i)<br\\s*/?>", "\n")
                .replaceAll("(?i)</(?:p|div|li|h[1-6])\\s*>", "\n");
        safe = HTML_TAG.matcher(safe).replaceAll("");
        safe = decodeHtmlEntities(safe);
        // CommentV3 may turn URL-looking text into clickable spans. Third-party reviews are
        // read-only; keep their prose in the native row without launching another app/site.
        safe = RAW_WEB_LINK.matcher(safe).replaceAll("[外部链接]");
        safe = CONTROL.matcher(safe).replaceAll("");
        safe = safe.replace("\r\n", "\n").replace('\r', '\n').trim();
        safe = safe.replaceAll("(?m)^\\s*```[^\\n]*\\n?", "")
                .replaceAll("(?m)^\\s*~~~[^\\n]*\\n?", "")
                .replaceAll("(?m)^\\s*>\\s?", "")
                .replaceAll("(?m)^\\s{0,3}#{1,6}[ \\t]*", "")
                .replaceAll("(?m)^\\s*(?:[-+*]|\\d+\\.)\\s+", "• ")
                .replaceAll("(?<!\\\\)[*_~]", "")
                .replace("`", "");
        safe = safe.replaceAll("[ \\t]+\\n", "\n")
                .replaceAll("\\n{3,}", "\n\n").trim();
        return bounded(safe, MAX_BODY_CHARS);
    }

    private static String decodeHtmlEntities(String value) {
        Matcher matcher = HTML_ENTITY.matcher(value);
        StringBuffer decoded = new StringBuffer(value.length());
        while (matcher.find()) {
            String entity = matcher.group(1);
            String replacement = null;
            switch (entity.toLowerCase(Locale.ROOT)) {
                case "amp": replacement = "&"; break;
                case "lt": replacement = "<"; break;
                case "gt": replacement = ">"; break;
                case "quot": replacement = "\""; break;
                case "apos":
                case "#39": replacement = "'"; break;
                case "nbsp": replacement = String.valueOf((char) 160); break;
                default:
                    try {
                        int codePoint = entity.regionMatches(true, 0, "#x", 0, 2)
                                ? Integer.parseInt(entity.substring(2), 16)
                                : entity.startsWith("#")
                                        ? Integer.parseInt(entity.substring(1)) : -1;
                        if (Character.isValidCodePoint(codePoint)
                                && !(codePoint >= 0xD800 && codePoint <= 0xDFFF))
                            replacement = new String(Character.toChars(codePoint));
                    } catch (IllegalArgumentException ignored) {
                        // Preserve malformed or unsupported entities literally.
                    }
            }
            if (replacement == null) replacement = matcher.group();
            matcher.appendReplacement(decoded, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(decoded);
        return decoded.toString();
    }

    private static String sanitizeAuthorName(String value) {
        if (value == null) return "";
        StringBuilder safe = new StringBuilder(Math.min(value.length(), 80));
        for (int i = 0; i < value.length() && safe.length() < 80; i++) {
            char character = value.charAt(i);
            if (!Character.isISOControl(character)) safe.append(character);
        }
        return safe.toString().trim();
    }

    static boolean titleMatches(List<String> catalogTitles, List<String> sourceTitles) {
        if (catalogTitles == null || sourceTitles == null) return false;
        LinkedHashSet<String> expected = new LinkedHashSet<>();
        for (String title : catalogTitles) {
            String normalized = normalizeTitle(title);
            if (!normalized.isEmpty()) expected.add(normalized);
        }
        for (String title : sourceTitles) {
            if (expected.contains(normalizeTitle(title))) return true;
        }
        return false;
    }

    static boolean yearMatches(int catalogYear, int sourceYear) {
        return catalogYear <= 0 || catalogYear == sourceYear;
    }

    /** Safe allowlisted failure category for crossing the isolated Provider IPC boundary. */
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
        if ("AniList API rate limit reached".equals(message)) return "http_429";
        String statusPrefix = "AniList API HTTP ";
        if (message != null && message.startsWith(statusPrefix)) {
            String status = message.substring(statusPrefix.length()).trim();
            // Keep only the fixed numeric response code; never return a response body or URL.
            if (status.matches("[1-5][0-9]{2}")) return "http_" + status;
        }
        if ("AniList GraphQL error".equals(message)) return "graphql_error";
        if ("no unique exact AniList anime mapping".equals(message))
            return "exact_media_match_missing";
        if ("catalog title is missing".equals(message)) return "catalog_title_missing";
        if ("catalog subject identity mismatch".equals(message))
            return "catalog_subject_mismatch";
        if ("AniList review response identity mismatch".equals(message))
            return "review_identity_mismatch";
        if ("AniList media identity missing".equals(message)) return "media_identity_missing";
        if ("AniList reviews connection missing".equals(message))
            return "reviews_connection_missing";
        if ("invalid AniList JSON response".equals(message)) return "invalid_json";
        if ("AniList response exceeds byte limit".equals(message))
            return "response_too_large";
        if ("AniList request cancelled".equals(message)) return "cancelled";
        if ("AniList request interrupted".equals(message)) return "interrupted";
        if ("AniList review page out of range".equals(message)) return "page_out_of_range";
        return "io_error";
    }

    private static JSONObject execute(String query, JSONObject variables,
                                      CancellationSignal signal) throws IOException {
        throwIfCanceled(signal);
        RATE_LIMITERS.computeIfAbsent("anilist", ignored -> new RateLimiter()).await(signal);
        JSONObject requestBody = new JSONObject();
        put(requestBody, "query", query);
        put(requestBody, "variables", variables);
        byte[] requestBytes = requestBody.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = (HttpURLConnection) new URL(ENDPOINT).openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestMethod("POST");
            connection.setUseCaches(false);
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(requestBytes.length);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("User-Agent", USER_AGENT);
            if (signal != null) signal.setOnCancelListener(connection::disconnect);
            throwIfCanceled(signal);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(requestBytes);
            }
            int status = connection.getResponseCode();
            if (status == 429) throw new IOException("AniList API rate limit reached");
            if (status < 200 || status >= 300)
                throw new IOException("AniList API HTTP " + status);
            byte[] response = readBounded(connection.getInputStream(), signal);
            JSONObject root;
            try { root = new JSONObject(new String(response, StandardCharsets.UTF_8)); }
            catch (JSONException e) { throw new IOException("invalid AniList JSON response", e); }
            JSONArray errors = root.optJSONArray("errors");
            if (errors != null && errors.length() > 0)
                throw new IOException("AniList GraphQL error");
            return root;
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
                    throw new IOException("AniList response exceeds byte limit");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static JSONObject objectAt(JSONObject root, String first, String second)
            throws IOException {
        JSONObject parent = root.optJSONObject(first);
        JSONObject child = parent == null ? null : parent.optJSONObject(second);
        if (child == null) throw new IOException("AniList response omitted " + second);
        return child;
    }

    private static String safeAniListUrl(String value) {
        return safeHttpsUrl(value, "anilist.co", false);
    }

    private static String safeAvatarUrl(String value) {
        String safe = safeHttpsUrl(value, "anilist.co", true);
        if (safe.isEmpty()) return "";
        try {
            String host = URI.create(safe).getHost().toLowerCase(Locale.ROOT);
            return host.equals("s4.anilist.co") || host.equals("anilist.co") ? safe : "";
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    /** Strict host/HTTPS validation shared with the isolated catalog avatar proxy. */
    public static boolean isAllowedAvatarUrl(String value) {
        return !safeAvatarUrl(value).isEmpty()
                || KitsuMediaReactionsSource.isAllowedAvatarUrl(value);
    }

    private static String safeHttpsUrl(String value, String allowedHost, boolean subdomains) {
        if (value == null || value.length() > 512) return "";
        try {
            URI uri = URI.create(value);
            String host = uri.getHost();
            String normalizedHost = host == null ? "" : host.toLowerCase(Locale.ROOT);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null
                    || !(normalizedHost.equals(allowedHost)
                    || (subdomains && normalizedHost.endsWith("." + allowedHost)))
                    || uri.getUserInfo() != null || (uri.getPort() != -1 && uri.getPort() != 443)
                    || uri.getFragment() != null) return "";
            return bounded(uri.toASCIIString(), 512);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static void addTitle(List<String> titles, String value) {
        if (value == null || value.trim().isEmpty() || titles.contains(value.trim())) return;
        titles.add(bounded(value.trim(), 240));
    }

    private static String bounded(String value, int max) {
        if (value == null) return "";
        return value.length() > max ? value.substring(0, max) : value;
    }

    private static void put(JSONObject object, String key, Object value) throws IOException {
        try { object.put(key, value); }
        catch (JSONException e) { throw new IOException("cannot build AniList request", e); }
    }

    private static void throwIfCanceled(CancellationSignal signal) throws IOException {
        if (signal != null && signal.isCanceled()) throw new IOException("AniList request cancelled");
    }

    private static final class RateLimiter {
        private long lastRequestMs;

        synchronized void await(CancellationSignal signal) throws IOException {
            long waitMs = 1100L - (System.currentTimeMillis() - lastRequestMs);
            while (waitMs > 0L) {
                throwIfCanceled(signal);
                try { wait(Math.min(waitMs, 100L)); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("AniList request interrupted", e);
                }
                waitMs = 1100L - (System.currentTimeMillis() - lastRequestMs);
            }
            lastRequestMs = System.currentTimeMillis();
        }
    }

    public static final class MediaMatch {
        public final int id;
        public final List<String> titles;
        public final int year;
        public final String url;
        /** AniList's own 0-100 average user score; 0 when the entry has none yet. */
        public final int averageScore;

        private MediaMatch(int id, List<String> titles, int year, String url,
                           int averageScore) {
            this.id = id;
            this.titles = Collections.unmodifiableList(new ArrayList<>(titles));
            this.year = year;
            this.url = url;
            this.averageScore = averageScore;
        }
    }

    public static final class Review {
        public final int id;
        public final String authorName;
        public final int authorId;
        public final String authorAvatarUrl;
        public final String summary;
        public final String body;
        public final int rating;
        public final int score;
        public final long createdAt;
        public final String sourceUrl;

        private Review(int id, String authorName, int authorId, String authorAvatarUrl,
                       String summary, String body, int rating, int score,
                       long createdAt, String sourceUrl) {
            this.id = id;
            this.authorName = authorName;
            this.authorId = authorId;
            this.authorAvatarUrl = authorAvatarUrl;
            this.summary = summary;
            this.body = body;
            this.rating = rating;
            this.score = score;
            this.createdAt = createdAt;
            this.sourceUrl = sourceUrl;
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
