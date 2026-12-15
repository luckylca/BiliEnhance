package io.github.luckylca.bilienhance.data.media;

import android.content.Context;
import android.os.CancellationSignal;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bounded clean-room executor for Animeko's declarative web-selector source format.
 *
 * It supports the bundled selector formats (HTML A/indexed results, JSONPath-indexed results,
 * grouped/no-channel episode lists) and static URL extraction from page markup. A separate,
 * bounded WebView resolver handles declarative sources that require browser network events;
 * neither path runs inside the Bilibili process or receives Bilibili credentials.
 */
public final class AnimekoWebSelectorAdapter {
    private static final String TAG = "BiliCacheFixAnimekoSource";
    private static final int CONNECT_TIMEOUT_MS = SourceRequestPolicy.TIMEOUT_MS;
    private static final int READ_TIMEOUT_MS = SourceRequestPolicy.TIMEOUT_MS;
    private static final int MAX_RESPONSE_BYTES = 1_500_000;
    private static final int MAX_ROWS = 16_384;
    private static final int MAX_EPISODE_CHANNELS = 512;
    private static final int MAX_REDIRECTS = 4;
    private static final int MAX_NESTED_PAGES = 3;
    private static final int MAX_CANDIDATE_URLS = 48;
    private static final Pattern URL_TOKEN = Pattern.compile("(?i)(?:https?:)?//[^\\s\\\"'<>\\\\]+|https?://[^\\s\\\"'<>\\\\]+");
    private static final Pattern EPISODE_NUMBER =
            Pattern.compile("(?i)(?:第\\s*)?([0-9]+(?:\\.[0-9]+)?)");
    private static final Map<String, RateLimiter> RATE_LIMITERS = new ConcurrentHashMap<>();
    private static final long METADATA_TTL_MS = 60_000L;
    private static final SourceMetadataCache<String, List<SourceSubject>> SEARCH_METADATA =
            new SourceMetadataCache<>(32);
    private static final SourceMetadataCache<String, List<SourceEpisode>> EPISODE_METADATA =
            new SourceMetadataCache<>(32);
    // HttpURLConnection.disconnect() can wait for an in-flight socket operation on Android.
    // CancellationSignal invokes listeners synchronously, so never run disconnect on a caller,
    // provider Binder thread, or the resolver's deadline thread.
    private static final ThreadPoolExecutor DISCONNECTS = new ThreadPoolExecutor(
            4, 4, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), runnable -> {
                Thread thread = new Thread(runnable, "bcf-web-selector-cancel");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardPolicy());

    private final AnimekoDefaultMediaSources.SourceConfig source;
    private final JSONObject config;
    private final String videoUserAgent;
    private final String videoReferer;
    private final String videoCookie;
    /** Per-channel quality tier declared by the source; lower is better. */
    private final Map<String, Integer> channelTiers;
    private final Context context;
    private int sourceSearchCalls;
    private String activeSearchKeyword = "";
    private int keywordResources, keywordMatchedResources;
    private int sourceSearchRows;
    private int exactSourceSubjects;
    private int sourceEpisodeCalls;
    private int sourceEpisodeRows;
    private int episodeResponseBytes;
    private int episodeHttpResponses;
    private int episodeChannelNodes;
    private int episodeListNodes;
    private int episodeCandidateNodes;
    private int exactSourceEpisodes;
    private int staticMediaAttempts;
    private int staticMediaMatches;
    private int staticMediaErrors;
    private int webViewAttempts;
    private int webViewMatches;
    private int webViewTimeouts;
    private int webViewErrors;
    private int webViewPageLoads;
    private int webViewRequests;
    private int webViewBlockedRequests;
    private int webViewNestedLoads;
    private int webViewEpisodeAttempts;
    private int webViewEpisodeRows;
    private int webViewEpisodeTimeouts;
    private int webViewEpisodeErrors;
    private boolean lastEpisodeDomFailedBeforePageLoad;

    public AnimekoWebSelectorAdapter(AnimekoDefaultMediaSources.SourceConfig source)
            throws IOException {
        this(source, null);
    }

    public AnimekoWebSelectorAdapter(AnimekoDefaultMediaSources.SourceConfig source,
                                    Context context)
            throws IOException {
        if (source == null || !"web-selector".equals(source.factoryId)
                || !source.isSiteSource())
            throw new IOException("unsupported Animeko web-selector source");
        this.source = source;
        this.context = context == null ? null : context.getApplicationContext();
        try {
            JSONObject arguments = new JSONObject(source.argumentsJson);
            config = arguments.optJSONObject("searchConfig");
            if (config == null || config.optString("searchUrl", "").trim().isEmpty())
                throw new IOException("web-selector search URL missing");
            JSONObject matchVideo = config.optJSONObject("matchVideo");
            JSONObject headers = matchVideo == null ? null
                    : matchVideo.optJSONObject("addHeadersToVideo");
            // Source-wide UA also governs extraction and playback. Site clearance/session
            // cookies can be bound to it, so do not replace it with VideoHeaders' default.
            videoUserAgent = value(config, "userAgent", value(headers, "userAgent",
                    AnimekoJsonApiAdapter.defaultVideoUserAgent("")));
            videoReferer = value(headers, "referer", "");
            // Sources gate their player page and CDN on a site preference cookie such as
            // quality=1080. Animeko installs it into the page cookie jar; the static HTTP path
            // has to send it explicitly or the site renders a player without a usable stream.
            videoCookie = MediaRequestHeaders.safeCookie(
                    matchVideo == null ? "" : matchVideo.optString("cookies", ""));
            channelTiers = parseChannelTiers(arguments.optJSONObject("channelTiers"));
        } catch (JSONException e) {
            throw new IOException("invalid Animeko web-selector config", e);
        }
    }

    public List<SourceSubject> searchSubjects(String keyword, CancellationSignal signal)
            throws IOException {
        if (keyword == null || keyword.trim().isEmpty() || keyword.length() > 120)
            throw new IOException("invalid web-selector search keyword");
        throwIfCanceled(signal);
        JSONObject search = config.optJSONObject("searchConfig");
        if (search == null) search = config;
        String query = keyword; // Browsing accepts the literal keyword; automatic search normalized it upstream.
        String cacheKey = ValidatedSourceStore.revision(source) + "\u0000" + query;
        List<SourceSubject> cached = SEARCH_METADATA.get(cacheKey, monotonicMs());
        if (cached != null) {
            throwIfCanceled(signal);
            return cached;
        }
        String address = search.optString("searchUrl", "").replace("{keyword}",
                encodeSegment(query));
        if (address.contains("{")) throw new IOException("unsupported search URL template");
        awaitSearchInterval(signal);
        FetchResult response = fetch(address, searchAccept(search), "", signal);
        if (response.status == 404 || response.status == 204)
            return Collections.emptyList();
        Object payload = parsePayload(response.body);
        List<SourceSubject> rows = Collections.unmodifiableList(new ArrayList<>(
                parseSearchSubjects(source, response.finalUrl, payload)));
        throwIfCanceled(signal);
        if (!rows.isEmpty()) SEARCH_METADATA.put(cacheKey, rows, monotonicMs(), METADATA_TTL_MS);
        return rows;
    }

    public List<SourceEpisode> listEpisodes(SourceSubject subject, CancellationSignal signal)
            throws IOException {
        return listEpisodes(subject, signal, null);
    }

    private List<SourceEpisode> listEpisodes(SourceSubject subject, CancellationSignal signal,
            FetchResult detail) throws IOException {
        verifySubject(subject);
        throwIfCanceled(signal);
        String cacheKey = ValidatedSourceStore.revision(source) + "\u0000" + subject.remoteId;
        List<SourceEpisode> cached = EPISODE_METADATA.get(cacheKey, monotonicMs());
        if (cached != null) {
            throwIfCanceled(signal);
            return cached;
        }
        List<SourceEpisode> rows = Collections.unmodifiableList(new ArrayList<>(
                loadEpisodes(subject, signal, detail)));
        throwIfCanceled(signal);
        if (!rows.isEmpty()) EPISODE_METADATA.put(cacheKey, rows, monotonicMs(), METADATA_TTL_MS);
        return rows;
    }

    private List<SourceEpisode> loadEpisodes(SourceSubject subject, CancellationSignal signal,
            FetchResult detail) throws IOException {
        FetchResult response = detail == null ? fetchSubjectPage(subject, signal) : detail;
        episodeHttpResponses++;
        episodeResponseBytes += response.body.length;
        if (response.status == 404 || response.status == 204)
            return Collections.emptyList();
        Object payload = parsePayload(response.body);
        JSONObject selector = config.optJSONObject("searchConfig");
        if (selector == null) selector = config;
        if (payload instanceof String) {
            JSONObject fields = selector.optJSONObject("selectorChannelFormatFlattened");
            if ("index-grouped".equals(selector.optString("channelFormatId", "no-channel"))
                    && fields != null) {
                Document page = Jsoup.parse((String) payload, response.finalUrl);
                Elements channels = page.select(required(fields, "selectChannelNames"));
                Elements lists = page.select(required(fields, "selectEpisodeLists"));
                episodeChannelNodes += channels.size();
                episodeListNodes += lists.size();
                String episodeSelector = required(fields, "selectEpisodesFromList");
                for (Element list : lists)
                    episodeCandidateNodes += list.select(episodeSelector).size();
            } else {
                JSONObject noChannelFields = selector.optJSONObject(
                        "selectorChannelFormatNoChannel");
                if (noChannelFields != null) {
                    Document page = Jsoup.parse((String) payload, response.finalUrl);
                    episodeCandidateNodes += page.select(
                            required(noChannelFields, "selectEpisodes")).size();
                }
            }
        }
        List<SourceEpisode> staticEpisodes;
        IOException staticParseError = null;
        try {
            staticEpisodes = parseEpisodes(source, response.finalUrl, payload, selector, subject);
        } catch (IOException invalidMarkup) {
            staticEpisodes = Collections.emptyList();
            staticParseError = invalidMarkup;
        }
        if (!staticEpisodes.isEmpty() || context == null
                || (signal != null && signal.isCanceled())) {
            if (staticParseError != null) throw staticParseError;
            return staticEpisodes;
        }

        try {
            List<SourceEpisode> renderedEpisodes = inspectRenderedEpisodes(
                    response.finalUrl, selector, subject, signal);
            if (!renderedEpisodes.isEmpty()) return renderedEpisodes;
            // A transient WebView setup/load failure can happen before the page starts. Retry
            // that case once with a fresh instance; a successfully loaded empty page is not
            // retried, and the overall source batch still has its existing deadline.
            if (lastEpisodeDomFailedBeforePageLoad
                    && (signal == null || !signal.isCanceled())) {
                Log.w(TAG, "selectorEpisodeDomRetry reason=no_page_start");
                renderedEpisodes = inspectRenderedEpisodes(
                        response.finalUrl, selector, subject, signal);
                if (!renderedEpisodes.isEmpty()) return renderedEpisodes;
            }
        } catch (IOException | RuntimeException failed) {
            webViewEpisodeErrors++;
            Log.w(TAG, "selectorEpisodeDomFailed error="
                    + failed.getClass().getSimpleName());
        }
        if (staticParseError != null) throw staticParseError;
        return Collections.emptyList();
    }

    /** Read normalized title artwork and synopsis from the selected source detail page. */
    public SourceSubject subjectMetadata(SourceSubject subject, CancellationSignal signal)
            throws IOException {
        verifySubject(subject);
        return subjectMetadata(subject, fetchSubjectPage(subject, signal));
    }

    private FetchResult fetchSubjectPage(SourceSubject subject, CancellationSignal signal)
            throws IOException {
        return fetch(subject.url, "text/html,application/json;q=0.9,*/*;q=0.8",
                subject.url, signal);
    }

    private static SourceSubject subjectMetadata(SourceSubject subject, FetchResult response)
            throws IOException {
        if (response.status == 404 || response.status == 204) return subject;
        Object payload = parsePayload(response.body);
        return parseSubjectMetadata(subject, response.finalUrl, payload);
    }

