package io.github.luckylca.bilienhance.data.catalog;

import android.content.Context;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.SystemClock;
import android.util.Log;

import io.github.luckylca.bilienhance.data.media.AnimekoDefaultMediaSources;
import io.github.luckylca.bilienhance.data.media.AnimekoJsonApiAdapter;
import io.github.luckylca.bilienhance.data.media.AnimekoWebSelectorAdapter;
import io.github.luckylca.bilienhance.data.media.AuthorizedMediaProxy;
import io.github.luckylca.bilienhance.data.media.Dm84MediaAdmission;
import io.github.luckylca.bilienhance.data.media.HlsSegmentAcceptancePolicy;
import io.github.luckylca.bilienhance.data.media.MediaPlaybackAuthorization;
import io.github.luckylca.bilienhance.data.media.SourceEpisodeRequest;
import io.github.luckylca.bilienhance.data.media.SourceMediaProperties;
import io.github.luckylca.bilienhance.data.media.CatalogPlaybackPreferences;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Discovers and ranks sources for the current catalog episode. */
final class AnimekoAutoPlayback {
    private static final String TAG = "BiliCacheFixAutoSource";
    private static final ThreadPoolExecutor SOURCES = new ThreadPoolExecutor(24, 24, 30L,
            TimeUnit.SECONDS, new ArrayBlockingQueue<>(44), job -> {
                Thread thread = new Thread(job, "bcf-auto-animeko-source");
                thread.setDaemon(true);
                return thread;
            });

    private AnimekoAutoPlayback() {}

    private static final java.util.concurrent.ScheduledThreadPoolExecutor TIMERS =
            new java.util.concurrent.ScheduledThreadPoolExecutor(1, job -> {
                Thread thread = new Thread(job, "bcf-source-scan-timers");
                thread.setDaemon(true);
                return thread;
            });
    static { TIMERS.setRemoveOnCancelPolicy(true); }

