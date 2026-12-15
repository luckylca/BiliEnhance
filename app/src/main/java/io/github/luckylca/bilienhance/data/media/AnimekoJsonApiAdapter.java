package io.github.luckylca.bilienhance.data.media;

import android.os.CancellationSignal;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Isolated-process adapter for Animeko's declarative json-api source format.
 * It does not execute source scripts and never receives Bilibili account data.
 */
public final class AnimekoJsonApiAdapter {
    // Animeko's JsonApiMediaSource falls back to SelectorSearchConfig.VideoHeaders().userAgent
    // when a JSON source leaves searchConfig.userAgent blank. Keep the same source-player
    // request identity without importing Animeko's AGPL implementation code.
    private static final String DEFAULT_VIDEO_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/58.0.3029.110 Safari/537.3";
    private static final int CONNECT_TIMEOUT_MS = SourceRequestPolicy.TIMEOUT_MS;
    private static final int READ_TIMEOUT_MS = SourceRequestPolicy.TIMEOUT_MS;
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_ROWS = 16_384;
    private static final long DEFAULT_SEARCH_TTL_MS = 2L * 60L * 60L * 1000L;
    private static final long MAX_SEARCH_TTL_MS = 24L * 60L * 60L * 1000L;
    private static final SourceMetadataCache<String, List<SourceSubject>> SEARCH_CACHE =
            new SourceMetadataCache<>(64);
    private static final SourceMetadataCache<String, List<ResourcePage>> EPISODE_CACHE =
            new SourceMetadataCache<>(128);
    private static final class ResourcePage {
        final SourceSubject subject;
        final List<SourceEpisode> episodes;
        ResourcePage(SourceSubject subject, List<SourceEpisode> episodes) {
            this.subject = subject; this.episodes = episodes;
        }
    }
    private static final Pattern TEMPLATE_VARIABLE =
            Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_]*)\\}");
    private static final Map<String, RateLimiter> RATE_LIMITERS = new ConcurrentHashMap<>();

    private final AnimekoDefaultMediaSources.SourceConfig source;
    private final JSONObject config;
    private final android.content.Context context;

    public AnimekoJsonApiAdapter(AnimekoDefaultMediaSources.SourceConfig source)
            throws IOException {
        this(source, null);
    }

    public AnimekoJsonApiAdapter(AnimekoDefaultMediaSources.SourceConfig source,
            android.content.Context context) throws IOException {
        this.context = context == null ? null : context.getApplicationContext();
        if (source == null || !"json-api".equals(source.factoryId))
            throw new IOException("unsupported Animeko media source factory");
        this.source = source;
        try {
            JSONObject arguments = new JSONObject(source.argumentsJson);
            this.config = arguments.optJSONObject("searchConfig");
            if (config == null) throw new IOException("json-api search config missing");
            if (config.optString("baseUrl", "").isEmpty())
                throw new IOException("json-api base URL missing");
        } catch (JSONException e) {
            throw new IOException("invalid json-api source config", e);
        }
    }

    public List<SourceSubject> searchSubjects(String keyword, CancellationSignal signal)
            throws IOException {
        return searchSubjects(keyword, 1, signal);
    }

    private List<SourceSubject> searchSubjects(String keyword, int page,
                                               CancellationSignal signal) throws IOException {
        if (keyword == null || keyword.trim().isEmpty() || keyword.length() > 120)
            throw new IOException("invalid json-api search keyword");
        if (page <= 0 || page > 4) throw new IOException("json-api page is outside safe bounds");
        throwIfCanceled(signal);
        long configuredTtl = config.optLong("searchCacheTtl", DEFAULT_SEARCH_TTL_MS);
        if (configuredTtl < 0L) throw new IOException("invalid json-api search cache TTL");
        long ttlMs = Math.min(configuredTtl, MAX_SEARCH_TTL_MS);
        String cacheKey = ValidatedSourceStore.revision(source) + "\u0000" + keyword.trim()
                + "\u0000" + page;
        long now = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
        List<SourceSubject> cached = SEARCH_CACHE.get(cacheKey, now);
        if (cached != null) return cached;
        JSONObject stage = config.optJSONObject("search");
        if (stage == null) throw new IOException("json-api search stage missing");
        JSONObject request = stage.optJSONObject("request");
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("keyword", keyword.trim());
        variables.put("page", Integer.toString(page));
        variables.put("pageSize", Integer.toString(Math.max(1,
                Math.min(100, stage.optInt("pageSize", 20)))));
        Object response = executeStage(request, variables, signal);
        if (response == null) return Collections.emptyList();

        String selectItems = required(stage, "selectItems");
        String selectName = required(stage, "selectName");
        String selectId = required(stage, "selectId");
        String subjectUrlTemplate = required(stage, "subjectUrlTemplate");
        if (!templateNames(subjectUrlTemplate).contains("id"))
            throw new IOException("json-api subject URL template lacks id");
        String aliasesPath = stage.optString("selectAliases", "").trim();
        String coverPath = stage.optString("selectCover", "").trim();
        String summaryPath = stage.optString("selectSummary", "").trim();

        List<Object> rows = select(response, selectItems);
        ArrayList<SourceSubject> result = new ArrayList<>();
        for (Object row : rows) {
            String id = scalar(first(row, selectId));
            String name = scalar(first(row, selectName));
            if (id.isEmpty() || name.isEmpty()) continue;
            List<String> aliases = aliasesPath.isEmpty()
                    ? Collections.emptyList() : stringValues(select(row, aliasesPath));
            Map<String, String> pageVariables = Collections.singletonMap("id", id);
            String subjectUrl = substitute(subjectUrlTemplate, pageVariables,
                    Escape.URL_COMPONENT, true);
            subjectUrl = resolveUrl(config.optString("baseUrl", ""), subjectUrl);
            String cover = coverPath.isEmpty() ? commonField(row, "cover", "cover_url",
                    "poster", "poster_url", "image", "image_url", "pic")
                    : scalar(first(row, coverPath));
            String summary = summaryPath.isEmpty() ? commonField(row, "summary",
                    "description", "synopsis", "intro") : scalar(first(row, summaryPath));
            if (!cover.isEmpty()) cover = resolveUrl(config.optString("baseUrl", ""), cover);
            result.add(new SourceSubject(source.stableKey(), source.name, id, name,
                    subjectUrl, aliases, cover, summary));
            if (result.size() >= MAX_ROWS) break;
        }
        throwIfCanceled(signal);
        List<SourceSubject> resultSnapshot = Collections.unmodifiableList(result);
        SEARCH_CACHE.put(cacheKey, resultSnapshot,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()), ttlMs);
        return resultSnapshot;
    }

    /** Read artwork and synopsis from the same configured detail API used for episodes. */
    public SourceSubject subjectMetadata(SourceSubject subject, CancellationSignal signal)
            throws IOException {
        verifySubject(subject);
        JSONObject stage = config.optJSONObject("subject");
        JSONObject request = stage == null ? null : stage.optJSONObject("request");
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("id", subject.remoteId);
        variables.put("url", subject.url);
        variables.put("name", subject.name);
        Object response = executeStage(request, variables, signal);
        if (response == null) return subject;
        String coverPath = stage.optString("selectCover", "").trim();
        String summaryPath = stage.optString("selectSummary", "").trim();
        String cover = coverPath.isEmpty() ? commonField(response, "cover", "cover_url",
                "poster", "poster_url", "image", "image_url", "pic")
                : scalar(first(response, coverPath));
        String summary = summaryPath.isEmpty() ? commonField(response, "summary",
                "description", "synopsis", "intro") : scalar(first(response, summaryPath));
        if (cover.isEmpty()) cover = subject.coverUrl;
        else cover = resolveUrl(config.optString("baseUrl", ""), cover);
        if (summary.isEmpty()) summary = subject.summary;
        return new SourceSubject(subject.sourceKey, subject.sourceName, subject.remoteId,
                subject.name, subject.url, subject.aliases, cover, summary);
    }

    private static String commonField(Object value, String... keys) {
        Object candidate = value;
        if (candidate instanceof JSONObject) {
            JSONObject object = (JSONObject) candidate;
            Object nested = object.opt("data");
            if (nested == null || nested == JSONObject.NULL) nested = object.opt("result");
            if (nested instanceof JSONObject) candidate = nested;
        }
        if (!(candidate instanceof JSONObject)) return "";
        JSONObject object = (JSONObject) candidate;
        for (String key : keys) {
            String text = scalar(object.opt(key)).trim();
            if (!text.isEmpty()) return text;
        }
        return "";
    }

    public List<SourceEpisode> listEpisodes(SourceSubject subject, CancellationSignal signal)
            throws IOException {
        verifySubject(subject);
        JSONObject stage = config.optJSONObject("subject");
        if (stage == null) throw new IOException("json-api subject stage missing");
        JSONObject request = stage.optJSONObject("request");
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("id", subject.remoteId);
        variables.put("url", subject.url);
        variables.put("name", subject.name);
        Object response = executeStage(request, variables, signal);
        if (response == null) return Collections.emptyList();

        JSONObject fields = stage.optJSONObject("episodes");
        if (fields == null) throw new IOException("json-api episode fields missing");
        String format = stage.optString("channelFormatId", "no-channel");
        ArrayList<SourceEpisode> result = new ArrayList<>();
        if ("grouped".equals(format)) {
            JSONObject grouped = stage.optJSONObject("channelFormatGrouped");
            if (grouped == null) throw new IOException("json-api grouped channel config missing");
            String channelsPath = required(grouped, "selectChannels");
            String channelNamePath = required(grouped, "selectChannelName");
            for (Object channel : select(response, channelsPath)) {
                String channelName = scalar(first(channel, channelNamePath));
                if (channelName.isEmpty()) continue;
                appendEpisodes(result, channel, fields, subject, channelName, channelName);
                if (result.size() >= MAX_ROWS) break;
            }
        } else if ("no-channel".equals(format)) {
            appendEpisodes(result, response, fields, subject, "", "");
        } else {
            throw new IOException("unsupported json-api channel format");
        }
        return Collections.unmodifiableList(result);
    }

    /** Resolve the exact episode returned by this source's own detail list. */
    public List<ResolvedStream> resolveEpisode(SourceSubject subject, SourceEpisode episode,
                                                CancellationSignal signal) throws IOException {
        verifySubject(subject);
        if (episode == null || !source.stableKey().equals(episode.sourceKey)
                || !subject.remoteId.equals(episode.subjectRemoteId))
            throw new IOException("json-api episode identity mismatch");
        if (!MediaPlaybackAuthorization.isAuthorized(source.stableKey(),
                subject.remoteId, episode.remoteId))
            throw new PlaybackAuthorizationRequiredException();
        return Collections.singletonList(resolve(subject, episode, signal, false));
    }

    private ResolvedStream resolve(SourceSubject subject, SourceEpisode episode,
                                   CancellationSignal signal, boolean allowFallback) throws IOException {
        verifySubject(subject);
        if (episode == null || !source.stableKey().equals(episode.sourceKey)
                || !subject.remoteId.equals(episode.subjectRemoteId))
            throw new IOException("json-api episode identity mismatch");

        if (!episode.directVideoUrl.isEmpty()) {
            return new ResolvedStream(source.stableKey(), source.name, episode.channelName,
                    episode.directVideoUrl,
                    defaultVideoUserAgent(config.optString("userAgent", "")), "", "", 0L, false);
        }
        JSONObject stage = config.optJSONObject("play");
        if (stage == null) throw new IOException("json-api play stage missing");
        JSONObject request = stage.optJSONObject("request");
        if (request == null) throw new IOException("json-api play request missing");

        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("id", episode.remoteId);
        variables.put("url", episode.url);
        variables.put("name", episode.name);
        variables.put("subjectId", subject.remoteId);
        variables.put("subjectUrl", subject.url);
        variables.put("subjectName", subject.name);
        variables.put("channel", episode.channelName);
        variables.put("channelMatch", episode.channelMatch);
        Object response = executeStage(request, variables, signal);
        if (response == null) throw new IOException("json-api play response empty");

        String candidatesPath = stage.optString("selectCandidates", "").trim();
        String videoPath = required(stage, "selectVideoUrl");
        String channelPath = stage.optString("selectCandidateChannel", "").trim();
        Object selected = null;
        boolean usedFallback = false;
        if (candidatesPath.isEmpty()) {
            selected = first(response, videoPath) == null ? null : response;
        } else {
            List<Object> candidates = select(response, candidatesPath);
            CandidateChoice choice = chooseCandidate(candidates, channelPath,
                    episode.channelMatch, allowFallback,
                    stage.optBoolean("fallbackToFirstCandidate", false));
            selected = choice.value;
            usedFallback = choice.usedFallback;
        }
        if (selected == null) throw new IOException("json-api requested channel unavailable");
        String videoUrl = selected == null ? "" : scalar(first(selected, videoPath));
        requireSourceHttpUrl(videoUrl);
        String actualChannel = episode.channelName;
        if (usedFallback) {
            String candidateChannel = channelPath.isEmpty() ? ""
                    : scalar(first(selected, channelPath));
            actualChannel = (candidateChannel.isEmpty() ? "未知线路" : candidateChannel)
                    + "（自动回退）";
        }
        return new ResolvedStream(source.stableKey(), source.name, actualChannel,
                videoUrl, defaultVideoUserAgent(config.optString("userAgent", "")),
                stage.optString("referer", ""), "", 0L, usedFallback);
    }

    static CandidateChoice chooseCandidate(List<Object> candidates, String channelPath,
            String requestedChannel, boolean allowFallback, boolean configuredFallback)
            throws IOException {
        for (Object candidate : candidates) {
            String candidateChannel = channelPath.isEmpty() ? ""
                    : scalar(first(candidate, channelPath));
            if (requestedChannel.isEmpty() || candidateChannel.equalsIgnoreCase(requestedChannel))
                return new CandidateChoice(candidate, false);
        }
        if (allowFallback && configuredFallback && !candidates.isEmpty())
            return new CandidateChoice(candidates.get(0), true);
        return new CandidateChoice(null, false);
    }

    static final class CandidateChoice {
        final Object value;
        final boolean usedFallback;
        CandidateChoice(Object value, boolean usedFallback) {
            this.value = value;
            this.usedFallback = usedFallback;
        }
    }

    static String defaultVideoUserAgent(String configured) {
        String value = configured == null ? "" : configured.trim();
        return value.isEmpty() ? DEFAULT_VIDEO_USER_AGENT : value;
    }

    /**
     * Resolve only a unique exact-title source subject and matching normalized episode number/type.
     * Legacy literal-title entry point; catalog requests use the shared discovery policy.
     */
    public List<ResolvedStream> resolveExactEpisode(List<String> catalogSubjectNames,
                                                     double catalogEpisodeSort,
                                                     int catalogEpisodeType,
                                                     String catalogEpisodeName,
                                                     String catalogDuration,
                                                     CancellationSignal signal)
            throws IOException {
        return resolveExactEpisode(catalogSubjectNames, catalogEpisodeSort, 0, catalogEpisodeType,
                catalogEpisodeName, catalogDuration, signal, ignored -> { });
    }

    public List<ResolvedStream> resolveExactEpisode(List<String> catalogSubjectNames,
            double catalogEpisodeSort, int localEpisodeNumber, int catalogEpisodeType,
            String catalogEpisodeName, String catalogDuration, CancellationSignal signal,
            java.util.function.Consumer<String> diagnostic) throws IOException {
        return resolveExactEpisode(catalogSubjectNames, catalogEpisodeSort, localEpisodeNumber,
                catalogEpisodeType, catalogEpisodeName, catalogDuration, signal, diagnostic, null, false, new java.util.LinkedHashSet<>(), ignored -> { });
    }

    public List<ResolvedStream> resolveEpisode(SourceEpisodeRequest request,
            CancellationSignal signal, java.util.function.Consumer<String> diagnostic) throws IOException {
        return resolveEpisode(request, signal, diagnostic, ignored -> { });
    }

    public List<ResolvedStream> resolveEpisode(SourceEpisodeRequest request,
            CancellationSignal signal, java.util.function.Consumer<String> diagnostic,
            java.util.function.Consumer<ResolvedStream> onResolved) throws IOException {
        return findRequestResources(request, signal, diagnostic, (subject, episode) -> {
            ResolvedStream stream = resolve(subject, episode, signal, true)
                    .withDuration(parseDurationMs(request.episode.duration));
            onResolved.accept(stream);
            return stream;
        });
    }

    public static final class MatchedEpisode {
        public final SourceSubject subject;
        public final SourceEpisode episode;
        MatchedEpisode(SourceSubject subject, SourceEpisode episode) {
            this.subject = subject; this.episode = episode;
        }
    }

    public List<MatchedEpisode> discoverEpisode(SourceEpisodeRequest request, CancellationSignal signal,
            java.util.function.Consumer<String> diagnostic,
            java.util.function.Consumer<MatchedEpisode> onDiscovered) throws IOException {
        return findRequestResources(request, signal, diagnostic, (subject, episode) -> {
            MatchedEpisode resource = new MatchedEpisode(subject, episode);
            onDiscovered.accept(resource);
            return resource;
        });
    }

    public ResolvedStream resolveMatchedEpisode(MatchedEpisode resource, CancellationSignal signal) throws IOException {
        if (!source.stableKey().equals(resource.subject.sourceKey)
                || !resource.subject.remoteId.equals(resource.episode.subjectRemoteId))
            throw new IOException("json source episode identity mismatch");
        return resolve(resource.subject, resource.episode, signal, false);
    }

    @FunctionalInterface private interface EpisodeResolver<T> {
        T resolve(SourceSubject subject, SourceEpisode episode) throws IOException;
    }

    private int keywordResources, keywordMatchedResources;
    private List<ResourcePage> keywordPages;
    private <T> List<T> findRequestResources(SourceEpisodeRequest request,
            CancellationSignal signal, java.util.function.Consumer<String> diagnostic,
            EpisodeResolver<T> resolver) throws IOException {
        String title = request.episode.title.isEmpty() ? request.episode.originalTitle : request.episode.title;
        JSONObject autoMatch = config.optJSONObject("autoMatch");
        JSONObject options = autoMatch == null ? config : autoMatch;
        if (!options.optBoolean("enabled", true)) return Collections.emptyList();
        int count = options.optInt("searchUseSubjectNamesCount", 1);
        java.util.function.Function<String, String> normalize = name -> SourceEpisodeRequest.onlineKeyword(name, options);
        java.util.Set<String> emitted = new java.util.LinkedHashSet<>();
        EpisodeResolver<T> unique = (subject, episode) -> emitted.add(subject.remoteId + "\u0000"
                + episode.channelName + "\u0000" + episode.remoteId)
                ? resolver.resolve(subject, episode) : null;
        return SourceSearchPipeline.searchResources(request, count, normalize,
                context == null ? null : context.getFilesDir(), ValidatedSourceStore.revision(source),
                config.optLong("searchCacheTtl", DEFAULT_SEARCH_TTL_MS), signal,
                query -> {
                    keywordResources = keywordMatchedResources = 0;
                    String key = request.subject.identity.key + "\u0000" + ValidatedSourceStore.revision(source)
                            + "\u0000" + query;
                    long now = System.currentTimeMillis();
                    List<ResourcePage> cached = EPISODE_CACHE.get(key, now);
                    List<T> cachedRows = new ArrayList<>();
                    if (cached != null) {
                        SourceEpisodeRequest probe = request.freshnessRequest(java.time.LocalDate.now());
                        for (ResourcePage page : cached) {
                            SourceEpisodeMatch<SourceEpisode> latest = new SourceEpisodeMatch<>(
                                    probe.episode.sort, probe.localNumber, probe.episode.title, probe.episode.type);
                            boolean fresh = false;
                            for (SourceEpisode row : page.episodes)
                                if (episodeTypeMatches(probe.episode.type, row.type)
                                        && latest.consider(row.channelName, row.remoteId, row.sort, row.name, row)) fresh = true;
                            if (!fresh) continue;
                            cachedRows.addAll(filterResourcePage(page.subject, page.episodes,
                                    request.episode.sort, request.localNumber, request.episode.type, title,
                                    signal, diagnostic, request, unique, Integer.MAX_VALUE));
                        }
                        if (keywordResources > 0) return new SourceSearchPipeline.KeywordResult<>(cachedRows,
                                true, keywordMatchedResources > 0);
                    }
                    keywordResources = keywordMatchedResources = 0;
                    keywordPages = new ArrayList<>();
                    List<T> rows = findExactResources(Collections.singletonList(query),
                            request.episode.sort, request.localNumber, request.episode.type, title,
                            request.episode.duration, signal, diagnostic, request, false,
                            new java.util.LinkedHashSet<>(), unique);
                    if (!keywordPages.isEmpty()) EPISODE_CACHE.put(key,
                            Collections.unmodifiableList(new ArrayList<>(keywordPages)), now,
                            config.optLong("searchCacheTtl", DEFAULT_SEARCH_TTL_MS));
                    return new SourceSearchPipeline.KeywordResult<>(rows, keywordResources > 0,
                            keywordMatchedResources > 0);
                });
    }

    private List<ResolvedStream> resolveExactEpisode(List<String> catalogSubjectNames,
            double catalogEpisodeSort, int localEpisodeNumber, int catalogEpisodeType,
            String catalogEpisodeName, String catalogDuration, CancellationSignal signal,
            java.util.function.Consumer<String> diagnostic, SourceEpisodeRequest request,
            boolean seriesFallback, java.util.Set<String> visited,
            java.util.function.Consumer<ResolvedStream> onResolved) throws IOException {
        return findExactResources(catalogSubjectNames, catalogEpisodeSort, localEpisodeNumber,
                catalogEpisodeType, catalogEpisodeName, catalogDuration, signal, diagnostic, request,
                seriesFallback, visited, (subject, episode) -> {
                    ResolvedStream stream = resolve(subject, episode, signal, true).withDuration(parseDurationMs(catalogDuration));
                    onResolved.accept(stream);
                    return stream;
                });
    }

    private <T> List<T> findExactResources(List<String> catalogSubjectNames,
            double catalogEpisodeSort, int localEpisodeNumber, int catalogEpisodeType,
            String catalogEpisodeName, String catalogDuration, CancellationSignal signal,
            java.util.function.Consumer<String> diagnostic, SourceEpisodeRequest request,
            boolean seriesFallback, java.util.Set<String> visited, EpisodeResolver<T> resolver) throws IOException {
        if (catalogSubjectNames == null || catalogSubjectNames.isEmpty() || catalogEpisodeType < 0)
            return Collections.emptyList();
        ArrayList<T> streams = new ArrayList<>();
        IOException failure = null;
        int rowsFound = 0, acceptedSubjects = 0;
        boolean otherSeriesPart = false;
        for (String query : catalogSubjectNames) {
            throwIfCanceled(signal);
            if (query == null || query.trim().isEmpty()) continue;
            JSONObject searchStage = config.optJSONObject("search");
            int pageSize = Math.max(1, Math.min(100, searchStage == null ? 20 : searchStage.optInt("pageSize", 20)));
            for (int page = 1; page <= 4; page++) {
                List<SourceSubject> matches;
                try { matches = new ArrayList<>(searchSubjects(query, page, signal)); }
                catch (IOException unavailable) {
                    throwIfCanceled(signal);
                    if (request == null || !SourceEpisodeRequest.retryWithAlias(unavailable)) {
                        if (!streams.isEmpty()) return Collections.unmodifiableList(streams);
                        throw unavailable;
                    }
                    failure = unavailable;
                    break;
                }
                rowsFound += matches.size();
                JSONObject options = config.optJSONObject("autoMatch");
                if (options == null) options = config;
                if (options.optBoolean("preferShorterName", true))
                    matches.sort(java.util.Comparator.comparingInt(row -> row.name.length()));
                for (SourceSubject candidate : matches) {
                    throwIfCanceled(signal);
                    boolean accepted = request == null ? normalizeName(candidate.name).equals(normalizeName(query))
                            : request.acceptsCandidatePage(candidate.name) || request.canMatchCombinedPage(candidate.name);
                    if (!accepted && request != null && request.isOtherSeriesPart(candidate.name)) {
                        otherSeriesPart = true;
                    }
                    if (!accepted && (request == null || request.splitSeason == null)) {
                        for (String alias : candidate.aliases) {
                            if (request == null ? normalizeName(alias).equals(normalizeName(query))
                                    : request.acceptsCandidatePage(alias)) { accepted = true; break; }
                        }
                    }
                    if ((!accepted && request == null) || !visited.add(candidate.remoteId)) continue;
                    acceptedSubjects++;
                    try {
                        streams.addAll(resolveMatchedSubject(candidate, catalogEpisodeSort, localEpisodeNumber,
                                catalogEpisodeType, catalogEpisodeName, catalogDuration, signal, diagnostic,
                                request, resolver, Integer.MAX_VALUE));
                    } catch (IOException unavailable) {
                        throwIfCanceled(signal);
                        failure = unavailable;
                        diagnostic.accept("candidate_detail_failed");
                    }
                }
                if (matches.size() < pageSize) break;
            }
            if (seriesFallback && !streams.isEmpty()) break;
        }
        if (streams.isEmpty()) {
            if (failure != null) throw failure;
            if (rowsFound == 0) diagnostic.accept("search_empty");
            else if (acceptedSubjects == 0)
                diagnostic.accept(otherSeriesPart ? "subject_other_part" : "subject_missing");
        }
        return Collections.unmodifiableList(streams);
    }

    private <T> List<T> resolveMatchedSubject(SourceSubject subject,
            double catalogEpisodeSort, int localEpisodeNumber, int catalogEpisodeType,
            String catalogEpisodeName, String catalogDuration, CancellationSignal signal,
            java.util.function.Consumer<String> diagnostic, SourceEpisodeRequest request,
            EpisodeResolver<T> resolver, int limit) throws IOException {
        List<SourceEpisode> listedEpisodes = listEpisodes(subject, signal);
        // A direct signed media URL is not durable page metadata. Such pages stay online.
        if (keywordPages != null && listedEpisodes.stream().allMatch(e -> e.directVideoUrl.isEmpty()))
            keywordPages.add(new ResourcePage(subject, listedEpisodes));
        return filterResourcePage(subject, listedEpisodes, catalogEpisodeSort, localEpisodeNumber,
                catalogEpisodeType, catalogEpisodeName, signal, diagnostic, request, resolver, limit);
    }

    private <T> List<T> filterResourcePage(SourceSubject subject, List<SourceEpisode> listedEpisodes,
            double catalogEpisodeSort, int localEpisodeNumber, int catalogEpisodeType,
            String catalogEpisodeName, CancellationSignal signal,
            java.util.function.Consumer<String> diagnostic, SourceEpisodeRequest request,
            EpisodeResolver<T> resolver, int limit) throws IOException {
        keywordResources += listedEpisodes.size();
        boolean accepted = request == null || request.acceptsCandidatePage(subject.name)
                || request.canMatchCombinedPage(subject.name)
                || subject.aliases.stream().anyMatch(request::acceptsCandidatePage);
        if (!accepted) return Collections.emptyList();
        keywordMatchedResources += listedEpisodes.size();
        List<SourceEpisode> episodeRows = listedEpisodes;
        boolean combined = request != null && request.canMatchCombinedPage(subject.name);
        SourceEpisodeMatch<SourceEpisode> matcher = new SourceEpisodeMatch<>(
                catalogEpisodeSort, localEpisodeNumber, catalogEpisodeName, catalogEpisodeType);
        for (SourceEpisode candidate : episodeRows) {
            if (!episodeTypeMatches(catalogEpisodeType, candidate.type)) continue;
            String channelKey = candidate.channelMatch.toLowerCase(Locale.ROOT);
            matcher.consider(channelKey, candidate.remoteId, candidate.sort, candidate.name, candidate);
        }
        LinkedHashMap<String, SourceEpisode> perChannel = combined
                ? SourceEpisodeMatch.combinedSeriesMatches(
                        episodeRows.stream().filter(item -> episodeTypeMatches(0, item.type)).collect(java.util.stream.Collectors.toList()),
                        request, item -> item.channelMatch.toLowerCase(Locale.ROOT), item -> item.remoteId, item -> item.sort)
                : request != null && request.splitSeason != null
                ? SourceEpisodeMatch.splitSeasonMatches(
                        episodeRows.stream().filter(item -> episodeTypeMatches(0, item.type))
                                .collect(java.util.stream.Collectors.toList()), request, subject.name,
                        item -> item.channelMatch.toLowerCase(Locale.ROOT), item -> item.remoteId,
                        item -> item.sort)
                : matcher.allMatchingResources();
        if (!combined && request != null && request.splitSeason == null && request.hasContinuousCatalogNumbering()) {
            perChannel = SourceEpisodeMatch.numberedPartMatches(
                    episodeRows.stream().filter(item -> episodeTypeMatches(0, item.type)).collect(java.util.stream.Collectors.toList()),
                    request, item -> item.channelMatch.toLowerCase(Locale.ROOT), item -> item.remoteId, item -> item.sort, false);
            perChannel.putAll(matcher.allNamedCandidates());
        }
        if (request != null && (combined || request.splitSeason != null) && !perChannel.isEmpty())
            diagnostic.accept("series_episode");
        if (perChannel.isEmpty()) {
            diagnostic.accept(matcher.hasAmbiguity() ? "episode_ambiguous"
                    : episodeRows.isEmpty() ? "episode_list_empty" : "episode_number");
            return Collections.emptyList();
        }
        if (localEpisodeNumber > 0 && Math.abs(localEpisodeNumber - catalogEpisodeSort) > 0.0001
                && perChannel.values().stream().anyMatch(item ->
                        Math.abs(item.sort - localEpisodeNumber) < 0.0001))
            diagnostic.accept("local_episode");
        diagnostic.accept("resolving");

        ArrayList<T> result = new ArrayList<>();
        IOException lastResolveFailure = null;
        int exactCandidates = 0;
        int authorizedCandidates = 0;
        for (Map.Entry<String, SourceEpisode> entry : perChannel.entrySet()) {
            SourceEpisode candidate = entry.getValue();
            exactCandidates++;
            if (!MediaPlaybackAuthorization.isAuthorized(candidate.sourceKey,
                    candidate.subjectRemoteId, candidate.remoteId)) continue;
            authorizedCandidates++;
            try {
                T resolved = resolver.resolve(subject, candidate);
                if (resolved != null) result.add(resolved);
            } catch (IOException error) {
                lastResolveFailure = error;
            }
            if (result.size() >= limit) break;
        }
        if (exactCandidates > 0 && authorizedCandidates == 0)
            throw new PlaybackAuthorizationRequiredException();
        if (result.isEmpty()) {
            diagnostic.accept("media_unresolved");
            if (lastResolveFailure != null) throw lastResolveFailure;
        }
        return Collections.unmodifiableList(result);
    }

    /** A unique source episode matched, but policy correctly denied its play-stage request. */
    public static final class PlaybackAuthorizationRequiredException extends IOException {
        public PlaybackAuthorizationRequiredException() {
            super("exact source episode has no explicit playback authorization");
        }
    }

    private void appendEpisodes(List<SourceEpisode> result, Object container,
                                JSONObject fields, SourceSubject subject,
                                String channelName, String channelMatch) throws IOException {
        String listPath = required(fields, "selectEpisodes");
        String namePath = required(fields, "selectName");
        String idPath = required(fields, "selectId");
        String sortPath = fields.optString("selectSort", "$.episode_number").trim();
        String typePath = fields.optString("selectType", "$.kind").trim();
        String videoPath = fields.optString("selectVideoUrl", "").trim();
        String sortRegex = fields.optString("matchEpisodeSortFromName", "第\\s*(?<ep>.+)\\s*[话集]");
        String episodeUrlTemplate = required(fields, "episodeUrlTemplate");
        if (!templateNames(episodeUrlTemplate).contains("id"))
            throw new IOException("json-api episode URL template lacks id");
        JSONObject typeMap = parseTypeMap(fields.optString("typeMapping",
                "main=MainStory\nsp=SP\nova=OVA\noad=OAD\nmovie=MainStory\nex=SP"));

        for (Object row : select(container, listPath)) {
            String id = scalar(first(row, idPath));
            String name = scalar(first(row, namePath));
            if (id.isEmpty()) continue;
            String sortText = sortPath.isEmpty() ? "" : scalar(first(row, sortPath));
            double sort = parseSort(sortText, name, sortRegex);
            String rawType = typePath.isEmpty() ? "" : scalar(first(row, typePath));
            String type = typeMap.optString(rawType.toLowerCase(Locale.ROOT), "MainStory");
            String displayName = fields.optString("nameTemplate", "{sort} {name}");
            Map<String, String> displayVars = new LinkedHashMap<>();
            displayVars.put("sort", sort > 0 ? trimNumber(sort) : "");
            displayVars.put("name", name);
            displayVars.put("id", id);
            displayName = displayName.isEmpty() ? name
                    : substitute(displayName, displayVars, Escape.NONE, false).trim();
            if (displayName.isEmpty()) displayName = id;
            Map<String, String> urlVars = new LinkedHashMap<>();
            urlVars.put("id", id);
            urlVars.put("subjectId", subject.remoteId);
            String episodeUrl = substitute(episodeUrlTemplate, urlVars,
                    Escape.URL_COMPONENT, true);
            episodeUrl = resolveUrl(config.optString("baseUrl", ""), episodeUrl);
            String directVideoUrl = videoPath.isEmpty() ? ""
                    : scalar(first(row, videoPath));
            if (!directVideoUrl.isEmpty()) requireSourceHttpUrl(directVideoUrl);
            result.add(new SourceEpisode(source.stableKey(), subject.remoteId,
                    id, displayName, episodeUrl, sort, type, channelName,
                    channelMatch, directVideoUrl));
            if (result.size() >= MAX_ROWS) return;
        }
    }

    private Object executeStage(JSONObject request, Map<String, String> variables,
                                CancellationSignal signal) throws IOException {
        return SourceRequestPolicy.call(signal, () -> executeStageOnce(request, variables, signal));
    }

    private Object executeStageOnce(JSONObject request, Map<String, String> variables,
                                CancellationSignal signal) throws IOException {
        if (request == null) throw new IOException("json-api request config missing");
        String method = request.optString("method", "GET").toUpperCase(Locale.ROOT);
        if (!"GET".equals(method) && !"POST".equals(method))
            throw new IOException("unsupported json-api HTTP method");
        String requestUrl = substitute(required(request, "url"), variables,
                Escape.URL_COMPONENT, true);
        requestUrl = resolveUrl(config.optString("baseUrl", ""), requestUrl);
        LinkedHashMap<String, String> headers = parseHeaders(config.optString("headers", ""));
        mergeHeaders(headers, parseHeaders(request.optString("headers", "")), variables);
        if (containsHeader(headers, "Cookie"))
            throw new IOException("source cookie headers are not supported");
        if (!containsHeader(headers, "Accept")) headers.put("Accept", "application/json");

        byte[] body = null;
        if ("POST".equals(method)) {
            String bodyTemplate = request.optString("body", "");
            if (!bodyTemplate.isEmpty()) {
                String rendered = substitute(bodyTemplate, variables, Escape.JSON_STRING, true);
                try { new JSONTokener(rendered).nextValue(); }
                catch (JSONException e) { throw new IOException("invalid json-api POST body", e); }
                body = rendered.getBytes(StandardCharsets.UTF_8);
                if (!containsHeader(headers, "Content-Type"))
                    headers.put("Content-Type", "application/json");
            }
        }

        int requestInterval = config.optInt("requestInterval", 0);
        if (requestInterval < 0 || requestInterval > 30_000)
            throw new IOException("json-api request interval is outside safe bounds");
        RATE_LIMITERS.computeIfAbsent(source.stableKey(), ignored -> new RateLimiter())
                .await(requestInterval, signal);

        HttpURLConnection connection = (HttpURLConnection) new URL(requestUrl).openConnection();
        try {
            connection.setInstanceFollowRedirects(true);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestMethod(method);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", defaultUserAgent(
                    config.optString("userAgent", "")));
            for (Map.Entry<String, String> header : headers.entrySet())
                connection.setRequestProperty(header.getKey(), header.getValue());
            if (signal != null) signal.setOnCancelListener(connection::disconnect);
            throwIfCanceled(signal);
            if (body != null) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(body.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(body);
                }
            }
            int status = connection.getResponseCode();
            if (status == 404 || status == 204) return null;
            if (status < 200 || status >= 300)
                throw new SourceHttpException(status);
            byte[] response = readBounded(connection.getInputStream(), signal);
            try {
                return new JSONTokener(new String(response, StandardCharsets.UTF_8)).nextValue();
            } catch (JSONException e) {
                throw new IOException("invalid json-api response", e);
            }
        } finally {
            if (signal != null) signal.setOnCancelListener(null);
            connection.disconnect();
        }
    }

    private void verifySubject(SourceSubject subject) throws IOException {
        if (subject == null || !source.stableKey().equals(subject.sourceKey))
            throw new IOException("json-api subject identity mismatch");
    }

    private static String resolveUrl(String base, String candidate) throws IOException {
        try {
            URL resolved = new URL(new URL(base), candidate);
            requireSourceHttpUrl(resolved.toString());
            return resolved.toString();
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IOException("invalid json-api URL", e);
        }
    }

    private static void requireSourceHttpUrl(String value) throws IOException {
        if (value == null || value.isEmpty()) throw new IOException("media URL missing");
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme();
            if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getHost().isEmpty())
                throw new IOException("unsupported source URL");
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid source URL", e);
        }
    }

    private static String defaultUserAgent(String configured) {
        String value = configured == null ? "" : configured.trim();
        return value.isEmpty() ? "BiliCacheFix/1.54 (Android; Animeko source adapter)" : value;
    }

    private static byte[] readBounded(InputStream input, CancellationSignal signal)
            throws IOException {
        try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                throwIfCanceled(signal);
                if (output.size() + count > MAX_RESPONSE_BYTES)
                    throw new IOException("json-api response exceeds size limit");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static LinkedHashMap<String, String> parseHeaders(String text) throws IOException {
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        if (text == null || text.isEmpty()) return result;
        for (String line : text.split("\\r?\\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if (name.isEmpty() || name.length() > 128 || value.length() > 2048
                    || containsControl(name) || containsControl(value))
                throw new IOException("invalid json-api header");
            if ("Cookie".equalsIgnoreCase(name))
                throw new IOException("source cookie headers are not supported");
            result.put(name, value);
        }
        return result;
    }

    private static void mergeHeaders(LinkedHashMap<String, String> target,
                                     Map<String, String> additions,
                                     Map<String, String> variables) throws IOException {
        for (Map.Entry<String, String> addition : additions.entrySet()) {
            String value = substitute(addition.getValue(), variables, Escape.NONE, true);
            String existingKey = null;
            for (String key : target.keySet()) {
                if (key.equalsIgnoreCase(addition.getKey())) { existingKey = key; break; }
            }
            target.put(existingKey == null ? addition.getKey() : existingKey, value);
        }
    }

    private static boolean containsHeader(Map<String, String> headers, String name) {
        for (String key : headers.keySet()) if (key.equalsIgnoreCase(name)) return true;
        return false;
    }

    private static boolean containsControl(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f) return true;
        }
        return false;
    }

    private static JSONObject parseTypeMap(String text) throws IOException {
        JSONObject result = new JSONObject();
        if (text == null) return result;
        for (String line : text.split("\\r?\\n")) {
            int equals = line.indexOf('=');
            if (equals <= 0) continue;
            String key = line.substring(0, equals).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(equals + 1).trim();
            if (!key.isEmpty() && !value.isEmpty()) {
                try { result.put(key, value); }
                catch (JSONException e) { throw new IOException("invalid episode type map", e); }
            }
        }
        return result;
    }

    private static Object first(Object root, String path) throws IOException {
        List<Object> values = select(root, path);
        return values.isEmpty() ? null : values.get(0);
    }

    static List<Object> select(Object root, String path) throws IOException {
        if (root == null || path == null || path.length() > 512 || !path.startsWith("$"))
            throw new IOException("invalid json-api selector");
        ArrayList<Object> current = new ArrayList<>();
        current.add(root);
        int i = 1;
        while (i < path.length()) {
            char c = path.charAt(i);
            if (c == '.') {
                int start = ++i;
                while (i < path.length() && isPathName(path.charAt(i))) i++;
                if (start == i) throw new IOException("invalid json-api selector property");
                String name = path.substring(start, i);
                ArrayList<Object> next = new ArrayList<>();
                for (Object node : current) {
                    if (node instanceof JSONObject) {
                        JSONObject object = (JSONObject) node;
                        if (object.has(name)) next.add(object.opt(name));
                    }
                }
                current = next;
            } else if (c == '[') {
                int close = path.indexOf(']', i + 1);
                if (close < 0) throw new IOException("invalid json-api selector bracket");
                String token = path.substring(i + 1, close).trim();
                ArrayList<Object> next = new ArrayList<>();
                if ("*".equals(token)) {
                    for (Object node : current) {
                        if (node instanceof JSONArray) {
                            JSONArray array = (JSONArray) node;
                            for (int index = 0; index < array.length(); index++)
                                next.add(array.opt(index));
                        }
                    }
                } else if (isQuotedKey(token)) {
                    String key = token.substring(1, token.length() - 1);
                    for (Object node : current) {
                        if (node instanceof JSONObject) {
                            JSONObject object = (JSONObject) node;
                            if (object.has(key)) next.add(object.opt(key));
                        }
                    }
                } else {
                    int index;
                    try { index = Integer.parseInt(token); }
                    catch (NumberFormatException e) {
                        throw new IOException("unsupported json-api selector bracket");
                    }
                    for (Object node : current) {
                        if (node instanceof JSONArray) {
                            Object value = ((JSONArray) node).opt(index);
                            if (value != null) next.add(value);
                        }
                    }
                }
                current = next;
                i = close + 1;
            } else {
                throw new IOException("unsupported json-api selector syntax");
            }
        }
        return current;
    }

    private static boolean isQuotedKey(String token) {
        return token.length() >= 2 && ((token.charAt(0) == '\''
                && token.charAt(token.length() - 1) == '\'') || (token.charAt(0) == '"'
                && token.charAt(token.length() - 1) == '"'));
    }

    private static boolean isPathName(char value) {
        return (value >= 'a' && value <= 'z') || (value >= 'A' && value <= 'Z')
                || (value >= '0' && value <= '9') || value == '_' || value == '-';
    }

    private static List<String> stringValues(List<Object> values) {
        ArrayList<String> result = new ArrayList<>();
        for (Object value : values) {
            String text = scalar(value);
            if (!text.isEmpty() && !result.contains(text)) result.add(text);
        }
        return Collections.unmodifiableList(result);
    }

    private static String scalar(Object value) {
        if (value == null || value == JSONObject.NULL || value instanceof JSONObject
                || value instanceof JSONArray) return "";
        return String.valueOf(value).trim();
    }

    private static double parseSort(String raw, String name, String expression) throws IOException {
        String selected = raw == null || raw.trim().isEmpty() ? null : raw.trim();
        if (selected == null && !expression.isEmpty()) {
            // A configured regex miss is unknown, rather than permission to reinterpret
            // the whole title. Whole-work labels are still recognized by the shared bridge.
            selected = "";
            try {
                Matcher match = Pattern.compile(expression).matcher(name);
                if (match.find()) {
                    try { selected = match.group("ep"); }
                    catch (IllegalArgumentException unnamed) { selected = match.group(); }
                    if (selected == null) selected = match.group();
                }
            } catch (RuntimeException invalidRegex) {
                throw new IOException("invalid json-api episode regex", invalidRegex);
            }
        }
        // The portable upstream parser also recognizes whole-work quality/language labels.
        // It never falls back to the first arbitrary digit found in the title.
        return me.him188.ani.app.domain.mediasource.UpstreamEpisodeParsing.INSTANCE.number(name, selected);
    }

    private static String trimNumber(double value) {
        if (value == Math.rint(value)) return Long.toString((long) value);
        return Double.toString(value);
    }

    static String normalizeName(String value) {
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

    private static boolean episodeTypeMatches(int catalogType, String sourceType) {
        String type = sourceType == null ? "" : sourceType.trim();
        if (catalogType > 0 && "MainStory".equalsIgnoreCase(type)) return true;
        switch (catalogType) {
            case 0: return "MainStory".equalsIgnoreCase(type);
            case 1: return "SP".equalsIgnoreCase(type) || "OVA".equalsIgnoreCase(type)
                    || "OAD".equalsIgnoreCase(type);
            case 2: return "OP".equalsIgnoreCase(type);
            case 3: return "ED".equalsIgnoreCase(type);
            case 4: return "PV".equalsIgnoreCase(type) || "Trailer".equalsIgnoreCase(type);
            case 5: return "MAD".equalsIgnoreCase(type);
            case 6: return "Other".equalsIgnoreCase(type);
            default: return false;
        }
    }

    public static long parseDurationMs(String duration) {
        if (duration == null || duration.trim().isEmpty()) return 0L;
        String value = duration.trim().toLowerCase(Locale.ROOT);
        try {
            String[] colonParts = value.split(":");
            if (colonParts.length == 2 || colonParts.length == 3) {
                long seconds = Long.parseLong(colonParts[colonParts.length - 1].trim());
                long minutes = Long.parseLong(colonParts[colonParts.length - 2].trim());
                long hours = colonParts.length == 3
                        ? Long.parseLong(colonParts[0].trim()) : 0L;
                return Math.addExact(Math.multiplyExact(
                        Math.addExact(Math.multiplyExact(hours, 60L), minutes), 60_000L),
                        Math.multiplyExact(seconds, 1_000L));
            }
            Matcher matcher = Pattern.compile("^(?:(\\d+)\\s*h)?\\s*(?:(\\d+)\\s*m(?:in)?s?)?\\s*(?:(\\d+)\\s*s(?:ec)?s?)?$")
                    .matcher(value.replace(" ", ""));
            if (!matcher.matches()) return 0L;
            long hours = matcher.group(1) == null ? 0L : Long.parseLong(matcher.group(1));
            long minutes = matcher.group(2) == null ? 0L : Long.parseLong(matcher.group(2));
            long seconds = matcher.group(3) == null ? 0L : Long.parseLong(matcher.group(3));
            return Math.addExact(Math.multiplyExact(
                    Math.addExact(Math.multiplyExact(hours, 60L), minutes), 60_000L),
                    Math.multiplyExact(seconds, 1_000L));
        } catch (ArithmeticException | NumberFormatException ignored) {
            return 0L;
        }
    }

    private static String required(JSONObject object, String key) throws IOException {
        String value = object == null ? "" : object.optString(key, "").trim();
        if (value.isEmpty()) throw new IOException("json-api config field missing: " + key);
        return value;
    }

    private static List<String> templateNames(String template) {
        ArrayList<String> result = new ArrayList<>();
        Matcher matcher = TEMPLATE_VARIABLE.matcher(template == null ? "" : template);
        while (matcher.find()) if (!result.contains(matcher.group(1))) result.add(matcher.group(1));
        return result;
    }

    static String substitute(String template, Map<String, String> variables,
                             Escape escape, boolean failUnknown) throws IOException {
        Matcher matcher = TEMPLATE_VARIABLE.matcher(template == null ? "" : template);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            String value = variables.get(matcher.group(1));
            if (value == null) {
                if (failUnknown) throw new IOException("unknown json-api template variable");
                matcher.appendReplacement(result, Matcher.quoteReplacement(matcher.group()));
                continue;
            }
            String replacement;
            switch (escape) {
                case URL_COMPONENT:
                    try {
                        replacement = URLEncoder.encode(value, "UTF-8").replace("+", "%20");
                    } catch (Exception e) {
                        throw new IOException("URL component encoding failed", e);
                    }
                    break;
                case JSON_STRING:
                    replacement = quoteJsonContent(value);
                    break;
                default:
                    replacement = value;
            }
            matcher.appendReplacement(result, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static String quoteJsonContent(String value) {
        String quoted = JSONObject.quote(value);
        return quoted.substring(1, quoted.length() - 1);
    }

    private static void throwIfCanceled(CancellationSignal signal) throws IOException {
        if (signal != null && signal.isCanceled()) throw new IOException("source request cancelled");
    }

    private static final class RateLimiter {
        private long lastRequestMs;

        synchronized void await(int intervalMs, CancellationSignal signal) throws IOException {
            long now = System.currentTimeMillis();
            long until = lastRequestMs + intervalMs;
            while (intervalMs > 0 && now < until) {
                throwIfCanceled(signal);
                try {
                    Thread.sleep(Math.min(100L, until - now));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("json-api request interrupted", e);
                }
                now = System.currentTimeMillis();
            }
            throwIfCanceled(signal);
            lastRequestMs = now;
        }
    }

    enum Escape { NONE, URL_COMPONENT, JSON_STRING }

    public static final class SourceSubject {
        public final String sourceKey;
        public final String sourceName;
        public final String remoteId;
        public final String name;
        public final String url;
        public final List<String> aliases;
        public final String coverUrl;
        public final String summary;

        private SourceSubject(String sourceKey, String sourceName, String remoteId,
                              String name, String url, List<String> aliases,
                              String coverUrl, String summary) {
            this.sourceKey = sourceKey;
            this.sourceName = sourceName;
            this.remoteId = remoteId;
            this.name = name;
            this.url = url;
            this.aliases = aliases;
            this.coverUrl = coverUrl == null ? "" : coverUrl;
            this.summary = summary == null ? "" : summary;
        }
    }

    public static final class SourceEpisode {
        public final String sourceKey;
        public final String subjectRemoteId;
        public final String remoteId;
        public final String name;
        public final String url;
        public final double sort;
        public final String type;
        public final String channelName;
        public final String channelMatch;
        private final String directVideoUrl;

        private SourceEpisode(String sourceKey, String subjectRemoteId, String remoteId,
                              String name, String url, double sort, String type,
                              String channelName, String channelMatch, String directVideoUrl) {
            this.sourceKey = sourceKey;
            this.subjectRemoteId = subjectRemoteId;
            this.remoteId = remoteId;
            this.name = name;
            this.url = url;
            this.sort = sort;
            this.type = type;
            this.channelName = channelName;
            this.channelMatch = channelMatch;
            this.directVideoUrl = directVideoUrl;
        }
    }

    public static final class ResolvedStream {
        public final String sourceKey;
        public final String sourceName;
        public final String channelName;
        public final String url;
        public final String userAgent;
        public final String referer;
        public final String cookie;
        public final long durationMs;
        public final boolean usedFallback;

        private ResolvedStream(String sourceKey, String sourceName, String channelName,
                               String url, String userAgent, String referer, String cookie,
                               long durationMs, boolean usedFallback) {
            this.sourceKey = sourceKey;
            this.sourceName = sourceName;
            this.channelName = channelName;
            this.url = url;
            this.userAgent = userAgent;
            this.referer = referer;
            this.cookie = cookie;
            this.durationMs = durationMs;
            this.usedFallback = usedFallback;
        }

        private ResolvedStream withDuration(long durationMs) {
            return new ResolvedStream(sourceKey, sourceName, channelName, url,
                    userAgent, referer, cookie, durationMs, usedFallback);
        }
    }

    public static final class SourceHttpException extends IOException {
        public final int statusCode;
        SourceHttpException(int statusCode) {
            super("Animeko JSON API HTTP " + statusCode);
            this.statusCode = statusCode;
        }
    }
}