    private static boolean declaresUnavailablePlaylist(byte[] body) {
        String html = new String(body, StandardCharsets.UTF_8);
        if (!html.contains("暂无播放资源")) return false;
        return Jsoup.parse(html).select(".movurl-bgm li > p").stream()
                .anyMatch(row -> row.text().contains("暂无播放资源"));
    }

    static SourceSubject parseSubjectMetadata(SourceSubject subject, String pageUrl,
            Object payload) {
        if (!(payload instanceof String)) return subject;
        Document page = Jsoup.parse((String) payload, pageUrl);
        String summary = firstMeta(page, "description", "og:description",
                "twitter:description", "dc.description");
        if (summary.isEmpty()) summary = firstDetailSummary(page);
        String cover = firstMeta(page, "og:image", "twitter:image", "twitter:image:src");
        if (cover.isEmpty()) {
            Element imageSource = page.selectFirst("link[rel=image_src][href]");
            if (imageSource != null) cover = imageSource.attr("href");
        }
        if (cover.isEmpty()) cover = firstDetailImage(page);
        cover = absoluteUrl(pageUrl, cover);
        return new SourceSubject(subject.sourceKey, subject.remoteId, subject.name,
                pageUrl, cover.isEmpty() ? subject.coverUrl : cover,
                summary.isEmpty() ? subject.summary : summary, explicitReleaseYear(page));
    }

    /** Only accept explicitly labelled release dates; never infer a year from synopsis text. */
    private static String explicitReleaseYear(Document page) {
        Set<String> years = new LinkedHashSet<>();
        Pattern date = Pattern.compile("^(19[0-9]{2}|20[0-9]{2}|21[0-9]{2})(?:[-/年].*)?$");
        for (Element element : page.select("head meta[property=\"video:release_date\"],"
                + "head meta[name=\"release_date\"]")) {
            String value = element.attr("content");
            Matcher match = date.matcher(value.trim());
            if (match.matches()) years.add(match.group(1));
        }
        // The stui detail template exposes an explicitly labelled year in the selected
        // work's detail block. Do not scan recommendations, synopsis or copyright footers.
        for (Element label : page.select(".stui-content__detail p.data span")) {
            if (!label.text().trim().matches("年份\\s*[：:]")) continue;
            Element value = label.nextElementSibling();
            if (value == null || !"a".equals(value.normalName())) continue;
            Matcher match = date.matcher(value.text().trim());
            if (match.matches()) years.add(match.group(1));
        }
        // This site's current detail template presents an explicit release date as one
        // metadata span. Restrict it to a single main detail block; recommendations and
        // the global search/filter drawer must not contribute an unrelated work's year.
        Elements detailBlocks = page.select("div.vod-detail > div.box-width > div.detail-info");
        if (detailBlocks.size() == 1) {
            Pattern release = Pattern.compile("^(19[0-9]{2}|20[0-9]{2}|21[0-9]{2})"
                    + "[-/][0-9]{1,2}[-/][0-9]{1,2}\\s*(?:\\([^()]{1,30}\\))?\\s*上映$");
            for (Element element : detailBlocks.first().select("a.deployment > span")) {
                Matcher match = release.matcher(element.text().trim());
                if (match.matches()) years.add(match.group(1));
            }
        }
        Elements sourceInfo = page.select("div.area > div.fire > div.rate > div.sinfo");
        if (sourceInfo.size() == 1) {
            for (Element label : sourceInfo.first().select("> span > label")) {
                if (!label.text().trim().matches("上映\\s*[：:]")) continue;
                Element yearLink = label.nextElementSibling();
                if (yearLink == null || !"a".equals(yearLink.normalName())) continue;
                String year = yearLink.text().trim();
                if (year.matches("(?:19|20|21)[0-9]{2}")
                        && yearLink.attr("href").equals("/list/?year=" + year)) years.add(year);
            }
        }
        // Some sites place a labelled release date inside the one main work-detail block.
        // Ignore the year filter and recommendations, and require a valid complete date.
        Elements moduleDetails = page.select("div.module.module-info > div.module-main > div.module-info-main");
        if (moduleDetails.size() == 1) {
            Pattern releaseDate = Pattern.compile("^((?:19|20|21)[0-9]{2})-([0-9]{2})-([0-9]{2})"
                    + "\\s*(?:\\([^()]{1,30}\\))?$");
            for (Element item : moduleDetails.first().select(
                    "> div.module-info-content > div.module-info-items > div.module-info-item")) {
                Elements labels = item.select("> span.module-info-item-title");
                Elements values = item.select("> div.module-info-item-content");
                if (labels.size() != 1 || values.size() != 1
                        || !labels.first().text().trim().matches("上映\\s*[：:]")) continue;
                Matcher match = releaseDate.matcher(values.first().text().trim());
                if (!match.matches()) continue;
                try {
                    java.time.LocalDate.of(Integer.parseInt(match.group(1)),
                            Integer.parseInt(match.group(2)), Integer.parseInt(match.group(3)));
                    years.add(match.group(1));
                } catch (java.time.DateTimeException invalidDate) { /* reject invalid dates */ }
            }
        }
        return years.size() == 1 ? years.iterator().next() : "";
    }

    /** Resolve the exact episode selected from this source's own detail list. */
    public List<ResolvedStream> resolveEpisode(SourceSubject subject, SourceEpisode episode,
                                                CancellationSignal signal) throws IOException {
        verifySubject(subject);
        if (episode == null || !source.stableKey().equals(episode.sourceKey)
                || !subject.remoteId.equals(episode.subjectRemoteId))
            throw new IOException("web-selector episode identity mismatch");
        if (!MediaPlaybackAuthorization.isAuthorized(source.stableKey(),
                subject.remoteId, episode.remoteId))
            throw new IOException("web-selector playback authorization required");
        throwIfCanceled(signal);
        staticMediaAttempts++;
        ResolvedStream stream = null;
        try {
            stream = resolveStaticVideo(episode, signal);
            if (stream != null) staticMediaMatches++;
        } catch (IOException error) {
            staticMediaErrors++;
            if (context == null || signal != null && signal.isCanceled()) throw error;
        }
        if (stream == null && context != null && (signal == null || !signal.isCanceled()))
            stream = resolveWebViewVideo(episode, signal);
        return stream == null ? Collections.emptyList()
                : Collections.singletonList(stream);
    }

    private List<SourceEpisode> inspectRenderedEpisodes(String pageUrl, JSONObject selector,
            SourceSubject subject, CancellationSignal signal) throws IOException {
        webViewEpisodeAttempts++;
        AnimekoSelectorWebViewResolver.EpisodeDom dom =
                AnimekoSelectorWebViewResolver.inspectEpisodeDom(context, pageUrl, selector,
                        value(selector, "userAgent", ""), episodeRowsScript(selector), signal);
        webViewPageLoads += dom.pageLoads;
        webViewRequests += dom.requestCount;
        webViewBlockedRequests += dom.blockedRequests;
        if (dom.timedOut) webViewEpisodeTimeouts++;
        if (dom.failed) {
            webViewEpisodeErrors++;
            lastEpisodeDomFailedBeforePageLoad = dom.pageLoads == 0;
            Log.w(TAG, "selectorEpisodeDomFailed pageLoads=" + dom.pageLoads
                    + " requests=" + dom.requestCount + " error="
                    + (dom.failureType.isEmpty() ? "unknown" : dom.failureType)
                    + " stage=" + (dom.failureStage.isEmpty() ? "unknown" : dom.failureStage));
        } else {
            lastEpisodeDomFailedBeforePageLoad = false;
        }
        List<SourceEpisode> renderedEpisodes = parseRenderedEpisodes(dom.rowsJson,
                source, pageUrl, selector, subject);
        webViewEpisodeRows += renderedEpisodes.size();
        return renderedEpisodes;
    }

    /** Exact title + episode number/type matching; ambiguous subjects are rejected. */
    public List<ResolvedStream> resolveExactEpisode(List<String> catalogSubjectNames,
            double catalogEpisodeSort, int catalogEpisodeType, String catalogEpisodeName,
            CancellationSignal signal) throws IOException {
        return resolveExactEpisode(catalogSubjectNames, catalogEpisodeSort, catalogEpisodeType,
                catalogEpisodeName, "", signal);
    }

    public List<ResolvedStream> resolveExactEpisode(List<String> catalogSubjectNames,
            double catalogEpisodeSort, int catalogEpisodeType, String catalogEpisodeName,
            String catalogYear, CancellationSignal signal) throws IOException {
        return resolveExactEpisode(catalogSubjectNames, catalogEpisodeSort, 0, catalogEpisodeType,
                catalogEpisodeName, catalogYear, signal, ignored -> { });
    }

    public List<ResolvedStream> resolveExactEpisode(List<String> catalogSubjectNames,
            double catalogEpisodeSort, int localEpisodeNumber, int catalogEpisodeType,
            String catalogEpisodeName, String catalogYear, CancellationSignal signal,
            java.util.function.Consumer<String> diagnostic) throws IOException {
        return resolveExactEpisode(catalogSubjectNames, catalogEpisodeSort, localEpisodeNumber,
                catalogEpisodeType, catalogEpisodeName, catalogYear, signal, diagnostic, null, false,
                ignored -> { });
    }

    public List<ResolvedStream> resolveEpisode(SourceEpisodeRequest request, String year,
            CancellationSignal signal, java.util.function.Consumer<String> diagnostic) throws IOException {
        return resolveEpisode(request, year, signal, diagnostic, ignored -> { });
    }

    public List<ResolvedStream> resolveEpisode(SourceEpisodeRequest request, String year,
            CancellationSignal signal, java.util.function.Consumer<String> diagnostic,
            java.util.function.Consumer<ResolvedStream> onResolved) throws IOException {
        return findEpisode(request, year, signal, diagnostic, (subject, episode) -> {
            ResolvedStream stream = resolveMedia(episode, signal, false);
            if (stream != null) onResolved.accept(stream);
            return stream;
        }, 3);
    }

    /** Discover source episode pages; no player page, CDN request or media probe is opened. */
    public List<MatchedEpisode> discoverEpisode(SourceEpisodeRequest request, String year,
            CancellationSignal signal, java.util.function.Consumer<String> diagnostic) throws IOException {
        return discoverEpisode(request, year, signal, diagnostic, ignored -> { });
    }

    public List<MatchedEpisode> discoverEpisode(SourceEpisodeRequest request, String year,
            CancellationSignal signal, java.util.function.Consumer<String> diagnostic,
            java.util.function.Consumer<MatchedEpisode> onDiscovered) throws IOException {
        return findEpisode(request, year, signal, diagnostic,
                (subject, episode) -> {
                    MatchedEpisode matched = new MatchedEpisode(subject, episode,
                            effectiveChannelTier(episode.channelName));
                    onDiscovered.accept(matched);
                    return matched;
                }, Integer.MAX_VALUE);
    }

    /** Resolve only a candidate that survived catalog/episode matching in this adapter. */
    public ResolvedStream resolveMatchedEpisode(MatchedEpisode candidate,
            CancellationSignal signal) throws IOException {
        verifySubject(candidate.subject);
        if (!source.stableKey().equals(candidate.episode.sourceKey)
                || !candidate.subject.remoteId.equals(candidate.episode.subjectRemoteId)
                || !MediaPlaybackAuthorization.isAuthorized(source.stableKey(),
                        candidate.subject.remoteId, candidate.episode.remoteId))
            throw new IOException("web-selector episode identity mismatch");
        throwIfCanceled(signal);
        return resolveMedia(candidate.episode, signal, true);
    }

    @FunctionalInterface
    private interface EpisodeResolver<T> {
        T resolve(SourceSubject subject, SourceEpisode episode) throws IOException;
    }