    private static final ThreadPoolExecutor BT =
            new ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(12), job -> {
                Thread thread = new Thread(job, "bcf-bt-source-scan");
                thread.setDaemon(true);
                return thread;
            });

    private static final ThreadPoolExecutor NATIVE_RESOLVERS = new ThreadPoolExecutor(6, 6, 30L,
            TimeUnit.SECONDS, new ArrayBlockingQueue<>(12), job -> {
                Thread thread = new Thread(job, "bcf-native-source-resolver");
                thread.setDaemon(true);
                return thread;
            });
    private static final int NATIVE_RESOLVE_WIDTH = 3;
    private static final long NATIVE_HEDGE_MS = 1_200L;

    interface LoadRequest {
        SourceEpisodeRequest load() throws Exception;
    }

    interface TorrentScan {
        void search(Scan scan, Entry entry, SourceEpisodeRequest request) throws Exception;
    }

    static final class Entry {
        final AnimekoDefaultMediaSources.SourceConfig config;
        final int tier;
        final CancellationSignal signal = new CancellationSignal();
        final List<Bundle> variants = new ArrayList<>();
        final List<Bundle> releases = new ArrayList<>();
        String state = "queued";
        String detail = "";
        Future<?> task;

        Entry(AnimekoDefaultMediaSources.SourceConfig config) {
            this.config = config;
            int declaredTier = 0;
            try { declaredTier = new org.json.JSONObject(config.argumentsJson).optInt("tier", 0); }
            catch (org.json.JSONException ignored) { }
            tier = Math.max(0, declaredTier);
        }

        boolean web() { return !"rss".equals(config.factoryId); }
    }

    static final class Scan {
        final CandidateRoutePool routes = new CandidateRoutePool(AuthorizedMediaProxy::releaseRoute);
        final CancellationSignal identitySignal = new CancellationSignal();
        final List<Entry> entries = new ArrayList<>();
        final Set<String> selectedRoutes = new LinkedHashSet<>();
        final Set<String> nativeAttemptedCandidates = new LinkedHashSet<>();
        private final android.content.SharedPreferences preferences;
        private final CatalogPlaybackPreferences playbackPreferences;
        private final java.util.Map<String, PendingWeb> pendingWeb = new java.util.LinkedHashMap<>();
        private final java.util.Map<String, CancellationSignal> resolutions = new java.util.LinkedHashMap<>();
        private final java.util.Map<String, Bundle> unselectedNativeResults = new java.util.LinkedHashMap<>();
        private long resolutionGeneration;

        private final String subjectKey;
        private final boolean watch;
        private final boolean remoteMedia3;
        private final AutomaticSourceSelection<Bundle> automatic = new AutomaticSourceSelection<>();
        private int completed;
        private boolean closed;

        Scan(Context context, List<AnimekoDefaultMediaSources.SourceConfig> sources,
                CatalogIdentity subject, CatalogIdentity episode) {
            this(context, sources, subject, episode, false);
        }

        Scan(Context context, List<AnimekoDefaultMediaSources.SourceConfig> sources,
                CatalogIdentity subject, CatalogIdentity episode, boolean watch) {
            this(context, sources, subject, episode, watch, false);
        }

        Scan(Context context, List<AnimekoDefaultMediaSources.SourceConfig> sources,
                CatalogIdentity subject, CatalogIdentity episode, boolean watch, boolean remoteMedia3) {
            preferences = context.getSharedPreferences("animeko_source_preference", Context.MODE_PRIVATE);
            playbackPreferences = new CatalogPlaybackPreferences(context);
            subjectKey = subject.key;
            this.watch = watch;
            this.remoteMedia3 = remoteMedia3;
            for (AnimekoDefaultMediaSources.SourceConfig config : sources) {
                if (io.github.luckylca.bilienhance.data.media.AnimekoBtSource.supports(config)
                        || (config.isSiteSource()
                        && MediaPlaybackAuthorization.isAuthorized(config.stableKey(),
                                subject.remoteKey, episode.remoteKey))) entries.add(new Entry(config));
            }
        }

        void start(Context context, LoadRequest loadRequest, TorrentScan torrent) {
            try {
                SOURCES.execute(() -> {
                    try {
                        identitySignal.throwIfCanceled();
                        SourceEpisodeRequest request = loadRequest.load();
                        Log.i(TAG, "sourceScanEpisode sort=" + request.episode.sort + " local="
                                + request.localNumber + " catalogEpisodes=" + request.episodes.size()
                                + " aliases=" + request.aliases.size());
                        for (Entry entry : entries) submit(context, entry, request, torrent);
                    } catch (Exception unavailable) {
                        for (Entry entry : entries) finish(entry, "error", "catalog");
                    }
                });
            } catch (RejectedExecutionException busy) {
                for (Entry entry : entries) finish(entry, "error", "busy");
            }
        }

        private void submit(Context context, Entry entry, SourceEpisodeRequest request, TorrentScan torrent) {
            boolean bt = "rss".equals(entry.config.factoryId);
            try {
                synchronized (this) {
                    if (closed) return;
                    entry.task = (bt ? BT : SOURCES).submit(() -> {
                        if (!stage(entry, "searching", "")) return;
                        // Upstream WEB discovery is cancelled by the session, not by a
                        // shared wall-clock budget across all keywords and subject pages.
                        java.util.concurrent.ScheduledFuture<?> timeout = !bt ? null : TIMERS.schedule(() -> {
                            if (finish(entry, "timeout", "") && entry.task != null) {
                                entry.task.cancel(true);
                                entry.signal.cancel();
                            }
                        }, 65, TimeUnit.SECONDS);
                        try {
                            if (bt) torrent.search(this, entry, request);
                            else resolveSource(context, entry, request, this);
                            finish(entry, "empty", bt ? "bt_release_missing" : "");
                        } catch (Exception error) {
                            finish(entry, "error", failureCode(error));
                        } finally {
                            if (timeout != null) timeout.cancel(false);
                        }
                    });
                }
            } catch (RejectedExecutionException busy) {
                finish(entry, "error", "busy");
            }
        }

        synchronized boolean stage(Entry entry, String state, String detail) {
            if (closed || terminal(entry.state)) return false;
            entry.state = state;
            entry.detail = detail;
            return true;
        }

        synchronized boolean finish(Entry entry, String state, String detail) {
            boolean available = !entry.variants.isEmpty();
            if (!stage(entry, available ? "ready" : state, available ? "" : detail)) return false;
            completed++;
            Log.i(TAG, "sourceScanProgress source=" + entry.config.id + " state=" + entry.state
                    + " completed=" + completed + " total=" + entries.size()
                    + " variants=" + entry.variants.size() + " releases=" + entry.releases.size()
                    + " detail=" + entry.detail);
            notifyAll();
            return true;
        }

        synchronized void addRelease(Entry entry, Bundle release) {
            if (!closed && !terminal(entry.state)) entry.releases.add(release);
        }

        synchronized boolean publish(Entry entry, Bundle variant) {
            if (closed || terminal(entry.state)) return false;
            for (Bundle existing : entry.variants) {
                if (existing.getString("playback_url").equals(variant.getString("playback_url"))) return false;
            }
            if (!variant.containsKey("source_tier")) variant.putInt("source_tier", entry.tier);
            entry.variants.add(variant);
            notifyAll();
            return true;
        }

        private Bundle automaticChoice(String preferredKey, long now) {
            return automaticChoice(preferredKey, now, false);
        }

        private Bundle automaticChoice(String preferredKey, long now, boolean onlineOnly) {
            List<AutomaticSourceSelection.Source<Bundle>> sources = new ArrayList<>();
            for (Entry entry : entries) {
                if (onlineOnly && !entry.web()) continue;
                dropExpired(entry);
                List<AutomaticSourceSelection.Candidate<Bundle>> candidates = new ArrayList<>();
                for (Bundle variant : entry.variants) {
                    if (!watch && nativeAttemptedCandidates.contains(variant.getString("playback_url", "")))
                        continue;
                    candidates.add(new AutomaticSourceSelection.Candidate<>(
                            variant.getInt("source_tier", entry.tier), variant,
                            variant.getString("declared_resolution", ""),
                            variant.getStringArrayList("subtitle_languages"),
                            variant.getBoolean("subject_match_exact", false)));
                }
                sources.add(new AutomaticSourceSelection.Source<>(entry.config.stableKey(),
                        entry.web(), terminal(entry.state), candidates));
            }
            return automatic.choose(sources, preferredKey.isEmpty()
                    ? preferences.getString(subjectKey, "") : preferredKey,
                    now, playbackPreferences.sourcePreference());
        }

        Bundle resolveNativePlayback(CancellationSignal caller) throws IOException {
            return resolveNativePlayback("", caller);
        }

        Bundle resolveNativePlayback(String failedUrl, CancellationSignal caller) throws IOException {
            return resolveNativePlayback(failedUrl, caller, false);
        }

        Bundle resolveNativePlayback(String failedUrl, CancellationSignal caller, boolean onlineOnly) throws IOException {
            synchronized (this) {
                if (!failedUrl.isEmpty() && !selectedRoutes.contains(failedUrl)) return new Bundle();
            }
            long generation = beginResolutionCycle();
            long nextHedgeAt = 0L;
            java.util.concurrent.BlockingQueue<Future<NativeAttempt>> completedAttempts =
                    new java.util.concurrent.LinkedBlockingQueue<>();
            List<NativeAttempt> attempts = new ArrayList<>();
            NativeAttempt winner = null;
            int running = 0;
            IOException last = new IOException("no verified automatic source found");
            try {
                while (true) {
                    if (caller != null) caller.throwIfCanceled();
                    long now = SystemClock.elapsedRealtime();
                    synchronized (this) {
                        if (closed || resolutionGeneration != generation)
                            throw new IOException("source resolution superseded");
                        if (running < NATIVE_RESOLVE_WIDTH && (running == 0 || now >= nextHedgeAt)) {
                            Bundle candidate = automaticChoice("", now, onlineOnly || !failedUrl.isEmpty());
                            if (candidate != null) {
                                String id = candidate.getString("playback_url", "");
                                nativeAttemptedCandidates.add(id);
                                NativeAttempt attempt = new NativeAttempt(id, new Bundle(candidate));
                                try {
                                    java.util.concurrent.FutureTask<NativeAttempt> task = new java.util.concurrent.FutureTask<>(() -> {
                                        try {
                                            attempt.result = attempt.candidate.getBoolean("needs_resolution")
                                                    ? chooseInCycle(attempt.id, attempt.signal, false, generation, false)
                                                    : attempt.candidate;
                                        } catch (Exception failure) { attempt.failure = failure; }
                                        return attempt;
                                    }) {
                                        @Override protected void done() { completedAttempts.add(this); }
                                    };
                                    // Queue the cancellable task itself. CompletionService's outer
                                    // wrapper survives cancel/purge and can fill the queue on rapid
                                    // episode switches while old network probes are finishing.
                                    attempt.task = task;
                                    NATIVE_RESOLVERS.execute(task);
                                    attempts.add(attempt);
                                    running++;
                                    nextHedgeAt = now + NATIVE_HEDGE_MS;
                                    Log.i(TAG, "nativeCandidateStarted active=" + running
                                            + " attempt=" + attempts.size());
                                } catch (RejectedExecutionException busy) {
                                    nativeAttemptedCandidates.remove(id);
                                    throw new IOException("native source resolver busy", busy);
                                }
                            } else if (running == 0 && (onlineOnly || !failedUrl.isEmpty()
                                    ? entries.stream().filter(Entry::web).allMatch(entry -> terminal(entry.state))
                                    : completed == entries.size())) {
                                if (!failedUrl.isEmpty() && attempts.isEmpty()) return new Bundle();
                                throw last;
                            }
                        }
                    }
                    Future<NativeAttempt> finished = completedAttempts.poll(100L, TimeUnit.MILLISECONDS);
                    if (finished == null) continue;
                    NativeAttempt attempt = finished.get();
                    running--;
                    if (attempt.result != null) {
                        if (caller != null) caller.throwIfCanceled();
                        synchronized (this) {
                            if (closed || resolutionGeneration != generation)
                                throw new IOException("source resolution superseded");
                            selectedRoutes.add(attempt.result.getString("playback_url"));
                            unselectedNativeResults.remove(generation + "/" + attempt.id);
                            winner = attempt;
                        }
                        Log.i(TAG, "nativeCandidateWon attempts=" + attempts.size()
                                + " format=" + attempt.result.getString("format", ""));
                        return new Bundle(attempt.result);
                    }
                    if (attempt.failure != null) last = new IOException("native candidate failed", attempt.failure);
                    nextHedgeAt = 0L; // A failure makes room immediately, without another hedge delay.
                    Log.i(TAG, "automaticCandidateFailedTryingNext active=" + running);
                }
            } catch (android.os.OperationCanceledException cancelled) {
                throw new IOException("automatic playback cancelled or timed out", cancelled);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("automatic playback interrupted", interrupted);
            } catch (java.util.concurrent.ExecutionException unexpected) {
                throw new IOException("native source worker failed", unexpected.getCause());
            } finally {
                // Cancel before looking for completed losers. A worker cannot publish after
                // cancellation because chooseInCycle checks its signal under the same lock.
                for (NativeAttempt attempt : attempts) if (attempt != winner) {
                    attempt.completedBeforeCancellation = attempt.task != null && attempt.task.isDone();
                    attempt.signal.cancel();
                    if (attempt.task != null) attempt.task.cancel(true);
                }
                ArrayList<String> discard = new ArrayList<>();
                synchronized (this) {
                    for (NativeAttempt attempt : attempts) if (attempt != winner) {
                        if (resolutionGeneration == generation
                                && (!attempt.completedBeforeCancellation || attempt.result != null))
                            nativeAttemptedCandidates.remove(attempt.id);
                        Bundle unused = unselectedNativeResults.remove(generation + "/" + attempt.id);
                        if (unused != null) {
                            discard.add(unused.getString("playback_url"));
                            if (resolutionGeneration == generation)
                                resolutionState(attempt.id, "cancelled", "", null);
                        }
                    }
                }
                for (String url : discard) routes.discard(url);
                NATIVE_RESOLVERS.purge();
            }
        }

        private static final class NativeAttempt {
            final String id;
            final Bundle candidate;
            final CancellationSignal signal = new CancellationSignal();
            Future<?> task;
            Bundle result;
            Exception failure;
            boolean completedBeforeCancellation;
            NativeAttempt(String id, Bundle candidate) { this.id = id; this.candidate = candidate; }
        }

        private long beginResolutionCycle() throws IOException {
            ArrayList<CancellationSignal> previous;
            long generation;
            synchronized (this) {
                if (closed) throw new IOException("source scan closed");
                generation = ++resolutionGeneration;
                previous = new ArrayList<>(resolutions.values());
                for (String id : resolutions.keySet()) resolutionState(id, "cancelled", "", null);
                resolutions.clear();
            }
            for (CancellationSignal signal : previous) signal.cancel();
            return generation;
        }

        private List<Bundle> ranked() {
            ArrayList<Bundle> variants = new ArrayList<>();
            for (Entry entry : entries) {
                dropExpired(entry);
                variants.addAll(entry.variants);
            }
            variants.sort(Comparator.comparing((Bundle item) -> "rss".equals(item.getString("source_kind")))
                    .thenComparing(item -> !item.getBoolean("subject_match_exact", false))
                    .thenComparingInt(item -> item.getInt("source_tier")));
            return variants;
        }

        synchronized Bundle snapshot() {
            Bundle result = new Bundle();
            ArrayList<Bundle> rows = new ArrayList<>();
            List<Bundle> ranked = ranked();
            for (Entry entry : entries) {
                Bundle row = new Bundle();
                row.putString("source", entry.config.name);
                row.putString("source_key", entry.config.stableKey());
                row.putString("kind", entry.config.factoryId);
                row.putBoolean("custom", entry.config.isCustom());
                row.putString("state", entry.state);
                row.putString("detail", entry.detail);
                ArrayList<Bundle> variants = new ArrayList<>();
                for (Bundle variant : entry.variants) variants.add(new Bundle(variant));
                row.putParcelableArrayList("variants", variants);
                row.putParcelableArrayList("releases", new ArrayList<>(entry.releases));
                rows.add(row);
            }
            result.putBoolean(CatalogProvider.KEY_OK, true);
            result.putInt("completed", completed);
            result.putInt("total", entries.size());
            if (!ranked.isEmpty())
                result.putString("recommended_url", ranked.get(0).getString("playback_url"));
            if (watch) {
                Bundle choice = automaticChoice(preferences.getString(subjectKey, ""),
                        SystemClock.elapsedRealtime());
                if (choice != null) result.putString("automatic_url", choice.getString("playback_url"));
            }
            result.putParcelableArrayList("sources", rows);
            return result;
        }

        Bundle choose(String url) throws IOException { return choose(url, null, true); }

        Bundle choose(String url, CancellationSignal caller) throws IOException {
            return choose(url, caller, true);
        }

        Bundle choose(String url, CancellationSignal caller, boolean rememberSource) throws IOException {
            return chooseInCycle(url, caller, rememberSource, beginResolutionCycle(), true);
        }

        private Bundle chooseInCycle(String url, CancellationSignal caller, boolean rememberSource,
                long generation, boolean selectResult) throws IOException {
            Bundle selected = null;
            PendingWeb pending;
            CancellationSignal resolution = new CancellationSignal();
            synchronized (this) {
                if (closed || resolutionGeneration != generation)
                    throw new IOException("source resolution superseded");
                if (caller != null) caller.throwIfCanceled();
                for (Entry entry : entries) {
                    dropExpired(entry);
                    for (Bundle variant : entry.variants) {
                        if (!url.equals(variant.getString("playback_url"))) continue;
                        selected = new Bundle(variant);
                        if (!watch) nativeAttemptedCandidates.add(url);
                        if (entry.web() && rememberSource) preferences.edit().putString(subjectKey,
                                entry.config.stableKey()).apply();
                        break;
                    }
                    if (selected != null) break;
                }
                if (selected == null) throw new IOException("source variant unavailable");
                pending = pendingWeb.get(url);
                if (pending == null) {
                    if (!watch && selectResult) selectedRoutes.add(url);
                    return selected;
                }
                resolutions.put(url, resolution);
                resolutionState(url, "resolving", "", null);
            }
            // Media extraction is deliberately outside the scan lock and discovery deadline.
            // Status polling, other sources, and episode cancellation keep making progress.
            if (caller != null) caller.setOnCancelListener(resolution::cancel);
            java.util.concurrent.atomic.AtomicBoolean expired = new java.util.concurrent.atomic.AtomicBoolean();
            java.util.concurrent.ScheduledFuture<?> timeout =
                    TIMERS.schedule(() -> { expired.set(true); resolution.cancel(); }, 25L, TimeUnit.SECONDS);
            String mediaRoute = null;
            boolean retained = false;
            long started = SystemClock.elapsedRealtime();
            resolutionStage(url, "extract");
            try {
                AnimekoWebSelectorAdapter.ResolvedStream stream =
                        pending.resolver.resolve(resolution);
                resolution.throwIfCanceled();
                if (stream == null || !MediaPlaybackAuthorization.isAuthorizedCatalogStream(
                        pending.entry.config.stableKey(), pending.subject.identity.remoteKey,
                        pending.catalogEpisode.identity.remoteKey, stream.format, stream.url))
                    throw new IOException("selected source did not resolve media");
                mediaRoute = "mp4".equals(stream.format)
                        ? AuthorizedMediaProxy.createMp4Route(stream.sourceKey,
                                pending.subject.identity.remoteKey, pending.catalogEpisode.identity.remoteKey,
                                stream.url, stream.userAgent, stream.referer, stream.cookie)
                        : AuthorizedMediaProxy.createHlsRoute(stream.sourceKey,
                                pending.subject.identity.remoteKey, pending.catalogEpisode.identity.remoteKey,
                                stream.url, stream.userAgent, stream.referer, stream.cookie);
                if (!watch) {
                    if ("mp4".equals(stream.format)) {
                        resolutionStage(url, "media_probe");
                        if (!remoteMedia3 || selected.getLong("duration_ms") <= 0) {
                            long bytes = AuthorizedMediaProxy.probeMp4OpeningRange(mediaRoute);
                            if (bytes <= 0) throw new IOException("native MP4 range length unavailable");
                            selected.putLong("media_bytes", bytes);
                            if (remoteMedia3 && selected.getLong("duration_ms") <= 0)
                                selected.putLong("duration_ms", AuthorizedMediaProxy.probeMp4Metadata(mediaRoute).durationMs);
                        }
                    } else if (!remoteMedia3 || selected.getLong("duration_ms") <= 0) {
                        resolutionStage(url, "manifest");
                        AuthorizedMediaProxy.HlsPlayability hls = AuthorizedMediaProxy.probeHlsPlayability(mediaRoute);
                        if (!hls.playlistValid || hls.encrypted)
                            throw new IOException("native HLS playlist unavailable");
                        if (!remoteMedia3) {
                            resolutionStage(url, "media_probe");
                            String container = AuthorizedMediaProxy.probeHlsOpeningSample(mediaRoute);
                            if (!HlsSegmentAcceptancePolicy.accepts(container, false))
                                throw new IOException("native HLS opening media unavailable");
                        }
                        if (hls.durationMs > 0) selected.putLong("duration_ms", hls.durationMs);
                    }
                }
                if (MediaPlaybackAuthorization.CUSTOM_DM84_KEY.equals(pending.entry.config.stableKey())) {
                    resolutionStage(url, "media_probe");
                    Dm84MediaAdmission.verify(mediaRoute, stream.format, resolution);
                }
                synchronized (this) {
                    if (closed || resolution.isCanceled() || resolutionGeneration != generation
                            || resolutions.get(url) != resolution)
                        throw new IOException("source resolution superseded");
                    retained = routes.register(mediaRoute);
                    if (!retained) throw new IOException("source scan closed");
                    selected.putString("candidate_id", url);
                    selected.putString("playback_url", mediaRoute);
                    selected.putString("format", stream.format);
                    selected.putBoolean("needs_resolution", false);
                    if (!watch) {
                        if (selectResult) selectedRoutes.add(mediaRoute);
                        else unselectedNativeResults.put(generation + "/" + url, new Bundle(selected));
                    }
                    selected.putLong("resolve_ms", SystemClock.elapsedRealtime() - started);
                    resolutionStage(url, "ready");
                    resolutionState(url, "resolved", "", selected);
                }
                Log.i(TAG, "selectedSourceResolved source=" + pending.entry.config.id
                        + " format=" + stream.format + " elapsedMs="
                        + (SystemClock.elapsedRealtime() - started));
                return selected;
            } catch (IOException | RuntimeException failed) {
                boolean ownsResolution;
                synchronized (this) {
                    ownsResolution = resolutions.get(url) == resolution;
                    if (ownsResolution) {
                        String detail = expired.get() ? "network_timeout" : failureCode(failed);
                        resolutionState(url, resolution.isCanceled() && !expired.get() ? "cancelled" : "failed",
                                detail, null);
                        Log.i(TAG, "selectedSourceFailed source=" + pending.entry.config.id
                                + " category=" + detail + " elapsedMs=" + (SystemClock.elapsedRealtime() - started));
                    }
                }
                if (!ownsResolution) throw new IOException("source resolution superseded", failed);
                if (failed instanceof android.os.OperationCanceledException
                        && (caller == null || !caller.isCanceled()))
                    throw new IOException("source resolution timed out", failed);
                throw failed;
            } finally {
                timeout.cancel(false);
                if (caller != null) caller.setOnCancelListener(null);
                if (!retained && mediaRoute != null) AuthorizedMediaProxy.releaseRoute(mediaRoute);
                synchronized (this) {
                    resolutions.remove(url, resolution);
                }
            }
        }

        private synchronized void resolutionStage(String candidate, String stage) {
            for (Entry entry : entries) for (Bundle variant : entry.variants)
                if (candidate.equals(variant.getString("playback_url"))) variant.putString("resolution_stage", stage);
        }

        private synchronized void resolutionState(String candidate, String state, String detail, Bundle result) {
            for (Entry entry : entries) for (Bundle variant : entry.variants) {
                if (!candidate.equals(variant.getString("playback_url"))) continue;
                variant.putString("resolution_state", state);
                variant.putString("resolution_detail", detail);
                if (result != null) {
                    variant.putString("resolved_playback_url", result.getString("playback_url", ""));
                    variant.putString("format", result.getString("format", ""));
                }
            }
            notifyAll();
        }

        synchronized void discover(Entry entry, AnimekoWebSelectorAdapter adapter,
                AnimekoWebSelectorAdapter.MatchedEpisode episode, SourceEpisodeRequest request) {
            discoverResource(entry, episode.subject.remoteId, episode.episode.remoteId,
                    episode.subject.name, episode.episode.name, episode.episode.sort,
                    episode.episode.channelName, episode.tier, request,
                    new PendingWeb(entry, adapter, episode, request));
        }

        synchronized void discover(Entry entry, AnimekoJsonApiAdapter adapter,
                AnimekoJsonApiAdapter.MatchedEpisode episode, SourceEpisodeRequest request) {
            discoverResource(entry, episode.subject.remoteId, episode.episode.remoteId,
                    episode.subject.name, episode.episode.name, episode.episode.sort,
                    episode.episode.channelName, entry.tier, request,
                    new PendingWeb(entry, signal -> AnimekoWebSelectorAdapter.ResolvedStream.fromJson(
                            adapter.resolveMatchedEpisode(episode, signal), signal), request));
        }

        private void discoverResource(Entry entry, String sourceSubject, String sourceEpisode,
                String title, String episodeName, double sort, String channel, int tier,
                SourceEpisodeRequest request, PendingWeb pending) {
            if (closed || terminal(entry.state)) return;
            String identity = entry.config.stableKey() + "\u0000" + sourceSubject
                    + "\u0000" + channel + "\u0000" + sourceEpisode;
            String id = "candidate:" + java.util.UUID.nameUUIDFromBytes(
                    identity.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            pendingWeb.put(id, pending);
            Bundle variant = new Bundle();
            variant.putString("playback_url", id);
            variant.putString("candidate_id", id);
            variant.putString("source_key", entry.config.stableKey());
            variant.putString("source_kind", entry.config.factoryId);
            variant.putString("source_name", entry.config.name);
            variant.putBoolean("source_hls_ads", entry.config.tags.contains("hls-ads"));
            variant.putString("channel_name", channel);
            variant.putString("source_subject_name", title);
            variant.putBoolean("subject_match_exact", request.matchesSubjectExactly(title));
            variant.putString("source_episode_name", episodeName);
            variant.putDouble("source_episode_sort", sort);
            variant.putDouble("catalog_episode_sort", request.episode.sort);
            putMediaProperties(variant, entry.config, channel, episodeName);
            variant.putInt("source_tier", tier);
            variant.putLong("duration_ms", AnimekoJsonApiAdapter.parseDurationMs(request.episode.duration));
            variant.putBoolean("needs_resolution", true);
            publish(entry, variant);
        }

        private void dropExpired(Entry entry) {
            if (!"rss".equals(entry.config.factoryId)) return;
            entry.variants.removeIf(variant -> !variant.getBoolean("needs_resolution")
                    && !AuthorizedMediaProxy.hasTorrentRoute(
                    variant.getString("playback_url", "")));
            if ("ready".equals(entry.state) && entry.variants.isEmpty()) {
                entry.state = "error";
                entry.detail = "bt_expired";
            }
        }

        boolean modulePlayer() { return watch; }

        void close() {
            Set<String> retained;
            ArrayList<CancellationSignal> pending;
            synchronized (this) {
                if (closed) return;
                closed = true;
                for (Entry entry : entries) if (entry.task != null) entry.task.cancel(true);
                ++resolutionGeneration;
                pending = new ArrayList<>(resolutions.values());
                resolutions.clear();
                pendingWeb.clear();
                retained = new LinkedHashSet<>(selectedRoutes);
                notifyAll();
            }
            for (CancellationSignal signal : pending) signal.cancel();
            identitySignal.cancel();
            for (Entry entry : entries) entry.signal.cancel();
            SOURCES.purge();
            BT.purge();
            routes.closeKeeping(retained);
        }

        private static boolean terminal(String state) {
            return !"queued".equals(state) && !"searching".equals(state) && !"testing".equals(state);
        }
    }

    @FunctionalInterface private interface StreamResolver {
        AnimekoWebSelectorAdapter.ResolvedStream resolve(CancellationSignal signal) throws IOException;
    }
    private static final class PendingWeb {
        final Entry entry;
        final StreamResolver resolver;
        final CatalogModels.Subject subject;
        final CatalogModels.Episode catalogEpisode;

        PendingWeb(Entry entry, AnimekoWebSelectorAdapter adapter,
                AnimekoWebSelectorAdapter.MatchedEpisode episode, SourceEpisodeRequest request) {
            this(entry, signal -> adapter.resolveMatchedEpisode(episode, signal), request);
        }
        PendingWeb(Entry entry, StreamResolver resolver, SourceEpisodeRequest request) {
            this.entry = entry;
            this.resolver = resolver;
            subject = request.subject;
            catalogEpisode = request.episode;
        }
    }

    static String failureCode(Exception error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof AnimekoWebSelectorAdapter.SourceHttpException)
                return "HTTP " + ((AnimekoWebSelectorAdapter.SourceHttpException) cause).statusCode;
            if (cause instanceof AnimekoJsonApiAdapter.SourceHttpException)
                return "HTTP " + ((AnimekoJsonApiAdapter.SourceHttpException) cause).statusCode;
            if (cause instanceof java.net.UnknownHostException) return "dns";
            if (cause instanceof java.net.ConnectException) return "connect";
            if (cause instanceof javax.net.ssl.SSLException) return "tls";
            if (cause instanceof java.net.SocketTimeoutException) return "network_timeout";
        }
        String detail = error.getMessage();
        if (detail != null && detail.matches("BT1 HTTP [0-9]{3}")) return detail.substring(4);
        if ("BT metadata unavailable".equals(detail)) return "bt_metadata";
        if ("BT opening piece unavailable".equals(detail)) return "bt_piece";
        if ("BT release has no unique video for this episode".equals(detail)) return "bt_file";
        if ("BT playback busy".equals(detail)) return "busy";
        if ("selected source did not resolve media".equals(detail)) return "media_unresolved";
        if ("native HLS playlist unavailable".equals(detail)) return "media_manifest";
        if ("native HLS opening media unavailable".equals(detail)) return "media_probe";
        if (error instanceof java.net.SocketTimeoutException) return "network_timeout";
        return "network";
    }

    private static void resolveSource(Context context, Entry entry,
            SourceEpisodeRequest request, Scan scan) throws IOException {
        AnimekoDefaultMediaSources.SourceConfig config = entry.config;
        CatalogModels.Subject subject = request.subject;
        CatalogModels.Episode episode = request.episode;
        java.util.concurrent.atomic.AtomicReference<String> failure =
                new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.function.Consumer<String> diagnostic = detail -> {
            if ("local_episode".equals(detail))
                Log.i(TAG, "sourceMatchedLocalEpisode source=" + config.id + " local=" + request.localNumber);
            else if ("series_episode".equals(detail))
                Log.i(TAG, "sourceMatchedSeriesEpisode source=" + config.id + " sort=" + episode.sort);
            else if ("resolving".equals(detail)) scan.stage(entry, "testing", "");
            else failure.accumulateAndGet(detail, AnimekoAutoPlayback::moreSpecificFailure);
        };
        if ("json-api".equals(config.factoryId)) {
            AnimekoJsonApiAdapter adapter = new AnimekoJsonApiAdapter(config, context);
            List<AnimekoJsonApiAdapter.MatchedEpisode> candidates = adapter.discoverEpisode(
                    request, entry.signal, diagnostic,
                    candidate -> scan.discover(entry, adapter, candidate, request));
            scan.finish(entry, "empty", candidates.isEmpty() ? failure.get() : "");
            return;
        } else if ("web-selector".equals(config.factoryId)) {
            AnimekoWebSelectorAdapter adapter = new AnimekoWebSelectorAdapter(config, context);
            List<AnimekoWebSelectorAdapter.MatchedEpisode> candidates = adapter.discoverEpisode(
                    request, CanonicalMatchPolicy.year(subject.airDate), entry.signal, diagnostic,
                    candidate -> scan.discover(entry, adapter, candidate, request));
            scan.finish(entry, "empty", candidates.isEmpty() ? failure.get() : "");
            return;
        }
        scan.finish(entry, "error", "media");
    }

    static String moreSpecificFailure(String previous, String latest) {
        return failureStage(latest) >= failureStage(previous) ? latest : previous;
    }

    private static int failureStage(String detail) {
        switch (detail) {
            case "media_unresolved": return 4;
            case "source_lists_no_playback": return 4;
            case "episode_ambiguous":
            case "episode_number":
            case "episode_list_empty":
            case "subject_year": return 3;
            case "subject_ambiguous":
            case "subject_other_part": return 2;
            case "subject_missing": return 1;
            default: return 0;
        }
    }

    private static void putMediaProperties(Bundle variant, AnimekoDefaultMediaSources.SourceConfig source,
            String channel, String episode) {
        SourceMediaProperties properties = SourceMediaProperties.fromArguments(source.argumentsJson, channel, episode);
        variant.putString("declared_resolution", properties.resolution);
        variant.putStringArrayList("subtitle_languages", new ArrayList<>(properties.languages));
        variant.putBoolean("subtitle_from_label", properties.languageFromLabel);
    }
}
