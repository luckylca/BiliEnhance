package io.github.luckylca.bilienhance.data.media;

import android.content.Context;
import android.os.CancellationSignal;
import android.os.SystemClock;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;

/** Bounded parallel fallback across the pinned Animeko CSS1 static web-selector sources. */
public final class AnimekoWebSelectorBatchResolver {
    private static final int MAX_SOURCES = 19;
    private static final int MAX_STREAMS = 4;
    private static final int MAX_WORKERS = 4;
    private static final long MAX_BATCH_TIME_MS = 45_000L;
    /**
     * Playback waits badly when every pinned source must finish. Once an exact stream exists,
     * give the remaining sources only this short grace window so the first playable option
     * reaches the official player quickly; the explicit source probe (limit 0) still waits
     * for every config or the full deadline.
     */
    private static final long STREAM_GRACE_TIME_MS = 12_000L;
    private static final ThreadPoolExecutor CANCELLATIONS = new ThreadPoolExecutor(
            2, 2, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), runnable -> {
                Thread thread = new Thread(runnable, "bcf-animeko-source-cancel");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardPolicy());
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(
            MAX_WORKERS, MAX_WORKERS, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), runnable -> {
                Thread thread = new Thread(runnable, "bcf-animeko-web-source");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    private AnimekoWebSelectorBatchResolver() {}

    /**
     * Query every pinned and authorized CSS1 web selector with exact title/episode matching.
     * Each source receives its own cancellation signal; the parent can cancel the whole batch.
     */
    public static BatchResult resolve(Context context,
            List<AnimekoDefaultMediaSources.SourceConfig> sources,
            List<String> subjectNames, String subjectRemoteKey, String episodeRemoteKey,
            double episodeSort, int episodeType, String episodeName, int streamLimit,
            CancellationSignal cancellationSignal) throws IOException {
        if (streamLimit < 0 || sources == null || subjectNames == null || subjectNames.isEmpty()
                || episodeType < 0) return BatchResult.empty();
        // A positive limit is used by playback to fill only the remaining native source slots.
        // Zero is reserved for the explicit source-probe action, which inspects every config.
        final boolean stopAfterCapacity = streamLimit > 0;
        final int targetStreamCount = stopAfterCapacity
                ? Math.min(MAX_STREAMS, streamLimit) : MAX_STREAMS;
        ArrayList<AnimekoDefaultMediaSources.SourceConfig> candidates = new ArrayList<>();
        for (AnimekoDefaultMediaSources.SourceConfig source : sources) {
            if (source == null || !source.isSiteSource()
                    || !"web-selector".equals(source.factoryId)
                    || !MediaPlaybackAuthorization.isAuthorized(source.stableKey(),
                            subjectRemoteKey, episodeRemoteKey)) continue;
            candidates.add(source);
            if (candidates.size() >= MAX_SOURCES) break;
        }
        if (candidates.isEmpty()) return BatchResult.empty();
        if (cancellationSignal != null && cancellationSignal.isCanceled())
            throw new IOException("Animeko source batch cancelled");

        CopyOnWriteArrayList<CancellationSignal> childSignals = new CopyOnWriteArrayList<>();
        ArrayList<Future<SourceResult>> futures = new ArrayList<>(candidates.size());
        ArrayList<SourceResult> results = new ArrayList<>(candidates.size());
        LinkedHashMap<String, Integer> failureCategories = new LinkedHashMap<>();
        CompletionService<SourceResult> completedSources =
                new ExecutorCompletionService<>(WORKERS);
        int rejected = 0;
        boolean deadlineReached = false;
        boolean streamLimitReached = false;
        if (cancellationSignal != null)
            cancellationSignal.setOnCancelListener(() -> {
                cancelChildrenAsync(childSignals);
            });
        try {
            for (int index = 0; index < candidates.size(); index++) {
                final int sourceOrder = index;
                AnimekoDefaultMediaSources.SourceConfig source = candidates.get(index);
                CancellationSignal childSignal = new CancellationSignal();
                childSignals.add(childSignal);
                if (cancellationSignal != null && cancellationSignal.isCanceled())
                    childSignal.cancel();
                try {
                    futures.add(completedSources.submit(() -> {
                        AnimekoWebSelectorAdapter adapter = null;
                        try {
                            adapter = new AnimekoWebSelectorAdapter(source, context);
                            List<AnimekoWebSelectorAdapter.ResolvedStream> streams =
                                    adapter.resolveExactEpisode(subjectNames, episodeSort,
                                            episodeType, episodeName, childSignal);
                            return new SourceResult(sourceOrder, streams, false,
                                    adapter.sourceDiagnostics(), null);
                        } catch (IOException | RuntimeException error) {
                            return new SourceResult(sourceOrder, Collections.emptyList(), true,
                                    adapter == null ? AnimekoWebSelectorAdapter.SourceDiagnostics
                                            .empty() : adapter.sourceDiagnostics(),
                                    AnimekoSourceFailureCategory.classify(error));
                        }
                    }));
                } catch (RejectedExecutionException rejectedExecution) {
                    childSignal.cancel();
                    rejected++;
                    addFailureCategory(failureCategories,
                            AnimekoSourceFailureCategory.EXECUTOR_REJECTED);
                }
            }

            int completed = 0;
            int failures = rejected;
            long deadline = SystemClock.elapsedRealtime() + MAX_BATCH_TIME_MS;
            long streamGraceDeadline = Long.MAX_VALUE;
            while (completed < futures.size()) {
                if (cancellationSignal != null && cancellationSignal.isCanceled())
                    throw new IOException("Animeko source batch cancelled");
                long now = SystemClock.elapsedRealtime();
                long remaining = deadline - now;
                if (remaining <= 0L) {
                    deadlineReached = true;
                    break;
                }
                if (now >= streamGraceDeadline) {
                    streamLimitReached = true;
                    break;
                }
                long waitMs = Math.min(remaining, 250L);
                if (streamGraceDeadline != Long.MAX_VALUE)
                    waitMs = Math.min(waitMs, streamGraceDeadline - now);
                Future<SourceResult> future;
                try {
                    future = completedSources.poll(waitMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Animeko source batch interrupted", interrupted);
                }
                if (future == null) continue;
                completed++;
                try {
                    SourceResult result = future.get();
                    results.add(result);
                    if (result.failed) {
                        failures++;
                        addFailureCategory(failureCategories, result.failureCategory);
                    }
                    if (stopAfterCapacity
                            && uniqueStreamCount(results, targetStreamCount) >= targetStreamCount) {
                        streamLimitReached = true;
                        break;
                    }
                    if (stopAfterCapacity && streamGraceDeadline == Long.MAX_VALUE
                            && uniqueStreamCount(results, 1) >= 1)
                        streamGraceDeadline = SystemClock.elapsedRealtime()
                                + STREAM_GRACE_TIME_MS;
                } catch (ExecutionException | CancellationException error) {
                    failures++;
                    Throwable sourceError = error instanceof ExecutionException
                            ? ((ExecutionException) error).getCause() : error;
                    addFailureCategory(failureCategories,
                            AnimekoSourceFailureCategory.classify(sourceError));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Animeko source batch interrupted", interrupted);
                }
            }

            results.sort(Comparator.comparingInt(result -> result.sourceOrder));
            int webViewAttempts = 0;
            int webViewMatches = 0;
            int webViewTimeouts = 0;
            int webViewErrors = 0;
            int webViewPageLoads = 0;
            int webViewRequests = 0;
            int webViewBlockedRequests = 0;
            int webViewNestedLoads = 0;
            int searchCalls = 0;
            int searchRows = 0;
            int exactSubjects = 0;
            int episodeCalls = 0;
            int episodeRows = 0;
            int episodeResponseBytes = 0;
            int episodeHttpResponses = 0;
            int episodeChannelNodes = 0;
            int episodeListNodes = 0;
            int episodeCandidateNodes = 0;
            int exactEpisodes = 0;
            int staticMediaAttempts = 0;
            int staticMediaMatches = 0;
            int staticMediaErrors = 0;
            int webViewEpisodeAttempts = 0;
            int webViewEpisodeRows = 0;
            int webViewEpisodeTimeouts = 0;
            int webViewEpisodeErrors = 0;
            for (SourceResult result : results) {
                AnimekoWebSelectorAdapter.SourceDiagnostics diagnostics =
                        result.sourceDiagnostics;
                searchCalls += diagnostics.searchCalls;
                searchRows += diagnostics.searchRows;
                exactSubjects += diagnostics.exactSubjects;
                episodeCalls += diagnostics.episodeCalls;
                episodeRows += diagnostics.episodeRows;
                episodeResponseBytes += diagnostics.episodeResponseBytes;
                episodeHttpResponses += diagnostics.episodeHttpResponses;
                episodeChannelNodes += diagnostics.episodeChannelNodes;
                episodeListNodes += diagnostics.episodeListNodes;
                episodeCandidateNodes += diagnostics.episodeCandidateNodes;
                exactEpisodes += diagnostics.exactEpisodes;
                staticMediaAttempts += diagnostics.staticMediaAttempts;
                staticMediaMatches += diagnostics.staticMediaMatches;
                staticMediaErrors += diagnostics.staticMediaErrors;
                webViewEpisodeAttempts += diagnostics.webViewEpisodeAttempts;
                webViewEpisodeRows += diagnostics.webViewEpisodeRows;
                webViewEpisodeTimeouts += diagnostics.webViewEpisodeTimeouts;
                webViewEpisodeErrors += diagnostics.webViewEpisodeErrors;
                webViewAttempts += diagnostics.attempts;
                webViewMatches += diagnostics.matches;
                webViewTimeouts += diagnostics.timeouts;
                webViewErrors += diagnostics.errors;
                webViewPageLoads += diagnostics.pageLoads;
                webViewRequests += diagnostics.requests;
                webViewBlockedRequests += diagnostics.blockedRequests;
                webViewNestedLoads += diagnostics.nestedLoads;
            }
            ArrayList<AnimekoWebSelectorAdapter.ResolvedStream> streams =
                    collectUniqueStreams(results, targetStreamCount);
            int attempted = candidates.size();
            int timedOut = deadlineReached ? Math.max(0, futures.size() - completed) : 0;
            int cancelled = streamLimitReached ? Math.max(0, futures.size() - completed) : 0;
            for (int index = 0; index < timedOut; index++)
                addFailureCategory(failureCategories, AnimekoSourceFailureCategory.TIMEOUT);
            return new BatchResult(attempted, completed, failures, timedOut, cancelled,
                    failureCategories, streams,
                    webViewAttempts, webViewMatches, webViewTimeouts, webViewErrors,
                    webViewPageLoads, webViewRequests, webViewBlockedRequests,
                    webViewNestedLoads, searchCalls, searchRows, exactSubjects, episodeCalls,
                    episodeRows, episodeResponseBytes, episodeHttpResponses, episodeChannelNodes,
                    episodeListNodes, episodeCandidateNodes, exactEpisodes, staticMediaAttempts,
                    staticMediaMatches, staticMediaErrors, webViewEpisodeAttempts,
                    webViewEpisodeRows, webViewEpisodeTimeouts, webViewEpisodeErrors);
        } finally {
            cancelBatchAsync(futures, childSignals);
            if (cancellationSignal != null)
                cancellationSignal.setOnCancelListener(null);
        }
    }

    private static int uniqueStreamCount(List<SourceResult> results, int limit) {
        Set<String> seenUrls = new HashSet<>();
        for (SourceResult result : results) {
            for (AnimekoWebSelectorAdapter.ResolvedStream stream : result.streams) {
                if (stream == null || stream.url == null || !seenUrls.add(stream.url)) continue;
                if (seenUrls.size() >= limit) return seenUrls.size();
            }
        }
        return seenUrls.size();
    }

    private static ArrayList<AnimekoWebSelectorAdapter.ResolvedStream> collectUniqueStreams(
            List<SourceResult> results, int limit) {
        ArrayList<AnimekoWebSelectorAdapter.ResolvedStream> streams = new ArrayList<>();
        Set<String> seenUrls = new HashSet<>();
        for (SourceResult result : results) {
            for (AnimekoWebSelectorAdapter.ResolvedStream stream : result.streams) {
                if (stream == null || stream.url == null || !seenUrls.add(stream.url)) continue;
                streams.add(stream);
                if (streams.size() >= limit) return streams;
            }
        }
        return streams;
    }

    private static void cancelBatchAsync(List<Future<SourceResult>> futures,
            List<CancellationSignal> signals) {
        try {
            CANCELLATIONS.execute(() -> {
                for (Future<SourceResult> future : futures) future.cancel(true);
                for (CancellationSignal child : signals) child.cancel();
            });
        } catch (RuntimeException ignored) {
            // Each network and DNS operation also has its own timeout.
        }
    }

    private static void cancelChildrenAsync(List<CancellationSignal> signals) {
        for (CancellationSignal child : signals) {
            try {
                CANCELLATIONS.execute(child::cancel);
            } catch (RuntimeException ignored) {
                // Socket and DNS operations have independent time bounds if cancellation is
                // delayed while this small bounded executor is saturated.
            }
        }
    }

    public static final class BatchResult {
        public final int attempted;
        public final int completed;
        public final int failed;
        public final int timedOut;
        /** Futures not awaited because enough exact-matched stream options were already found. */
        public final int cancelled;
        /** Fixed failure category names and counts; never includes source IDs or exception text. */
        public final Map<String, Integer> failureCategories;
        public final List<AnimekoWebSelectorAdapter.ResolvedStream> streams;
        public final int webViewAttempts;
        public final int webViewMatches;
        public final int webViewTimeouts;
        public final int webViewErrors;
        public final int webViewPageLoads;
        public final int webViewRequests;
        public final int webViewBlockedRequests;
        public final int webViewNestedLoads;
        public final int searchCalls;
        public final int searchRows;
        public final int exactSubjects;
        public final int episodeCalls;
        public final int episodeRows;
        public final int episodeResponseBytes;
        public final int episodeHttpResponses;
        public final int episodeChannelNodes;
        public final int episodeListNodes;
        public final int episodeCandidateNodes;
        public final int exactEpisodes;
        public final int staticMediaAttempts;
        public final int staticMediaMatches;
        public final int staticMediaErrors;
        public final int webViewEpisodeAttempts;
        public final int webViewEpisodeRows;
        public final int webViewEpisodeTimeouts;
        public final int webViewEpisodeErrors;

        private BatchResult(int attempted, int completed, int failed, int timedOut,
                int cancelled, Map<String, Integer> failureCategories,
                List<AnimekoWebSelectorAdapter.ResolvedStream> streams,
                int webViewAttempts, int webViewMatches, int webViewTimeouts, int webViewErrors,
                int webViewPageLoads, int webViewRequests, int webViewBlockedRequests,
                int webViewNestedLoads, int searchCalls, int searchRows, int exactSubjects,
                int episodeCalls, int episodeRows, int episodeResponseBytes,
                int episodeHttpResponses, int episodeChannelNodes, int episodeListNodes,
                int episodeCandidateNodes, int exactEpisodes, int staticMediaAttempts,
                int staticMediaMatches, int staticMediaErrors, int webViewEpisodeAttempts,
                int webViewEpisodeRows, int webViewEpisodeTimeouts, int webViewEpisodeErrors) {
            this.attempted = attempted;
            this.completed = completed;
            this.failed = failed;
            this.timedOut = timedOut;
            this.cancelled = cancelled;
            this.failureCategories = Collections.unmodifiableMap(
                    new LinkedHashMap<>(failureCategories));
            this.streams = Collections.unmodifiableList(new ArrayList<>(streams));
            this.webViewAttempts = webViewAttempts;
            this.webViewMatches = webViewMatches;
            this.webViewTimeouts = webViewTimeouts;
            this.webViewErrors = webViewErrors;
            this.webViewPageLoads = webViewPageLoads;
            this.webViewRequests = webViewRequests;
            this.webViewBlockedRequests = webViewBlockedRequests;
            this.webViewNestedLoads = webViewNestedLoads;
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
            this.webViewEpisodeAttempts = webViewEpisodeAttempts;
            this.webViewEpisodeRows = webViewEpisodeRows;
            this.webViewEpisodeTimeouts = webViewEpisodeTimeouts;
            this.webViewEpisodeErrors = webViewEpisodeErrors;
        }

        private static BatchResult empty() {
            return new BatchResult(0, 0, 0, 0, 0, Collections.emptyMap(),
                    Collections.emptyList(),
                    0, 0, 0, 0, 0, 0, 0, 0,
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        }
    }

    private static final class SourceResult {
        final int sourceOrder;
        final List<AnimekoWebSelectorAdapter.ResolvedStream> streams;
        final boolean failed;
        final AnimekoWebSelectorAdapter.SourceDiagnostics sourceDiagnostics;
        final String failureCategory;

        SourceResult(int sourceOrder, List<AnimekoWebSelectorAdapter.ResolvedStream> streams,
                boolean failed,
                AnimekoWebSelectorAdapter.SourceDiagnostics sourceDiagnostics,
                String failureCategory) {
            this.sourceOrder = sourceOrder;
            this.streams = streams == null ? Collections.emptyList() : streams;
            this.failed = failed;
            this.sourceDiagnostics = sourceDiagnostics == null
                    ? AnimekoWebSelectorAdapter.SourceDiagnostics.empty() : sourceDiagnostics;
            this.failureCategory = failureCategory == null
                    ? AnimekoSourceFailureCategory.OTHER : failureCategory;
        }
    }

    private static void addFailureCategory(Map<String, Integer> categories, String category) {
        if (category == null || category.isEmpty())
            category = AnimekoSourceFailureCategory.OTHER;
        categories.put(category, categories.getOrDefault(category, 0) + 1);
    }
}
