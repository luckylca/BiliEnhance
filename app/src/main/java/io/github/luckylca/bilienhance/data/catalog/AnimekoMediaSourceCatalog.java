package io.github.luckylca.bilienhance.data.catalog;

import android.content.Context;
import android.os.CancellationSignal;
import android.util.Log;

import io.github.luckylca.bilienhance.data.media.AnimekoDefaultMediaSources;
import io.github.luckylca.bilienhance.data.media.AnimekoJsonApiAdapter;
import io.github.luckylca.bilienhance.data.media.AnimekoWebSelectorAdapter;
import io.github.luckylca.bilienhance.data.media.EpisodeSortNormalizer;
import io.github.luckylca.bilienhance.data.media.MediaPlaybackAuthorization;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Clean-room catalog adapter over the pinned Animeko CSS1 source definitions. Each source has
 * its own provider namespace and keeps its own subject/episode identities from search to play.
 */
public final class AnimekoMediaSourceCatalog implements CatalogSource {
    public static final String SEARCH_PROVIDER = "animeko-sources";
    private static final int PAGE_SIZE = 100;
    private static final String TAG = "BiliCacheFix/AnimekoSource";
    private static final int MAX_ROWS_PER_SOURCE = 20;
    /** The adapter caps source results; a full cap cannot prove a unique result. */
    static boolean identitySearchMayBeTruncated(int rows) { return rows >= MAX_ROWS_PER_SOURCE; }
    private static final int MAX_TOTAL_ROWS = 400;
    private static final long SEARCH_DEADLINE_MS = 22_000L;
    private static final CatalogSearchSnapshotCache<CatalogModels.Subject> SEARCH_SNAPSHOTS =
            new CatalogSearchSnapshotCache<>(4, 60_000L);
    private static final ThreadPoolExecutor SEARCH_WORKERS = new ThreadPoolExecutor(
            8, 8, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32), runnable -> {
                Thread thread = new Thread(runnable, "bcf-animeko-source-search");
                thread.setDaemon(true);
                return thread;
            }, (task, executor) -> runRejectedSearchInline(task));

    /**
     * One aggregate search submits one task per pinned source (20 today) and holds its slots for the
     * whole deadline, so a second or third concurrent search can fill all eight threads and all
     * thirty-two queue slots. The old abort policy then dropped those sources without a future, and
     * because the caller only treats an empty result as "partial" it reported zero results instead
     * of an error - a search that silently finds nothing whenever a background discovery is already
     * running. Running the overflow on the calling thread instead keeps every source attempted and
     * turns pool saturation into back-pressure.
     */
    private static void runRejectedSearchInline(Runnable task) {
        Log.i(TAG, "sourceSearchPoolSaturated runningInline=true");
        task.run();
    }

    private final Context context;
    private final AnimekoDefaultMediaSources.SourceConfig source;
    private final String searchQuery;

    public AnimekoMediaSourceCatalog(Context context,
            AnimekoDefaultMediaSources.SourceConfig source, String searchQuery) {
        this.context = context == null ? null : context.getApplicationContext();
        this.source = source;
        this.searchQuery = clean(searchQuery, 120);
    }

    public static String providerId(AnimekoDefaultMediaSources.SourceConfig source) {
        return source != null && source.isSiteSource()
                ? providerIdFromSourceKey(source.stableKey()) : "";
    }

    public static String providerIdFromSourceKey(String sourceKey) {
        return MediaPlaybackAuthorization.providerForSourceKey(sourceKey);
    }

    public static boolean isSourceProvider(String providerId) {
        return !sourceKeyFromProvider(providerId).isEmpty();
    }

    public static String sourceKeyFromProvider(String providerId) {
        return MediaPlaybackAuthorization.sourceKeyForProvider(providerId);
    }

    /** Search every pinned executable CSS1 source and preserve a separate row per source. */
    public static CatalogModels.Page<CatalogModels.Subject> searchAll(Context context,
            List<AnimekoDefaultMediaSources.SourceConfig> configuredSources, String keyword,
            int offset, CancellationSignal signal) throws IOException {
        String query = clean(keyword, 120);
        if (context == null || query.isEmpty() || offset < 0 || offset > 10_000)
            throw new IOException("invalid Animeko source search request");
        ArrayList<AnimekoDefaultMediaSources.SourceConfig> sources = new ArrayList<>();
        if (configuredSources != null) {
            for (AnimekoDefaultMediaSources.SourceConfig item : configuredSources) {
                if (!providerId(item).isEmpty()
                        && ("web-selector".equals(item.factoryId)
                        || "json-api".equals(item.factoryId))) sources.add(item);
            }
        }
        if (sources.isEmpty()) throw new IOException("no pinned Animeko CSS1 sources available");

        String snapshotKey = searchSnapshotKey(query, sources);
        if (signal != null && signal.isCanceled()) throw new IOException("Animeko source search cancelled");
        if (offset > 0) {
            CatalogSearchSnapshotCache.Entry<CatalogModels.Subject> snapshot =
                    SEARCH_SNAPSHOTS.get(snapshotKey, android.os.SystemClock.elapsedRealtime());
            if (snapshot != null) {
                Log.i(TAG, "sourceSearchSnapshotHit offset=" + offset + " rows=" + snapshot.rows.size());
                return searchPage(snapshot.rows, offset, snapshot.partial);
            }
        }

        CompletionService<SourceSearchResult> completed =
                new ExecutorCompletionService<>(SEARCH_WORKERS);
        ArrayList<Future<SourceSearchResult>> futures = new ArrayList<>();
        ArrayList<CancellationSignal> childSignals = new ArrayList<>();
        int rejected = 0;
        for (int index = 0; index < sources.size(); index++) {
            final int sourceOrder = index;
            AnimekoDefaultMediaSources.SourceConfig item = sources.get(index);
            CancellationSignal child = new CancellationSignal();
            childSignals.add(child);
            try {
                futures.add(completed.submit(() -> new SourceSearchResult(sourceOrder,
                        searchOne(context, item, query, child), null)));
            } catch (RuntimeException rejectedExecution) {
                rejected++;
            }
        }
        if (signal != null) signal.setOnCancelListener(() -> {
            for (CancellationSignal child : childSignals) child.cancel();
        });

        ArrayList<SourceSearchResult> results = new ArrayList<>();
        long deadline = android.os.SystemClock.elapsedRealtime() + SEARCH_DEADLINE_MS;
        int completedCount = 0;
        int failedCount = 0;
        while (completedCount < futures.size()) {
            if (signal != null && signal.isCanceled()) {
                cancelAll(futures, childSignals);
                throw new IOException("Animeko source search cancelled");
            }
            long remaining = deadline - android.os.SystemClock.elapsedRealtime();
            if (remaining <= 0L) break;
            Future<SourceSearchResult> future;
            try {
                future = completed.poll(Math.min(remaining, 250L), TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                cancelAll(futures, childSignals);
                throw new IOException("Animeko source search interrupted", interrupted);
            }
            if (future == null) continue;
            completedCount++;
            try {
                results.add(future.get());
            } catch (Exception ignored) {
                // One source failure does not suppress results from the other configured sources.
                failedCount++;
            }
        }
        if (futures.isEmpty())
            throw new IOException("no pinned Animeko CSS1 source search could be scheduled");
        boolean partial = completedCount < futures.size() || rejected > 0 || failedCount > 0;
        if (partial) cancelAll(futures, childSignals);
        if (signal != null) signal.setOnCancelListener(null);

        results.sort(Comparator.comparingInt(value -> value.sourceOrder));
        ArrayList<CatalogModels.Subject> all = new ArrayList<>();
        for (SourceSearchResult result : results) {
            if (result.items == null) continue;
            for (CatalogModels.Subject item : result.items) {
                if (all.size() >= MAX_TOTAL_ROWS) break;
                all.add(item);
            }
            if (all.size() >= MAX_TOTAL_ROWS) break;
        }
        CatalogSearchPagePolicy.requireMeaningfulResult(all.size(), partial);
        String normalizedQuery = normalize(query);
        all.sort(Comparator
                .comparingInt((CatalogModels.Subject item) -> relevance(item.title,
                        normalizedQuery))
                .thenComparing(item -> item.platform.toLowerCase(Locale.ROOT))
                .thenComparing(item -> normalize(item.title)));

        if (signal != null && signal.isCanceled()) throw new IOException("Animeko source search cancelled");
        if (offset == 0) SEARCH_SNAPSHOTS.put(snapshotKey, all, partial,
                android.os.SystemClock.elapsedRealtime());
        return searchPage(all, offset, partial);
    }

    private static CatalogModels.Page<CatalogModels.Subject> searchPage(
            List<CatalogModels.Subject> rows, int offset, boolean partial) {
        CatalogSearchPagePolicy.Slice slice =
                CatalogSearchPagePolicy.slice(rows.size(), offset, PAGE_SIZE, partial);
        return new CatalogModels.Page<>(rows.subList(slice.from, slice.to), offset,
                PAGE_SIZE, slice.total, slice.hasMore);
    }

    private static String searchSnapshotKey(String query,
            List<AnimekoDefaultMediaSources.SourceConfig> sources) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digestPart(digest, query);
            for (AnimekoDefaultMediaSources.SourceConfig source : sources) {
                digestPart(digest, source.stableKey());
                digestPart(digest, source.factoryId);
                digestPart(digest, Integer.toString(source.version));
                digestPart(digest, source.argumentsJson);
            }
            StringBuilder key = new StringBuilder(64);
            for (byte value : digest.digest())
                key.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            return key.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 unavailable", impossible);
        }
    }

    private static void digestPart(MessageDigest digest, String value) {
        byte[] data = value.getBytes(StandardCharsets.UTF_8);
        digest.update(java.nio.ByteBuffer.allocate(4).putInt(data.length).array());
        digest.update(data);
    }

    private static List<CatalogModels.Subject> searchOne(Context context,
            AnimekoDefaultMediaSources.SourceConfig source, String query,
            CancellationSignal signal) throws IOException {
        ArrayList<CatalogModels.Subject> rows = new ArrayList<>();
        String provider = providerId(source);
        if ("json-api".equals(source.factoryId)) {
            AnimekoJsonApiAdapter adapter = new AnimekoJsonApiAdapter(source, context);
            for (AnimekoJsonApiAdapter.SourceSubject item : adapter.searchSubjects(query, signal)) {
                rows.add(subject(provider, source, item.remoteId, item.name,
                        item.coverUrl, item.summary, ""));
                if (rows.size() >= MAX_ROWS_PER_SOURCE) break;
            }
        } else if ("web-selector".equals(source.factoryId)) {
            AnimekoWebSelectorAdapter adapter = new AnimekoWebSelectorAdapter(source, context);
            for (AnimekoWebSelectorAdapter.SourceSubject item : adapter.searchSubjects(query, signal)) {
                rows.add(subject(provider, source, item.remoteId, item.name,
                        item.coverUrl, item.summary, item.url));
                if (rows.size() >= MAX_ROWS_PER_SOURCE) break;
            }
        }
        return Collections.unmodifiableList(rows);
    }

    private static CatalogModels.Subject subject(String provider,
            AnimekoDefaultMediaSources.SourceConfig source, String remoteId, String title) {
        return subject(provider, source, remoteId, title, "", "", "");
    }

    private static CatalogModels.Subject subject(String provider,
            AnimekoDefaultMediaSources.SourceConfig source, String remoteId, String title,
            String coverUrl, String summary) {
        return subject(provider, source, remoteId, title, coverUrl, summary, "");
    }

    private static CatalogModels.Subject subject(String provider,
            AnimekoDefaultMediaSources.SourceConfig source, String remoteId, String title,
            String coverUrl, String summary, String pageUrl) {
        return subject(provider, source, remoteId, title, coverUrl, summary, pageUrl, "");
    }

    private static CatalogModels.Subject subject(String provider,
            AnimekoDefaultMediaSources.SourceConfig source, String remoteId, String title,
            String coverUrl, String summary, String pageUrl, String releaseYear) {
        CatalogIdentity identity = CatalogIdentity.fromSource(provider, "subject", remoteId);
        return new CatalogModels.Subject(identity, title, title, summary,
                coverUrl, pageUrl, releaseYear, source.name, 2, -1, -1);
    }

    @Override public String providerId() { return providerId(source); }

    public String sourceFactoryId() { return source == null ? "" : source.factoryId; }

    @Override public CatalogModels.Page<CatalogModels.Subject> search(String keyword, int offset,
            CancellationSignal cancellationSignal) throws IOException {
        requireSource();
        String query = clean(keyword, 120);
        List<CatalogModels.Subject> rows = searchOne(context, source, query,
                cancellationSignal);
        int safeOffset = Math.min(Math.max(0, offset), rows.size());
        int end = Math.min(rows.size(), safeOffset + PAGE_SIZE);
        noteOutcome(true, "");
        return new CatalogModels.Page<>(rows.subList(safeOffset, end), offset, PAGE_SIZE,
                rows.size(), end < rows.size());
    }

    @Override public CatalogModels.Subject detail(CatalogIdentity identity,
            CancellationSignal cancellationSignal) throws IOException {
        AnimekoJsonApiAdapter.SourceSubject jsonSubject = null;
        AnimekoWebSelectorAdapter.SourceSubject webSubject = null;
        verifyIdentity(identity, "subject");
        if (searchQuery.isEmpty()) throw new IOException("source detail search query missing");
        if ("json-api".equals(source.factoryId)) {
            AnimekoJsonApiAdapter adapter = new AnimekoJsonApiAdapter(source, context);
            jsonSubject = uniqueJsonSubject(adapter, identity.remoteKey, searchQuery,
                    cancellationSignal);
            jsonSubject = adapter.subjectMetadata(jsonSubject, cancellationSignal);
            noteOutcome(true, "");
            return subject(providerId(), source, jsonSubject.remoteId, jsonSubject.name,
                    jsonSubject.coverUrl, jsonSubject.summary, jsonSubject.url);
        }
        AnimekoWebSelectorAdapter adapter = new AnimekoWebSelectorAdapter(source, context);
        webSubject = uniqueWebSubject(adapter, identity.remoteKey, searchQuery,
                cancellationSignal);
        webSubject = adapter.subjectMetadata(webSubject, cancellationSignal);
        noteOutcome(true, "");
        return subject(providerId(), source, webSubject.remoteId, webSubject.name,
                webSubject.coverUrl, webSubject.summary, webSubject.url, webSubject.releaseYear);
    }

    @Override public CatalogModels.Page<CatalogModels.Episode> episodes(CatalogIdentity identity,
            int offset, CancellationSignal cancellationSignal) throws IOException {
        ArrayList<PendingEpisode> kept = new ArrayList<>();
        // A grouped source can expose the same episode through a main and backup channel. Keep the
        // first channel's ordered episode list in the UI; channel alternatives are media choices
        // for that same episode, not duplicate episodes. Both source kinds need this: the
        // web-selector path used to list every channel, so an eight episode show with three lines
        // produced twenty-four rows and three rows claiming to be episode one.
        EpisodeVisibilityPolicy visible = new EpisodeVisibilityPolicy();
        if ("json-api".equals(source.factoryId)) {
            AnimekoJsonApiAdapter adapter = new AnimekoJsonApiAdapter(source, context);
            AnimekoJsonApiAdapter.SourceSubject sourceSubject = uniqueJsonSubject(adapter,
                    identity.remoteKey, searchQuery, cancellationSignal);
            for (AnimekoJsonApiAdapter.SourceEpisode item : adapter.listEpisodes(sourceSubject,
                    cancellationSignal)) {
                int type = episodeType(item.type);
                if (!visible.shouldShow(type, item.sort, item.name)) continue;
                kept.add(new PendingEpisode(episodeIdentity(identity.provider, identity.remoteKey,
                        item.remoteId, item.channelMatch), type, item.sort, item.name,
                        item.channelName));
            }
        } else {
            AnimekoWebSelectorAdapter adapter = new AnimekoWebSelectorAdapter(source, context);
            AnimekoWebSelectorAdapter.SourceSubject sourceSubject = uniqueWebSubject(adapter,
                    identity.remoteKey, searchQuery, cancellationSignal);
            for (AnimekoWebSelectorAdapter.SourceEpisode item : adapter.listEpisodes(
                    sourceSubject, cancellationSignal)) {
                if (!visible.shouldShow(item.type, item.sort, item.name)) continue;
                kept.add(new PendingEpisode(episodeIdentity(identity.provider, identity.remoteKey,
                        item.remoteId, item.channelName), item.type, item.sort, item.name,
                        item.channelName));
            }
        }
        // Deduplication runs first because it is the raw scraped number that recognises the same
        // episode on another channel. Only then are the surviving numbers checked as a sequence:
        // a number lifted out of a free-form title is not an episode number, and keeping it would
        // leave the detail page unable to recognise an episode one.
        double[] sorts = EpisodeSortNormalizer.normalize(parsedSorts(kept));
        ArrayList<CatalogModels.Episode> all = new ArrayList<>(kept.size());
        for (int index = 0; index < kept.size(); index++) {
            PendingEpisode item = kept.get(index);
            all.add(new CatalogModels.Episode(item.identity, identity, item.type, sorts[index],
                    item.name, item.name, "", "", item.channelName, 1));
        }
        int safeOffset = Math.min(Math.max(0, offset), all.size());
        int end = Math.min(all.size(), safeOffset + 100);
        noteOutcome(true, "");
        return new CatalogModels.Page<>(all.subList(safeOffset, end), offset, 100,
                all.size(), end < all.size());
    }

    private static double[] parsedSorts(List<PendingEpisode> episodes) {
        double[] parsed = new double[episodes.size()];
        for (int index = 0; index < parsed.length; index++) parsed[index] = episodes.get(index).sort;
        return parsed;
    }

    /** List unambiguous source lines for the same source episode, without resolving media. */
    public List<EpisodeChannel> episodeChannels(CatalogIdentity subjectIdentity,
            CatalogIdentity episodeIdentity, CancellationSignal signal) throws IOException {
        requireSource();
        verifyIdentity(subjectIdentity, "subject");
        verifyIdentity(episodeIdentity, "episode");
        if (!subjectIdentity.provider.equals(episodeIdentity.provider))
            throw new IOException("source episode provider mismatch");
        ArrayList<EpisodeChannelPolicy.Row> rows = new ArrayList<>();
        if ("json-api".equals(source.factoryId)) {
            AnimekoJsonApiAdapter adapter = new AnimekoJsonApiAdapter(source, context);
            AnimekoJsonApiAdapter.SourceSubject subject = uniqueJsonSubject(adapter,
                    subjectIdentity.remoteKey, searchQuery, signal);
            for (AnimekoJsonApiAdapter.SourceEpisode episode : adapter.listEpisodes(subject, signal))
                rows.add(new EpisodeChannelPolicy.Row(episodeIdentity(subjectIdentity.provider,
                        subjectIdentity.remoteKey, episode.remoteId, episode.channelMatch),
                        episodeType(episode.type), episode.sort, episode.channelName, episode.name));
        } else {
            AnimekoWebSelectorAdapter adapter = new AnimekoWebSelectorAdapter(source, context);
            AnimekoWebSelectorAdapter.SourceSubject subject = uniqueWebSubject(adapter,
                    subjectIdentity.remoteKey, searchQuery, signal);
            for (AnimekoWebSelectorAdapter.SourceEpisode episode : adapter.listEpisodes(subject, signal))
                rows.add(new EpisodeChannelPolicy.Row(episodeIdentity(subjectIdentity.provider,
                        subjectIdentity.remoteKey, episode.remoteId, episode.channelName),
                        episode.type, episode.sort, episode.channelName, episode.name));
        }
        List<EpisodeChannelPolicy.Row> selected = EpisodeChannelPolicy.channels(rows, episodeIdentity);
        if (selected.isEmpty()) throw new IOException("source episode channels unavailable or ambiguous");
        ArrayList<EpisodeChannel> result = new ArrayList<>();
        for (EpisodeChannelPolicy.Row row : selected)
            result.add(new EpisodeChannel(row.episode, row.channel));
        return Collections.unmodifiableList(result);
    }

    public static final class EpisodeChannel {
        public final CatalogIdentity episode;
        public final String name;
        EpisodeChannel(CatalogIdentity episode, String name) {
            this.episode = episode;
            this.name = name;
        }
    }

    /** One episode row whose number has not been checked yet. */
    private static final class PendingEpisode {
        final CatalogIdentity identity;
        final int type;
        final double sort;
        final String name;
        final String channelName;

        PendingEpisode(CatalogIdentity identity, int type, double sort, String name,
                       String channelName) {
            this.identity = identity;
            this.type = type;
            this.sort = sort;
            this.name = name;
            this.channelName = channelName;
        }
    }

    public SourcePlayback resolvePlayback(CatalogIdentity subjectIdentity,
            CatalogIdentity episodeIdentity, CancellationSignal signal) throws IOException {
        requireSource();
        verifyIdentity(subjectIdentity, "subject");
        verifyIdentity(episodeIdentity, "episode");
        if (!subjectIdentity.provider.equals(episodeIdentity.provider))
            throw new IOException("source episode provider mismatch");

        String subjectRemoteId;
        String episodeRemoteId;
        String subjectName;
        double episodeSort;
        int normalizedEpisodeType;
        String sourceName;
        String channelName;
        String url;
        String userAgent;
        String referer;
        String cookie;
        String format;
        if ("json-api".equals(source.factoryId)) {
            AnimekoJsonApiAdapter adapter = new AnimekoJsonApiAdapter(source, context);
            AnimekoJsonApiAdapter.SourceSubject subject = uniqueJsonSubject(adapter,
                    subjectIdentity.remoteKey, searchQuery, signal);
            AnimekoJsonApiAdapter.SourceEpisode selected = null;
            for (AnimekoJsonApiAdapter.SourceEpisode item : adapter.listEpisodes(subject, signal)) {
                if (episodeIdentity.equals(episodeIdentity(subjectIdentity.provider,
                        subjectIdentity.remoteKey, item.remoteId, item.channelMatch))) {
                    if (selected != null) throw new IOException("ambiguous source episode identity");
                    selected = item;
                }
            }
            if (selected == null) throw new IOException("source episode not found");
            List<AnimekoJsonApiAdapter.ResolvedStream> streams = adapter.resolveEpisode(
                    subject, selected, signal);
            if (streams.isEmpty()) throw new IOException("source returned no media");
            AnimekoJsonApiAdapter.ResolvedStream stream = streams.get(0);
            subjectRemoteId = subject.remoteId;
            episodeRemoteId = selected.remoteId;
            subjectName = subject.name;
            episodeSort = selected.sort;
            normalizedEpisodeType = episodeType(selected.type);
            sourceName = stream.sourceName;
            channelName = stream.channelName;
            url = stream.url;
            userAgent = stream.userAgent;
            referer = stream.referer;
            cookie = stream.cookie;
            format = mediaFormat(url);
        } else {
            AnimekoWebSelectorAdapter adapter = new AnimekoWebSelectorAdapter(source, context);
            AnimekoWebSelectorAdapter.SourceSubject subject = uniqueWebSubject(adapter,
                    subjectIdentity.remoteKey, searchQuery, signal);
            AnimekoWebSelectorAdapter.SourceEpisode selected = null;
            for (AnimekoWebSelectorAdapter.SourceEpisode item : adapter.listEpisodes(
                    subject, signal)) {
                if (episodeIdentity.equals(episodeIdentity(subjectIdentity.provider,
                        subjectIdentity.remoteKey, item.remoteId, item.channelName))) {
                    if (selected != null) throw new IOException("ambiguous source episode identity");
                    selected = item;
                }
            }
            if (selected == null) throw new IOException("source episode not found");
            List<AnimekoWebSelectorAdapter.ResolvedStream> streams = adapter.resolveEpisode(
                    subject, selected, signal);
            if (streams.isEmpty()) throw new IOException("source returned no media");
            AnimekoWebSelectorAdapter.ResolvedStream stream = streams.get(0);
            subjectRemoteId = subject.remoteId;
            episodeRemoteId = selected.remoteId;
            subjectName = subject.name;
            episodeSort = selected.sort;
            normalizedEpisodeType = selected.type;
            sourceName = stream.sourceName;
            channelName = stream.channelName;
            url = stream.url;
            userAgent = stream.userAgent;
            referer = stream.referer;
            cookie = stream.cookie;
            format = stream.format;
        }
        if (!MediaPlaybackAuthorization.isAuthorizedNativeStream(source.stableKey(),
                subjectRemoteId, episodeRemoteId, format, url))
            throw new IOException("resolved source stream is not authorized");
        return new SourcePlayback(source.stableKey(), sourceName, channelName,
                subjectRemoteId, episodeRemoteId, subjectName, episodeSort,
                normalizedEpisodeType,
                url, format, userAgent, referer, cookie);
    }

    private static AnimekoJsonApiAdapter.SourceSubject uniqueJsonSubject(
            AnimekoJsonApiAdapter adapter, String remoteId, String query,
            CancellationSignal signal) throws IOException {
        AnimekoJsonApiAdapter.SourceSubject selected = null;
        for (AnimekoJsonApiAdapter.SourceSubject candidate : adapter.searchSubjects(query, signal)) {
            if (!remoteId.equals(candidate.remoteId)) continue;
            if (selected != null) throw new IOException("ambiguous source subject identity");
            selected = candidate;
        }
        if (selected == null) throw new IOException("source subject not found in search");
        return selected;
    }

    private static AnimekoWebSelectorAdapter.SourceSubject uniqueWebSubject(
            AnimekoWebSelectorAdapter adapter, String remoteId, String query,
            CancellationSignal signal) throws IOException {
        AnimekoWebSelectorAdapter.SourceSubject selected = null;
        for (AnimekoWebSelectorAdapter.SourceSubject candidate : adapter.searchSubjects(query, signal)) {
            if (!remoteId.equals(candidate.remoteId)) continue;
            if (selected != null) throw new IOException("ambiguous source subject identity");
            selected = candidate;
        }
        if (selected == null) throw new IOException("source subject not found in search");
        return selected;
    }

    /**
     * Report one request outcome to the revision store.
     *
     * <p>Only the promoted revision can be demoted, so a source whose definition came from the
     * bundled set is unaffected; this call exists so that a revision which starts failing in the
     * field can be restored to the last one that worked instead of failing forever.
     */
    private void noteOutcome(boolean ok, String reason) {
        AnimekoDefaultMediaSources.recordSourceOutcome(context, providerId(source), ok, reason);
    }

    private void verifyIdentity(CatalogIdentity identity, String kind) throws IOException {
        requireSource();
        if (identity == null || !providerId().equals(identity.provider)
                || !kind.equals(identity.kind))
            throw new IOException("Animeko source catalog identity mismatch");
    }

    private void requireSource() throws IOException {
        if (context == null || source == null || providerId(source).isEmpty()
                || !MediaPlaybackAuthorization.isKnownSourceKey(source.stableKey()))
            throw new IOException("Animeko source is not in the pinned CSS1 allowlist");
        if (!"json-api".equals(source.factoryId) && !"web-selector".equals(source.factoryId))
            throw new IOException("Animeko source factory is not executable");
    }

    private static CatalogIdentity episodeIdentity(String provider, String subjectRemoteId,
            String episodeRemoteId, String channel) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String material = provider + "\u0000" + subjectRemoteId + "\u0000"
                    + episodeRemoteId + "\u0000" + (channel == null ? "" : channel);
            byte[] bytes = digest.digest(material.getBytes(StandardCharsets.UTF_8));
            StringBuilder key = new StringBuilder(64);
            for (byte value : bytes) key.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            return CatalogIdentity.fromSource(provider, "episode", key.toString());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 unavailable", impossible);
        }
    }

    private static int episodeType(String value) {
        if (value == null) return 0;
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (normalized.contains("special") || normalized.equals("sp")
                || normalized.equals("ova") || normalized.equals("oad")) return 1;
        if (normalized.equals("op") || normalized.contains("opening")) return 2;
        if (normalized.equals("ed") || normalized.contains("ending")) return 3;
        if (normalized.contains("trailer")) return 4;
        return 0;
    }

    private static String mediaFormat(String url) {
        if (url == null) return "";
        String value = url.toLowerCase(Locale.ROOT);
        if (value.matches("https://[^?#]+\\.m3u8(?:[?#].*)?")) return "m3u8";
        if (value.matches("https://[^?#]+\\.(?:mp4|m4v)(?:[?#].*)?")) return "mp4";
        return "";
    }

    private static int relevance(String title, String query) {
        String normalized = normalize(title);
        if (normalized.equals(query)) return 0;
        if (!query.isEmpty() && normalized.contains(query)) return 1;
        if (!query.isEmpty() && query.contains(normalized) && !normalized.isEmpty()) return 2;
        return 3;
    }

    private static String normalize(String value) {
        String normalized = Normalizer.normalize(value == null ? "" : value,
                Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return normalized.replaceAll("[\\s\\p{Punct}·・，。！？：；、（）【】《》]+", "");
    }

    private static String clean(String value, int max) {
        if (value == null) return "";
        String result = value.trim();
        return result.length() > max ? result.substring(0, max) : result;
    }

    private static void cancelAll(List<Future<SourceSearchResult>> futures,
                                  List<CancellationSignal> signals) {
        for (CancellationSignal child : signals) child.cancel();
        for (Future<SourceSearchResult> future : futures) future.cancel(true);
    }

    private static final class SourceSearchResult {
        final int sourceOrder;
        final List<CatalogModels.Subject> items;
        final String error;
        SourceSearchResult(int sourceOrder, List<CatalogModels.Subject> items, String error) {
            this.sourceOrder = sourceOrder;
            this.items = items;
            this.error = error;
        }
    }

    public static final class SourcePlayback {
        public final String sourceKey;
        public final String sourceName;
        public final String channelName;
        public final String subjectRemoteId;
        public final String episodeRemoteId;
        public final String subjectName;
        public final double episodeSort;
        public final int episodeType;
        public final String url;
        public final String format;
        public final String userAgent;
        public final String referer;
        public final String cookie;

        private SourcePlayback(String sourceKey, String sourceName, String channelName,
                String subjectRemoteId, String episodeRemoteId, String subjectName,
                double episodeSort, int episodeType, String url, String format,
                String userAgent, String referer, String cookie) {
            this.sourceKey = sourceKey;
            this.sourceName = sourceName;
            this.channelName = channelName;
            this.subjectRemoteId = subjectRemoteId;
            this.episodeRemoteId = episodeRemoteId;
            this.subjectName = subjectName == null ? "" : subjectName;
            this.episodeSort = episodeSort;
            this.episodeType = episodeType;
            this.url = url;
            this.format = format;
            this.userAgent = userAgent;
            this.referer = referer;
            this.cookie = cookie;
        }
    }
}
