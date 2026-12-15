package io.github.luckylca.bilienhance.data.media;

import android.os.CancellationSignal;
import android.util.Xml;

import org.json.JSONException;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Read the two pinned BT1 RSS feeds without contacting any peer. */
public final class AnimekoBtSource {
    private static final int MAX_FEED_BYTES = 1024 * 1024;
    private static final Pattern EPISODE = Pattern.compile(
            "(?:\\s*-\\s*|\\[\\s*(?:第\\s*)?|\\s+ep(?:isode)?\\s*|第\\s*)"
            + "0*([0-9]{1,4})(?:v[0-9]+)?(?=\\s*(?:[\\]话話集]|END\\b|\\[|\\(|$))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FILE_EPISODE = Pattern.compile(
            "(?:^|[\\s._-])s[0-9]{1,3}e0*([0-9]{1,4})(?=$|[\\s._-])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern EPISODE_RANGE = Pattern.compile(
            "\\[\\s*(?:第\\s*)?0*([0-9]{1,4})\\s*[-~～至]\\s*0*([0-9]{1,4})\\s*(?:话|話|集)?\\]",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MAGNET_HASH = Pattern.compile(
            "(?:^|&)xt=urn:btih:(?:[0-9a-fA-F]{40}|[A-Z2-7a-z]{32})(?:&|$)");

    private AnimekoBtSource() {}

    public static boolean supports(AnimekoDefaultMediaSources.SourceConfig config) {
        return "bt1".equals(config.subscriptionId) && "rss".equals(config.factoryId)
                && config.version == 1
                && ("animegarden".equals(config.id) || "nyaa-land".equals(config.id));
    }

    public static List<Release> search(AnimekoDefaultMediaSources.SourceConfig config,
            String keyword, List<String> aliases, int episode, int localEpisode,
            CancellationSignal signal)
            throws IOException {
        return search(config, keyword, aliases, episode, localEpisode, null, signal);
    }

    public static List<Release> search(AnimekoDefaultMediaSources.SourceConfig config,
            String keyword, SourceEpisodeRequest request, CancellationSignal signal) throws IOException {
        return search(config, keyword, request.aliases, (int) request.episode.sort,
                request.localNumber, request, signal);
    }

    public static List<Release> search(AnimekoDefaultMediaSources.SourceConfig config,
            SourceEpisodeRequest request, CancellationSignal signal) throws IOException {
        java.util.Map<String, Release> unique = new java.util.LinkedHashMap<>();
        IOException firstFailure = null;
        boolean fetched = false;
        for (String title : request.primaryNames) {
            if (signal != null) signal.throwIfCanceled();
            String keyword = title.trim();
            if (keyword.isEmpty() || keyword.length() > 120) continue;
            try {
                for (Release release : search(config, keyword, request, signal))
                    unique.putIfAbsent(release.resource, release);
                fetched = true;
            } catch (IOException unavailable) {
                if (firstFailure == null) firstFailure = unavailable;
                if (unavailable.getMessage() != null && unavailable.getMessage().matches("BT1 HTTP (401|403|429)"))
                    break;
            }
            if (unique.size() >= 12) break;
        }
        if (!fetched && firstFailure != null) throw firstFailure;
        ArrayList<Release> releases = new ArrayList<>(unique.values());
        return new ArrayList<>(releases.subList(0, Math.min(12, releases.size())));
    }

    private static List<Release> search(AnimekoDefaultMediaSources.SourceConfig config,
            String keyword, List<String> aliases, int episode, int localEpisode,
            SourceEpisodeRequest request, CancellationSignal signal) throws IOException {
        if (!supports(config) || keyword.isEmpty() || keyword.length() > 120)
            throw new IOException("unsupported BT1 query");
        try {
            JSONObject search = new JSONObject(config.argumentsJson).getJSONObject("searchConfig");
            if (!search.getBoolean("filterByEpisodeSort") || !search.getBoolean("filterBySubjectName"))
                throw new IOException("BT1 release filters unavailable");
            String template = search.getString("searchUrl");
            String encoded = URLEncoder.encode(keyword, "UTF-8").replace("+", "%20");
            if ("animegarden".equals(config.id)) {
                if (!template.startsWith("https://garden.breadio.wiki/feed.xml?filter="))
                    throw new IOException("BT1 search template invalid");
                // The pinned legacy URL redirects to this endpoint with the same search filter.
                template = "https://api.animes.garden/feed.xml?page=1&pageSize=100&search="
                        + encoded + "&type=%E5%8A%A8%E7%94%BB";
            } else {
                template = template.replace("{keyword}", encoded);
            }
            String expectedHost = "animegarden".equals(config.id) ? "api.animes.garden" : "nyaa.land";
            URI url = URI.create(template);
            if (!"https".equals(url.getScheme()) || !expectedHost.equals(url.getHost())
                    || url.getUserInfo() != null || url.getFragment() != null)
                throw new IOException("BT1 search host invalid");
            int pages = "animegarden".equals(config.id) ? 3 : 1;
            for (int page = 1; page <= pages; page++) {
                URI address = page == 1 ? url : URI.create(template.replace("?page=1&", "?page=" + page + "&"));
                List<Release> results = parse(config, fetch(address, MAX_FEED_BYTES, signal),
                        aliases, episode, localEpisode, request, signal);
                if (!results.isEmpty() || page == pages) return results;
            }
            return java.util.Collections.emptyList();
        } catch (JSONException | IllegalArgumentException malformed) {
            throw new IOException("BT1 configuration invalid", malformed);
        }
    }

    static byte[] fetch(URI url, int limit, CancellationSignal signal) throws IOException {
        if (signal != null) signal.throwIfCanceled();
        HttpURLConnection connection = (HttpURLConnection) url.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(4500);
        connection.setReadTimeout(8500);
        try {
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("BT1 HTTP " + status);
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    if (signal != null) signal.throwIfCanceled();
                    if (output.size() + read > limit || System.nanoTime() > deadline)
                        throw new IOException("BT1 response limit reached");
                    output.write(buffer, 0, read);
                }
                return output.toByteArray();
            }
        } finally {
            connection.disconnect();
        }
    }

    private static List<Release> parse(AnimekoDefaultMediaSources.SourceConfig config,
            byte[] feed, List<String> aliases, int episode, int localEpisode,
            SourceEpisodeRequest request, CancellationSignal signal)
            throws IOException {
        ArrayList<Release> releases = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        try {
            XmlPullParser xml = Xml.newPullParser();
            xml.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
            xml.setInput(new ByteArrayInputStream(feed), StandardCharsets.UTF_8.name());
            String title = "", resource = "", link = "";
            int itemDepth = -1;
            for (int event = xml.nextToken(); event != XmlPullParser.END_DOCUMENT;
                    event = xml.nextToken()) {
                if (signal != null) signal.throwIfCanceled();
                if (event == XmlPullParser.DOCDECL || xml.getDepth() > 16)
                    throw new IOException("BT1 invalid RSS structure");
                if (event == XmlPullParser.START_TAG) {
                    String name = xml.getName();
                    if ("item".equals(name) && xml.getDepth() == 3) {
                        itemDepth = xml.getDepth();
                        title = resource = link = "";
                    } else if (itemDepth > 0 && xml.getDepth() == itemDepth + 1) {
                        if ("title".equals(name)) title = xml.nextText().trim();
                        else if ("link".equals(name)) link = xml.nextText().trim();
                        else if ("enclosure".equals(name)) resource = xml.getAttributeValue(null, "url");
                    }
                } else if (event == XmlPullParser.END_TAG && xml.getDepth() == itemDepth) {
                    itemDepth = -1;
                    if (!validResource(config.id, resource)) resource = link;
                    if (title.length() > 220 || !validResource(config.id, resource)
                            || seen.contains(resource)) continue;
                    int matched = matchesRelease(title, aliases, episode, request) ? episode
                            : localEpisode > 0 && localEpisode != episode
                            && matchesRelease(title, aliases, localEpisode, request) ? localEpisode : 0;
                    boolean batch = matched == 0;
                    if (batch) matched = matchesBatch(title, aliases, episode, request) ? episode
                            : localEpisode > 0 && matchesBatch(title, aliases, localEpisode, request)
                                    ? localEpisode : 0;
                    if (matched == 0) continue;
                    seen.add(resource);
                    releases.add(new Release(config.id, config.name, title, resource, matched, batch,
                            episode, localEpisode, request == null ? "" : request.episode.title,
                            request == null ? "" : request.episode.originalTitle));
                    if (releases.size() == 12) break;
                }
            }
        } catch (XmlPullParserException invalid) {
            throw new IOException("BT1 RSS invalid", invalid);
        }
        return releases;
    }

    static boolean validResource(String source, String value) {
        if (value == null || value.length() > 4096) return false;
        try {
            URI uri = URI.create(value);
            if ("magnet".equals(uri.getScheme()) && uri.getFragment() == null && value.startsWith("magnet:?"))
                return MAGNET_HASH.matcher(value.substring(8)).find();
            return "nyaa-land".equals(source) && "https".equals(uri.getScheme())
                    && "nyaa.land".equals(uri.getHost()) && uri.getPort() == -1
                    && uri.getUserInfo() == null && uri.getRawQuery() == null
                    && uri.getFragment() == null && uri.getRawPath().matches("/download/[0-9]+\\.torrent");
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    static boolean matchesRelease(String title, List<String> aliases, int episode) {
        return matchesRelease(title, aliases, episode, null);
    }

    static boolean matchesRelease(String title, List<String> aliases, int episode,
            SourceEpisodeRequest request) {
        String original = Normalizer.normalize(title, Normalizer.Form.NFKC)
                .replace('【', '[').replace('】', ']').trim();
        if (matchesTitleBeforeEpisode(original, aliases, episode, request)) return true;
        // Release group and title can be adjacent bracketed fields.
        while (original.startsWith("[") && original.indexOf(']') > 0) {
            original = original.substring(original.indexOf(']') + 1).trim();
            if (matchesTitleBeforeEpisode(original, aliases, episode, request)) return true;
        }
        return false;
    }

    static boolean matchesBatch(String title, List<String> aliases, int episode) {
        return matchesBatch(title, aliases, episode, null);
    }

    static boolean matchesBatch(String title, List<String> aliases, int episode,
            SourceEpisodeRequest request) {
        String normalized = Normalizer.normalize(title, Normalizer.Form.NFKC)
                .replace('【', '[').replace('】', ']').trim();
        Matcher range = EPISODE_RANGE.matcher(normalized);
        while (range.find()) {
            int low = Integer.parseInt(range.group(1));
            int high = Integer.parseInt(range.group(2));
            if (low < 1 || high <= low || episode < low || episode > high
                    || request != null && !request.includesBatch(low, high, episode)) continue;
            String prefix = normalized.substring(0, range.start()).trim();
            if (matchesTitlePrefix(prefix, aliases, request)) return true;
            while (prefix.startsWith("[") && prefix.indexOf(']') > 0) {
                prefix = prefix.substring(prefix.indexOf(']') + 1).trim();
                if (matchesTitlePrefix(prefix, aliases, request)) return true;
            }
        }
        return false;
    }

    private static boolean matchesTitleBeforeEpisode(String text, List<String> aliases, int episode,
            SourceEpisodeRequest request) {
        Matcher marker = EPISODE.matcher(text);
        while (marker.find()) {
            if (Integer.parseInt(marker.group(1)) != episode) continue;
            String prefix = text.substring(0, marker.start()).trim();
            if (prefix.endsWith("[") || prefix.endsWith("-")) continue;
            if (matchesTitlePrefix(prefix, aliases, request)) return true;
        }
        return false;
    }

    private static boolean matchesTitlePrefix(String prefix, List<String> aliases, SourceEpisodeRequest request) {
        boolean matches = false;
        for (String part : prefix.split("\\s+/\\s+|_")) {
            if (request != null && request.conflictsWithTorrentTitle(part)) return false;
            String key = titleKey(part);
            if (key.isEmpty()) continue;
            for (String alias : aliases) if (key.equals(titleKey(alias))) matches = true;
        }
        return matches;
    }

    private static final Pattern EXPLICIT_SEASON = Pattern.compile(
            "第\\s*([一二三四五六七八九十]|[0-9]{1,3})\\s*[季期]"
            + "|(?<![a-z0-9])(?:season|s)\\s*([0-9]{1,3})(?![a-z0-9])",
            Pattern.CASE_INSENSITIVE);

    static Set<Integer> explicitSeasons(String title) {
        Set<Integer> numbers = new HashSet<>();
        Matcher marker = EXPLICIT_SEASON.matcher(Normalizer.normalize(title, Normalizer.Form.NFKC));
        while (marker.find()) {
            String value = marker.group(1) == null ? marker.group(2) : marker.group(1);
            int chinese = "一二三四五六七八九十".indexOf(value);
            numbers.add(chinese < 0 ? Integer.parseInt(value) : chinese + 1);
        }
        return numbers;
    }

    // Preserve punctuation that distinguishes a declared sibling title from this title.
    static String distinctTitleKey(String title) {
        return Normalizer.normalize(title, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}?!]", "");
    }

    static boolean matchesFileEpisode(String name, int episode) {
        Matcher marker = EPISODE.matcher(name.replaceFirst("\\.[^.]+$", ""));
        while (marker.find()) if (Integer.parseInt(marker.group(1)) == episode) return true;
        marker = FILE_EPISODE.matcher(name);
        return marker.find() && Integer.parseInt(marker.group(1)) == episode;
    }

    private static String titleKey(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]", "");
    }

    public static final class Release {
        public final String sourceId, sourceName, title;
        public final int episodeNumber;
        final String resource;
        final boolean batch;
        final int seriesNumber, localNumber;
        final String episodeTitle, originalEpisodeTitle;

        Release(String sourceId, String sourceName, String title, String resource, int episodeNumber) {
            this(sourceId, sourceName, title, resource, episodeNumber, false);
        }

        Release(String sourceId, String sourceName, String title, String resource, int episodeNumber,
                boolean batch) {
            this(sourceId, sourceName, title, resource, episodeNumber, batch,
                    episodeNumber, 0, "", "");
        }

        Release(String sourceId, String sourceName, String title, String resource, int episodeNumber,
                boolean batch, int seriesNumber, int localNumber, String episodeTitle,
                String originalEpisodeTitle) {
            this.sourceId = sourceId;
            this.sourceName = sourceName;
            this.title = title;
            this.resource = resource;
            this.episodeNumber = episodeNumber;
            this.batch = batch;
            this.seriesNumber = seriesNumber;
            this.localNumber = localNumber;
            this.episodeTitle = episodeTitle;
            this.originalEpisodeTitle = originalEpisodeTitle;
        }
    }
}