    private <T> List<T> findEpisode(SourceEpisodeRequest request, String year,
            CancellationSignal signal, java.util.function.Consumer<String> diagnostic,
            EpisodeResolver<T> resolver, int maxResults) throws IOException {
        String title = request.episode.title.isEmpty() ? request.episode.originalTitle : request.episode.title;
        JSONObject search = config.optJSONObject("searchConfig");
        if (search == null) search = config;
        JSONObject autoMatch = search.optJSONObject("autoMatch");
        JSONObject options = autoMatch == null ? search : autoMatch;
        if (!options.optBoolean("enabled", true)) return Collections.emptyList();
        int count = options.optInt("searchUseSubjectNamesCount", 1);
        java.util.function.Function<String, String> normalize =
                name -> SourceEpisodeRequest.onlineKeyword(name, options);
        Set<String> emitted = new LinkedHashSet<>();
        EpisodeResolver<T> unique = (subject, episode) -> emitted.add(subject.remoteId + "\u0000"
                + episode.channelName + "\u0000" + episode.remoteId)
                ? resolver.resolve(subject, episode) : null;
        return SourceSearchPipeline.searchResources(request, count, normalize,
                context == null ? null : context.getFilesDir(), ValidatedSourceStore.revision(source),
                episodeCacheTtl(), signal, query -> {
                    activeSearchKeyword = query;
                    keywordResources = keywordMatchedResources = 0;
                    SourceSearchPipeline.KeywordResult<T> cached = cachedEpisode(request, year, signal,
                            diagnostic, unique, maxResults);
                    if (cached != null) return cached;
                    List<T> rows = matchEpisodeCandidates(Collections.singletonList(query),
                            request.episode.sort, request.localNumber, request.episode.type, title, year,
                            signal, diagnostic, request, false, unique, maxResults, new LinkedHashSet<>());
                    return new SourceSearchPipeline.KeywordResult<>(rows, keywordResources > 0,
                            keywordMatchedResources > 0);
                });
    }

    private List<ResolvedStream> resolveExactEpisode(List<String> catalogSubjectNames,
            double catalogEpisodeSort, int localEpisodeNumber, int catalogEpisodeType,
            String catalogEpisodeName, String catalogYear, CancellationSignal signal,
            java.util.function.Consumer<String> diagnostic, SourceEpisodeRequest request,
            boolean seriesFallback, java.util.function.Consumer<ResolvedStream> onResolved)
            throws IOException {
        return matchEpisodeCandidates(catalogSubjectNames, catalogEpisodeSort, localEpisodeNumber,
                catalogEpisodeType, catalogEpisodeName, catalogYear, signal, diagnostic, request,
                seriesFallback, (subject, episode) -> {
                    ResolvedStream stream = resolveMedia(episode, signal, false);
                    if (stream != null) onResolved.accept(stream);
                    return stream;
                }, 3, new LinkedHashSet<>());
    }

    private <T> List<T> matchEpisodeCandidates(List<String> catalogSubjectNames,
            double catalogEpisodeSort, int localEpisodeNumber, int catalogEpisodeType,
            String catalogEpisodeName, String catalogYear, CancellationSignal signal,
            java.util.function.Consumer<String> diagnostic, SourceEpisodeRequest request,
            boolean seriesFallback, EpisodeResolver<T> resolver, int maxResults, Set<String> visited)
            throws IOException {
        if (catalogSubjectNames == null || catalogSubjectNames.isEmpty() || catalogEpisodeType < 0)
            return Collections.emptyList();
        ArrayList<T> streams = new ArrayList<>();
        IOException failure = null;
        int rowsFound = 0;
        boolean otherSeriesPart = false;
        for (String query : catalogSubjectNames) {
            throwIfCanceled(signal);
            if (query == null || query.trim().isEmpty()) continue;
            sourceSearchCalls++;
            List<SourceSubject> searchRows;
            try {
                searchRows = new ArrayList<>(searchSubjects(query, signal));
            } catch (IOException unavailable) {
                throwIfCanceled(signal);
                if (request == null || !SourceEpisodeRequest.retryWithAlias(unavailable)) {
                    if (!streams.isEmpty()) return Collections.unmodifiableList(streams);
                    throw unavailable;
                }
                failure = unavailable;
                continue;
            }
            sourceSearchRows += searchRows.size();
            rowsFound += searchRows.size();
            JSONObject searchConfig = config.optJSONObject("searchConfig");
            if (searchConfig == null) searchConfig = config;
            JSONObject options = searchConfig.optJSONObject("autoMatch");
            if (options == null) options = searchConfig;
            if (options.optBoolean("preferShorterName", true))
                searchRows.sort(java.util.Comparator.comparingInt(row -> row.name.length()));
            for (SourceSubject candidate : searchRows) {
                throwIfCanceled(signal);
                boolean combined = request != null && request.canMatchCombinedPage(candidate.name);
                boolean accepted = request == null
                        ? normalizeName(candidate.name).equals(normalizeName(query))
                        : request.acceptsCandidatePage(candidate.name);
                if (!combined && !accepted) {
                    if (request != null && request.isOtherSeriesPart(candidate.name)) otherSeriesPart = true;
                    if (request == null) continue;
                }
                if (!visited.add(candidate.remoteId)) continue;
                exactSourceSubjects++;
                try {
                    streams.addAll(resolveMatchedSubject(candidate, catalogEpisodeSort, localEpisodeNumber,
                            catalogEpisodeType, catalogEpisodeName, catalogYear, signal, diagnostic,
                            request, resolver, null, combined, maxResults - streams.size()));
                } catch (IOException unavailable) {
                    throwIfCanceled(signal);
                    failure = unavailable;
                    Log.i(TAG, "selectorCandidateSkipped source=" + source.id
                            + " stage=detail_or_episode type=" + unavailable.getClass().getSimpleName());
                }
                if (streams.size() >= maxResults) break;
            }
            // Primary keywords all contribute. A fallback stops only on an actual episode
            // match, never merely because a same-named page exists without this episode.
            if (streams.size() >= maxResults || seriesFallback && !streams.isEmpty()) break;
        }
        if (streams.isEmpty()) {
            if (failure != null) throw failure;
            if (rowsFound == 0) diagnostic.accept("search_empty");
            else if (exactSourceSubjects == 0)
                diagnostic.accept(otherSeriesPart ? "subject_other_part" : "subject_missing");
        }
        return Collections.unmodifiableList(streams);
    }

    private <T> List<T> resolveMatchedSubject(SourceSubject subject,
            double catalogEpisodeSort, int localEpisodeNumber, int catalogEpisodeType,
            String catalogEpisodeName, String catalogYear, CancellationSignal signal,
            java.util.function.Consumer<String> diagnostic, SourceEpisodeRequest request,
            EpisodeResolver<T> resolver,
            FetchResult detail, boolean combinedPage, int maxResults) throws IOException {
        verifySubject(subject);
        if (detail == null) detail = fetchSubjectPage(subject, signal);
        SourceSubject metadata = subjectMetadata(subject, detail);
        // A redirect's final URL must not replace the original URL-hashed identity.
        subject = new SourceSubject(subject.sourceKey, subject.remoteId, subject.name, subject.url,
                metadata.coverUrl, metadata.summary, metadata.releaseYear);
        sourceEpisodeCalls++;
        List<SourceEpisode> episodeRows = listEpisodes(subject, signal, detail);
        sourceEpisodeRows += episodeRows.size();
        keywordResources += episodeRows.size();
        boolean accepted = request == null || request.acceptsCandidatePage(subject.name)
                || request.canMatchCombinedPage(subject.name);
        if (accepted) keywordMatchedResources += episodeRows.size();
        // Upstream WEB filtering has no release-year veto. Site years are often stale on
        // combined pages, reissues and ongoing shows; catalog identity is retained separately.
        if (context != null && request != null && !episodeRows.isEmpty()) {
            episodeCache().put(episodeCacheKey(request, activeSearchKeyword),
                    new SelectorEpisodeCache.Page(subject, episodeRows, combinedPage),
                    System.currentTimeMillis(), episodeCacheTtl());
        }
        if (!accepted) return Collections.emptyList();
        return matchEpisodeRows(subject, episodeRows, catalogEpisodeSort, localEpisodeNumber,
                catalogEpisodeType, catalogEpisodeName, signal, diagnostic, request, resolver,
                combinedPage, maxResults, detail != null && declaresUnavailablePlaylist(detail.body));
    }

    private <T> List<T> matchEpisodeRows(SourceSubject subject, List<SourceEpisode> episodeRows,
            double catalogEpisodeSort, int localEpisodeNumber, int catalogEpisodeType,
            String catalogEpisodeName, CancellationSignal signal,
            java.util.function.Consumer<String> diagnostic, SourceEpisodeRequest request,
            EpisodeResolver<T> resolver, boolean combinedPage, int maxResults,
            boolean unavailablePlaylist) throws IOException {
        SourceEpisodeMatch<SourceEpisode> matcher = new SourceEpisodeMatch<>(
                catalogEpisodeSort, localEpisodeNumber, catalogEpisodeName, catalogEpisodeType);
        for (SourceEpisode candidate : episodeRows) {
            if (!episodeTypeMatches(catalogEpisodeType, candidate.type)) continue;
            String channelKey = normalizeName(candidate.channelName);
            if (matcher.consider(channelKey, candidate.remoteId, candidate.sort, candidate.name, candidate))
                exactSourceEpisodes++;
        }
        LinkedHashMap<String, SourceEpisode> perChannel = combinedPage
                ? SourceEpisodeMatch.combinedSeriesMatches(
                        episodeRows.stream().filter(item -> item.type == 0)
                                .collect(java.util.stream.Collectors.toList()), request,
                        item -> normalizeName(item.channelName), item -> item.remoteId, item -> item.sort)
                : request != null && request.splitSeason != null
                ? SourceEpisodeMatch.splitSeasonMatches(
                        episodeRows.stream().filter(item -> item.type == 0)
                                .collect(java.util.stream.Collectors.toList()), request, subject.name,
                        item -> normalizeName(item.channelName), item -> item.remoteId, item -> item.sort)
                : matcher.allMatchingResources();
        if (!combinedPage && request != null && request.splitSeason == null
                && request.hasContinuousCatalogNumbering()) {
            perChannel = SourceEpisodeMatch.numberedPartMatches(
                    episodeRows.stream().filter(item -> item.type == 0).collect(java.util.stream.Collectors.toList()),
                    request, item -> normalizeName(item.channelName), item -> item.remoteId, item -> item.sort, false);
            perChannel.putAll(matcher.allNamedCandidates());
        }
        if (request != null && (combinedPage || request.splitSeason != null) && !perChannel.isEmpty())
            diagnostic.accept("series_episode");
        if (perChannel.isEmpty()) {
            if (episodeRows.isEmpty() && unavailablePlaylist) {
                diagnostic.accept("source_lists_no_playback");
            } else {
                diagnostic.accept(matcher.hasAmbiguity() ? "episode_ambiguous"
                        : episodeRows.isEmpty() ? "episode_list_empty" : "episode_number");
            }
            return Collections.emptyList();
        }
        if (localEpisodeNumber > 0 && Math.abs(localEpisodeNumber - catalogEpisodeSort) > 0.0001
                && perChannel.values().stream().anyMatch(item ->
                        Math.abs(item.sort - localEpisodeNumber) < 0.0001))
            diagnostic.accept("local_episode");
        diagnostic.accept("resolving");

        ArrayList<T> result = new ArrayList<>();
        IOException lastError = null;
        for (Map.Entry<String, SourceEpisode> entry : orderedByChannelTier(perChannel)) {
            throwIfCanceled(signal);
            SourceEpisode episode = entry.getValue();
            if (!MediaPlaybackAuthorization.isAuthorized(source.stableKey(),
                    subject.remoteId, episode.remoteId)) continue;
            try {
                T item = resolver.resolve(subject, episode);
                if (item != null) result.add(item);
            } catch (IOException unavailable) {
                lastError = unavailable;
            }
            if (result.size() >= maxResults) break;
        }
        if (result.isEmpty()) {
            diagnostic.accept("media_unresolved");
            if (lastError != null) throw lastError;
        }
        return Collections.unmodifiableList(result);
    }

    private SelectorEpisodeCache episodeCache() {
        return new SelectorEpisodeCache(new java.io.File(context.getFilesDir(), "selector-episode-cache"));
    }

    private String episodeCacheKey(SourceEpisodeRequest request, String keyword) throws IOException {
        return "discovery-v6\u0000" + request.subject.identity.key + "\u0000" + ValidatedSourceStore.revision(source)
                + "\u0000" + keyword;
    }

    private long episodeCacheTtl() {
        JSONObject search = config.optJSONObject("searchConfig");
        if (search == null) search = config;
        return Math.max(0L, Math.min(6L * 60 * 60 * 1000,
                search.optLong("searchCacheTtl", 2L * 60 * 60 * 1000)));
    }

    private <T> SourceSearchPipeline.KeywordResult<T> cachedEpisode(SourceEpisodeRequest request, String year,
            CancellationSignal signal, java.util.function.Consumer<String> diagnostic,
            EpisodeResolver<T> resolver, int limit) throws IOException {
        if (context == null || episodeCacheTtl() <= 0) return null;
        List<SelectorEpisodeCache.Page> pages = episodeCache().get(episodeCacheKey(request, activeSearchKeyword),
                System.currentTimeMillis());
        ArrayList<T> results = new ArrayList<>();
        SourceEpisodeRequest freshness = request.freshnessRequest(java.time.LocalDate.now());
        for (SelectorEpisodeCache.Page page : pages) {
            throwIfCanceled(signal);
            if (!source.stableKey().equals(page.subject.sourceKey)) continue;
            boolean accepted = request.acceptsCandidatePage(page.subject.name);
            try {
                verifySubject(page.subject);
                String newestName = freshness.episode.title.isEmpty()
                        ? freshness.episode.originalTitle : freshness.episode.title;
                List<SourceEpisode> latest = matchEpisodeRows(page.subject, page.episodes,
                        freshness.episode.sort, freshness.localNumber, freshness.episode.type,
                        newestName, signal, ignored -> { }, freshness,
                        (subject, episode) -> episode, page.combined, limit, false);
                if (latest.isEmpty()) {
                    invalidateSourceMetadata();
                    continue;
                }
                keywordResources += page.episodes.size();
                if (!(page.combined ? accepted || request.canMatchCombinedPage(page.subject.name) : accepted)) continue;
                keywordMatchedResources += page.episodes.size();
                String selectedName = request.episode.title.isEmpty()
                        ? request.episode.originalTitle : request.episode.title;
                results.addAll(matchEpisodeRows(page.subject, page.episodes, request.episode.sort,
                        request.localNumber, request.episode.type, selectedName, signal,
                        ignored -> { }, request, resolver, page.combined, limit - results.size(), false));
                if (results.size() >= limit) break;
            } catch (IOException unavailable) {
                throwIfCanceled(signal);
                invalidateSourceMetadata();
                Log.i(TAG, "selectorCandidateSkipped source=" + source.id
                        + " stage=cache type=" + unavailable.getClass().getSimpleName());
            }
        }
        if (keywordResources > 0) {
            diagnostic.accept("episode_cache");
            Log.i(TAG, "selectorEpisodeCacheHit source=" + source.id + " candidates=" + results.size());
        }
        return keywordResources > 0 ? new SourceSearchPipeline.KeywordResult<>(results, true,
                keywordMatchedResources > 0) : null;
    }

    private void invalidateSourceMetadata() throws IOException {
        String prefix = ValidatedSourceStore.revision(source) + "\u0000";
        SEARCH_METADATA.removeMatching(key -> key.startsWith(prefix));
        EPISODE_METADATA.removeMatching(key -> key.startsWith(prefix));
    }

    private ResolvedStream resolveMedia(SourceEpisode episode, CancellationSignal signal,
            boolean selectedByPlayer) throws IOException {
        throwIfCanceled(signal);
        IOException lastError = null;
        if (MediaPlaybackAuthorization.CUSTOM_DM84_KEY.equals(source.stableKey())) {
            try {
                ResolvedStream direct = resolveDm84Player(episode, signal);
                if (direct != null) {
                    Log.i(TAG, "selectorPublicParserResolved source=dm84 format=" + direct.format);
                    return direct;
                }
            } catch (IOException unavailable) {
                lastError = unavailable;
                Log.i(TAG, "selectorPublicParserFailed source=dm84 type=" + unavailable.getClass().getSimpleName());
                // Transport retries already ran. A browser does not repair an exhausted
                // socket or a rejected parse response; leave that budget for another line.
                if (!(unavailable instanceof Dm84HttpResolver.Failure)
                        || !((Dm84HttpResolver.Failure) unavailable).browserMayHelp()) throw unavailable;
            }
        }
        boolean webViewFirst = context != null && (selectedByPlayer
                || "haixing-dongman".equals(source.id) || source.isCustom());
        ResolvedStream stream = null;
        if (webViewFirst) {
            try { stream = resolveWebViewVideo(episode, signal); }
            catch (IOException unavailable) { lastError = unavailable; }
        }
        if (stream == null && (signal == null || !signal.isCanceled())) {
            try {
                staticMediaAttempts++;
                stream = resolveStaticVideo(episode, signal);
                if (stream != null) {
                    staticMediaMatches++;
                    // Legacy IJK needs a preflight. Media3 opens the selected resource itself.
                    if (!selectedByPlayer) {
                        String reachability = probeMediaUrl(stream, signal);
                        if (reachability != null) {
                            staticMediaErrors++;
                            stream = null;
                        }
                    }
                }
            } catch (IOException unavailable) {
                staticMediaErrors++;
                lastError = unavailable;
            }
        }
        if (stream == null && context != null && !webViewFirst
                && (signal == null || !signal.isCanceled())) {
            try { stream = resolveWebViewVideo(episode, signal); }
            catch (IOException unavailable) { lastError = unavailable; }
        }
        throwIfCanceled(signal);
        if (stream == null && lastError != null) throw lastError;
        return stream;
    }


    /**
     * Confirm a statically extracted media URL really serves media, using the same headers the
     * player would send. Returns {@code null} when the URL is usable, otherwise a short
     * content-free reason.
     */
    private String probeMediaUrl(ResolvedStream stream, CancellationSignal signal) {
        String referer = stream.referer == null || stream.referer.isEmpty()
                ? stream.url : stream.referer;
        HttpURLConnection connection = null;
        try {
            URL url = sourceUrl(stream.url);
            connection = (HttpURLConnection) url.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (!stream.userAgent.isEmpty())
                connection.setRequestProperty("User-Agent", stream.userAgent);
            if (!stream.cookie.isEmpty())
                connection.setRequestProperty("Cookie", stream.cookie);
            if (!referer.isEmpty()) connection.setRequestProperty("Referer", referer);
            if ("m3u8".equals(stream.format)) {
                connection.setRequestProperty("Accept",
                        "application/vnd.apple.mpegurl, application/x-mpegURL, */*");
            } else {
                // A single byte is enough to prove the CDN serves the container.
                connection.setRequestProperty("Range", "bytes=0-0");
            }
            connection.setUseCaches(false);
            throwIfCanceled(signal);
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) return "http_" + status;
            if (!"m3u8".equals(stream.format)) return null;
            try (InputStream input = connection.getInputStream()) {
                byte[] head = new byte[16];
                int read = 0;
                while (read < head.length) {
                    int count = input.read(head, read, head.length - read);
                    if (count < 0) break;
                    read += count;
                }
                String prefix = new String(head, 0, read, StandardCharsets.US_ASCII).trim();
                return prefix.startsWith("#EXTM3U") ? null : "not_a_playlist";
            }
        } catch (IOException error) {
            return error.getClass().getSimpleName();
        } catch (RuntimeException error) {
            return "rejected";
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static Map<String, Integer> parseChannelTiers(JSONObject declared) {
        if (declared == null || declared.length() == 0) return Collections.emptyMap();
        LinkedHashMap<String, Integer> tiers = new LinkedHashMap<>();
        for (Iterator<String> keys = declared.keys(); keys.hasNext(); ) {
            String name = keys.next();
            int tier = declared.optInt(name, Integer.MAX_VALUE);
            tiers.put(normalizeName(name), tier);
        }
        return tiers;
    }

    /**
     * Try the source's preferred channel first. Animeko ranks its channels with channelTiers
     * (0 is best, larger values are backups); ignoring that order makes the first usable stream
     * come from whatever the page happens to list first, which is frequently a dead backup line.
     */
    private List<Map.Entry<String, SourceEpisode>> orderedByChannelTier(
            LinkedHashMap<String, SourceEpisode> perChannel) {
        ArrayList<Map.Entry<String, SourceEpisode>> ordered =
                new ArrayList<>(perChannel.entrySet());
        if (channelTiers.isEmpty()) return ordered;
        ordered.sort((left, right) -> {
            int leftTier = tierOf(normalizeName(left.getValue().channelName));
            int rightTier = tierOf(normalizeName(right.getValue().channelName));
            if (leftTier != rightTier) return Integer.compare(leftTier, rightTier);
            return 0;
        });
        return ordered;
    }

    private int tierOf(String normalizedChannel) {
        Integer tier = channelTiers.get(normalizedChannel);
        if (tier != null) return tier;
        // The source may label the same line differently on the page; fall back to a
        // containment match before treating it as unranked.
        for (Map.Entry<String, Integer> entry : channelTiers.entrySet()) {
            String known = entry.getKey();
            if (known.isEmpty() || normalizedChannel.isEmpty()) continue;
            if (known.contains(normalizedChannel) || normalizedChannel.contains(known))
                return entry.getValue();
        }
        return Integer.MAX_VALUE;
    }

    private ResolvedStream resolveWebViewVideo(SourceEpisode episode, CancellationSignal signal)
            throws IOException {
        webViewAttempts++;
        int channelTier = tierOf(normalizeName(episode.channelName));
        long timeoutMs = "haixing-dongman".equals(source.id) && channelTier == 1 ? 16_000L : 8_000L;
        long startedAt = android.os.SystemClock.elapsedRealtime();
        JSONObject matcher = config.optJSONObject("matchVideo");
        AnimekoSelectorWebViewResolver.Resolution resolution;
        try {
            resolution = AnimekoSelectorWebViewResolver.resolve(context, episode.url, matcher,
                    value(config, "userAgent", ""), timeoutMs, signal);
        } catch (IOException error) {
            webViewErrors++;
            Log.w(TAG, "selectorMediaResolveFailed error="
                    + error.getClass().getSimpleName());
            throw error;
        }
        webViewPageLoads += resolution.pageLoads;
        webViewRequests += resolution.requestCount;
        webViewBlockedRequests += resolution.blockedRequests;
        webViewNestedLoads += resolution.nestedLoads;
        if (resolution.timedOut) webViewTimeouts++;
        if (resolution.failed) webViewErrors++;
        String streamUrl = resolution.url;
        if (streamUrl == null || streamUrl.isEmpty()) {
            Log.i(TAG, "selectorMediaNotCaptured source=" + source.id
                    + " channelTier=" + channelTier
                    + " timedOut=" + resolution.timedOut + " requests=" + resolution.requestCount
                    + " blocked=" + resolution.blockedRequests
                    + " elapsedMs=" + (android.os.SystemClock.elapsedRealtime() - startedAt));
            return null;
        }
        String cookie = resolution.cookie.isEmpty() ? videoCookie : resolution.cookie;
        String format = SourceMediaTransport.detect(streamUrl, videoUserAgent, videoReferer, cookie, signal);
        Log.i(TAG, "selectorMediaResolved source=" + source.id
                + " channelTier=" + channelTier + " format=" + format
                + " elapsedMs=" + (android.os.SystemClock.elapsedRealtime() - startedAt));
        webViewMatches++;
        streamUrl = sourceUrl(streamUrl).toExternalForm();
        String referer = videoReferer;
        // Prefer the cookies the site's own player page installed: an anti-hotlink or session
        // cookie set by page JavaScript is required by the CDN and is not in the static config.
        return new ResolvedStream(source.stableKey(), source.name, episode.channelName,
                streamUrl, format, videoUserAgent, referer, cookie);
    }

    private ResolvedStream resolveDm84Player(SourceEpisode episode, CancellationSignal signal) throws IOException {
        Dm84HttpResolver resolver = new Dm84HttpResolver(
                (stage, address, body, referer, timeout) -> dm84Request(stage, address, body, referer, timeout, signal),
                () -> signal != null && signal.isCanceled(),
                (stage, attempt, status, elapsed, bytes, error) -> Log.i(TAG,
                        "dm84HttpStage stage=" + stage + " attempt=" + attempt + " status=" + status
                                + " elapsedMs=" + elapsed + " bytes=" + bytes + " error=" + error));
        String address = resolver.resolve(episode.url);
        if (address == null) return null;
        JSONObject matcher = config.optJSONObject("matchVideo");
        String media = matchingMediaUrl(address, compilePattern(matcher == null ? "" : matcher.optString("matchVideoUrl")));
        String format = mediaFormat(media);
        return format == null ? null : new ResolvedStream(source.stableKey(), source.name,
                episode.channelName, sourceUrl(media).toExternalForm(), format, videoUserAgent,
                videoReferer.isEmpty() ? Dm84ParserProtocol.ORIGIN : videoReferer, videoCookie);
    }

    private Dm84HttpResolver.Reply dm84Request(String stage, String address, byte[] body,
            String referer, int timeoutMs, CancellationSignal signal) throws IOException {
        String current = address;
        long deadline = monotonicMs() + timeoutMs;
        for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
            throwIfCanceled(signal);
            HttpURLConnection connection = (HttpURLConnection) sourceUrl(current).openConnection();
            try {
                int remaining = (int) Math.max(1, deadline - monotonicMs());
                connection.setConnectTimeout(Math.min(3000, remaining));
                connection.setReadTimeout(remaining);
                connection.setInstanceFollowRedirects(false); connection.setUseCaches(false);
                connection.setRequestMethod(body == null ? "GET" : "POST");
                connection.setRequestProperty("Accept", body == null ? "text/html" : "application/json");
                connection.setRequestProperty("Accept-Encoding", "identity");
                // The source player and its media use one request identity throughout this chain.
                connection.setRequestProperty("User-Agent", videoUserAgent);
                connection.setRequestProperty("Referer", referer);
                if (!videoCookie.isEmpty()) connection.setRequestProperty("Cookie", videoCookie);
                if (body != null) {
                    connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "application/json");
                    connection.setRequestProperty("Origin", "https://hhjx.hhplayer.com");
                    connection.setFixedLengthStreamingMode(body.length);
                }
                if (signal != null) signal.setOnCancelListener(() -> {
                    try { DISCONNECTS.execute(connection::disconnect); } catch (RuntimeException ignored) { }
                });
                throwIfCanceled(signal);
                if (body != null) try (java.io.OutputStream output = connection.getOutputStream()) { output.write(body); }
                int status = connection.getResponseCode();
                if (status >= 300 && status < 400 && body == null) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || redirects == MAX_REDIRECTS) throw new IOException("dm84_redirect_limit");
                    current = absoluteUrl(current, location);
                    if (current.isEmpty()) throw new IOException("dm84_redirect_invalid");
                    continue;
                }
                if (status != 200) return new Dm84HttpResolver.Reply(status, current, "");
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                int maximum = body == null ? MAX_RESPONSE_BYTES : 32768;
                try (InputStream input = connection.getInputStream()) {
                    byte[] buffer = new byte[4096]; int count;
                    while ((count = input.read(buffer)) != -1) {
                        throwIfCanceled(signal);
                        if (monotonicMs() >= deadline) throw new java.net.SocketTimeoutException("dm84_response_deadline");
                        if (output.size() + count > maximum) throw new IOException("dm84_response_limit");
                        output.write(buffer, 0, count);
                    }
                }
                return new Dm84HttpResolver.Reply(status, current, output.toString(StandardCharsets.UTF_8.name()));
            } finally {
                if (signal != null) signal.setOnCancelListener(null);
                connection.disconnect();
            }
        }
        throw new IOException("dm84_redirect_limit");
    }

    SourceDiagnostics sourceDiagnostics() {
        return new SourceDiagnostics(sourceSearchCalls, sourceSearchRows, exactSourceSubjects,
                sourceEpisodeCalls, sourceEpisodeRows, episodeResponseBytes, episodeHttpResponses,
                episodeChannelNodes, episodeListNodes, episodeCandidateNodes, exactSourceEpisodes,
                staticMediaAttempts, staticMediaMatches, staticMediaErrors, webViewAttempts, webViewMatches,
                webViewTimeouts, webViewErrors, webViewPageLoads, webViewRequests,
                webViewBlockedRequests, webViewNestedLoads, webViewEpisodeAttempts,
                webViewEpisodeRows, webViewEpisodeTimeouts, webViewEpisodeErrors);
    }

    private static String episodeRowsScript(JSONObject selector) throws IOException {
        String format = selector.optString("channelFormatId", "no-channel");
        boolean grouped = "index-grouped".equals(format);
        JSONObject fields = selector.optJSONObject(grouped
                ? "selectorChannelFormatFlattened" : "selectorChannelFormatNoChannel");
        if (fields == null) throw new IOException("episode selector config missing");
        String namesSelector = required(fields,
                grouped ? "selectEpisodesFromList" : "selectEpisodes");
        String linksSelector = fields.optString(
                grouped ? "selectEpisodeLinksFromList" : "selectEpisodeLinks", "").trim();
        String channelSelector = grouped ? required(fields, "selectChannelNames") : "";
        String listsSelector = grouped ? required(fields, "selectEpisodeLists") : "";
        if (namesSelector.length() > 512 || linksSelector.length() > 512
                || channelSelector.length() > 512 || listsSelector.length() > 512)
            throw new IOException("episode selector exceeds bound");
        String common = "const txt=e=>((e.getAttribute('title')||e.textContent||'').trim()).slice(0,256);"
                + "const href=e=>((e.getAttribute('href')||'').trim()).slice(0,2048);"
                + "const all=(r,s)=>{try{return Array.from(r.querySelectorAll(s)).slice(0," + MAX_ROWS + ")}catch(e){return []}};";
        if (grouped) {
            String links = linksSelector.isEmpty() ? "names"
                    : "all(r," + JSONObject.quote(linksSelector) + ")";
            return "(()=>{" + common
                    + "const channels=all(document," + JSONObject.quote(channelSelector)
                    + ").slice(0," + MAX_EPISODE_CHANNELS + ").map(txt);const roots=all(document,"
                    + JSONObject.quote(listsSelector) + ").slice(0," + MAX_EPISODE_CHANNELS + ");"
                    + "const lists=roots.map(r=>{const names=all(r,"
                    + JSONObject.quote(namesSelector) + ");"
                    + "const links=" + links + ";return names.map((e,i)=>({name:txt(e),"
                    + "href:href(links[i]||e)}));});"
                    + "return JSON.stringify({channels:channels,lists:lists});})()";
        }
        String links = linksSelector.isEmpty() ? "names"
                : "all(document," + JSONObject.quote(linksSelector) + ")";
        return "(()=>{" + common + "const names=all(document,"
                + JSONObject.quote(namesSelector) + ");const links=" + links
                + ";return JSON.stringify({rows:names.slice(0," + MAX_ROWS + ").map((e,i)=>({name:txt(e),"
                + "href:href(links[i]||e)}))});})()";
    }

    private static List<SourceEpisode> parseRenderedEpisodes(String encoded,
            AnimekoDefaultMediaSources.SourceConfig source, String pageUrl,
            JSONObject selector, SourceSubject subject) throws IOException {
        if (encoded == null || encoded.isEmpty()) return Collections.emptyList();
        final JSONObject root;
        try { root = new JSONObject(encoded); }
        catch (JSONException invalid) {
            throw new IOException("invalid rendered episode data", invalid);
        }
        ArrayList<SourceEpisode> result = new ArrayList<>();
        String format = selector.optString("channelFormatId", "no-channel");
        if ("index-grouped".equals(format)) {
            JSONObject fields = selector.optJSONObject("selectorChannelFormatFlattened");
            if (fields == null) return Collections.emptyList();
            JSONArray channels = root.optJSONArray("channels");
            JSONArray lists = root.optJSONArray("lists");
            int count = Math.min(channels == null ? 0 : channels.length(),
                    lists == null ? 0 : lists.length());
            String channelPattern = fields.optString("matchChannelName", "");
            String sortPattern = fields.optString("matchEpisodeSortFromName", "第\\s*(?<ep>.+)\\s*[话集]");
            for (int i = 0; i < count && i < MAX_EPISODE_CHANNELS; i++) {
                String label = channels.optString(i, "").trim();
                if (label.isEmpty()) continue;
                String channel = matchGroup(label, channelPattern, "ch");
                if (channel == null) continue;
                JSONArray rows = lists.optJSONArray(i);
                if (rows != null)
                    appendRenderedEpisodeRows(result, rows, source, subject, pageUrl,
                            sortPattern, channel);
            }
        } else if ("no-channel".equals(format)) {
            JSONObject fields = selector.optJSONObject("selectorChannelFormatNoChannel");
            JSONArray rows = root.optJSONArray("rows");
            if (fields != null && rows != null)
                appendRenderedEpisodeRows(result, rows, source, subject, pageUrl,
                        fields.optString("matchEpisodeSortFromName", "第\\s*(?<ep>.+)\\s*[话集]"), "");
        }
        return Collections.unmodifiableList(result);
    }

    private static void appendRenderedEpisodeRows(List<SourceEpisode> into, JSONArray rows,
            AnimekoDefaultMediaSources.SourceConfig source, SourceSubject subject,
            String pageUrl, String sortPattern, String channel) throws IOException {
        int channelLimit = into.size() + MAX_ROWS;
        for (int i = 0; i < rows.length() && into.size() < channelLimit; i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String name = row.optString("name", "").trim();
            String href = row.optString("href", "").trim();
            if (name.isEmpty() || href.isEmpty()) continue;
            String episodeUrl = absoluteUrl(episodePageBase(pageUrl), href);
            if (episodeUrl.isEmpty()) continue;
            String rawSort = matchGroup(name, sortPattern, "ep");
            into.add(new SourceEpisode(source.stableKey(), subject.remoteId,
                    identityForUrl(source.stableKey(), episodeUrl), name, episodeUrl,
                    parseSort(rawSort, name), episodeType(name), channel));
        }
    }

    private static String episodePageBase(String pageUrl) throws IOException {
        try {
            URL url = new URL(pageUrl);
            String path = url.getPath();
            int slash = path.lastIndexOf('/');
            String directory = slash < 0 ? "/" : path.substring(0, slash + 1);
            return new URL(url.getProtocol(), url.getHost(), url.getPort(), directory)
                    .toExternalForm();
        } catch (RuntimeException invalid) {
            throw new IOException("invalid Animeko episode page URL", invalid);
        }
    }

    static List<SourceSubject> parseSearchSubjects(
            AnimekoDefaultMediaSources.SourceConfig source, String responseUrl, Object payload)
            throws IOException {
        try {
            JSONObject config = new JSONObject(source.argumentsJson).optJSONObject("searchConfig");
            if (config == null) throw new IOException("web-selector search config missing");
            String linkBase = selectorLinkBase(config);
            String format = config.optString("subjectFormatId", "a");
            ArrayList<SourceSubject> result = new ArrayList<>();
            if ("a".equals(format) || "indexed".equals(format)) {
                if (!(payload instanceof String))
                    throw new IOException("HTML subject format received non-HTML response");
                Document document = Jsoup.parse((String) payload, responseUrl);
                if ("a".equals(format)) {
                    JSONObject fields = config.optJSONObject("selectorSubjectFormatA");
                    if (fields == null) throw new IOException("subject selector A missing");
                    Elements rows = document.select(required(fields, "selectLists"));
                    for (Element row : rows) {
                        addSubject(result, source, responseUrl, linkBase,
                                firstNonBlank(row.attr("title"), row.text()), row.attr("href"),
                                fields.optString("linkTemplate", ""), row);
                        if (result.size() >= MAX_ROWS) break;
                    }
                } else {
                    JSONObject fields = config.optJSONObject("selectorSubjectFormatIndexed");
                    if (fields == null) throw new IOException("indexed subject selector missing");
                    List<String> names = selectedTexts(document,
                            required(fields, "selectNames"), false);
                    List<String> links = selectedAttributes(document,
                            required(fields, "selectLinks"), "href");
                    Elements linkNodes = document.select(required(fields, "selectLinks"));
                    int count = Math.min(names.size(), links.size());
                    for (int i = 0; i < count && i < MAX_ROWS; i++)
                        addSubject(result, source, responseUrl, linkBase, names.get(i), links.get(i),
                                fields.optString("linkTemplate", ""),
                                i < linkNodes.size() ? linkNodes.get(i) : null);
                }
            } else if ("json-path-indexed".equals(format)) {
                JSONObject fields = config.optJSONObject("selectorSubjectFormatJsonPathIndexed");
                if (fields == null) throw new IOException("JSONPath subject selector missing");
                List<String> names = evaluateJsonPath(payload, required(fields, "selectNames"));
                List<String> links = evaluateJsonPath(payload, required(fields, "selectLinks"));
                // Preserve missing scalar values in both lists. Dropping them independently can
                // pair one title with another row's URL and play the wrong work.
                if (names.size() != links.size())
                    throw new IOException("web-selector JSONPath result cardinality mismatch");
                int count = names.size();
                for (int i = 0; i < count && i < MAX_ROWS; i++)
                    addSubject(result, source, responseUrl, linkBase, names.get(i), links.get(i),
                        fields.optString("linkTemplate", ""), null);
            } else {
                throw new IOException("unsupported web-selector subject format");
            }
            return Collections.unmodifiableList(result);
        } catch (JSONException | IllegalArgumentException e) {
            throw new IOException("invalid web-selector subject config", e);
        }
    }

    /** Animeko resolves subject links against rawBaseUrl, or the configured search origin. */
    private static String selectorLinkBase(JSONObject config) throws IOException {
        String raw = config.optString("rawBaseUrl", "").trim();
        try {
            URL url = new URL(raw.isEmpty() ? required(config, "searchUrl") : raw);
            String protocol = url.getProtocol();
            if (!("http".equalsIgnoreCase(protocol) || "https".equalsIgnoreCase(protocol))
                    || url.getHost().isEmpty() || url.getUserInfo() != null)
                throw new IOException("invalid web-selector base URL");
            if (!raw.isEmpty()) return url.toExternalForm();
            return new URL(protocol, url.getHost(), url.getPort(), "/").toExternalForm();
        } catch (java.net.MalformedURLException invalid) {
            throw new IOException("invalid web-selector base URL", invalid);
        }
    }

    static List<SourceEpisode> parseEpisodes(
            AnimekoDefaultMediaSources.SourceConfig source, String pageUrl, Object payload,
            JSONObject config, SourceSubject subject) throws IOException {
        if (!(payload instanceof String))
            throw new IOException("web-selector episode page is not HTML");
        Document document = Jsoup.parse((String) payload, pageUrl);
        String format = config.optString("channelFormatId", "no-channel");
        ArrayList<SourceEpisode> result = new ArrayList<>();
        if ("index-grouped".equals(format)) {
            JSONObject fields = config.optJSONObject("selectorChannelFormatFlattened");
            if (fields == null) throw new IOException("grouped episode selector missing");
            Elements channelNodes = document.select(required(fields, "selectChannelNames"));
            Elements lists = document.select(required(fields, "selectEpisodeLists"));
            int count = Math.min(channelNodes.size(), lists.size());
            for (int i = 0; i < count && i < MAX_EPISODE_CHANNELS; i++) {
                String label = channelNodes.get(i).text().trim();
                String channel = matchGroup(label, fields.optString("matchChannelName", ""), "ch");
                if (channel == null) continue;
                appendEpisodeRows(result, source, subject, pageUrl, lists.get(i),
                        fields, required(fields, "selectEpisodesFromList"),
                        fields.optString("selectEpisodeLinksFromList", ""), channel);
            }
        } else if ("no-channel".equals(format)) {
            JSONObject fields = config.optJSONObject("selectorChannelFormatNoChannel");
            if (fields == null) throw new IOException("no-channel episode selector missing");
            appendEpisodeRows(result, source, subject, pageUrl, document, fields,
                    required(fields, "selectEpisodes"),
                    fields.optString("selectEpisodeLinks", ""), "");
        } else {
            throw new IOException("unsupported web-selector channel format");
        }
        return Collections.unmodifiableList(result);
    }

    private static void appendEpisodeRows(List<SourceEpisode> result,
            AnimekoDefaultMediaSources.SourceConfig source, SourceSubject subject,
            String pageUrl, Element root, JSONObject fields, String selectNames,
            String selectLinks, String channel) throws IOException {
        Elements names = root.select(selectNames);
        Elements links = selectLinks.trim().isEmpty() ? new Elements()
                : root.select(selectLinks);
        String sortRegex = fields.optString("matchEpisodeSortFromName", "第\\s*(?<ep>.+)\\s*[话集]");
        int channelLimit = result.size() + MAX_ROWS;
        for (int i = 0; i < names.size() && result.size() < channelLimit; i++) {
            Element row = names.get(i);
            String name = firstNonBlank(row.attr("title"), row.text()).trim();
            if (name.isEmpty()) continue;
            String href = i < links.size() ? links.get(i).attr("href") : row.attr("href");
            String episodeUrl = absoluteUrl(episodePageBase(pageUrl), href);
            if (episodeUrl.isEmpty()) continue;
            String rawSort = matchGroup(name, sortRegex, "ep");
            double sort = parseSort(rawSort, name);
            int type = episodeType(name);
            result.add(new SourceEpisode(source.stableKey(), subject.remoteId,
                    identityForUrl(source.stableKey(), episodeUrl), name, episodeUrl,
                    sort, type, channel));
        }
    }

    private static void addSubject(List<SourceSubject> into,
            AnimekoDefaultMediaSources.SourceConfig source, String responseUrl, String linkBase,
            String name, String rawLink, String linkTemplate, Element cardNode)
            throws IOException {
        String safeName = name == null ? "" : name.trim();
        String link = rawLink == null ? "" : rawLink.trim();
        if (safeName.isEmpty() || link.isEmpty()) return;
        if (linkTemplate != null && !linkTemplate.trim().isEmpty())
            link = linkTemplate.replace("{value}", link);
        String absolute = absoluteUrl(linkBase, link);
        if (absolute.isEmpty()) return;
        String id = identityForUrl(source.stableKey(), absolute);
        for (SourceSubject old : into) if (old.remoteId.equals(id)) return;
        String cover = cardCover(cardNode, responseUrl);
        into.add(new SourceSubject(source.stableKey(), id, safeName, absolute,
                cover, ""));
    }

    private static String firstMeta(Document page, String... keys) {
        for (String key : keys) {
            Element meta = page.selectFirst("meta[property=\"" + key
                    + "\"],meta[name=\"" + key + "\"]");
            if (meta == null) continue;
            String value = meta.hasAttr("content") ? meta.attr("content").trim() : "";
            if (!value.isEmpty()) return value;
        }
        return "";
    }

    /** Lazy-load attributes used by MACCMS/Stui themes instead of a plain {@code <img src>}. */
    private static final String[] CARD_COVER_ATTRIBUTES = {
            "data-original", "data-src", "data-lazy-src", "data-original-src", "data-echo",
            "data-lazy", "data-url", "data-bg", "data-background", "data-cover", "poster"};

    /**
     * Extract the poster for one search-result card.
     *
     * <p>Most MACCMS/Stui themes do not put the artwork on an {@code <img>}: the card carries a
     * {@code lazyload} anchor or div whose {@code data-original} is turned into a CSS
     * background-image by page script. Looking only for {@code <img>} silently produced an empty
     * cover for those sites, so each ancestor level is probed for an image, then for a
     * lazy-load attribute carrier, then for an inline background-image.
     */
    private static String cardCover(Element node, String pageUrl) {
        Element current = node;
        for (int depth = 0; current != null && depth < 5; depth++, current = current.parent()) {
            for (Element image : current.select("img")) {
                String absolute = absoluteUrl(pageUrl, firstImageAttribute(image));
                if (isUsableCover(absolute)) return absolute;
            }
            for (String attribute : CARD_COVER_ATTRIBUTES) {
                for (Element carrier : current.select("[" + attribute + "]")) {
                    String absolute = absoluteUrl(pageUrl, carrier.attr(attribute));
                    if (isUsableCover(absolute)) return absolute;
                }
            }
            for (Element carrier : current.select("[style*=background-image]")) {
                String absolute = absoluteUrl(pageUrl,
                        backgroundImageUrl(carrier.attr("style")));
                if (isUsableCover(absolute)) return absolute;
            }
        }
        return "";
    }

    private static String firstImageAttribute(Element image) {
        String value = image.attr("data-original");
        if (value.isEmpty()) value = image.attr("data-src");
        if (value.isEmpty()) value = image.attr("data-lazy-src");
        if (value.isEmpty()) value = image.attr("data-echo");
        if (value.isEmpty()) value = image.attr("src");
        if (value.isEmpty()) value = image.attr("srcset").split(",", 2)[0].trim()
                .split("\\s+", 2)[0];
        return value;
    }

    private static String backgroundImageUrl(String style) {
        if (style == null || style.isEmpty()) return "";
        int start = style.toLowerCase(Locale.ROOT).indexOf("url(");
        if (start < 0) return "";
        int end = style.indexOf(')', start + 4);
        if (end < 0) return "";
        String value = style.substring(start + 4, end).trim();
        if (value.length() > 1 && (value.charAt(0) == '\'' || value.charAt(0) == '"'))
            value = value.substring(1, value.length() - 1);
        return value.trim();
    }

    /** Reject 1x1 spacers and site chrome that would render as a meaningless card image. */
    private static boolean isUsableCover(String absolute) {
        if (absolute == null || absolute.isEmpty()) return false;
        String lower = absolute.toLowerCase(Locale.ROOT);
        if (lower.startsWith("data:")) return false;
        return !lower.contains("blank.gif") && !lower.contains("spacer.gif")
                && !lower.contains("placeholder") && !lower.contains("loading.gif")
                && !lower.contains("/statics/icon/") && !lower.contains("/static/icon/");
    }

    private static String firstDetailImage(Document page) {
        Elements images = page.select(".module-info-poster img,.detail-pic img,.cover img,"
                + ".pic img,.poster img,.module-item-pic img,img[data-original],img[data-src]");
        for (Element image : images) {
            String value = image.attr("data-original");
            if (value.isEmpty()) value = image.attr("data-src");
            if (value.isEmpty()) value = image.attr("src");
            if (!value.isEmpty() && !value.startsWith("data:")) return value;
        }
        return "";
    }

    private static String firstDetailSummary(Document page) {
        Elements descriptions = page.select(".module-info-introduction,.module-info-content ."
                + "content,.detail-content .content,.video-info-content,.video-info .desc,"
                + ".detail-desc,.description,.intro,.desc");
        for (Element element : descriptions) {
            String value = element.text().trim();
            if (value.length() >= 8) return value;
        }
        return "";
    }

    private ResolvedStream resolveStaticVideo(SourceEpisode episode,
            CancellationSignal signal) throws IOException {
        JSONObject matcher = config.optJSONObject("matchVideo");
        String videoPattern = matcher == null ? "" : matcher.optString("matchVideoUrl", "");
        Pattern videoRegex = compilePattern(videoPattern);
        Pattern nestedRegex = nestedVideoPattern(matcher);
        LinkedHashSet<String> visited = new LinkedHashSet<>();
        return inspectPage(episode.url, episode.url, videoRegex, nestedRegex,
                episode.channelName, signal, visited, 0);
    }

    static Pattern nestedVideoPattern(JSONObject matcher) throws IOException {
        return matcher == null || !matcher.optBoolean("enableNestedUrl", true) ? null
                : compilePattern(matcher.optString("matchNestedUrl", ""));
    }

    private ResolvedStream inspectPage(String pageUrl, String referer, Pattern videoRegex,
            Pattern nestedRegex, String channelName, CancellationSignal signal,
            Set<String> visited, int depth)
            throws IOException {
        if (depth > MAX_NESTED_PAGES || !visited.add(pageUrl)) return null;
        FetchResult response = fetch(pageUrl, "text/html,application/json,video/*,*/*;q=0.8",
                referer, signal);
        if (response.status == 404 || response.status == 204) return null;
        String body = new String(response.body, StandardCharsets.UTF_8);
        List<String> candidates = extractUrlCandidates(body, response.finalUrl);

        for (String candidate : candidates) {
            String streamUrl = matchingMediaUrl(candidate, videoRegex);
            if (!streamUrl.isEmpty()) {
                String format = SourceMediaTransport.detect(streamUrl, videoUserAgent, videoReferer, videoCookie, signal);
                // A source page can point to a different host than its search/detail page.
                // Apply the same DNS-based public-address check before returning that media
                // URL to the isolated provider's proxy.
                streamUrl = sourceUrl(streamUrl).toExternalForm();
                String finalReferer = videoReferer;
                return new ResolvedStream(source.stableKey(), source.name,
                        channelName, streamUrl, format, videoUserAgent, finalReferer, videoCookie);
            }
        }
        if (depth >= MAX_NESTED_PAGES) return null;
        for (String candidate : candidates) {
            if (!matches(nestedRegex, candidate) || visited.contains(candidate)) continue;
            ResolvedStream nested = inspectPage(candidate, response.finalUrl,
                    videoRegex, nestedRegex, channelName, signal, visited, depth + 1);
            if (nested != null) return nested;
        }
        return null;
    }

    static List<String> extractUrlCandidates(String body, String pageUrl)
            throws IOException {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        String normalized = decodeUnicodeEscapes(body).replace("\\/", "/")
                .replace("&amp;", "&");
        Document document = Jsoup.parse(normalized, pageUrl);
        for (Element element : document.getAllElements()) {
            for (String attribute : new String[]{"href", "src", "data-url", "data-src",
                    "data-play", "content"}) {
                if (!element.hasAttr(attribute)) continue;
                String absolute = absoluteUrl(pageUrl, element.attr(attribute));
                if (!absolute.isEmpty()) result.add(absolute);
                if (result.size() >= MAX_CANDIDATE_URLS) return new ArrayList<>(result);
            }
        }
        Matcher matcher = URL_TOKEN.matcher(normalized);
        while (matcher.find() && result.size() < MAX_CANDIDATE_URLS) {
            String candidate = matcher.group().replaceAll("[),;\\]}]+$", "");
            String absolute = absoluteUrl(pageUrl, candidate);
            if (!absolute.isEmpty()) result.add(absolute);
        }
        return new ArrayList<>(result);
    }

    private static final Pattern JSON_UNICODE_ESCAPE = Pattern.compile("\\\\u([0-9a-fA-F]{4})");

    /**
     * Decode JSON {@code &#92;uXXXX} escapes before URL extraction.
     *
     * <p>MACCMS/Stui player pages embed their stream list as a JSON blob whose URL fields use
     * escaped slashes and {@code &#92;uXXXX} escapes for non-ASCII path segments. Only escaped
     * slashes used to be unescaped, so such a segment stayed as literal escape text and the
     * upstream manifest request answered 404: the proxy failed at {@code rewrite_hls_playlist},
     * IJK reported a terminal open error with zero bytes moved, and the player buffered forever.
     */
    static String decodeUnicodeEscapes(String value) {
        if (value == null || value.indexOf("\\u") < 0) return value;
        Matcher matcher = JSON_UNICODE_ESCAPE.matcher(value);
        StringBuffer decoded = new StringBuffer(value.length());
        while (matcher.find()) {
            int codePoint;
            try {
                codePoint = Integer.parseInt(matcher.group(1), 16);
            } catch (NumberFormatException invalid) {
                continue;
            }
            matcher.appendReplacement(decoded,
                    Matcher.quoteReplacement(new String(Character.toChars(codePoint))));
        }
        matcher.appendTail(decoded);
        return decoded.toString();
    }

    static String matchingMediaUrl(String candidate, Pattern matcher) {
        if (candidate == null || candidate.length() > 4096) return "";
        Matcher match = matcher == null ? null : matcher.matcher(candidate);
        if (match != null && match.find()) {
            try {
                String captured = match.group("v");
                if (captured != null && !captured.trim().isEmpty())
                    return cleanCandidate(captured.trim());
            } catch (IllegalArgumentException ignored) { }
            return cleanCandidate(candidate);
        }
        // A configured matcher is an explicit source rule. A familiar extension alone must
        // not turn a rejected URL into a valid candidate.
        if (matcher != null) return "";
        String format = mediaFormat(candidate);
        return format == null ? "" : cleanCandidate(candidate);
    }

    private FetchResult fetch(String address, String accept, String referer,
            CancellationSignal signal) throws IOException {
        return SourceRequestPolicy.call(signal, () -> fetchOnce(address, accept, referer, signal));
    }

    private FetchResult fetchOnce(String address, String accept, String referer,
            CancellationSignal signal) throws IOException {
        String current = address;
        for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
            URL url = sourceUrl(current);
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(READ_TIMEOUT_MS);
                connection.setRequestMethod("GET");
                connection.setRequestProperty("Accept", accept);
                connection.setRequestProperty("Accept-Encoding", "identity");
                connection.setRequestProperty("User-Agent", requestUserAgent());
                if (!videoCookie.isEmpty())
                    connection.setRequestProperty("Cookie", videoCookie);
                if (referer != null && !referer.isEmpty())
                    connection.setRequestProperty("Referer", referer);
                connection.setUseCaches(false);
                if (signal != null) signal.setOnCancelListener(() -> {
                    try {
                        DISCONNECTS.execute(connection::disconnect);
                    } catch (RuntimeException ignored) {
                        // The bounded disconnect queue may be saturated; socket timeouts and
                        // the worker interrupt still bound the request in that case.
                    }
                });
                throwIfCanceled(signal);
                int status = connection.getResponseCode();
                if (status >= 300 && status < 400) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || redirects == MAX_REDIRECTS)
                        throw new IOException("web-selector redirect limit exceeded");
                    current = absoluteUrl(current, location);
                    if (current.isEmpty()) throw new IOException("invalid web-selector redirect");
                    continue;
                }
                if (status == 429) throw new SourceHttpException(status);
                if (status == 404 || status == 204)
                    return new FetchResult(status, current, new byte[0]);
                if (status < 200 || status >= 300) throw new SourceHttpException(status);
                try (InputStream input = connection.getInputStream()) {
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        throwIfCanceled(signal);
                        if (output.size() + count > MAX_RESPONSE_BYTES)
                            throw new IOException("web-selector response exceeds size limit");
                        output.write(buffer, 0, count);
                    }
                    return new FetchResult(status, current, output.toByteArray());
                }
            } finally {
                if (signal != null) signal.setOnCancelListener(null);
                connection.disconnect();
            }
        }
        throw new IOException("web-selector redirect limit exceeded");
    }

    private String requestUserAgent() {
        return value(config, "userAgent", "BiliCacheFix/1.197 (Android; isolated source adapter)");
    }

    static URL sourceUrl(String address) throws IOException {
        try {
            URI uri = URI.create(address);
            String scheme = uri.getScheme();
            if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getHost().isEmpty())
                throw new IOException("unsupported source URL");
            return uri.toURL();
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid source URL", e);
        }
    }

    private void awaitSearchInterval(CancellationSignal signal) throws IOException {
        // Animeko's requestInterval separates searches, not detail pages, redirects or media IO.
        int interval = Math.max(0, Math.min(30_000, config.optInt("requestInterval", 3_000)));
        if (interval == 0) return;
        RateLimiter limiter = RATE_LIMITERS.computeIfAbsent(source.stableKey(), ignored -> new RateLimiter());
        limiter.await(interval, signal);
    }

    private static String searchAccept(JSONObject config) {
        return "json-path-indexed".equals(config.optString("subjectFormatId", ""))
                ? "application/json,text/html;q=0.8,*/*;q=0.5"
                : "text/html,application/xhtml+xml,*/*;q=0.8";
    }

    static Object parsePayload(byte[] body) throws IOException {
        String text = new String(body, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) return text;
        char first = text.charAt(0);
        // Android's JSONTokener accepts unquoted literals. Passing an HTML document that begins
        // with <!doctype html> to nextValue() therefore returns only the first token, "<!doctype",
        // silently discarding the entire document before the CSS selector parser can see it.
        // Only attempt JSON parsing for JSON containers or a quoted JSON string.
        if (first != '{' && first != '[' && first != '"') return text;
        try {
            Object value = new JSONTokener(text).nextValue();
            if (value instanceof String) return value;
            if (value instanceof JSONObject || value instanceof JSONArray) return value;
        } catch (JSONException ignored) { }
        return text;
    }

    private static List<String> selectedTexts(Document document, String selector,
                                               boolean preferTitle) {
        ArrayList<String> result = new ArrayList<>();
        for (Element element : document.select(selector)) {
            String value = preferTitle ? firstNonBlank(element.attr("title"), element.text())
                    : element.text();
            if (!value.trim().isEmpty()) result.add(value.trim());
        }
        return result;
    }

    private static List<String> selectedAttributes(Document document, String selector,
                                                     String attribute) {
        ArrayList<String> result = new ArrayList<>();
        for (Element element : document.select(selector)) {
            String value = element.attr(attribute).trim();
            if (!value.isEmpty()) result.add(value);
        }
        return result;
    }

    static List<String> evaluateJsonPath(Object root, String path) throws IOException {
        if (path == null || !path.startsWith("$"))
            throw new IOException("unsupported JSONPath expression");
        ArrayList<Object> current = new ArrayList<>();
        current.add(root);
        int index = 1;
        while (index < path.length()) {
            if (path.startsWith("[*]", index)) {
                ArrayList<Object> next = new ArrayList<>();
                for (Object item : current) {
                    if (item instanceof JSONArray) {
                        JSONArray array = (JSONArray) item;
                        for (int i = 0; i < array.length(); i++) next.add(array.opt(i));
                    } else if (item instanceof JSONObject) {
                        JSONObject object = (JSONObject) item;
                        java.util.Iterator<String> keys = object.keys();
                        while (keys.hasNext()) next.add(object.opt(keys.next()));
                    }
                }
                current = next;
                index += 3;
                continue;
            }
            if (path.charAt(index) == '.') {
                int start = ++index;
                while (index < path.length() && isPathName(path.charAt(index))) index++;
                if (start == index) throw new IOException("invalid JSONPath property");
                current = property(current, Collections.singletonList(path.substring(start, index)));
                continue;
            }
            if (path.startsWith("['", index)) {
                int end = path.indexOf(']', index + 2);
                if (end < 0) throw new IOException("invalid JSONPath union");
                String inside = path.substring(index + 1, end);
                ArrayList<String> keys = new ArrayList<>();
                Matcher matcher = Pattern.compile("'([^']+)'").matcher(inside);
                while (matcher.find()) keys.add(matcher.group(1));
                if (keys.isEmpty()) throw new IOException("empty JSONPath union");
                current = property(current, keys);
                index = end + 1;
                continue;
            }
            throw new IOException("unsupported JSONPath expression");
        }
        ArrayList<String> result = new ArrayList<>();
        for (Object item : current) {
            result.add(jsonScalar(item));
            if (result.size() >= MAX_ROWS) break;
        }
        return result;
    }

    private static ArrayList<Object> property(List<Object> input, List<String> keys) {
        ArrayList<Object> result = new ArrayList<>();
        for (Object item : input) {
            Object selected = JSONObject.NULL;
            if (item instanceof JSONObject) {
                JSONObject object = (JSONObject) item;
                for (String key : keys) {
                    Object value = object.opt(key);
                    if (value != null && value != JSONObject.NULL) {
                        selected = value;
                        break;
                    }
                }
            }
            result.add(selected);
        }
        return result;
    }

    private static String jsonScalar(Object value) {
        if (value == null || value == JSONObject.NULL) return "";
        if (value instanceof String || value instanceof Number || value instanceof Boolean)
            return String.valueOf(value).trim();
        return "";
    }

    private static boolean isPathName(char value) {
        return Character.isLetterOrDigit(value) || value == '_' || value == '$';
    }

    private static String matchGroup(String value, String regex, String group) throws IOException {
        if (regex == null || regex.isEmpty()) return value;
        Pattern pattern = compilePattern(regex);
        if (pattern == null) throw new IOException("invalid source selector regex");
        Matcher matcher = pattern.matcher(value);
        if (!matcher.find()) return null;
        try {
            String capture = matcher.group(group);
            return capture == null ? null : capture.trim();
        } catch (IllegalArgumentException ignored) {
            return matcher.group().trim();
        }
    }

    private static Pattern compilePattern(String regex) throws IOException {
        if (regex == null || regex.isEmpty() || "$^".equals(regex)) return null;
        if (regex.length() > 2048) throw new IOException("source regex exceeds bound");
        try { return Pattern.compile(regex, Pattern.CASE_INSENSITIVE); }
        catch (RuntimeException e) { throw new IOException("invalid source regex", e); }
    }

    private static boolean matches(Pattern pattern, String value) {
        return pattern != null && value != null && value.length() <= 4096
                && pattern.matcher(value).find();
    }

    static String mediaFormat(String value) {
        try {
            URI uri = URI.create(value);
            String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
            if (path.endsWith(".m3u8")) return "m3u8";
            if (path.endsWith(".mp4") || path.endsWith(".m4v")) return "mp4";
        } catch (IllegalArgumentException ignored) { }
        return null;
    }

    private static String cleanCandidate(String value) {
        return value.replace("\\/", "/").replace("&amp;", "&").trim();
    }

    private static String absoluteUrl(String base, String candidate) {
        if (candidate == null || candidate.trim().isEmpty()) return "";
        try {
            String link = candidate.trim().replace("\\/", "/").replace("&amp;", "&");
            URL resolved = new URL(new URL(base), link);
            URI uri = resolved.toURI();
            String scheme = uri.getScheme();
            if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getHost().isEmpty()) return "";
            return uri.toASCIIString();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String encodeSegment(String value) throws IOException {
        try { return URLEncoder.encode(value, "UTF-8").replace("+", "%20"); }
        catch (java.io.UnsupportedEncodingException impossible) {
            throw new IOException("UTF-8 unavailable", impossible);
        }
    }

    private static String normalizeName(String value) {
        if (value == null) return "";
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT);
        StringBuilder result = new StringBuilder(normalized.length());
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            int kind = Character.getType(c);
            if (!Character.isWhitespace(c) && !Character.isSpaceChar(c)
                    && kind != Character.CONNECTOR_PUNCTUATION
                    && kind != Character.DASH_PUNCTUATION
                    && kind != Character.START_PUNCTUATION
                    && kind != Character.END_PUNCTUATION
                    && kind != Character.OTHER_PUNCTUATION
                    && kind != Character.INITIAL_QUOTE_PUNCTUATION
                    && kind != Character.FINAL_QUOTE_PUNCTUATION) result.append(c);
        }
        return result.toString();
    }

    private static double parseSort(String raw, String name) {
        return me.him188.ani.app.domain.mediasource.UpstreamEpisodeParsing.INSTANCE.number(name, raw);
    }

    private static int episodeType(String name) {
        String value = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (value.contains("ova") || value.contains("oad") || value.contains("sp")
                || value.contains("特别篇") || value.contains("特別篇")
                || value.contains("番外")) return 1;
        if (value.contains("op") && (value.contains("片头") || value.contains("opening"))) return 2;
        if (value.contains("ed") && (value.contains("片尾") || value.contains("ending"))) return 3;
        if (value.contains("预告") || value.contains("預告") || value.contains("trailer")) return 4;
        return 0;
    }

    private static boolean episodeTypeMatches(int catalogType, int sourceType) {
        // Upstream permits a requested special to match an ordinary numbered resource.
        // Many sites place specials in the same continuous playlist as the main story.
        if (catalogType > 0) return sourceType == 0 || sourceType == catalogType;
        return catalogType == 0 && sourceType == 0;
    }

    private static String identityForUrl(String sourceKey, String url) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((sourceKey + "\u0000" + url).getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder("urlsha256:");
            for (byte value : digest) result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 unavailable", impossible);
        }
    }

    private void verifySubject(SourceSubject subject) throws IOException {
        if (subject == null || !source.stableKey().equals(subject.sourceKey)
                || !identityForUrl(source.stableKey(), subject.url).equals(subject.remoteId))
            throw new IOException("web-selector subject identity mismatch");
    }

    private static String required(JSONObject object, String key) throws IOException {
        String result = object.optString(key, "").trim();
        if (result.isEmpty()) throw new IOException("web-selector field missing: " + key);
        return result;
    }

    private static String value(JSONObject object, String key, String fallback) {
        String value = object == null ? "" : object.optString(key, "").trim();
        return value.isEmpty() ? fallback : value;
    }

    private static String firstNonBlank(String first, String second) {
        return first == null || first.trim().isEmpty() ? second : first;
    }

    private static void throwIfCanceled(CancellationSignal signal) throws IOException {
        if (signal != null && signal.isCanceled()) throw new IOException("source request cancelled");
    }

    private static long monotonicMs() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    /** An exact catalog match, still pointing to a source episode page rather than a CDN. */
    public static final class MatchedEpisode {
        public final SourceSubject subject;
        public final SourceEpisode episode;
        public final int tier;

        MatchedEpisode(SourceSubject subject, SourceEpisode episode, int tier) {
            this.subject = subject;
            this.episode = episode;
            this.tier = tier;
        }
    }

    private int effectiveChannelTier(String channel) {
        int configured = tierOf(normalizeName(channel));
        if (configured != Integer.MAX_VALUE) return configured;
        try { return Math.max(0, new JSONObject(source.argumentsJson).optInt("tier", 0)); }
        catch (org.json.JSONException invalid) { return 0; }
    }

    public static final class SourceSubject {
        public final String sourceKey;
        public final String remoteId;
        public final String name;
        public final String url;
        public final String coverUrl;
        public final String summary;
        /** A source-declared release year, or empty when absent or conflicting. */
        public final String releaseYear;

        private SourceSubject(String sourceKey, String remoteId, String name, String url,
                              String coverUrl, String summary) {
            this(sourceKey, remoteId, name, url, coverUrl, summary, "");
        }

        SourceSubject(String sourceKey, String remoteId, String name, String url,
                              String coverUrl, String summary, String releaseYear) {
            this.sourceKey = sourceKey;
            this.remoteId = remoteId;
            this.name = name;
            this.url = url;
            this.coverUrl = coverUrl == null ? "" : coverUrl;
            this.summary = summary == null ? "" : summary;
            this.releaseYear = releaseYear == null ? "" : releaseYear;
        }
    }

    public static final class SourceEpisode {
        public final String sourceKey;
        public final String subjectRemoteId;
        public final String remoteId;
        public final String name;
        public final String url;
        public final double sort;
        public final int type;
        public final String channelName;

        SourceEpisode(String sourceKey, String subjectRemoteId, String remoteId,
                String name, String url, double sort, int type, String channelName) {
            this.sourceKey = sourceKey;
            this.subjectRemoteId = subjectRemoteId;
            this.remoteId = remoteId;
            this.name = name;
            this.url = url;
            this.sort = sort;
            this.type = type;
            this.channelName = channelName;
        }
    }

    public static final class ResolvedStream {
        public static ResolvedStream fromJson(AnimekoJsonApiAdapter.ResolvedStream stream,
                CancellationSignal signal) throws IOException {
            return new ResolvedStream(stream.sourceKey, stream.sourceName, stream.channelName,
                    stream.url, SourceMediaTransport.detect(stream.url, stream.userAgent, stream.referer,
                            stream.cookie, signal), stream.userAgent, stream.referer, stream.cookie);
        }
        public final String sourceKey;
        public final String sourceName;
        public final String channelName;
        public final String url;
        public final String format;
        public final String userAgent;
        public final String referer;
        public final String cookie;

        private ResolvedStream(String sourceKey, String sourceName, String channelName,
                String url, String format, String userAgent, String referer, String cookie) {
            this.sourceKey = sourceKey;
            this.sourceName = sourceName;
            this.channelName = channelName;
            this.url = url;
            this.format = format;
            this.userAgent = userAgent;
            this.referer = referer;
            this.cookie = cookie;
        }
    }

    static final class SourceDiagnostics {
        final int searchCalls;
        final int searchRows;
        final int exactSubjects;
        final int episodeCalls;
        final int episodeRows;
        final int episodeResponseBytes;
        final int episodeHttpResponses;
        final int episodeChannelNodes;
        final int episodeListNodes;
        final int episodeCandidateNodes;
        final int exactEpisodes;
        final int staticMediaAttempts;
        final int staticMediaMatches;
        final int staticMediaErrors;
        final int attempts;
        final int matches;
        final int timeouts;
        final int errors;
        final int pageLoads;
        final int requests;
        final int blockedRequests;
        final int nestedLoads;
        final int webViewEpisodeAttempts;
        final int webViewEpisodeRows;
        final int webViewEpisodeTimeouts;
        final int webViewEpisodeErrors;

        SourceDiagnostics(int searchCalls, int searchRows, int exactSubjects,
                int episodeCalls, int episodeRows, int episodeResponseBytes,
                int episodeHttpResponses, int episodeChannelNodes, int episodeListNodes,
                int episodeCandidateNodes, int exactEpisodes,
                int staticMediaAttempts, int staticMediaMatches, int staticMediaErrors,
                int attempts, int matches, int timeouts, int errors, int pageLoads,
                int requests, int blockedRequests, int nestedLoads,
                int webViewEpisodeAttempts, int webViewEpisodeRows,
                int webViewEpisodeTimeouts, int webViewEpisodeErrors) {
            this.searchCalls = searchCalls;
            this.searchRows = searchRows;
            this.exactSubjects = exactSubjects;
            this.episodeCalls = episodeCalls;
            this.episodeRows = episodeRows;
            this.episodeResponseBytes = episodeResponseBytes;
            this.episodeHttpResponses = episodeHttpResponses;
            this.episodeChannelNodes = episodeChannelNodes;
            this.episodeListNodes = episodeListNodes;
            this.episodeCandidateNodes = episodeCandidateNodes;
            this.exactEpisodes = exactEpisodes;
            this.staticMediaAttempts = staticMediaAttempts;
            this.staticMediaMatches = staticMediaMatches;
            this.staticMediaErrors = staticMediaErrors;
            this.attempts = attempts;
            this.matches = matches;
            this.timeouts = timeouts;
            this.errors = errors;
            this.pageLoads = pageLoads;
            this.requests = requests;
            this.blockedRequests = blockedRequests;
            this.nestedLoads = nestedLoads;
            this.webViewEpisodeAttempts = webViewEpisodeAttempts;
            this.webViewEpisodeRows = webViewEpisodeRows;
            this.webViewEpisodeTimeouts = webViewEpisodeTimeouts;
            this.webViewEpisodeErrors = webViewEpisodeErrors;
        }

        static SourceDiagnostics empty() {
            return new SourceDiagnostics(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        }
    }

    private static final class FetchResult {
        final int status;
        final String finalUrl;
        final byte[] body;

        FetchResult(int status, String finalUrl, byte[] body) {
            this.status = status;
            this.finalUrl = finalUrl;
            this.body = body;
        }
    }

    private static final class RateLimiter {
        private long lastRequestAt;

        synchronized void await(int interval, CancellationSignal signal) throws IOException {
            long remaining = interval - (System.currentTimeMillis() - lastRequestAt);
            while (remaining > 0) {
                throwIfCanceled(signal);
                try { wait(Math.min(remaining, 250L)); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("source request interrupted", e);
                }
                remaining = interval - (System.currentTimeMillis() - lastRequestAt);
            }
            throwIfCanceled(signal);
            lastRequestAt = System.currentTimeMillis();
        }
    }

    public static final class SourceHttpException extends IOException {
        public final int statusCode;
        SourceHttpException(int statusCode) {
            super("web-selector HTTP " + statusCode);
            this.statusCode = statusCode;
        }
    }
}
