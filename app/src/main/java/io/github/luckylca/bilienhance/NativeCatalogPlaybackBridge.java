package io.github.luckylca.bilienhance;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.TextUtils;
import android.os.SystemClock;
import android.os.Looper;
import android.os.CancellationSignal;
import android.os.Bundle;
import android.os.Handler;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ActivityInfo;
import android.os.IBinder;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.Toast;
import android.widget.TextView;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;
import io.github.luckylca.bilienhance.data.catalog.AnimekoMediaSourceCatalog;
import io.github.luckylca.bilienhance.data.media.CatalogPlaybackCapabilities;
import io.github.luckylca.bilienhance.data.media.MarkedReadinessPolicy;
import io.github.luckylca.bilienhance.data.media.MediaRequestHeaders;
import io.github.luckylca.bilienhance.data.media.PlaybackProgressTracker;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.net.URI;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exact-route bridge from a marked local OGV episode into the official Theseus player pipeline. */
final class NativeCatalogPlaybackBridge {
    private static final String TAG = "BiliCacheFix/NativeCatalogPlayback";
    private static final String MARKER = "BCF1";
    private static final String PLAYER_MOSS =
            "com.bapis.bilibili.app.playerunite.v1.PlayerMoss";
    private static final String PLAY_VIEW_REQ =
            "com.bapis.bilibili.app.playerunite.v1.PlayViewUniteReq";
    private static final String MOSS_HANDLER = "com.bilibili.lib.moss.api.MossResponseHandler";
    private static final String VOD_INFO = "com.bapis.bilibili.playershared.VodInfo";
    private static final String MEDIA_RESOURCE = "com.bilibili.lib.media.resource.MediaResource";
    private static final int MAX_BINDINGS = 512;
    private static final int IJK_PROP_FILE_TYPE = 30100;
    private static final int IJK_PROP_ITEM_OPEN_STATUS = 20299;
    private static final long SELECTION_WINDOW_MS = 3_000L;
    // Cold :catalog provider startup and the first exact-source lookup have exceeded 10 s on
    // device. The Moss callback runs off-main, so give the marked route time to become ready,
    // while staying below CatalogProvider's 60 s request/session lifetime.
    private static final long MARKED_REQUEST_READINESS_TIMEOUT_MS = 20_000L;
    private static final long MARKED_REQUEST_POLL_MS = 200L;

    private static final Map<Long, EpisodeBinding> EPISODES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> SELECTED_EPISODES =
            new ConcurrentHashMap<>();
    private static final Map<String, Long> SELECTION_TIMES = new ConcurrentHashMap<>();
    private static final Map<String, Long> NATIVE_PENDING_RESUME = new ConcurrentHashMap<>();
    private static final Map<String, Long> NATIVE_INITIAL_RESUME = new ConcurrentHashMap<>();
    private static final Map<String, String> RESOLUTION_FAILURES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Integer> MANUAL_SOURCE_PENDING = new ConcurrentHashMap<>();
    private static final java.util.Set<String> NATIVE_POSITION_OBSERVED = ConcurrentHashMap.newKeySet();
    private static final java.util.Set<String> NATIVE_RESUME_INITIALIZED = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<String, EpisodeBinding> AUTHORIZED_ROUTES =
            new ConcurrentHashMap<>();
    private static final Map<String, EpisodeBinding> AUTHORIZED_VARIANT_URLS =
            new ConcurrentHashMap<>();
    private static final Map<String, String> MANUAL_SCAN_URLS = new ConcurrentHashMap<>();
    private static final Map<String, Integer> TEST_MEDIA_INDEX = new ConcurrentHashMap<>();
    private static final Map<String, EpisodeSourceSelection> ROUTE_SOURCE_SELECTIONS =
            new ConcurrentHashMap<>();
    /** Stable Animeko source choice for the whole detail route; never a response-local index. */
    private static final Map<String, RouteSourcePreference> ROUTE_SOURCE_PREFERENCES =
            new ConcurrentHashMap<>();
    private static final Map<String, CancellationSignal> ACTIVE_MEDIA_RESOLUTIONS =
            new ConcurrentHashMap<>();
    private static final Map<String, CancellationSignal> ACTIVE_SOURCE_DISCOVERIES =
            new ConcurrentHashMap<>();
    private static final java.util.Set<String> AUTO_SOURCE_DISCOVERY_STARTED =
            ConcurrentHashMap.newKeySet();
    private static final Map<String, Object> MEDIA_RESOLUTION_LOCKS = new ConcurrentHashMap<>();
    /**
     * Per-episode resolutions kept for the lifetime of their detail route. Switching episodes
     * clears only the single-slot AUTHORIZED_ROUTES entry; re-selecting an episode that already
     * resolved must not rerun a full source batch while the loopback proxy routes it references
     * are still alive in :catalog (proxy TTL exceeds the detail route TTL).
     */
    private static final int MAX_CACHED_RESOLUTIONS_PER_ROUTE = 4;
    private static final Map<String, Map<CatalogIdentity, EpisodeBinding>>
            RESOLVED_EPISODE_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Deque<CatalogIdentity>> RESOLVED_EPISODE_ORDER =
            new ConcurrentHashMap<>();
    private static final java.util.Set<String> FOREGROUND_LOCAL_ROUTES =
            ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<EpisodeBinding> ACTIVE_EPISODE_CALL = new ThreadLocal<>();
    private static final Map<Object, EpisodeBinding> VOD_INFO_BINDINGS =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private static final Map<Object, EpisodeBinding> RESOURCE_BINDINGS =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private static final Map<Object, Boolean> QUALITY_WIDGETS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Boolean> FULLSCREEN_WIDGETS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, WeakReference<View>> PLAYER_CONTAINER_ROOTS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, String> THIRD_PARTY_CONTROL_ROUTES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, String> THIRD_PARTY_CONTROL_FAILURES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, WeakReference<Object>> CONTROL_LAZY_SERVICES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, ControlAttempt> THIRD_PARTY_CONTROL_ATTEMPTS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, EpisodeBinding> PLAYER_ITEM_BINDINGS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Integer> IJK_NATIVE_HTTP_EVENT_COUNTS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final java.util.Set<Object> DIAGNOSTIC_ITEMS =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final ThreadLocal<EpisodeBinding> TRANSFORMING_EPISODE = new ThreadLocal<>();
    private static final AtomicBoolean PLAYER_MOSS_HOOKED = new AtomicBoolean();
    private static final AtomicBoolean SYNC_PLAYER_MOSS_HOOKED = new AtomicBoolean();
    private static final AtomicBoolean RESOLVER_HOOKED = new AtomicBoolean();
    private static final AtomicBoolean TRANSFORMER_HOOKED = new AtomicBoolean();
    private static final AtomicBoolean SOURCE_REQUEST_HOOKS_HOOKED = new AtomicBoolean();
    private static final AtomicBoolean SOURCE_PICKER_HOOKED = new AtomicBoolean();
    private static final AtomicBoolean CATALOG_FULLSCREEN_HOOKED = new AtomicBoolean();
    private static final AtomicBoolean CONTROL_LAZY_SERVICE_OBSERVED = new AtomicBoolean();
    private static final AtomicBoolean SOURCE_PICKER_WIDGET_SEEN = new AtomicBoolean();
    private static final AtomicBoolean IJK_DIAGNOSTIC_HOOKED = new AtomicBoolean();
    private static final AtomicBoolean IJK_NATIVE_HTTP_HOOKED = new AtomicBoolean();
    private static final ExecutorService MOSS_CALLBACKS = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "bcf-player-moss-callback");
        thread.setDaemon(true);
        return thread;
    });
    /** Starts source resolution at episode-selection time instead of at player-request time. */
    private static final ExecutorService EAGER_RESOLUTIONS =
            Executors.newSingleThreadExecutor(task -> {
                Thread thread = new Thread(task, "bcf-eager-media-resolution");
                thread.setDaemon(true);
                return thread;
            });
    private static final ThreadPoolExecutor SOURCE_DISCOVERY =
            new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(2), task -> {
                Thread thread = new Thread(task, "bcf-animeko-source-discovery");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private static final ScheduledExecutorService IJK_DIAGNOSTICS =
            Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "bcf-authorized-ijk-diagnostics");
                thread.setDaemon(true);
                return thread;
            });
    private static volatile Context applicationContext;

    private NativeCatalogPlaybackBridge() {}

    static void setApplicationContext(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        applicationContext = app == null ? context : app;
        NativeCatalogDanmakuBridge.setApplicationContext(applicationContext);
        CatalogProxyLeaseRegistry.setApplicationContext(applicationContext);
    }

    static boolean install(ClassLoader loader) {
        boolean moss = installPlayerMossHook(loader);
        boolean resolver = installResolverHook(loader);
        NativeCatalogDanmakuBridge.install(loader);
        installTransformerEvidenceHook(loader);
        CatalogMedia3Kernel.install(loader);
        XposedBridge.log(TAG + ": installed playerMoss=" + moss + " resourceResolver=" + resolver);
        return moss && resolver;
    }

    static void registerEpisode(long syntheticId, String routeToken,
                                CatalogIdentity subjectIdentity, CatalogIdentity episodeIdentity,
                                String title, String mediaUrl, long durationMs, long bytes,
                                boolean defaultSelection) {
        if (syntheticId <= 0 || routeToken == null || subjectIdentity == null
                || episodeIdentity == null || !"subject".equals(subjectIdentity.kind)
                || !"episode".equals(episodeIdentity.kind)
                || !subjectIdentity.provider.equals(episodeIdentity.provider)
                || durationMs < 0 || bytes < 0) return;
        EpisodeBinding binding = new EpisodeBinding(syntheticId, routeToken, subjectIdentity,
                episodeIdentity, title == null ? "" : title,
                mediaUrl == null || mediaUrl.isEmpty() ? null : mediaUrl, durationMs, bytes,
                TextUtils.isEmpty(mediaUrl) ? null : mediaFormat(mediaUrl), -1, false, "", "");
        EPISODES.put(syntheticId, binding);
        trimBindings();
        if (defaultSelection && binding.hasMedia())
            selectDefaultEpisodeIfUnselected(syntheticId, routeToken);
    }

    private static final java.util.Set<String> OFFLINE_ROUTES = java.util.concurrent.ConcurrentHashMap.newKeySet();
    static void markOfflineRoute(String routeToken) { OFFLINE_ROUTES.add(routeToken); }

    static void registerAuthorizedRoute(String routeToken,
                                        CatalogIdentity subjectIdentity,
                                        CatalogIdentity episodeIdentity,
                                        String title, String mediaUrl,
                                        long durationMs, long bytes) {
        registerAuthorizedRoute(routeToken, subjectIdentity, episodeIdentity, title, mediaUrl,
                durationMs, bytes, false);
    }

    static void registerAuthorizedRoute(String routeToken,
                                        CatalogIdentity subjectIdentity,
                                        CatalogIdentity episodeIdentity,
                                        String title, String mediaUrl,
                                        long durationMs, long bytes, boolean localProxy) {
        if (routeToken == null || subjectIdentity == null || episodeIdentity == null
                || !"subject".equals(subjectIdentity.kind)
                || !"episode".equals(episodeIdentity.kind)
                || !subjectIdentity.provider.equals(episodeIdentity.provider)
                || TextUtils.isEmpty(mediaUrl) || durationMs <= 0 || bytes < 0) return;
        String format = mediaFormat(mediaUrl);
        if (format == null) return;
        AUTHORIZED_ROUTES.put(routeToken, new EpisodeBinding(0L, routeToken,
                subjectIdentity, episodeIdentity, title == null ? "" : title,
                mediaUrl, durationMs, bytes, format, -1, localProxy, "", ""));
    }

    static boolean canPlay(long syntheticId, String routeToken) {
        EpisodeBinding binding = EPISODES.get(syntheticId);
        return binding != null && binding.routeToken.equals(routeToken)
                && (binding.hasMedia() || binding.canResolve());
    }

    /** Test-only source selection supplied by the explicitly action-gated catalog test route. */
    static void setTestMediaIndex(String routeToken, int mediaIndex) {
        if (routeToken == null
                || mediaIndex < CatalogProviderClient.MEDIA_INDEX_FIRST_WEB_SELECTOR
                || mediaIndex > 3)
            return;
        TEST_MEDIA_INDEX.put(routeToken, mediaIndex);
    }

    static boolean hasTestMediaIndex(String routeToken) {
        return TEST_MEDIA_INDEX.containsKey(routeToken);
    }

    static String tokenForEpisode(long syntheticId) {
        EpisodeBinding binding = EPISODES.get(syntheticId);
        return binding == null ? null : binding.routeToken;
    }

    static void selectEpisode(long syntheticId, String routeToken) {
        if (!canPlay(syntheticId, routeToken)) return;
        Long previous = SELECTED_EPISODES.put(routeToken, syntheticId);
        onEpisodeSelected(syntheticId, routeToken, previous);
    }

    static boolean isSelectedEpisode(long syntheticId, String routeToken) {
        Long selected = routeToken == null ? null : SELECTED_EPISODES.get(routeToken);
        return selected != null && selected.longValue() == syntheticId
                && canPlay(syntheticId, routeToken);
    }

    static String selectedEpisodeTitle(String routeToken) {
        Long selectedId = routeToken == null ? null : SELECTED_EPISODES.get(routeToken);
        EpisodeBinding selected = selectedId == null ? null : EPISODES.get(selectedId);
        return selected == null || !routeToken.equals(selected.routeToken)
                ? "" : selected.title;
    }

    private static final Map<String, EpisodeBinding> BT_SELECTIONS = new ConcurrentHashMap<>();

    static PlaybackSelection btEpisode(String routeToken) {
        Long id = SELECTED_EPISODES.get(routeToken);
        EpisodeBinding selected = id == null ? null : EPISODES.get(id);
        if (selected == null || !routeToken.equals(selected.routeToken)
                || !"animeko".equals(selected.subjectIdentity.provider)) return null;
        return new PlaybackSelection(routeToken, selected.subjectIdentity, selected.episodeIdentity,
                selected.title, selected.durationMs, episodeSortFor(selected.episodeIdentity));
    }

    static String activeScannedUrl(String routeToken) {
        EpisodeBinding binding = AUTHORIZED_ROUTES.get(routeToken);
        return binding == null ? "" : binding.mediaUrl;
    }

    static boolean selectScannedSource(PlaybackSelection selection, android.os.Bundle variant) {
        return selectScannedSource(selection, variant, null, null);
    }

    private static boolean selectScannedSource(PlaybackSelection selection, Bundle variant,
            EpisodeBinding failed, io.github.luckylca.bilienhance.data.media.NativeStartupClock.Snapshot stalled) {
        Long id = SELECTED_EPISODES.get(selection.routeToken);
        EpisodeBinding selected = id == null ? null : EPISODES.get(id);
        if (selected == null || !sameScanEpisode(selection, selected)
                || !FOREGROUND_LOCAL_ROUTES.contains(selection.routeToken)) return false;
        String url = variant.getString("playback_url", "");
        String format = variant.getString("format", "");
        long bytes = variant.getLong("media_bytes");
        long duration = variant.getLong("duration_ms");
        String kind = variant.getString("source_kind", "");
        if (!isLocalProxyUrl(url) || !format.equals(mediaFormat(url))
                || !io.github.luckylca.bilienhance.data.media.NativePlaybackMetadataPolicy.accepts(
                        format, duration, bytes, CatalogMedia3Kernel.supportsProvider(selected.subjectIdentity.provider))) return false;
        String label = variant.getString("source_name", "");
        String channel = variant.getString("channel_name", "");
        if (!channel.isEmpty()) label += " · " + channel;
        PlaybackOption option = new PlaybackOption(url, format, duration, bytes, 0,
                variant.getString("source_key", ""), kind, "unknown", label, 64);
        EpisodeBinding replacement = new EpisodeBinding(selected.syntheticId, selected.routeToken,
                selected.subjectIdentity, selected.episodeIdentity, selected.title, url,
                duration, bytes, format, 0, true, "", "", "unknown",
                Collections.singletonList(option));
        Object host = NativeCatalogDanmakuBridge.findPlayerContainerForRoute(selection.routeToken);
        EpisodeBinding previous = AUTHORIZED_ROUTES.get(selection.routeToken);
        if (failed != null && !canReplaceFailedSource(failed)) return false;
        Object resource = null;
        try {
            Object core = host == null ? null : XposedHelpers.callMethod(host, "getPlayerCoreService");
            EpisodeBinding current = host == null ? null : bridgeBinding(currentResource(host));
            if (core != null && isCurrentSelection(selected)
                    && (current == null || selected.routeToken.equals(current.routeToken))) {
                ClassLoader loader = host.getClass().getClassLoader();
                resource = NativePlayerExperiment.buildAuthorizedDirectResource(loader,
                        Collections.singletonList(new NativePlayerExperiment.AuthorizedDirectOption(
                                url, format, duration, bytes, label, "unknown", 64)));
                Object params = nativeMediaItemParams(host, core, resource, loader);
                long position = sameEpisodeBinding(selected, current) ? Math.max(0L,
                        ((Number) XposedHelpers.callMethod(core, "getCurrentPosition")).longValue()) : 0L;
                int coreState = ((Number) XposedHelpers.callMethod(core, "getState")).intValue();
                if (failed != null && (current == null || !failed.mediaUrl.equals(current.mediaUrl)
                        || stalled == null || !stalled.canReplace(coreState, position, SystemClock.elapsedRealtime()))) {
                    log("ijkStartupFallbackDiscarded reason=coreChanged");
                    return false;
                }
                String resumeKey = selected.routeToken + "/" + selected.episodeIdentity.key;
                position = io.github.luckylca.bilienhance.data.media.NativeResumePolicy.switchPosition(position,
                        NATIVE_INITIAL_RESUME.getOrDefault(resumeKey, variant.getLong("resume_position_ms", 0L)),
                        NATIVE_POSITION_OBSERVED.contains(resumeKey), duration, coreState == 2,
                        variant.getLong("resume_position_ms", 0L));
                XposedHelpers.callMethod(params, "setStartPosition", position);
                AUTHORIZED_ROUTES.put(selection.routeToken, replacement);
                AUTHORIZED_VARIANT_URLS.put(url, replacement);
                RESOURCE_BINDINGS.put(resource, replacement);
                boolean resumeAfterSwitch = (coreState == 2 || coreState == 4)
                        && (previous == null || !CatalogMedia3Kernel.isPausedRoute(
                                previous.routeToken, previous.mediaUrl));
                XposedHelpers.callMethod(core, "setMediaResource", resource, resumeAfterSwitch, params);
                if (resumeAfterSwitch) XposedHelpers.callMethod(core, "resume");
            } else {
                if (failed != null) return false;
                AUTHORIZED_ROUTES.put(selection.routeToken, replacement);
                AUTHORIZED_VARIANT_URLS.put(url, replacement);
            }
        } catch (Throwable error) {
            if (resource != null) RESOURCE_BINDINGS.remove(resource);
            AUTHORIZED_VARIANT_URLS.remove(url, replacement);
            if (previous == null) AUTHORIZED_ROUTES.remove(selection.routeToken, replacement);
            else AUTHORIZED_ROUTES.replace(selection.routeToken, replacement, previous);
            log("scannedSourceSwitchFailed type=" + rootCause(error).getClass().getSimpleName());
            return false;
        }
        ROUTE_SOURCE_SELECTIONS.remove(selection.routeToken);
        RESOLUTION_FAILURES.remove(selection.routeToken);
        cacheResolvedEpisode(replacement);
        if (failed == null) MANUAL_SCAN_URLS.put(selection.routeToken, url);
        ROUTE_SOURCE_PREFERENCES.remove(selection.routeToken);
        if ("rss".equals(kind)) {
            EpisodeBinding priorBt = BT_SELECTIONS.put(selection.routeToken, replacement);
            if (priorBt != null && !url.equals(priorBt.mediaUrl)) releaseBtBinding(priorBt);
        } else {
            clearBt(selection.routeToken);
        }
        NativeCatalogDetail.refreshDetailSourcePicker(selection.routeToken);
        suspendReplacedPlayback(previous, replacement);
        if (resource == null) {
            String resumeKey = replacement.routeToken + "/" + replacement.episodeIdentity.key;
            NATIVE_INITIAL_RESUME.putIfAbsent(resumeKey, Math.max(0L, variant.getLong("resume_position_ms", 0L)));
            MAIN_HANDLER.post(() -> ensureAutomaticPlayback(replacement, 0));
        }
        log("scannedSourceSelected kind=" + kind + " playerUpdated=" + (resource != null));
        return true;
    }

    private static void suspendReplacedPlayback(EpisodeBinding previous, EpisodeBinding replacement) {
        Context context = applicationContext;
        if (context == null || previous == null || !isLocalProxyUrl(previous.mediaUrl)
                || (replacement != null && previous.mediaUrl.equals(replacement.mediaUrl))) return;
        MAIN_HANDLER.post(() -> {
            try {
                SOURCE_DISCOVERY.execute(() -> {
                    // A quick A -> B -> A selection must not let B's delayed cleanup close A.
                    for (EpisodeBinding active : AUTHORIZED_ROUTES.values())
                        if (previous.mediaUrl.equals(active.mediaUrl)) return;
                    try { CatalogProviderClient.suspendMediaProxy(context, previous.mediaUrl); }
                    catch (java.io.IOException ignored) { }
                });
            } catch (RejectedExecutionException busy) { }
        });
    }

    private static boolean canReplaceFailedSource(EpisodeBinding failed) {
        EpisodeBinding current = AUTHORIZED_ROUTES.get(failed.routeToken);
        return !OFFLINE_ROUTES.contains(failed.routeToken) && "animeko".equals(failed.subjectIdentity.provider)
                && sameEpisodeBinding(current, failed) && failed.mediaUrl.equals(current.mediaUrl)
                && FOREGROUND_LOCAL_ROUTES.contains(failed.routeToken) && isCurrentSelection(failed)
                && !MANUAL_SOURCE_PENDING.containsKey(failed.routeToken)
                && !CatalogMedia3Kernel.isPausedRoute(failed.routeToken, failed.mediaUrl)
                && !failed.mediaUrl.equals(MANUAL_SCAN_URLS.get(failed.routeToken))
                && !TEST_MEDIA_INDEX.containsKey(failed.routeToken);
    }

    private static void recoverFailedSource(EpisodeBinding failed,
            io.github.luckylca.bilienhance.data.media.NativeStartupClock.Snapshot stalled,
            java.util.function.Consumer<Boolean> completed) {
        Context context = applicationContext;
        if (context == null || !canReplaceFailedSource(failed)) {
            MAIN_HANDLER.post(() -> completed.accept(true));
            return;
        }
        try {
            SOURCE_DISCOVERY.execute(() -> {
                if (!canReplaceFailedSource(failed)) {
                    MAIN_HANDLER.post(() -> completed.accept(true));
                    return;
                }
                try {
                    Bundle replacement = CatalogProviderClient.animekoSourceScan(context,
                            failed.subjectIdentity, failed.episodeIdentity, failed.routeToken,
                            "next", failed.mediaUrl);
                    if (replacement.getString("playback_url", "").isEmpty()) {
                        log("ijkStartupFallbackUnavailable");
                        MAIN_HANDLER.post(() -> completed.accept(false));
                        return;
                    }
                    MAIN_HANDLER.post(() -> {
                        try {
                            PlaybackSelection selection = btEpisode(failed.routeToken);
                            boolean selected = selection != null
                                    && selectScannedSource(selection, replacement, failed, stalled);
                            if (selected) log("ijkStartupFallbackSelected format=" + replacement.getString("format", ""));
                            completed.accept(!selected);
                        } catch (Throwable unavailable) {
                            completed.accept(true);
                            log("nativeRecoveryApplyFailed type=" + rootCause(unavailable).getClass().getSimpleName());
                        }
                    });
                } catch (Throwable error) {
                    log("ijkStartupFallbackFailed type=" + rootCause(error).getClass().getSimpleName());
                    MAIN_HANDLER.post(() -> completed.accept(true));
                }
            });
        } catch (RejectedExecutionException busy) {
            log("ijkStartupFallbackBusy");
            MAIN_HANDLER.post(() -> completed.accept(true));
        }
    }

    private static boolean sameScanEpisode(PlaybackSelection selection, EpisodeBinding binding) {
        return selection.routeToken.equals(binding.routeToken)
                && selection.subjectIdentity.equals(binding.subjectIdentity)
                && selection.episodeIdentity.equals(binding.episodeIdentity);
    }

    static String btSourceLabel(String routeToken) {
        EpisodeBinding binding = BT_SELECTIONS.get(routeToken);
        return binding == null ? "" : binding.variants.get(0).displayLabel;
    }

    static void clearBt(String routeToken) {
        EpisodeBinding previous = BT_SELECTIONS.remove(routeToken);
        if (previous != null) releaseBtBinding(previous);
    }

    private static void releaseBtBinding(EpisodeBinding binding) {
        AUTHORIZED_ROUTES.remove(binding.routeToken, binding);
        AUTHORIZED_VARIANT_URLS.remove(binding.mediaUrl);
        Context context = applicationContext;
        if (context != null) NativeCatalogSourcePicker.releaseTorrent(context, binding.mediaUrl);
    }

    private static EpisodeBinding activateBt(EpisodeBinding selected) {
        EpisodeBinding bt = BT_SELECTIONS.computeIfPresent(selected.routeToken, (token, binding) -> {
            if (sameEpisodeBinding(selected, binding) && isCurrentSelection(selected)) {
                AUTHORIZED_ROUTES.put(token, binding);
                AUTHORIZED_VARIANT_URLS.put(binding.mediaUrl, binding);
            }
            return binding;
        });
        return sameEpisodeBinding(selected, bt) && isCurrentSelection(selected) ? bt : null;
    }

    static DetailSourceState detailSourceState(String routeToken) {
        if (routeToken == null) return null;
        Long selectedId = SELECTED_EPISODES.get(routeToken);
        EpisodeBinding selected = selectedId == null ? null : EPISODES.get(selectedId);
        if (selected == null || !routeToken.equals(selected.routeToken)) return null;
        EpisodeBinding resolved = authorizedSelection(selected);
        if (resolved == null) resolved = cachedResolution(selected);
        if (resolved == null || !resolved.hasMedia()) {
            boolean failed = RESOLUTION_FAILURES.containsKey(routeToken);
            return new DetailSourceState(failed ? "播放源：暂无可用线路，查看或重试" : "播放源：正在搜索与解析…",
                    Collections.emptyList(), false, true, !failed);
        }
        RouteSourcePreference preference = ROUTE_SOURCE_PREFERENCES.get(routeToken);
        PlaybackOption active = optionForMedia(resolved, resolved.mediaUrl);
        String selectedSourceKey = preference == null
                ? (active == null ? null : active.sourceKey) : preference.sourceKey;
        java.util.LinkedHashMap<String, PlaybackOption> choicesBySource =
                new java.util.LinkedHashMap<>();
        for (PlaybackOption option : orderedOptions(resolved))
            if (!TextUtils.isEmpty(option.sourceKey))
                choicesBySource.putIfAbsent(option.sourceKey, option);
        ArrayList<DetailSourceChoice> choices = new ArrayList<>();
        for (Map.Entry<String, PlaybackOption> entry : choicesBySource.entrySet()) {
            PlaybackOption option = entry.getValue();
            choices.add(new DetailSourceChoice(routeToken, selected.syntheticId,
                    selected.episodeIdentity, option,
                    entry.getKey().equals(selectedSourceKey)));
        }
        boolean canDiscover = resolved.selectorScanSkipped
                && "animeko".equals(resolved.subjectIdentity.provider)
                && "animeko".equals(resolved.episodeIdentity.provider);
        boolean preferredAvailable = selectedSourceKey != null
                && choicesBySource.containsKey(selectedSourceKey);
        // The fallback names the route's own provider. A hardcoded "Animeko" here labelled a licensed test
        // fixture as a third-party site.
        String displaySource = preferredAvailable
                ? sourceOnlyLabel(choicesBySource.get(selectedSourceKey).displayLabel)
                : preference != null ? preference.displayLabel
                        + (choices.isEmpty() ? "" : "（本集无此源）")
                        : active == null
                                ? fallbackSourceName(resolved.subjectIdentity == null
                                        ? "" : resolved.subjectIdentity.provider)
                                : sourceOnlyLabel(active.displayLabel);
        String label = "播放源：" + displaySource
                + (choices.size() > 1 || canDiscover ? "  ▾" : "");
        return new DetailSourceState(label, choices, canDiscover, true, false);
    }

    static boolean selectDetailSource(String routeToken, DetailSourceChoice choice) {
        if (routeToken == null || choice == null || !routeToken.equals(choice.routeToken))
            return false;
        Long selectedId = SELECTED_EPISODES.get(routeToken);
        if (selectedId == null || selectedId.longValue() != choice.syntheticEpisodeId) return false;
        EpisodeBinding selected = EPISODES.get(selectedId);
        EpisodeBinding resolved = selected == null ? null : authorizedSelection(selected);
        if (resolved == null || !choice.episodeIdentity.equals(resolved.episodeIdentity)
                || TextUtils.isEmpty(choice.option.sourceKey)
                || !containsAuthorizedOption(resolved, choice.option)) return false;
        RouteSourcePreference preference = new RouteSourcePreference(choice.option.sourceKey,
                choice.option.sourceKind, sourceOnlyLabel(choice.option.displayLabel));
        ROUTE_SOURCE_PREFERENCES.put(routeToken, preference);
        ROUTE_SOURCE_SELECTIONS.put(routeToken,
                new EpisodeSourceSelection(selected.syntheticId, choice.option.sourceIndex));
        AUTHORIZED_ROUTES.put(routeToken, resolved.forOption(choice.option));
        for (PlaybackOption option : resolved.variants)
            AUTHORIZED_VARIANT_URLS.put(option.playbackUrl, resolved.forOption(option));
        log("detailSourceSelected sourceKind=" + choice.option.sourceKind
                + " format=" + choice.option.format);
        Object playerContainer = NativeCatalogDanmakuBridge.findPlayerContainerForRoute(routeToken);
        if (playerContainer != null)
            requestOfficialQualitySwitch(playerContainer, resolved, choice.option);
        NativeCatalogDetail.refreshDetailSourcePicker(routeToken);
        return true;
    }

    static boolean discoverDetailSources(String routeToken) {
        if (routeToken == null) return false;
        Long selectedId = SELECTED_EPISODES.get(routeToken);
        EpisodeBinding selected = selectedId == null ? null : EPISODES.get(selectedId);
        EpisodeBinding resolved = selected == null ? null : authorizedSelection(selected);
        if (resolved == null || !resolved.selectorScanSkipped) return false;
        scheduleAuthorizedSourceDiscovery(null, resolved);
        return true;
    }

    /** The detail reply can be rebuilt while the user is on another episode. */
    static boolean selectDefaultEpisodeIfUnselected(long syntheticId, String routeToken) {
        if (!canPlay(syntheticId, routeToken)) return false;
        EpisodeSelectionPolicy.Result result = EpisodeSelectionPolicy.selectDefaultIfUnselected(
                SELECTED_EPISODES, routeToken, syntheticId, episodeId -> {
                    EpisodeBinding current = EPISODES.get(episodeId);
                    return current != null && routeToken.equals(current.routeToken)
                            && (current.hasMedia() || current.canResolve());
                });
        if (!result.changed) return false;
        onEpisodeSelected(syntheticId, routeToken, result.previousEpisodeId);
        return true;
    }

    private static void onEpisodeSelected(long syntheticId, String routeToken, Long previous) {
        RESOLUTION_FAILURES.remove(routeToken);
        EpisodeBinding selected = EPISODES.get(syntheticId);
        if (previous != null && previous.longValue() != syntheticId) {
            EpisodeBinding retired = AUTHORIZED_ROUTES.get(routeToken);
            stopRetiredEpisode(retired);
            suspendReplacedPlayback(retired, null);
            MANUAL_SCAN_URLS.remove(routeToken);
            EpisodeBinding oldEpisode = EPISODES.get(previous);
            if (oldEpisode != null && "animeko".equals(oldEpisode.subjectIdentity.provider))
                NativeCatalogSourcePicker.close(applicationContext, routeToken,
                        oldEpisode.subjectIdentity, oldEpisode.episodeIdentity);
            clearBt(routeToken);
            CancellationSignal signal = ACTIVE_MEDIA_RESOLUTIONS.get(routeToken);
            if (signal != null) signal.cancel();
            CancellationSignal discovery = ACTIVE_SOURCE_DISCOVERIES.remove(routeToken);
            if (discovery != null) discovery.cancel();
            NativeCatalogDanmakuBridge.cancelRoute(routeToken);
            // Animeko source indexes are scoped to one resolver response and may be
            // reordered for the next episode. Never carry a selected numeric index across
            // episode changes; the new episode must resolve its own authorized variants.
            ROUTE_SOURCE_SELECTIONS.remove(routeToken);
            if (selected != null && "animeko".equals(selected.subjectIdentity.provider))
                ROUTE_SOURCE_PREFERENCES.remove(routeToken);
            AUTHORIZED_ROUTES.remove(routeToken);
            clearAuthorizedVariantBindings(routeToken);
            log("episodeSourceSelectionReset reason=episodeChanged");
        }
        SELECTION_TIMES.put(routeToken, SystemClock.elapsedRealtime());
        if (selected != null && "animeko".equals(selected.episodeIdentity.provider)) {
            NativeCatalogDanmakuBridge.prefetch(routeToken, selected.subjectIdentity, selected.episodeIdentity, selected.durationMs);
            scheduleEagerResolution(selected);
        }
        NativeCatalogDetail.refreshDetailSourcePicker(routeToken);
    }

    /** Closing a loopback socket alone lets the old IJK demuxer reopen the next segment. */
    private static void stopRetiredEpisode(EpisodeBinding retired) {
        if (retired == null || !"animeko".equals(retired.subjectIdentity.provider)) return;
        Runnable stop = () -> {
            if (isCurrentSelection(retired)) return; // A quick A -> B -> A keeps A alive.
            // The normal route lookup intentionally requires the CURRENT selected episode.
            // After a switch it cannot reliably find the retired resource. Inspect only
            // tracked containers and require the exact previous episode and opaque URL.
            for (Object container : NativeCatalogDanmakuBridge.trackedPlayerContainers()) try {
                EpisodeBinding current = bridgeBinding(currentResource(container));
                if (!sameEpisodeBinding(current, retired) || !retired.mediaUrl.equals(current.mediaUrl)) continue;
                Object core = XposedHelpers.callMethod(container, "getPlayerCoreService");
                XposedHelpers.callMethod(core, "stop");
                log("nativeRetiredEpisodeStopped episode=" + retired.episodeIdentity.remoteKey);
            } catch (Throwable unavailable) {
                log("nativeRetiredEpisodeStopFailed type=" + rootCause(unavailable).getClass().getSimpleName());
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) stop.run();
        else MAIN_HANDLER.post(stop);
    }

    static PlaybackSelection selectionForPlayerContainer(Object container) {
        if (container == null) return null;
        try {
            Object playerCore = XposedHelpers.callMethod(container, "getPlayerCoreService");
            Object resource = XposedHelpers.callMethod(playerCore, "getMediaResource");
            EpisodeBinding mediaBinding;
            synchronized (RESOURCE_BINDINGS) {
                mediaBinding = bridgeBinding(resource);
            }
            // A cold detail may expose a copied MediaResource. The exact current item
            // already bound to our remote kernel is an independent, scoped identity proof.
            if (!isAuthorizedEpisodeMedia(mediaBinding)) try {
                Object current = XposedHelpers.callMethod(playerCore, "getCurrentMediaItem");
                Object real = current == null ? null : XposedHelpers.callMethod(current, "realMediaItem");
                if (CatalogMedia3Kernel.ownsActiveItem(real)) {
                    EpisodeBinding exact;
                    synchronized (PLAYER_ITEM_BINDINGS) { exact = PLAYER_ITEM_BINDINGS.get(real); }
                    if (isAuthorizedEpisodeMedia(exact)) mediaBinding = exact;
                }
            } catch (Throwable unavailable) { }
            if (mediaBinding == null) return null;
            Long selectedId = SELECTED_EPISODES.get(mediaBinding.routeToken);
            EpisodeBinding selected = selectedId == null ? null : EPISODES.get(selectedId);
            if (selected == null || !selected.subjectIdentity.equals(mediaBinding.subjectIdentity)
                    || !selected.episodeIdentity.equals(mediaBinding.episodeIdentity)
                    || !isCurrentSelection(selected)
                    || !isAuthorizedVariantOf(mediaBinding, authorizedSelection(selected)))
                return null;
            return new PlaybackSelection(mediaBinding.routeToken,
                    mediaBinding.subjectIdentity, mediaBinding.episodeIdentity,
                    mediaBinding.title, mediaBinding.durationMs,
                    episodeSortFor(mediaBinding.episodeIdentity));
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean isRouteSelection(String routeToken, CatalogIdentity episodeIdentity) {
        if (routeToken == null || episodeIdentity == null) return false;
        Long selectedId = SELECTED_EPISODES.get(routeToken);
        EpisodeBinding selected = selectedId == null ? null : EPISODES.get(selectedId);
        return selected != null && routeToken.equals(selected.routeToken)
                && episodeIdentity.equals(selected.episodeIdentity);
    }

    static boolean hasSelectedAnimekoEpisode() {
        for (String routeToken : FOREGROUND_LOCAL_ROUTES) {
            Long selectedId = SELECTED_EPISODES.get(routeToken);
            EpisodeBinding selected = selectedId == null ? null : EPISODES.get(selectedId);
            if (selected != null && "animeko".equals(selected.episodeIdentity.provider))
                return true;
        }
        return false;
    }

    static boolean hasForegroundLocalRoute() {
        return !FOREGROUND_LOCAL_ROUTES.isEmpty();
    }

    static View media3Root(String routeToken) {
        Object container = NativeCatalogDanmakuBridge.findPlayerContainerForRoute(routeToken);
        WeakReference<View> reference = PLAYER_CONTAINER_ROOTS.get(container);
        View root = reference == null ? null : reference.get();
        if (root != null || container == null) return root;
        // onCreateView can precede the marked route's foreground registration.
        try {
            Object created = XposedHelpers.callMethod(container, "getView");
            if (created instanceof View) {
                root = (View) created;
                PLAYER_CONTAINER_ROOTS.put(container, new WeakReference<>(root));
            }
        } catch (Throwable ignored) {}
        return root;
    }

    static void onPlayerContainerViewCreated(Object container, View root) {
        if (container == null || root == null) return;
        synchronized (PLAYER_CONTAINER_ROOTS) {
            PLAYER_CONTAINER_ROOTS.put(container, new WeakReference<>(root));
        }
        if (!hasForegroundLocalRoute()) return;
        log("nativePlayerContainerRootObserved root=" + root.getClass().getName()
                + " parent=" + (root.getParent() == null ? "none"
                : root.getParent().getClass().getName()));
        showSourcePickerForAuthorizedResources();
    }

    /**
     * Ch1.g normally takes its initial control mode from the page's PlayerParamsV2. Third-party
     * OGV replies intentionally do not borrow a Bilibili season, so that page may select NONE.
     * For an exact, currently selected third-party media resource only, select the official
     * HALF_SCREEN container before Fragment.onStart asks the official service to display it.
     */
    static void selectNativeControlsForThirdParty(Object container, ClassLoader loader) {
        if (container == null || loader == null) return;
        PlaybackSelection selection = selectionForPlayerContainer(container);
        if (selection == null || !isControlRouteForeground(container, selection.routeToken)) return;
        synchronized (THIRD_PARTY_CONTROL_ROUTES) {
            if (selection.routeToken.equals(THIRD_PARTY_CONTROL_ROUTES.get(container))) return;
        }
        if (!beginThirdPartyControlAttempt(container, selection)) return;
        WeakReference<Object> containerRef = new WeakReference<>(container);
        PlaybackSelection expected = selection;
        Runnable apply = () -> {
            Object liveContainer = containerRef.get();
            if (liveContainer == null
                    || !isSelectionCurrentForPlayerContainer(liveContainer, expected)
                    || !isControlRouteForeground(liveContainer, expected.routeToken)) return;
            synchronized (THIRD_PARTY_CONTROL_ROUTES) {
                if (expected.routeToken.equals(THIRD_PARTY_CONTROL_ROUTES.get(liveContainer)))
                    return;
            }
            applyNativeControlsForThirdParty(liveContainer, loader, expected);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) apply.run();
        else new Handler(Looper.getMainLooper()).post(apply);
    }

    private static View controlRoot(Object container) {
        WeakReference<View> reference = PLAYER_CONTAINER_ROOTS.get(container);
        View view = reference == null ? null : reference.get();
        if (view == null) {
            Object created = XposedHelpers.callMethod(container, "getView");
            if (created instanceof View) view = (View) created;
        }
        return view;
    }

    private static boolean isControlRouteForeground(Object container, String routeToken) {
        if (FOREGROUND_LOCAL_ROUTES.contains(routeToken)) return true;
        try {
            View view = controlRoot(container);
            return view != null && view.isAttachedToWindow() && view.isShown() && view.hasWindowFocus();
        } catch (Throwable unavailable) { return false; }
    }

    private static void applyNativeControlsForThirdParty(Object container, ClassLoader loader,
                                                          PlaybackSelection selection) {
        try {
            Class<?> type = XposedHelpers.findClass(
                    "tv.danmaku.biliplayerv2.ControlContainerType", loader);
            Object halfScreen = XposedHelpers.callStaticMethod(type, "valueOf", "HALF_SCREEN");
            Object configs = XposedHelpers.getObjectField(container, "d");
            boolean hasHalfScreenConfig = configs instanceof Map
                    && ((Map<?, ?>) configs).containsKey(halfScreen);
            Object control = XposedHelpers.callMethod(container, "getControlContainerService");
            if (!hasHalfScreenConfig) {
                Object lazyService = null;
                synchronized (CONTROL_LAZY_SERVICES) {
                    WeakReference<Object> reference = CONTROL_LAZY_SERVICES.get(control);
                    if (reference != null) lazyService = reference.get();
                }
                if (lazyService == null) {
                    logThirdPartyControlsFailure(container, selection,
                            "reason=officialLazyConfigServiceUnavailable");
                    return;
                }
                XposedHelpers.callMethod(lazyService, "a");
            }
            // Switching a layout does not enable its gesture controller. The ordinary
            // playback setup normally enables this separately; synthetic detail replies
            // can leave it disabled, making the official single-tap listener return early.
            Object allModes = XposedHelpers.callStaticMethod(type, "valueOf", "NONE");
            boolean wasEnabled = Boolean.TRUE.equals(XposedHelpers.callMethod(control, "isControllerEnable"));
            XposedHelpers.callMethod(control, "setControllerEnable", true, allModes);
            log("kernelControllerEnabled previous=" + wasEnabled + " current="
                    + XposedHelpers.callMethod(control, "isControllerEnable"));
            Object oldMode = XposedHelpers.getObjectField(container, "s");
            View root = controlRoot(container);
            boolean attached = root != null && root.isAttachedToWindow();
            if (hasHalfScreenConfig && oldMode != null && !attached) {
                XposedHelpers.setObjectField(container, "s", halfScreen);
                Object applied = XposedHelpers.getObjectField(container, "s");
                if (applied != halfScreen) {
                    logThirdPartyControlsFailure(container, selection,
                            "reason=initialModeWriteNotObserved");
                    return;
                }
                // Initial layout configuration is not proof that the active controller
                // has been enabled/shown. Finish that step after the real ready/frame event.
                log("nativeThirdPartyControlsSelected provider="
                        + selection.episodeIdentity.provider
                        + " mode=HALF_SCREEN stage=initial");
            } else {
                Object switched = XposedHelpers.callMethod(control, "switchTo", halfScreen);
                Object stateBeforeShow = XposedHelpers.callMethod(control, "getState");
                if (Boolean.FALSE.equals(switched) && stateBeforeShow != halfScreen) {
                    logThirdPartyControlsFailure(container, selection,
                            "reason=officialSwitchRejected "
                                    + nativeControlStateSummary(control));
                    return;
                }
                XposedHelpers.callMethod(control, "show");
                Object state = XposedHelpers.callMethod(control, "getState");
                if (state != halfScreen) {
                    logThirdPartyControlsFailure(container, selection,
                            "reason=officialStateNotHalfScreen");
                    return;
                }
                synchronized (THIRD_PARTY_CONTROL_ROUTES) {
                    THIRD_PARTY_CONTROL_ROUTES.put(container, selection.routeToken);
                }
                log("nativeThirdPartyControlsSelected provider="
                        + selection.episodeIdentity.provider
                        + " mode=HALF_SCREEN stage=active");
            }
        } catch (Throwable error) {
            logThirdPartyControlsFailure(container, selection,
                    "error=" + rootCause(error).getClass().getSimpleName());
        }
    }

    static void rememberControlContainerLazyService(Object control, Object lazyService) {
        if (control == null || lazyService == null) return;
        synchronized (CONTROL_LAZY_SERVICES) {
            CONTROL_LAZY_SERVICES.put(control, new WeakReference<>(lazyService));
        }
        if (CONTROL_LAZY_SERVICE_OBSERVED.compareAndSet(false, true))
            log("nativeControlLazyConfigServiceObserved");
    }

    private static void logThirdPartyControlsFailure(Object container,
                                                      PlaybackSelection selection,
                                                      String reason) {
        synchronized (THIRD_PARTY_CONTROL_FAILURES) {
            if (selection.routeToken.equals(THIRD_PARTY_CONTROL_FAILURES.get(container))) return;
            THIRD_PARTY_CONTROL_FAILURES.put(container, selection.routeToken);
        }
        log("nativeThirdPartyControlsUnavailable provider="
                + selection.episodeIdentity.provider + " " + reason);
    }

    private static boolean beginThirdPartyControlAttempt(Object container,
                                                          PlaybackSelection selection) {
        long now = SystemClock.elapsedRealtime();
        synchronized (THIRD_PARTY_CONTROL_ATTEMPTS) {
            ControlAttempt previous = THIRD_PARTY_CONTROL_ATTEMPTS.get(container);
            if (previous != null && selection.routeToken.equals(previous.routeToken)) {
                if (previous.count >= 5 || now - previous.lastAttemptMs < 1_500L) return false;
                THIRD_PARTY_CONTROL_ATTEMPTS.put(container,
                        new ControlAttempt(selection.routeToken, previous.count + 1, now));
            } else {
                THIRD_PARTY_CONTROL_ATTEMPTS.put(container,
                        new ControlAttempt(selection.routeToken, 1, now));
            }
            return true;
        }
    }

    private static String nativeControlStateSummary(Object control) {
        try {
            Object state = XposedHelpers.callMethod(control, "getState");
            Object alive = XposedHelpers.getBooleanField(control, "n");
            Object container = XposedHelpers.getObjectField(control, "b");
            Object configs = container == null ? null : XposedHelpers.getObjectField(container, "b");
            String keys = configs instanceof Map ? ((Map<?, ?>) configs).keySet().toString()
                    : "unavailable";
            return "state=" + state + " alive=" + alive + " configKeys=" + keys;
        } catch (Throwable error) {
            return "stateSummaryError=" + rootCause(error).getClass().getSimpleName();
        }
    }

    static boolean isSelectionCurrentForPlayerContainer(Object container,
                                                         PlaybackSelection expected) {
        if (expected == null) return false;
        PlaybackSelection current = selectionForPlayerContainer(container);
        return current != null && expected.sameAs(current);
    }

    static boolean isLocalHlsTestSelection(PlaybackSelection selection) {
        if (selection == null || selection.episodeIdentity == null
                || !"testmedia".equals(selection.episodeIdentity.provider)
                || !"big-buck-bunny-30s-hls".equals(selection.episodeIdentity.remoteKey))
            return false;
        return resourceBindingForSelection(selection) != null;
    }

    private static EpisodeBinding resourceBindingForSelection(PlaybackSelection selection) {
        Long selectedId = SELECTED_EPISODES.get(selection.routeToken);
        EpisodeBinding registered = selectedId == null ? null : EPISODES.get(selectedId);
        EpisodeBinding authorized = registered == null ? null : authorizedSelection(registered);
        if (authorized == null || !"m3u8".equals(authorized.format)) return null;
        boolean directFixture = NativeCatalogTestMediaPolicy.isAuthorizedLocalHlsFixture(
                authorized.subjectIdentity, authorized.episodeIdentity,
                authorized.mediaUrl, authorized.durationMs);
        boolean proxyFixture = authorized.localProxy
                && NativeCatalogTestMediaPolicy.isAuthorizedLocalHlsProxyFixture(
                        authorized.subjectIdentity, authorized.episodeIdentity,
                        authorized.mediaUrl, authorized.durationMs);
        return directFixture || proxyFixture ? authorized : null;
    }

    static void setLocalRouteForeground(String routeToken, boolean foreground) {
        if (routeToken == null) return;
        if (foreground) {
            FOREGROUND_LOCAL_ROUTES.add(routeToken);
            CatalogProxyLeaseRegistry.acquire(routeToken);
            // Refresh the single route-wide source selector above the episode list.
            NativeCatalogDetail.refreshDetailSourcePicker(routeToken);
        } else {
            captureNativeProgress(routeToken);
            FOREGROUND_LOCAL_ROUTES.remove(routeToken);
        }
    }

    static PlaybackScope enterSelectedEpisode(long syntheticId, String routeToken) {
        EpisodeBinding selected = EPISODES.get(syntheticId);
        if (selected == null || !selected.routeToken.equals(routeToken)
                || !isSelectedEpisode(syntheticId, routeToken)
                || (!selected.hasMedia() && !selected.canResolve()))
            return null;
        EpisodeBinding previous = ACTIVE_EPISODE_CALL.get();
        ACTIVE_EPISODE_CALL.set(selected);
        return new PlaybackScope(previous);
    }

    static void leaveSelectedEpisode(PlaybackScope scope) {
        if (scope == null) return;
        if (scope.previous == null) ACTIVE_EPISODE_CALL.remove();
        else ACTIVE_EPISODE_CALL.set(scope.previous);
    }

    static void clearRoute(String routeToken) {
        if (routeToken == null) return;
        OFFLINE_ROUTES.remove(routeToken);
        CatalogMedia3Kernel.closeRoute(routeToken);
        suspendReplacedPlayback(AUTHORIZED_ROUTES.get(routeToken), null);
        MANUAL_SCAN_URLS.remove(routeToken);
        RESOLUTION_FAILURES.remove(routeToken);
        MANUAL_SOURCE_PENDING.remove(routeToken);
        PlaybackSelection scan = btEpisode(routeToken);
        if (scan != null) NativeCatalogSourcePicker.close(applicationContext, routeToken,
                scan.subjectIdentity, scan.episodeIdentity);
        clearBt(routeToken);
        NativeCatalogDanmakuBridge.clearRoute(routeToken);
        SELECTED_EPISODES.remove(routeToken);
        SELECTION_TIMES.remove(routeToken);
        NATIVE_PENDING_RESUME.keySet().removeIf(key -> key.startsWith(routeToken + "/"));
        NATIVE_INITIAL_RESUME.keySet().removeIf(key -> key.startsWith(routeToken + "/"));
        NATIVE_POSITION_OBSERVED.removeIf(key -> key.startsWith(routeToken + "/"));
        NATIVE_RESUME_INITIALIZED.removeIf(key -> key.startsWith(routeToken + "/"));
        AUTHORIZED_ROUTES.remove(routeToken);
        clearAuthorizedVariantBindings(routeToken);
        TEST_MEDIA_INDEX.remove(routeToken);
        ROUTE_SOURCE_SELECTIONS.remove(routeToken);
        ROUTE_SOURCE_PREFERENCES.remove(routeToken);
        CancellationSignal sourceRequest = ACTIVE_MEDIA_RESOLUTIONS.remove(routeToken);
        if (sourceRequest != null) sourceRequest.cancel();
        CancellationSignal discoveryRequest = ACTIVE_SOURCE_DISCOVERIES.remove(routeToken);
        if (discoveryRequest != null) discoveryRequest.cancel();
        AUTO_SOURCE_DISCOVERY_STARTED.remove(routeToken);
        MEDIA_RESOLUTION_LOCKS.remove(routeToken);
        FOREGROUND_LOCAL_ROUTES.remove(routeToken);
        RESOLVED_EPISODE_CACHE.remove(routeToken);
        RESOLVED_EPISODE_ORDER.remove(routeToken);
        CatalogProxyLeaseRegistry.release(routeToken);
        CatalogProxyLeaseRegistry.release("catalog-image:detail-cover:" + routeToken);
        for (Map.Entry<Long, EpisodeBinding> item : EPISODES.entrySet()) {
            if (routeToken.equals(item.getValue().routeToken)) EPISODES.remove(item.getKey(), item.getValue());
        }
        synchronized (VOD_INFO_BINDINGS) {
            removeBindingsForRoute(VOD_INFO_BINDINGS, routeToken);
        }
        synchronized (RESOURCE_BINDINGS) {
            removeBindingsForRoute(RESOURCE_BINDINGS, routeToken);
        }
        synchronized (PLAYER_ITEM_BINDINGS) {
            removeBindingsForRoute(PLAYER_ITEM_BINDINGS, routeToken);
        }
    }

    private static void clearAuthorizedVariantBindings(String routeToken) {
        if (routeToken == null) return;
        for (Map.Entry<String, EpisodeBinding> entry : AUTHORIZED_VARIANT_URLS.entrySet()) {
            if (routeToken.equals(entry.getValue().routeToken))
                AUTHORIZED_VARIANT_URLS.remove(entry.getKey(), entry.getValue());
        }
    }

    static boolean isBridgeResource(Object resource) {
        return bridgeBinding(resource) != null;
    }

    private static EpisodeBinding bridgeBinding(Object resource) {
        if (resource == null) return null;
        EpisodeBinding base;
        synchronized (RESOURCE_BINDINGS) { base = RESOURCE_BINDINGS.get(resource); }
        try {
            Object playIndex = XposedHelpers.callMethod(resource, "getPlayIndex");
            Object segmentList = XposedHelpers.getObjectField(playIndex, "mSegmentList");
            if (segmentList instanceof List && !((List<?>) segmentList).isEmpty()) {
                Object firstSegment = ((List<?>) segmentList).get(0);
                Object value = XposedHelpers.getObjectField(firstSegment, "mUrl");
                if (value instanceof String) {
                    EpisodeBinding urlBinding = AUTHORIZED_VARIANT_URLS.get(value);
                    if (urlBinding != null) return urlBinding;
                }
            }
            if (base == null || base.variants.isEmpty()) return base;
            int quality = XposedHelpers.getIntField(playIndex, "mQuality");
            for (PlaybackOption option : base.variants) {
                if (option.nativeQuality == quality) return base.forOption(option);
            }
        } catch (Throwable ignored) {
            // The exact default resource binding remains safe if this client build exposes
            // its selected PlayIndex through a different method.
        }
        return base;
    }

    private static int nativeSourceOptionCount(Object resource) {
        synchronized (RESOURCE_BINDINGS) {
            EpisodeBinding binding = RESOURCE_BINDINGS.get(resource);
            if (binding != null) return binding.variants.size();
        }
        try {
            Object vodIndex = XposedHelpers.getObjectField(resource, "mVodIndex");
            Object listValue = XposedHelpers.getObjectField(vodIndex, "mVodList");
            if (!(listValue instanceof List)) return 0;
            int count = 0;
            for (Object playIndex : (List<?>) listValue) {
                Object segments = XposedHelpers.getObjectField(playIndex, "mSegmentList");
                if (!(segments instanceof List) || ((List<?>) segments).isEmpty()) continue;
                Object url = XposedHelpers.getObjectField(((List<?>) segments).get(0), "mUrl");
                if (url instanceof String && AUTHORIZED_VARIANT_URLS.containsKey(url)) count++;
            }
            return count;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static boolean installPlayerMossHook(ClassLoader loader) {
        if (PLAYER_MOSS_HOOKED.get())
            return SYNC_PLAYER_MOSS_HOOKED.get()
                    || installSynchronousPlayerMossHook(
                    XposedHelpers.findClass(PLAYER_MOSS, loader),
                    XposedHelpers.findClass(PLAY_VIEW_REQ, loader), loader);
        if (!PLAYER_MOSS_HOOKED.compareAndSet(false, true)) return false;
        try {
            Class<?> playerMoss = XposedHelpers.findClass(PLAYER_MOSS, loader);
            Class<?> request = XposedHelpers.findClass(PLAY_VIEW_REQ, loader);
            Class<?> handler = XposedHelpers.findClass(MOSS_HANDLER, loader);
            Method target = null;
            for (Method method : playerMoss.getDeclaredMethods()) {
                Class<?>[] parameters = method.getParameterTypes();
                if ("playViewUnite".equals(method.getName()) && parameters.length == 2
                        && parameters[0] == request && parameters[1] == handler) {
                    target = method;
                    break;
                }
            }
            if (target == null) throw new NoSuchMethodException("PlayerMoss.playViewUnite");
            XposedBridge.hookMethod(target, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object requestObject = param.args[0];
                    String bvid = requestBvid(requestObject);
                    if (bvid == null || !bvid.startsWith(MARKER)) return;
                    // Never send our private route token or any synthetic episode key to Bilibili RPC.
                    param.setResult(null);
                    Object callback = param.args[1];
                    String token = tokenFromBvid(bvid);
                    int requestedQuality = requestQuality(requestObject);
                    try {
                        MOSS_CALLBACKS.execute(() -> deliverMarkedRequest(
                                callback, loader, token, requestedQuality));
                    } catch (Throwable error) {
                        log("markedPlayViewCallbackDispatchFailed error="
                                + rootCause(error).getClass().getSimpleName());
                    }
                }
            });
            return installSynchronousPlayerMossHook(playerMoss, request, loader);
        } catch (Throwable error) {
            PLAYER_MOSS_HOOKED.set(false);
            log("playerMossHookUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
            return false;
        }
    }

    private static void deliverMarkedRequest(Object callback, ClassLoader loader, String token,
                                             int requestedQuality) {
        try {
            long waitStartedAt = SystemClock.elapsedRealtime();
            EpisodeBinding binding = token == null ? null : awaitMarkedBinding(token);
            if (binding == null || !binding.hasMedia() || !binding.routeToken.equals(token)) {
                deliverError(callback, loader,
                        "No matching Animeko media source was found for this episode");
                log("markedPlayViewRequestDenied sourceUnavailable=true waitMs="
                        + (SystemClock.elapsedRealtime() - waitStartedAt));
                return;
            }
            binding = selectQualityVariant(binding, requestedQuality);
            deliverReply(callback, buildPlayViewReply(loader, binding,
                    effectiveQuality(binding, requestedQuality)));
            log("markedPlayViewRequestServed source=resolvedThirdPartyMedia waitMs="
                    + (SystemClock.elapsedRealtime() - waitStartedAt)
                    + " requestedQuality=" + effectiveQuality(binding, requestedQuality));
        } catch (Throwable error) {
            log("markedPlayViewRequestFailed error="
                    + rootCause(error).getClass().getSimpleName()
                    + " reason=" + resolveReason(error));
            try {
                deliverError(callback, loader,
                        "Unable to build the local third-party playback session");
            } catch (Throwable callbackError) {
                log("markedPlayViewCallbackFailed error="
                        + rootCause(callbackError).getClass().getSimpleName());
            }
        }
    }

    /** Wait off-main for the marked detail route and a user-selected episode to become ready. */
    private static EpisodeBinding awaitMarkedBinding(String routeToken) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper())
            throw new IllegalStateException("marked media readiness wait reached the main thread");
        // Fast path. Episode selection starts eager resolution, so the binding is normally
        // already present; never make a ready route wait, and never burn the bounded wait on a
        // route that is not the visible detail page.
        EpisodeBinding ready = bindingForMarkedRouteAwaitingSelection(routeToken);
        if (ready != null && ready.hasMedia() && routeToken.equals(ready.routeToken)) return ready;
        // The detail Activity asks for playback as soon as it launches, which is BEFORE its
        // onResume marks the route foreground and before the default episode is selected. Denying
        // on the first poll therefore rejects the page's very first request with
        // "no matching source" while the page is still coming up. Wait for the route to become
        // foreground instead, and keep the abandonment guard for a route that was foreground and
        // then left (for example the user navigated back while resolution was still running).
        boolean sawForeground = FOREGROUND_LOCAL_ROUTES.contains(routeToken);
        long startedAt = SystemClock.elapsedRealtime();
        while (true) {
            Thread.sleep(MARKED_REQUEST_POLL_MS);
            boolean foreground = FOREGROUND_LOCAL_ROUTES.contains(routeToken);
            if (foreground) sawForeground = true;
            EpisodeBinding binding = bindingForMarkedRouteAwaitingSelection(routeToken);
            boolean mediaReady = binding != null && binding.hasMedia()
                    && routeToken.equals(binding.routeToken);
            long elapsed = SystemClock.elapsedRealtime() - startedAt;
            switch (MarkedReadinessPolicy.decide(mediaReady, foreground, sawForeground,
                    elapsed, MARKED_REQUEST_READINESS_TIMEOUT_MS)) {
                case SERVE:
                    return binding;
                case ABANDON_LEFT_FOREGROUND:
                    log("markedReadinessAbandoned reason=route_left_foreground");
                    return null;
                case ABANDON_NEVER_FOREGROUND:
                    log("markedReadinessAbandoned reason=route_never_foreground");
                    return null;
                case TIMED_OUT:
                    log("markedReadinessTimedOut waitMs=" + elapsed);
                    return null;
                default:
                    break;
            }
        }
    }

    private static EpisodeBinding bindingForMarkedRouteAwaitingSelection(String routeToken) throws Exception {
        Long requestedEpisode = SELECTED_EPISODES.get(routeToken);
        try {
            return bindingForMarkedRoute(routeToken);
        } catch (Exception failure) {
            Long selectedEpisode = SELECTED_EPISODES.get(routeToken);
            if (requestedEpisode != null && selectedEpisode != null
                    && !requestedEpisode.equals(selectedEpisode)
                    && FOREGROUND_LOCAL_ROUTES.contains(routeToken)) {
                // The marked RPC belongs to this detail route. Its old episode was cancelled
                // while resolving; deliver the current episode through the official success
                // callback instead of leaving the page in a permanent failure UI while a
                // separately installed PlayerCore resource plays underneath it.
                log("markedReadinessFollowingSelectionChange");
                return null;
            }
            throw failure;
        }
    }

    private static boolean installSynchronousPlayerMossHook(Class<?> playerMoss,
                                                             Class<?> request,
                                                             ClassLoader loader) {
        if (!SYNC_PLAYER_MOSS_HOOKED.compareAndSet(false, true)) return true;
        try {
            Method target = null;
            for (Method method : playerMoss.getDeclaredMethods()) {
                Class<?>[] parameters = method.getParameterTypes();
                if ("executePlayViewUnite".equals(method.getName())
                        && parameters.length == 1 && parameters[0] == request
                        && "com.bapis.bilibili.app.playerunite.v1.PlayViewUniteReply"
                        .equals(method.getReturnType().getName())) {
                    target = method;
                    break;
                }
            }
            if (target == null) throw new NoSuchMethodException("PlayerMoss.executePlayViewUnite");
            XposedBridge.hookMethod(target, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object requestObject = param.args[0];
                    String bvid = requestBvid(requestObject);
                    int requestedQuality = requestQuality(requestObject);
                    EpisodeBinding binding = null;
                    String token = tokenFromBvid(bvid);
                    if (token != null) {
                        try {
                            binding = bindingForMarkedRoute(token);
                        } catch (Throwable error) {
                            param.setThrowable(error);
                            log("markedSyncPlayResolveFailed error="
                                    + rootCause(error).getClass().getSimpleName()
                                    + " reason=" + resolveReason(error));
                            return;
                        }
                    } else if (requestHasZeroMediaIds(requestObject)) {
                        try {
                            binding = scopedAuthorizedBinding();
                        } catch (Throwable error) {
                            param.setThrowable(error);
                            log("scopedPlayResolveFailed error="
                                    + rootCause(error).getClass().getSimpleName()
                                    + " reason=" + resolveReason(error));
                            return;
                        }
                    }
                    if (binding == null || !binding.hasMedia()) return;
                    try {
                        binding = selectQualityVariant(binding, requestedQuality);
                        int effectiveQuality = effectiveQuality(binding, requestedQuality);
                        param.setResult(buildPlayViewReply(loader, binding, effectiveQuality));
                        log("syncPlayViewRequestServed source=resolvedThirdPartyMedia quality="
                                + effectiveQuality);
                    } catch (Throwable error) {
                        param.setThrowable(error);
                        log("syncPlayViewRequestFailed error="
                                + rootCause(error).getClass().getSimpleName());
                    }
                }
            });
            return true;
        } catch (Throwable error) {
            SYNC_PLAYER_MOSS_HOOKED.set(false);
            log("synchronousPlayerMossHookUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
            return false;
        }
    }

    private static EpisodeBinding scopedAuthorizedBinding() throws Exception {
        EpisodeBinding active = ACTIVE_EPISODE_CALL.get();
        if (active != null && active.syntheticId > 0) {
            return authorizedOrResolve(active);
        }

        // Gemini dispatches executePlayViewUnite on a worker thread in 8.98.0, so a
        // ThreadLocal alone cannot cover it. Require a live marked detail route plus a
        // just-selected synthetic episode from that exact route; stale global selection
        // is never enough to affect an ordinary Bilibili request.
        String activeRoute = null;
        for (String routeToken : FOREGROUND_LOCAL_ROUTES) {
            if (activeRoute != null) return null;
            activeRoute = routeToken;
        }
        if (activeRoute == null) return null;
        Long selectedId = SELECTED_EPISODES.get(activeRoute);
        Long selectedAt = SELECTION_TIMES.get(activeRoute);
        if (selectedId == null || selectedAt == null
                || SystemClock.elapsedRealtime() - selectedAt > SELECTION_WINDOW_MS) return null;
        EpisodeBinding selected = EPISODES.get(selectedId);
        return selected == null ? null : authorizedOrResolve(selected);
    }

    private static EpisodeBinding resolveSelectedEpisodeForRoute(String routeToken)
            throws Exception {
        if (!FOREGROUND_LOCAL_ROUTES.contains(routeToken)) return null;
        Long selectedId = SELECTED_EPISODES.get(routeToken);
        Long selectedAt = SELECTION_TIMES.get(routeToken);
        if (selectedId == null || selectedAt == null
                || SystemClock.elapsedRealtime() - selectedAt > SELECTION_WINDOW_MS) return null;
        EpisodeBinding selected = EPISODES.get(selectedId);
        if (selected == null || !routeToken.equals(selected.routeToken)) return null;
        return authorizedOrResolve(selected);
    }

    private static EpisodeBinding bindingForMarkedRoute(String routeToken) throws Exception {
        EpisodeBinding current = AUTHORIZED_ROUTES.get(routeToken);
        Long selectedId = SELECTED_EPISODES.get(routeToken);
        EpisodeBinding selected = selectedId == null ? null : EPISODES.get(selectedId);
        if (selected == null) return current;
        EpisodeBinding bt = activateBt(selected);
        if (bt != null) return bt;
        if (current != null && current.hasMedia()
                && current.subjectIdentity.equals(selected.subjectIdentity)
                && current.episodeIdentity.equals(selected.episodeIdentity))
            return current.syntheticId == selected.syntheticId ? current
                    : current.forSyntheticEpisode(selected.syntheticId);
        if (!FOREGROUND_LOCAL_ROUTES.contains(routeToken) || !isCurrentSelection(selected))
            return null;
        return authorizedOrResolve(selected);
    }

    private static EpisodeBinding authorizedOrResolve(EpisodeBinding selected) throws Exception {
        if (selected == null) return null;
        // A PlayerMoss worker can win resolution after the eager task failed or was
        // cancelled. Initialize history before publishing any resource, not only in
        // the eager callback, or that successful native request starts from zero.
        if (Looper.myLooper() != Looper.getMainLooper() && isCurrentSelection(selected))
            prepareNativeResume(selected);
        EpisodeBinding bt = activateBt(selected);
        if (bt != null) return bt;
        EpisodeBinding authorized = authorizedSelection(selected);
        if (authorized != null) return authorized;
        EpisodeBinding cached = cachedResolution(selected);
        if (cached != null) return cached;
        if (!selected.canResolve()) return null;
        if (Looper.myLooper() == Looper.getMainLooper())
            throw new IllegalStateException("media source resolution reached the main thread");
        Object lock = MEDIA_RESOLUTION_LOCKS.computeIfAbsent(
                selected.routeToken, ignored -> new Object());
        synchronized (lock) {
            bt = activateBt(selected);
            if (bt != null) return bt;
            authorized = authorizedSelection(selected);
            if (authorized != null) return authorized;
            cached = cachedResolution(selected);
            if (cached != null) return cached;
            if (!isCurrentSelection(selected))
                throw new java.io.IOException("catalog episode selection changed");
            Context context = applicationContext;
            if (context == null) throw new IllegalStateException("catalog context unavailable");
            CancellationSignal requestSignal = new CancellationSignal();
            CancellationSignal previous = ACTIVE_MEDIA_RESOLUTIONS.put(
                    selected.routeToken, requestSignal);
            if (previous != null) previous.cancel();
            int retryIndex = TEST_MEDIA_INDEX.getOrDefault(selected.routeToken, -1);
            try {
                int requestedIndex = TEST_MEDIA_INDEX.getOrDefault(selected.routeToken, -1);
                RouteSourcePreference routePreference =
                        ROUTE_SOURCE_PREFERENCES.get(selected.routeToken);
                if (!TEST_MEDIA_INDEX.containsKey(selected.routeToken)
                        && routePreference != null
                        && "web-selector".equals(routePreference.sourceKind)) {
                    // Ask the isolated provider to include its fixed CSS1 selector candidates;
                    // the stable source key is matched against the returned options below.
                    requestedIndex = CatalogProviderClient.MEDIA_INDEX_FIRST_WEB_SELECTOR;
                }
                retryIndex = requestedIndex;
                CatalogProviderClient.ResolvedPlayback playback;
                try {
                    playback = NativeCatalogDetail.resolvePlaybackForRoute(context,
                            selected.routeToken, selected.subjectIdentity,
                            selected.episodeIdentity, requestedIndex, requestSignal);
                } catch (java.io.IOException sourceError) {
                    EpisodeBinding manuallySelected = authorizedSelection(selected);
                    if (manuallySelected != null) return manuallySelected;
                    if (routePreference == null
                            || TEST_MEDIA_INDEX.containsKey(selected.routeToken)
                            || requestedIndex != CatalogProviderClient.MEDIA_INDEX_FIRST_WEB_SELECTOR
                            || !"web-selector".equals(routePreference.sourceKind)
                            || !isPreferredSourceMissingForEpisode(sourceError)) throw sourceError;
                    log("detailSourceUnavailable episodeFallback=providerDefault");
                    playback = NativeCatalogDetail.resolvePlaybackForRoute(context,
                            selected.routeToken, selected.subjectIdentity,
                            selected.episodeIdentity, -1, requestSignal);
                }
                if (playback == null && AnimekoMediaSourceCatalog.isSourceProvider(
                        selected.subjectIdentity.provider))
                    throw new java.io.IOException("selected source returned no playback route");
                if (!isCurrentSelection(selected))
                    throw new java.io.IOException("catalog episode selection changed");
                bt = activateBt(selected);
                if (bt != null) return bt;
                EpisodeBinding selectedDuringScan = authorizedSelection(selected);
                if (selectedDuringScan != null) return selectedDuringScan;
                if (playback == null || !isLocalProxyUrl(playback.playbackUrl)
                        || (playback.durationMs <= 0
                        && !CatalogPlaybackCapabilities.hasNativeResolver(
                                selected.subjectIdentity.provider))) {
                    throw new java.io.IOException("catalog returned invalid playback metadata");
                }
                List<PlaybackOption> variants = playbackOptions(playback);
                EpisodeBinding resolved = new EpisodeBinding(selected.syntheticId,
                        selected.routeToken, selected.subjectIdentity,
                        selected.episodeIdentity, selected.title, playback.playbackUrl,
                        playback.durationMs, playback.bytes, playback.format,
                        playback.sourceIndex,
                        true, "", "", playback.videoCodec, variants,
                        playback.selectorScanSkipped);
                cacheResolvedEpisode(resolved);
                EpisodeBinding routeBinding = applyRouteSourcePreference(resolved);
                AUTHORIZED_ROUTES.put(selected.routeToken, routeBinding);
                for (PlaybackOption option : variants)
                    AUTHORIZED_VARIANT_URLS.put(option.playbackUrl, resolved.forOption(option));
                String selectionMode = TEST_MEDIA_INDEX.containsKey(selected.routeToken)
                        ? "testOverride" : routePreference != null
                                ? "routeSourcePreference" : "providerDefault";
                log("mediaSourceResolved format=" + routeBinding.format + " durationMs="
                        + routeBinding.durationMs + " sourceKind=" + sourceKindForMedia(
                                routeBinding, routeBinding.mediaUrl)
                        + " sourceCount=" + playback.sourceCount
                        + " nativeOptions=" + variants.size()
                        + " videoCodec=" + playback.videoCodec + " selection="
                        + selectionMode
                        + " transport=isolatedProxy metadataOnlyIpc=true");
                NativeCatalogDetail.refreshDetailSourcePicker(selected.routeToken);
                if (routePreference == null && routeBinding.selectorScanSkipped
                        && AUTO_SOURCE_DISCOVERY_STARTED.add(selected.routeToken)) {
                    // Populate the detail source menu in the background so choosing a source
                    // remains one direct action instead of a separate "find sources" step.
                    scheduleAuthorizedSourceDiscovery(null, routeBinding, false);
                }
                return routeBinding;
            } catch (java.io.IOException sourceError) {
                if (!AnimekoMediaSourceCatalog.isSourceProvider(
                        selected.subjectIdentity.provider)
                        || requestSignal.isCanceled() || !isCurrentSelection(selected))
                    throw sourceError;
                log("mediaSourceRetry attempt=1 reason=source_resolution_failure");
                try {
                    Thread.sleep(800L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw sourceError;
                }
                if (requestSignal.isCanceled() || !isCurrentSelection(selected))
                    throw sourceError;
                CatalogProviderClient.ResolvedPlayback playback =
                        NativeCatalogDetail.resolvePlaybackForRoute(context,
                                selected.routeToken, selected.subjectIdentity,
                                selected.episodeIdentity, retryIndex, requestSignal);
                if (!isCurrentSelection(selected) || playback == null
                        || !isLocalProxyUrl(playback.playbackUrl)
                        || (playback.durationMs <= 0
                        && !CatalogPlaybackCapabilities.hasNativeResolver(
                                selected.subjectIdentity.provider))) {
                    throw new java.io.IOException("catalog retry returned invalid playback metadata");
                }
                EpisodeBinding resolved = new EpisodeBinding(selected.syntheticId,
                        selected.routeToken, selected.subjectIdentity,
                        selected.episodeIdentity, selected.title, playback.playbackUrl,
                        playback.durationMs, playback.bytes, playback.format,
                        playback.sourceIndex, true, "", "", playback.videoCodec,
                        playbackOptions(playback), playback.selectorScanSkipped);
                cacheResolvedEpisode(resolved);
                EpisodeBinding routeBinding = applyRouteSourcePreference(resolved);
                AUTHORIZED_ROUTES.put(selected.routeToken, routeBinding);
                for (PlaybackOption option : playbackOptions(playback))
                    AUTHORIZED_VARIANT_URLS.put(option.playbackUrl, resolved.forOption(option));
                log("mediaSourceResolvedAfterRetry format=" + routeBinding.format
                        + " durationMs=" + routeBinding.durationMs
                        + " sourceKind=" + sourceKindForMedia(routeBinding,
                                routeBinding.mediaUrl)
                        + " transport=isolatedProxy metadataOnlyIpc=true");
                NativeCatalogDetail.refreshDetailSourcePicker(selected.routeToken);
                return routeBinding;
            } finally {
                ACTIVE_MEDIA_RESOLUTIONS.remove(selected.routeToken, requestSignal);
            }
        }
    }

    private static boolean isCurrentSelection(EpisodeBinding selected) {
        if (selected == null || selected.syntheticId <= 0) return false;
        Long selectedId = SELECTED_EPISODES.get(selected.routeToken);
        EpisodeBinding registered = EPISODES.get(selected.syntheticId);
        return selectedId != null && selectedId.longValue() == selected.syntheticId
                && sameEpisodeBinding(registered, selected);
    }

    private static boolean sameEpisodeBinding(EpisodeBinding first, EpisodeBinding second) {
        return first != null && second != null && first.routeKey.equals(second.routeKey);
    }

    /**
     * Restore an earlier resolution for the currently selected episode. The single-slot
     * authorized route may have been cleared by an episode switch even though its per-episode
     * resolution and loopback proxy routes are still valid for this detail route.
     */
    private static EpisodeBinding cachedResolution(EpisodeBinding selected) {
        if (selected == null || selected.syntheticId <= 0) return null;
        Long selectedId = SELECTED_EPISODES.get(selected.routeToken);
        if (selectedId == null || selectedId.longValue() != selected.syntheticId
                || !sameEpisodeBinding(EPISODES.get(selected.syntheticId), selected)) return null;
        Map<CatalogIdentity, EpisodeBinding> routeCache =
                RESOLVED_EPISODE_CACHE.get(selected.routeToken);
        EpisodeBinding cached = routeCache == null
                ? null : routeCache.get(selected.episodeIdentity);
        if (cached == null || !cached.hasMedia()
                || !cached.subjectIdentity.equals(selected.subjectIdentity)) return null;
        EpisodeBinding routeBinding = applyRouteSourcePreference(cached);
        AUTHORIZED_ROUTES.put(selected.routeToken, routeBinding);
        for (PlaybackOption option : cached.variants)
            AUTHORIZED_VARIANT_URLS.put(option.playbackUrl, cached.forOption(option));
        log("mediaSourceCacheHit format=" + routeBinding.format + " nativeOptions="
                + cached.variants.size());
        return routeBinding;
    }

    /** What to call the source when no option identifies one, never a site that is not this route's. */
    private static String fallbackSourceName(String provider) {
        return io.github.luckylca.bilienhance.data.catalog.SourceLabelPolicy.fallback(provider);
    }

    private static EpisodeBinding applyRouteSourcePreference(EpisodeBinding resolved) {
        if (resolved == null || resolved.variants.isEmpty()
                || !"animeko".equals(resolved.subjectIdentity.provider)) return resolved;
        RouteSourcePreference preference = ROUTE_SOURCE_PREFERENCES.get(resolved.routeToken);
        if (preference == null) return resolved;
        for (PlaybackOption option : resolved.variants) {
            if (!preference.sourceKey.equals(option.sourceKey)) continue;
            ROUTE_SOURCE_SELECTIONS.put(resolved.routeToken,
                    new EpisodeSourceSelection(resolved.syntheticId, option.sourceIndex));
            return resolved.forOption(option);
        }
        ROUTE_SOURCE_SELECTIONS.remove(resolved.routeToken);
        log("detailSourceUnavailable episodeFallback=providerDefault");
        return resolved;
    }

    private static void cacheResolvedEpisode(EpisodeBinding resolved) {
        if (resolved == null || !resolved.hasMedia()) return;
        Map<CatalogIdentity, EpisodeBinding> routeCache = RESOLVED_EPISODE_CACHE
                .computeIfAbsent(resolved.routeToken, ignored -> new ConcurrentHashMap<>());
        Deque<CatalogIdentity> order = RESOLVED_EPISODE_ORDER
                .computeIfAbsent(resolved.routeToken, ignored -> new ArrayDeque<>());
        synchronized (order) {
            if (routeCache.put(resolved.episodeIdentity, resolved) == null)
                order.addLast(resolved.episodeIdentity);
            while (order.size() > MAX_CACHED_RESOLUTIONS_PER_ROUTE) {
                CatalogIdentity evicted = order.pollFirst();
                if (evicted == null) break;
                EpisodeBinding removed = routeCache.remove(evicted);
                if (removed != null) removeVariantUrls(removed);
            }
        }
    }

    private static void removeVariantUrls(EpisodeBinding binding) {
        for (PlaybackOption option : binding.variants)
            AUTHORIZED_VARIANT_URLS.remove(option.playbackUrl);
    }

    /** Resolve the selected episode off-thread as soon as it is chosen, not on player demand. */
    private static void scheduleEagerResolution(EpisodeBinding selected) {
        if (selected == null || !selected.canResolve()) return;
        try {
            EAGER_RESOLUTIONS.execute(() -> {
                try {
                    if (!isCurrentSelection(selected)) return;
                    if (authorizedSelection(selected) != null) return;
                    EpisodeBinding resolved = authorizedOrResolve(selected);
                    if (resolved != null) {
                        RESOLUTION_FAILURES.remove(selected.routeToken);
                        prepareNativeResume(resolved);
                        MAIN_HANDLER.postDelayed(() -> ensureAutomaticPlayback(resolved, 0), 1000L);
                    }
                } catch (Throwable error) {
                    log("mediaSourceEagerResolveFailed reason=" + resolveReason(error));
                    // Tell the user instead of leaving the official player buffering on a route
                    // the source cannot serve (for example an encrypted or dead HLS manifest).
                    if (isCurrentSelection(selected) && authorizedSelection(selected) == null
                            && !MANUAL_SOURCE_PENDING.containsKey(selected.routeToken)) {
                        RESOLUTION_FAILURES.put(selected.routeToken, resolveReason(error));
                        NativeCatalogDetail.refreshDetailSourcePicker(selected.routeToken);
                        postSourceDiscoveryToast(NativeCatalogDetail.applicationContext(),
                                "暂未找到可用线路，可打开数据源查看或重试");
                    }
                }
            });
        } catch (RuntimeException rejected) {
            // A shut-down or saturated executor must not break the selection path; the
            // official player request still resolves on demand.
        }
    }

    static void retryAutomaticPlayback(String routeToken) {
        Long id = SELECTED_EPISODES.get(routeToken);
        EpisodeBinding selected = id == null ? null : EPISODES.get(id);
        if (selected == null || authorizedSelection(selected) != null) return;
        RESOLUTION_FAILURES.remove(routeToken);
        scheduleEagerResolution(selected);
        NativeCatalogDetail.refreshDetailSourcePicker(routeToken);
    }

    static void manualSourceSelectionStarted(String routeToken) {
        MANUAL_SOURCE_PENDING.merge(routeToken, 1, Integer::sum);
    }

    static void manualSourceSelectionFinished(String routeToken) {
        MANUAL_SOURCE_PENDING.computeIfPresent(routeToken, (key, count) -> count <= 1 ? null : count - 1);
    }

    private static void ensureAutomaticPlayback(EpisodeBinding resolved, int attempt) {
        if (!FOREGROUND_LOCAL_ROUTES.contains(resolved.routeToken) || !isCurrentSelection(resolved)
                || authorizedSelection(resolved) != resolved) return;
        Object container = NativeCatalogDanmakuBridge.findPlayerContainerForRoute(resolved.routeToken);
        if (container == null) {
            if (attempt < 8) MAIN_HANDLER.postDelayed(() -> ensureAutomaticPlayback(resolved, attempt + 1), 250L);
            return;
        }
        try {
            EpisodeBinding existing = bridgeBinding(currentResource(container));
            if (sameEpisodeBinding(existing, resolved) && resolved.mediaUrl.equals(existing.mediaUrl)) return;
            if (existing != null && !resolved.routeToken.equals(existing.routeToken)) return;
            ClassLoader loader = container.getClass().getClassLoader();
            Object core = XposedHelpers.callMethod(container, "getPlayerCoreService");
            Object resource = NativePlayerExperiment.buildAuthorizedDirectResource(loader,
                    Collections.singletonList(new NativePlayerExperiment.AuthorizedDirectOption(
                            resolved.mediaUrl, resolved.format, resolved.durationMs, resolved.bytes,
                            resolved.title, "unknown", 64)));
            Object params = nativeMediaItemParams(container, core, resource, loader);
            String key = resolved.routeToken + "/" + resolved.episodeIdentity.key;
            XposedHelpers.callMethod(params, "setStartPosition", NATIVE_INITIAL_RESUME.getOrDefault(key, 0L));
            RESOURCE_BINDINGS.put(resource, resolved);
            XposedHelpers.callMethod(core, "setMediaResource", resource, true, params);
            XposedHelpers.callMethod(core, "resume");
            log("automaticDetailPlaybackStarted episode=" + resolved.episodeIdentity.remoteKey);
        } catch (Throwable unavailable) {
            log("automaticDetailPlaybackStartFailed type=" + rootCause(unavailable).getClass().getSimpleName());
        }
    }

    private static Object nativeMediaItemParams(Object container, Object core, Object resource, ClassLoader loader)
            throws Exception {
        try { return currentMediaItemParams(core, loader); }
        catch (Exception missing) {
            Class<?> helper = XposedHelpers.findClass("tv.danmaku.biliplayerv2.utils.MediaItemBuilderExtKt", loader);
            Object builder = XposedHelpers.callStaticMethod(helper, "getMediaItemParamsBuilder", container, resource);
            return XposedHelpers.callMethod(builder, "build");
        }
    }

    private static void prepareNativeResume(EpisodeBinding binding) {
        String key = binding.routeToken + "/" + binding.episodeIdentity.key;
        if (NATIVE_RESUME_INITIALIZED.contains(key) || applicationContext == null) return;
        long resume = 0L;
        try {
            resume = CatalogProviderClient.catalogProgress(applicationContext, binding.subjectIdentity,
                    binding.episodeIdentity, false, 0L);
            if (binding.durationMs > 0 && resume >= binding.durationMs - 1_000L) resume = 0L;
        } catch (java.io.IOException unavailable) { }
        if (NATIVE_RESUME_INITIALIZED.add(key)) {
            NATIVE_INITIAL_RESUME.put(key, resume);
            if (resume > 0) NATIVE_PENDING_RESUME.put(key, resume);
        }
    }

    /**
     * Bounded, content-free failure classification. Matches only constant message shapes the
     * module itself produces; anything else falls back to the exception class name.
     */
    private static String resolveReason(Throwable error) {
        Throwable root = rootCause(error);
        String message = root == null ? null : root.getMessage();
        String fallback = root == null ? "unknown" : root.getClass().getSimpleName();
        if (message == null) return fallback;
        if (message.contains("selection changed")) return "selection_changed";
        if (message.contains("request cancelled") || message.contains("batch cancelled"))
            return "cancelled";
        if (message.contains("invalid playback metadata")) return "invalid_metadata";
        if (message.contains("invalid native playback route")) return "invalid_route";
        java.util.regex.Matcher providerDetail = java.util.regex.Pattern
                .compile("catalog provider error: [A-Za-z0-9]+ \\(([a-z_]{1,48})\\)")
                .matcher(message);
        if (providerDetail.find()) return providerDetail.group(1);
        if (message.startsWith("catalog provider error:")) return "provider_error";
        if (message.startsWith("catalog IPC")) return "ipc_failed";
        if (message.startsWith("catalog request begin refused:")) return "begin_refused";
        return fallback;
    }

    private static boolean isPreferredSourceMissingForEpisode(Throwable error) {
        String reason = resolveReason(error);
        return "no_exact_media_match".equals(reason)
                || "no_range_capable_selector".equals(reason)
                || "no_range_capable_stream".equals(reason);
    }

    private static String mediaFormat(String address) {
        try {
            String path = URI.create(address).getPath();
            if (path == null) return null;
            String lower = path.toLowerCase(java.util.Locale.ROOT);
            if (lower.endsWith(".m3u8")) return "m3u8";
            if (lower.endsWith(".mp4") || lower.endsWith(".m4v")) return "mp4";
            return null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static boolean isLocalProxyUrl(String address) {
        return address != null && address.matches(
                "http://127\\.0\\.0\\.1:[0-9]{1,5}/[0-9a-f]{32}/"
                        + "(?:media\\.mp4|index\\.m3u8)");
    }

    private static EpisodeBinding authorizedSelection(EpisodeBinding selected) {
        if (selected == null || selected.syntheticId <= 0) return null;
        Long selectedId = SELECTED_EPISODES.get(selected.routeToken);
        if (selectedId == null || selectedId.longValue() != selected.syntheticId) return null;
        EpisodeBinding registered = EPISODES.get(selected.syntheticId);
        EpisodeBinding authorized = AUTHORIZED_ROUTES.get(selected.routeToken);
        if (!sameEpisodeBinding(registered, selected) || authorized == null || !authorized.hasMedia()
                || !registered.routeToken.equals(authorized.routeToken)
                || !registered.subjectIdentity.equals(authorized.subjectIdentity)
                || !registered.episodeIdentity.equals(authorized.episodeIdentity)) return null;
        return authorized.syntheticId == selected.syntheticId
                ? authorized : authorized.forSyntheticEpisode(selected.syntheticId);
    }

    private static List<PlaybackOption> playbackOptions(
            CatalogProviderClient.ResolvedPlayback playback) {
        ArrayList<CatalogProviderClient.PlaybackVariant> ordered = new ArrayList<>();
        for (CatalogProviderClient.PlaybackVariant option : playback.variants) {
            if (option.sourceIndex == playback.sourceIndex) ordered.add(option);
        }
        for (CatalogProviderClient.PlaybackVariant option : playback.variants) {
            if (option.sourceIndex != playback.sourceIndex) ordered.add(option);
        }
        // Keep the selected first source at the normal PGC default (720p, qn=64) so the
        // client's quality service does not silently replace it with the next variant.
        // The labels shown in the native panel identify sources; these qn values only provide
        // stable, distinct keys through the official quality-switch callback.
        int[] qualityCodes = {64, 32, 16, 6};
        ArrayList<PlaybackOption> result = new ArrayList<>();
        for (int index = 0; index < ordered.size() && index < qualityCodes.length; index++) {
            CatalogProviderClient.PlaybackVariant option = ordered.get(index);
            if (!isLocalProxyUrl(option.playbackUrl)) continue;
            result.add(new PlaybackOption(option.playbackUrl, option.format,
                    option.durationMs, option.bytes, option.sourceIndex, option.sourceKey,
                    option.sourceKind, option.videoCodec, option.displayLabel,
                    qualityCodes[index]));
        }
        return Collections.unmodifiableList(result);
    }

    private static List<PlaybackOption> orderedOptions(EpisodeBinding binding) {
        if (binding == null || binding.variants.size() < 2) return binding == null
                ? Collections.emptyList() : binding.variants;
        ArrayList<PlaybackOption> ordered = new ArrayList<>(binding.variants.size());
        for (PlaybackOption option : binding.variants) {
            if (option.playbackUrl.equals(binding.mediaUrl)) ordered.add(option);
        }
        for (PlaybackOption option : binding.variants) {
            if (!option.playbackUrl.equals(binding.mediaUrl)) ordered.add(option);
        }
        return ordered;
    }

    private static EpisodeBinding selectQualityVariant(EpisodeBinding binding, int quality) {
        if (binding == null || binding.variants.isEmpty()) return binding;
        EpisodeSourceSelection sourceSelection = ROUTE_SOURCE_SELECTIONS.get(binding.routeToken);
        Integer selectedSource = sourceSelection == null ? null
                : sourceSelection.sourceIndexFor(binding.syntheticId);
        if (selectedSource != null) {
            for (PlaybackOption option : binding.variants) {
                if (option.sourceIndex == selectedSource.intValue())
                    return binding.forOption(option);
            }
        }
        if (quality <= 0) return binding;
        for (PlaybackOption option : binding.variants) {
            if (option.nativeQuality == quality) return binding.forOption(option);
        }
        return binding;
    }

    private static int effectiveQuality(EpisodeBinding binding, int requestedQuality) {
        if (binding != null) {
            EpisodeSourceSelection sourceSelection =
                    ROUTE_SOURCE_SELECTIONS.get(binding.routeToken);
            Integer selectedSource = sourceSelection == null ? null
                    : sourceSelection.sourceIndexFor(binding.syntheticId);
            if (selectedSource != null) {
                for (PlaybackOption option : binding.variants) {
                    if (option.sourceIndex == selectedSource.intValue())
                        return option.nativeQuality;
                }
            }
        }
        if (requestedQuality > 0 && binding != null) {
            for (PlaybackOption option : binding.variants) {
                if (option.nativeQuality == requestedQuality) return requestedQuality;
            }
        }
        if (binding != null) {
            for (PlaybackOption option : binding.variants) {
                if (option.playbackUrl.equals(binding.mediaUrl)) return option.nativeQuality;
            }
        }
        return 80;
    }

    private static boolean isAuthorizedVariantOf(EpisodeBinding candidate,
                                                  EpisodeBinding authorized) {
        if (candidate == null || authorized == null || !candidate.hasMedia()
                || !candidate.routeToken.equals(authorized.routeToken)
                || !candidate.subjectIdentity.equals(authorized.subjectIdentity)
                || !candidate.episodeIdentity.equals(authorized.episodeIdentity)) return false;
        if (candidate.mediaUrl.equals(authorized.mediaUrl)
                && candidate.format.equals(authorized.format)) return true;
        for (PlaybackOption option : authorized.variants) {
            if (candidate.mediaUrl.equals(option.playbackUrl)
                    && candidate.format.equals(option.format)
                    && candidate.durationMs == option.durationMs) return true;
        }
        return false;
    }

    private static boolean isAuthorizedEpisodeMedia(EpisodeBinding binding) {
        if (binding == null || binding.syntheticId <= 0 || !binding.hasMedia()) return false;
        Long selectedId = SELECTED_EPISODES.get(binding.routeToken);
        EpisodeBinding registered = EPISODES.get(binding.syntheticId);
        EpisodeBinding authorized = AUTHORIZED_ROUTES.get(binding.routeToken);
        return selectedId != null && selectedId.longValue() == binding.syntheticId
                && registered != null
                && registered.subjectIdentity.equals(binding.subjectIdentity)
                && registered.episodeIdentity.equals(binding.episodeIdentity)
                && isAuthorizedVariantOf(binding, authorized);
    }

    private static boolean requestHasZeroMediaIds(Object request) {
        if (request == null) return false;
        try {
            Object vod = XposedHelpers.callMethod(request, "getVod");
            long aid = ((Number) XposedHelpers.callMethod(vod, "getAid")).longValue();
            long cid = ((Number) XposedHelpers.callMethod(vod, "getCid")).longValue();
            return aid == 0L && cid == 0L;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean installResolverHook(ClassLoader loader) {
        if (!RESOLVER_HOOKED.compareAndSet(false, true)) return true;
        try {
            Class<?> resolver = XposedHelpers.findClass(
                    "com.bilibili.app.gemini.base.resolver.GeminiCommonResolver$a", loader);
            Class<?> vodInfo = XposedHelpers.findClass(VOD_INFO, loader);
            Class<?> resource = XposedHelpers.findClass(MEDIA_RESOURCE, loader);
            Method target = null;
            for (Method method : resolver.getDeclaredMethods()) {
                Class<?>[] parameters = method.getParameterTypes();
                if ("d".equals(method.getName()) && parameters.length == 5
                        && parameters[0] == vodInfo && method.getReturnType() == resource) {
                    target = method;
                    break;
                }
            }
            if (target == null) throw new NoSuchMethodException("GeminiCommonResolver.a.d");
            XposedBridge.hookMethod(target, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    EpisodeBinding binding = VOD_INFO_BINDINGS.get(param.args[0]);
                    if (binding == null || !binding.hasMedia()) return;
                    try {
                        Object directResource;
                        if (binding.variants.size() > 1) {
                            ArrayList<NativePlayerExperiment.AuthorizedDirectOption> options =
                                    new ArrayList<>();
                            for (PlaybackOption option : orderedOptions(binding)) {
                                options.add(new NativePlayerExperiment.AuthorizedDirectOption(
                                        option.playbackUrl, option.format, option.durationMs,
                                        option.bytes, option.displayLabel, option.videoCodec,
                                        option.nativeQuality));
                            }
                            directResource = NativePlayerExperiment
                                    .buildAuthorizedDirectResource(loader, options);
                        } else {
                            directResource = NativePlayerExperiment.buildAuthorizedDirectResource(
                                    loader, binding.mediaUrl, binding.format, binding.durationMs,
                                    binding.bytes, binding.variants.isEmpty()
                                            ? "Third-party source stream"
                                            : binding.variants.get(0).displayLabel,
                                    binding.videoCodec);
                        }
                        RESOURCE_BINDINGS.put(directResource, binding);
                        NativeCatalogDanmakuBridge.onMediaResourceBound();
                        param.setResult(directResource);
                        log("officialMediaResourceAdapter applied format=" + binding.format
                                + " videoCodec=" + binding.videoCodec
                                + " hasByteLength=" + (binding.bytes > 0L)
                                + " nativeOptions=" + binding.variants.size());
                    } catch (Throwable error) {
                        log("officialMediaResourceAdapterFailed error="
                                + rootCause(error).getClass().getSimpleName());
                    }
                }
            });
            return true;
        } catch (Throwable error) {
            RESOLVER_HOOKED.set(false);
            log("resourceResolverHookUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
            return false;
        }
    }

    private static void installTransformerEvidenceHook(ClassLoader loader) {
        if (!TRANSFORMER_HOOKED.compareAndSet(false, true)) return;
        try {
            Class<?> resource = XposedHelpers.findClass(MEDIA_RESOURCE, loader);
            Class<?> params = XposedHelpers.findClass(
                    "tv.danmaku.videoplayer.coreV2.transformer.MediaItemParams", loader);
            Class<?> listener = XposedHelpers.findClass(
                    "tv.danmaku.videoplayer.coreV2.MediaItem$IStatusListener", loader);
            XposedHelpers.findAndHookMethod(
                    "tv.danmaku.videoplayer.coreV2.transformer.IjkMediaItemTransformer",
                    loader, "createMediaItem", resource, params, listener, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            EpisodeBinding binding = bridgeBinding(param.args[0]);
                            if (binding == null || !binding.hasMedia()) return;
                            String resumeKey = binding.routeToken + "/" + binding.episodeIdentity.key;
                            Long resume = NATIVE_PENDING_RESUME.remove(resumeKey);
                            if (resume != null && resume > 0 && isAuthorizedEpisodeMedia(binding)) {
                                XposedHelpers.callMethod(param.args[1], "setStartPosition", resume);
                                log("nativeStartPositionApplied episode=" + binding.episodeIdentity.remoteKey
                                        + " positionMs=" + resume);
                            }
                            param.setObjectExtra("bcf.previousTransformBinding",
                                    TRANSFORMING_EPISODE.get());
                            param.setObjectExtra("bcf.transformBindingSet", Boolean.TRUE);
                            TRANSFORMING_EPISODE.set(binding);
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (Boolean.TRUE.equals(param.getObjectExtra(
                                    "bcf.transformBindingSet"))) {
                                EpisodeBinding previous = (EpisodeBinding) param.getObjectExtra(
                                        "bcf.previousTransformBinding");
                                if (previous == null) TRANSFORMING_EPISODE.remove();
                                else TRANSFORMING_EPISODE.set(previous);
                            }
                            if (bridgeBinding(param.args[0]) == null) return;
                            Object item = param.getResult();
                            if (item != null) try {
                                CatalogMedia3Kernel.rememberStart(item, ((Number)
                                        XposedHelpers.callMethod(param.args[1], "getStartPosition")).longValue());
                            } catch (Throwable ignored) {}
                            log("officialIjkTransformerReturned item="
                                    + (item == null ? "null" : item.getClass().getName()));
                            showSourcePickerOnMainThread();
                        }
                    });
            installSourceRequestHooks(loader);
            installSeekbarBufferedFeed(loader);
            installBufferingSpeedHook(loader);
            installNativeSourcePickerHook(loader);
        } catch (Throwable error) {
            TRANSFORMER_HOOKED.set(false);
            log("transformerEvidenceHookUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    /** Reveal the client's own quality widget only for a bridge resource with real variants. */
    /** Keep source selection in the detail header, never in the video controls. */
    private static void installNativeSourcePickerHook(ClassLoader loader) {
        if (!SOURCE_PICKER_HOOKED.compareAndSet(false, true)) return;
        try {
            Class<?> widget = XposedHelpers.findClass(
                    "com.bilibili.bangumi.ui.page.detail.playerV2.widget.quality."
                            + "PGCPlayerQualitySwitchWidget", loader);
            XposedBridge.hookAllConstructors(widget, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    synchronized (QUALITY_WIDGETS) { QUALITY_WIDGETS.put(param.thisObject, true); }
                }
            });
            XposedHelpers.findAndHookMethod(widget, "l0", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object core = XposedHelpers.getObjectField(param.thisObject, "g");
                        Object resource = XposedHelpers.callMethod(core, "getMediaResource");
                        if (!isBridgeResource(resource)) return;
                        XposedHelpers.callMethod(param.thisObject, "setVisibility", View.GONE);
                        log("nativeSourcePickerHidden reason=detailHeader");
                    } catch (Throwable error) {
                        log("nativeSourcePickerHideFailed error="
                                + rootCause(error).getClass().getSimpleName());
                    }
                }
            });
            log("nativeSourcePickerHookInstalled target=detailHeader");
            installCatalogNativeFullscreenBridge(loader);
        } catch (Throwable error) {
            SOURCE_PICKER_HOOKED.set(false);
            log("nativeSourcePickerHookUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static void installCatalogNativeFullscreenBridge(ClassLoader loader) {
        if (!CATALOG_FULLSCREEN_HOOKED.compareAndSet(false, true)) return;
        try {
            Class<?> widget = XposedHelpers.findClass(
                    "com.bilibili.app.gemini.player.widget.story.GeminiPlayerFullscreenWidget",
                    loader);
            XposedBridge.hookAllConstructors(widget, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    synchronized (FULLSCREEN_WIDGETS) {
                        FULLSCREEN_WIDGETS.put(param.thisObject, true);
                    }
                }
            });
            XposedHelpers.findAndHookMethod(widget, "o", widget, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object fullscreenWidget = param.args[0];
                    try {
                        Object core = XposedHelpers.callMethod(fullscreenWidget,
                                "getPlayerCoreService");
                        Object resource = XposedHelpers.callMethod(core, "getMediaResource");
                        if (!isBridgeResource(resource)) return;
                        Object control = XposedHelpers.callMethod(fullscreenWidget,
                                "getControlContainerService");
                        Object delegate = XposedHelpers.callMethod(control,
                                "getScreenOrientationDelegate");
                        if (delegate == null) {
                            Class<?> delegateType = XposedHelpers.findClass(
                                    "tv.danmaku.biliplayerv2.service.ScreenOrientationDelegate",
                                    loader);
                            Object fallback = Proxy.newProxyInstance(loader,
                                    new Class<?>[]{delegateType}, (proxy, method, args) -> {
                                        if (method.getDeclaringClass() == Object.class)
                                            return objectMethod(proxy, method, args);
                                        if ("enterFullScreen".equals(method.getName())) {
                                            applyCatalogFullscreen(fullscreenWidget, control,
                                                    loader, true);
                                            return null;
                                        }
                                        return defaultValue(method.getReturnType());
                                    });
                            XposedHelpers.callMethod(control,
                                    "setScreenOrientationDelegate", fallback);
                            log("nativeFullscreenFallbackInstalled sourceOptions="
                                    + nativeSourceOptionCount(resource));
                        } else {
                            log("nativeFullscreenControlTapped officialDelegate=true");
                        }
                    } catch (Throwable error) {
                        log("nativeFullscreenFallbackUnavailable error="
                                + rootCause(error).getClass().getSimpleName());
                    }
                }
            });
            log("nativeCatalogFullscreenHookInstalled target=officialFullscreenWidget");
        } catch (Throwable error) {
            CATALOG_FULLSCREEN_HOOKED.set(false);
            log("nativeCatalogFullscreenHookUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static void applyCatalogFullscreen(Object widget, Object control,
            ClassLoader loader, boolean enterLandscape) {
        Activity activity = findActivity((Context) XposedHelpers.callMethod(widget, "getContext"));
        if (activity == null) {
            log("nativeFullscreenFallbackFailed reason=activityUnavailable");
            return;
        }
        Handler handler = new Handler(Looper.getMainLooper());
        handler.post(() -> {
            try {
                activity.setRequestedOrientation(enterLandscape
                        ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
                handler.postDelayed(() -> {
                    try {
                        Class<?> type = XposedHelpers.findClass(
                                "tv.danmaku.biliplayerv2.ControlContainerType", loader);
                        Object mode = XposedHelpers.callStaticMethod(type, "valueOf",
                                enterLandscape ? "LANDSCAPE_FULLSCREEN" : "HALF_SCREEN");
                        XposedHelpers.callMethod(control, "switchTo", mode);
                        XposedHelpers.callMethod(control, "show");
                        log("nativeFullscreenFallbackApplied mode="
                                + (enterLandscape ? "LANDSCAPE_FULLSCREEN" : "HALF_SCREEN"));
                    } catch (Throwable error) {
                        log("nativeFullscreenFallbackFailed error="
                                + rootCause(error).getClass().getSimpleName());
                    }
                }, 500L);
            } catch (Throwable error) {
                log("nativeFullscreenOrientationFailed error="
                        + rootCause(error).getClass().getSimpleName());
            }
        });
    }

    private static Activity findActivity(Context context) {
        Context current = context;
        for (int depth = 0; depth < 8 && current != null; depth++) {
            if (current instanceof Activity) return (Activity) current;
            if (!(current instanceof ContextWrapper)) return null;
            current = ((ContextWrapper) current).getBaseContext();
        }
        return null;
    }

    private static Object objectMethod(Object proxy, Method method, Object[] args) {
        String name = method.getName();
        if ("toString".equals(name)) return "BiliCacheFixNativeOrientationDelegate";
        if ("hashCode".equals(name)) return System.identityHashCode(proxy);
        if ("equals".equals(name))
            return args != null && args.length == 1 && proxy == args[0];
        return null;
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }

    private static void showSourcePickerOnMainThread() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            showSourcePickerOnMainThreadNow();
            return;
        }
        new Handler(Looper.getMainLooper()).postDelayed(
                NativeCatalogPlaybackBridge::showSourcePickerOnMainThreadNow, 250L);
    }

    static void showSourcePickerForAuthorizedResources() {
        showSourcePickerOnMainThread();
    }

    private static void showSourcePickerOnMainThreadNow() {
        ArrayList<Object> widgets;
        synchronized (QUALITY_WIDGETS) { widgets = new ArrayList<>(QUALITY_WIDGETS.keySet()); }
        for (Object widget : widgets) {
            if (widget == null) continue;
            try {
                Object core = XposedHelpers.getObjectField(widget, "g");
                Object resource = XposedHelpers.callMethod(core, "getMediaResource");
                if (isBridgeResource(resource))
                    XposedHelpers.callMethod(widget, "setVisibility", View.GONE);
            } catch (Throwable error) {
                log("nativeSourcePickerHideFailed error="
                        + rootCause(error).getClass().getSimpleName());
            }
        }
        for (String routeToken : FOREGROUND_LOCAL_ROUTES)
            NativeCatalogDetail.refreshDetailSourcePicker(routeToken);
    }

    private static boolean installSourcePickerButtonForRoot(Object container, View root) {
        try {
            if (!(root instanceof ViewGroup)) return false;
            Object resource = currentResource(container);
            EpisodeBinding binding = bridgeBinding(resource);
            if (!isAuthorizedEpisodeMedia(binding) || !hasSourcePickerChoices(binding)) return false;
            ViewGroup parent = (ViewGroup) root;
            View existing = findDirectSourcePickerButton(parent);
            if (existing instanceof TextView) {
                updateSourcePickerButton(container);
                return true;
            }
            if (!(parent instanceof FrameLayout) && !isConstraintLayout(parent)) {
                log("nativeSourcePickerRootSkipped root=" + parent.getClass().getName());
                return false;
            }
            Context context = root.getContext();
            int density = Math.max(1, Math.round(context.getResources()
                    .getDisplayMetrics().density));
            TextView button = new TextView(context);
            button.setTag("io.github.luckylca.bilienhance.source-picker");
            button.setTextColor(Color.WHITE);
            button.setTextSize(13.0f);
            button.setGravity(Gravity.CENTER);
            button.setPadding(10 * density, 0, 10 * density, 0);
            button.setMinWidth(68 * density);
            button.setFocusable(true);
            button.setClickable(true);
            button.setElevation(8 * density);
            GradientDrawable background = new GradientDrawable();
            background.setColor(0x99000000);
            background.setCornerRadius(6 * density);
            button.setBackground(background);
            String label = sourceButtonLabel(binding);
            button.setText(label);
            button.setContentDescription("切换第三方播放源，当前" + label);
            WeakReference<Object> containerRef = new WeakReference<>(container);
            button.setOnClickListener(view -> {
                Object target = containerRef.get();
                if (target != null) showAuthorizedSourceOptions(target, view);
            });
            ViewGroup.LayoutParams params;
            if (parent instanceof FrameLayout) {
                FrameLayout.LayoutParams frameParams = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, 40 * density,
                        Gravity.TOP | Gravity.END);
                frameParams.topMargin = 10 * density;
                frameParams.setMarginEnd(10 * density);
                params = frameParams;
            } else {
                params = constraintRootPickerLayoutParams(parent, 40 * density,
                        10 * density);
                if (params == null) {
                    log("nativeSourcePickerRootSkipped root=constraintParamsUnavailable");
                    return false;
                }
            }
            parent.addView(button, params);
            button.bringToFront();
            parent.requestLayout();
            parent.invalidate();
            log("nativeSourcePickerRootControlAdded options=" + binding.variants.size()
                    + " root=" + parent.getClass().getName());
            return true;
        } catch (Throwable error) {
            log("nativeSourcePickerRootControlFailed error="
                    + rootCause(error).getClass().getSimpleName());
            return false;
        }
    }

    private static boolean installSourcePickerButtonOnActivity(Object playerHost,
            View hostView, EpisodeBinding binding) {
        return installSourcePickerButtonOnActivity(playerHost,
                activityFrom(hostView.getContext()), binding);
    }

    private static boolean installSourcePickerButtonOnActivity(Object playerHost,
            Activity activity, EpisodeBinding binding) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return false;
        View decorView = activity.getWindow() == null ? null : activity.getWindow().getDecorView();
        if (!(decorView instanceof FrameLayout)) return false;
        FrameLayout decor = (FrameLayout) decorView;
        View existing = findDirectSourcePickerButton(decor);
        if (existing instanceof TextView) {
            String existingLabel = sourceButtonLabel(binding);
            ((TextView) existing).setText(existingLabel);
            existing.setContentDescription("切换第三方播放源，当前" + existingLabel);
            existing.setVisibility(View.VISIBLE);
            return true;
        }
        Context context = activity;
        int density = Math.max(1, Math.round(context.getResources()
                .getDisplayMetrics().density));
        TextView button = new TextView(context);
        button.setTag("io.github.luckylca.bilienhance.source-picker");
        button.setTextColor(Color.WHITE);
        button.setTextSize(13.0f);
        button.setGravity(Gravity.CENTER);
        button.setPadding(10 * density, 0, 10 * density, 0);
        button.setMinWidth(68 * density);
        button.setFocusable(true);
        button.setClickable(true);
        button.setElevation(12 * density);
        GradientDrawable background = new GradientDrawable();
        background.setColor(0x99000000);
        background.setCornerRadius(6 * density);
        button.setBackground(background);
        String label = sourceButtonLabel(binding);
        button.setText(label);
        button.setContentDescription("切换第三方播放源，当前" + label);
        WeakReference<Object> hostRef = new WeakReference<>(playerHost);
        button.setOnClickListener(view -> {
            Object target = hostRef.get();
            if (target != null) showAuthorizedSourceOptions(target, view);
        });
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, 40 * density,
                Gravity.TOP | Gravity.END);
        params.topMargin = 76 * density;
        params.setMarginEnd(10 * density);
        decor.addView(button, params);
        button.bringToFront();
        decor.requestLayout();
        decor.invalidate();
        log("nativeSourcePickerActivityOverlayAdded options=" + binding.variants.size());
        return true;
    }

    private static Activity activityFrom(Context context) {
        Context current = context;
        for (int depth = 0; depth < 12 && current != null; depth++) {
            if (current instanceof Activity) return (Activity) current;
            if (!(current instanceof ContextWrapper)) return null;
            Context next = ((ContextWrapper) current).getBaseContext();
            if (next == current) return null;
            current = next;
        }
        return null;
    }

    private static void scheduleSourcePickerButton(Object fullscreenWidget, int attempt) {
        if (fullscreenWidget == null || attempt > 16) return;
        Handler handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(() -> {
            if (!installSourcePickerButton(fullscreenWidget) && attempt < 16)
                scheduleSourcePickerButton(fullscreenWidget, attempt + 1);
        }, attempt == 0 ? 250L : 250L);
    }

    private static boolean installSourcePickerButton(Object fullscreenWidget) {
        try {
            if (!(fullscreenWidget instanceof View)) return false;
            Object core = XposedHelpers.callMethod(fullscreenWidget, "getPlayerCoreService");
            Object resource = XposedHelpers.callMethod(core, "getMediaResource");
            EpisodeBinding binding = bridgeBinding(resource);
            if (!hasSourcePickerChoices(binding)
                    || !isAuthorizedEpisodeMedia(binding)) return false;
            View anchor = (View) fullscreenWidget;
            if (installSourcePickerButtonOnActivity(fullscreenWidget, anchor, binding))
                return true;
            if (!(anchor.getParent() instanceof ViewGroup)) return false;
            ViewGroup parent = (ViewGroup) anchor.getParent();
            View existing = parent.findViewWithTag("io.github.luckylca.bilienhance.source-picker");
            if (existing instanceof TextView) {
                updateSourcePickerButton(fullscreenWidget);
                return true;
            }
            if (!(parent instanceof LinearLayout) && !(parent instanceof FrameLayout)
                    && !isConstraintLayout(parent)) {
                log("nativeSourcePickerControlSkipped parent="
                        + parent.getClass().getName());
                return false;
            }
            Context context = anchor.getContext();
            TextView button = new TextView(context);
            button.setTag("io.github.luckylca.bilienhance.source-picker");
            button.setTextColor(Color.WHITE);
            button.setTextSize(13.0f);
            button.setGravity(Gravity.CENTER);
            int density = Math.max(1, Math.round(context.getResources()
                    .getDisplayMetrics().density));
            button.setPadding(10 * density, 0, 10 * density, 0);
            button.setMinWidth(58 * density);
            button.setFocusable(true);
            button.setClickable(true);
            GradientDrawable background = new GradientDrawable();
            background.setColor(0x99000000);
            background.setCornerRadius(6 * density);
            button.setBackground(background);
            java.lang.ref.WeakReference<Object> widgetRef =
                    new java.lang.ref.WeakReference<>(fullscreenWidget);
            button.setOnClickListener(view -> {
                Object target = widgetRef.get();
                if (target != null) showAuthorizedSourceOptions(target, view);
            });
            String label = sourceButtonLabel(binding);
            button.setText(label);
            button.setContentDescription("切换第三方播放源，当前" + label);
            ViewGroup.LayoutParams params = sourcePickerLayoutParams(parent, anchor,
                    92 * density, 40 * density);
            if (params == null) return false;
            if (parent instanceof LinearLayout) {
                int index = parent.indexOfChild(anchor);
                parent.addView(button, index < 0 ? parent.getChildCount() : index + 1, params);
            } else {
                parent.addView(button, params);
            }
            button.bringToFront();
            parent.requestLayout();
            parent.invalidate();
            try {
                Object control = XposedHelpers.callMethod(fullscreenWidget,
                        "getControlContainerService");
                XposedHelpers.callMethod(control, "show");
                log("nativeSourcePickerOfficialControlsShown");
            } catch (Throwable error) {
                log("nativeSourcePickerShowControlsFailed error="
                        + rootCause(error).getClass().getSimpleName());
            }
            log("nativeSourcePickerControlAdded options=" + binding.variants.size()
                    + " parent=" + parent.getClass().getName());
            return true;
        } catch (Throwable error) {
            log("nativeSourcePickerControlFailed error="
                    + rootCause(error).getClass().getSimpleName());
            return false;
        }
    }

    private static ViewGroup.LayoutParams sourcePickerLayoutParams(ViewGroup parent,
            View anchor, int width, int height) {
        ViewGroup.LayoutParams current = anchor.getLayoutParams();
        int currentHeight = current != null && current.height > 0 ? current.height : height;
        if (parent instanceof LinearLayout) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(width, currentHeight);
            params.gravity = Gravity.CENTER_VERTICAL;
            params.leftMargin = Math.max(4, Math.round(anchor.getResources()
                    .getDisplayMetrics().density * 4));
            params.rightMargin = params.leftMargin;
            return params;
        }
        if (isConstraintLayout(parent)) {
            if (anchor.getId() == View.NO_ID) return null;
            try {
                ClassLoader loader = parent.getClass().getClassLoader();
                Class<?> paramsType = XposedHelpers.findClass(
                        "androidx.constraintlayout.widget.ConstraintLayout$LayoutParams", loader);
                Object params = XposedHelpers.newInstance(paramsType, width, currentHeight);
                XposedHelpers.setIntField(params, "endToStart", anchor.getId());
                XposedHelpers.setIntField(params, "topToTop", anchor.getId());
                XposedHelpers.setIntField(params, "bottomToBottom", anchor.getId());
                XposedHelpers.callMethod(params, "setMarginEnd", Math.max(4,
                        Math.round(anchor.getResources().getDisplayMetrics().density * 6)));
                return (ViewGroup.LayoutParams) params;
            } catch (Throwable ignored) {
                return null;
            }
        }
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(width, currentHeight);
        if (current instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams anchorParams = (FrameLayout.LayoutParams) current;
            params.gravity = anchorParams.gravity;
            params.topMargin = anchorParams.topMargin;
            params.bottomMargin = anchorParams.bottomMargin;
            params.leftMargin = anchorParams.leftMargin;
            params.rightMargin = anchorParams.rightMargin;
            if ((params.gravity & Gravity.RIGHT) == Gravity.RIGHT
                    || (params.gravity & Gravity.END) == Gravity.END) {
                params.rightMargin += width + Math.round(anchor.getResources()
                        .getDisplayMetrics().density * 6);
            } else if ((params.gravity & Gravity.LEFT) == Gravity.LEFT
                    || (params.gravity & Gravity.START) == Gravity.START) {
                params.leftMargin += width + Math.round(anchor.getResources()
                        .getDisplayMetrics().density * 6);
            } else {
                params.gravity = Gravity.TOP | Gravity.END;
                params.rightMargin = width + Math.round(anchor.getResources()
                        .getDisplayMetrics().density * 6);
            }
        } else {
            params.gravity = Gravity.TOP | Gravity.END;
            params.rightMargin = width + Math.round(anchor.getResources()
                    .getDisplayMetrics().density * 6);
        }
        return params;
    }

    private static boolean isConstraintLayout(ViewGroup parent) {
        if (parent == null) return false;
        try {
            Class<?> type = Class.forName("androidx.constraintlayout.widget.ConstraintLayout",
                    false, parent.getClass().getClassLoader());
            return type.isInstance(parent);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static ViewGroup.LayoutParams constraintRootPickerLayoutParams(ViewGroup parent,
            int height, int margin) {
        try {
            Class<?> paramsType = XposedHelpers.findClass(
                    "androidx.constraintlayout.widget.ConstraintLayout$LayoutParams",
                    parent.getClass().getClassLoader());
            Object params = XposedHelpers.newInstance(paramsType,
                    ViewGroup.LayoutParams.WRAP_CONTENT, height);
            XposedHelpers.setIntField(params, "topToTop", 0);
            XposedHelpers.setIntField(params, "endToEnd", 0);
            XposedHelpers.setIntField(params, "topMargin", margin);
            XposedHelpers.callMethod(params, "setMarginEnd", margin);
            return (ViewGroup.LayoutParams) params;
        } catch (Throwable error) {
            log("nativeSourcePickerConstraintParamsFailed error="
                    + rootCause(error).getClass().getSimpleName());
            return null;
        }
    }

    private static View findDirectSourcePickerButton(ViewGroup parent) {
        for (int index = 0; index < parent.getChildCount(); index++) {
            View child = parent.getChildAt(index);
            if ("io.github.luckylca.bilienhance.source-picker".equals(child.getTag())) return child;
        }
        return null;
    }

    private static void updateSourcePickerButton(Object playerHost) {
        try {
            View button = findSourcePickerButton(playerHost);
            if (button != null) button.setVisibility(View.GONE);
            EpisodeBinding binding = bridgeBinding(currentResource(playerHost));
            if (binding != null)
                NativeCatalogDetail.refreshDetailSourcePicker(binding.routeToken);
        } catch (Throwable error) {
            log("nativeSourcePickerControlRefreshFailed error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static View findSourcePickerButton(Object playerHost) {
        if (playerHost instanceof View) {
            View anchor = (View) playerHost;
            if (anchor.getParent() instanceof ViewGroup) {
                View button = ((ViewGroup) anchor.getParent())
                        .findViewWithTag("io.github.luckylca.bilienhance.source-picker");
                if (button != null) return button;
            }
            Activity activity = activityFrom(anchor.getContext());
            View decorView = activity == null || activity.getWindow() == null ? null
                    : activity.getWindow().getDecorView();
            if (decorView instanceof ViewGroup) {
                View direct = findDirectSourcePickerButton((ViewGroup) decorView);
                if (direct != null) return direct;
            }
        }
        WeakReference<View> rootRef;
        synchronized (PLAYER_CONTAINER_ROOTS) {
            rootRef = PLAYER_CONTAINER_ROOTS.get(playerHost);
        }
        View root = rootRef == null ? null : rootRef.get();
        if (root instanceof ViewGroup) {
            View direct = findDirectSourcePickerButton((ViewGroup) root);
            if (direct != null) return direct;
            View nested = ((ViewGroup) root)
                    .findViewWithTag("io.github.luckylca.bilienhance.source-picker");
            if (nested != null) return nested;
        }
        if (playerHost != null) try {
            EpisodeBinding binding = bridgeBinding(currentResource(playerHost));
            Activity activity = binding == null ? null
                    : NativeCatalogDetail.foregroundLocalActivity(binding.routeToken);
            View decor = activity == null || activity.getWindow() == null ? null
                    : activity.getWindow().getDecorView();
            if (decor instanceof ViewGroup)
                return findDirectSourcePickerButton((ViewGroup) decor);
        } catch (Throwable ignored) {
            // A stale player host is ignored; the current marked route may recreate its button.
        }
        return null;
    }

    private static String sourceButtonLabel(EpisodeBinding binding) {
        if ("animeko".equals(binding.subjectIdentity.provider)) return "播放源 ▾";
        return "源 " + ("m3u8".equals(binding.format) ? "HLS" : "MP4") + " ▾";
    }

    private static boolean hasSourcePickerChoices(EpisodeBinding binding) {
        return binding != null && (binding.variants.size() >= 2
                || "animeko".equals(binding.subjectIdentity.provider)
                || (binding.selectorScanSkipped && !binding.variants.isEmpty()));
    }

    private static void showAuthorizedSourceOptions(Object fullscreenWidget, View anchor) {
        EpisodeBinding fallbackBinding = null;
        try {
            Object resource = currentResource(fullscreenWidget);
            EpisodeBinding binding = bridgeBinding(resource);
            fallbackBinding = binding;
            if (!isAuthorizedEpisodeMedia(binding) || !hasSourcePickerChoices(binding)) return;
            Activity activity = activityFrom(anchor.getContext());
            if (activity != null && "animeko".equals(binding.subjectIdentity.provider)) {
                NativeCatalogSourcePicker.show(activity, binding.routeToken);
                return;
            }
            Context popupContext = activity == null ? anchor.getContext() : activity;
            PopupMenu menu = new PopupMenu(popupContext, anchor);
            HashMap<Integer, PlaybackOption> options = new HashMap<>();
            int itemId = 1;
            for (PlaybackOption option : binding.variants) {
                String formatLabel = "m3u8".equals(option.format) ? "HLS" : "MP4";
                String label = shortSourceLabel(option.displayLabel) + " · " + formatLabel;
                menu.getMenu().add(0, itemId, itemId - 1, label);
                options.put(itemId++, option);
            }
            final int discoverSourcesItemId = 0x00fffffe;
            if (binding.selectorScanSkipped
                    && "animeko".equals(binding.subjectIdentity.provider)) {
                menu.getMenu().add(0, discoverSourcesItemId, Integer.MAX_VALUE,
                        "查找其他 Animeko 内置源…");
            }
            java.lang.ref.WeakReference<Object> widgetRef =
                    new java.lang.ref.WeakReference<>(fullscreenWidget);
            menu.setOnMenuItemClickListener(item -> {
                Object target = widgetRef.get();
                if (item.getItemId() == discoverSourcesItemId) {
                    if (target != null)
                        scheduleAuthorizedSourceDiscovery(target, binding);
                    return true;
                }
                PlaybackOption option = options.get(item.getItemId());
                if (target == null || option == null) return true;
                log("nativeSourcePickerOptionSelected format=" + option.format
                        + " sourceIndex=" + option.sourceIndex
                        + " quality=" + option.nativeQuality);
                requestOfficialQualitySwitch(target, binding, option);
                return true;
            });
            menu.show();
            log("nativeSourcePickerMenuShown options=" + options.size());
        } catch (Throwable error) {
            log("nativeSourcePickerMenuFailed error="
                    + rootCause(error).getClass().getSimpleName());
            showAuthorizedSourceDialog(fullscreenWidget, anchor, fallbackBinding);
        }
    }

    private static void showAuthorizedSourceDialog(Object fullscreenWidget, View anchor,
            EpisodeBinding binding) {
        try {
            if (!isAuthorizedEpisodeMedia(binding) || !hasSourcePickerChoices(binding)) return;
            Activity activity = activityFrom(anchor.getContext());
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
            if ("animeko".equals(binding.subjectIdentity.provider)) {
                NativeCatalogSourcePicker.show(activity, binding.routeToken);
                return;
            }
            ArrayList<PlaybackOption> options = new ArrayList<>(binding.variants);
            ArrayList<String> labels = new ArrayList<>();
            for (PlaybackOption option : options) {
                String formatLabel = "m3u8".equals(option.format) ? "HLS" : "MP4";
                labels.add(shortSourceLabel(option.displayLabel) + " · " + formatLabel);
            }
            if (binding.selectorScanSkipped
                    && "animeko".equals(binding.subjectIdentity.provider))
                labels.add("查找其他 Animeko 内置源…");
            String[] items = labels.toArray(new String[0]);
            java.lang.ref.WeakReference<Object> widgetRef =
                    new java.lang.ref.WeakReference<>(fullscreenWidget);
            new AlertDialog.Builder(activity)
                    .setTitle("切换第三方播放源")
                    .setItems(items, (dialog, which) -> {
                        Object target = widgetRef.get();
                        if (which < 0 || which >= items.length) return;
                        if (which == options.size() && items.length > options.size()) {
                            if (target != null)
                                scheduleAuthorizedSourceDiscovery(target, binding);
                            return;
                        }
                        PlaybackOption option = options.get(which);
                        if (target == null) return;
                        log("nativeSourcePickerOptionSelected format=" + option.format
                                + " sourceIndex=" + option.sourceIndex
                                + " quality=" + option.nativeQuality);
                        requestOfficialQualitySwitch(target, binding, option);
                    })
                    .show();
            log("nativeSourcePickerDialogShown options=" + options.size());
        } catch (Throwable error) {
            log("nativeSourcePickerDialogFailed error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    /** Discover pinned Animeko CSS1 alternatives off the UI and first-frame request paths. */
    private static void scheduleAuthorizedSourceDiscovery(Object playerHost,
            EpisodeBinding binding) {
        scheduleAuthorizedSourceDiscovery(playerHost, binding, true);
    }

    private static void scheduleAuthorizedSourceDiscovery(Object playerHost,
            EpisodeBinding binding, boolean notifyUser) {
        if (binding == null || !binding.selectorScanSkipped
                || !"animeko".equals(binding.subjectIdentity.provider)
                || !"animeko".equals(binding.episodeIdentity.provider)
                || !"subject".equals(binding.subjectIdentity.kind)
                || !"episode".equals(binding.episodeIdentity.kind)) return;
        Context context = applicationContext;
        if (context == null) return;
        String routeToken = binding.routeToken;
        CancellationSignal signal = new CancellationSignal();
        if (ACTIVE_SOURCE_DISCOVERIES.putIfAbsent(routeToken, signal) != null) {
            if (notifyUser) postSourceDiscoveryToast(context, "正在查找其他线路，请稍候");
            return;
        }
        WeakReference<Object> hostRef = new WeakReference<>(playerHost);
        if (notifyUser)
            postSourceDiscoveryToast(context, "正在后台查找其他 Animeko 内置源，当前播放继续");
        try {
            SOURCE_DISCOVERY.execute(() -> {
                try {
                    EpisodeBinding selected = EPISODES.get(binding.syntheticId);
                    if (!isCurrentSelection(selected)
                            || !routeToken.equals(selected.routeToken)
                            || !selected.episodeIdentity.equals(binding.episodeIdentity)) return;
                    CatalogProviderClient.ResolvedPlayback discovered =
                            CatalogProviderClient.resolveAnimekoNativePlayback(context,
                                    binding.subjectIdentity, binding.episodeIdentity,
                                    CatalogProviderClient.MEDIA_INDEX_FIRST_WEB_SELECTOR,
                                    signal);
                    if (discovered.webSelectorStreamCount <= 0)
                        throw new java.io.IOException("no exact CSS1 selector source found");
                    if (!isCurrentSelection(selected) || signal.isCanceled()) return;
                    EpisodeBinding enriched = mergeDiscoveredSourceOptions(selected, discovered);
                    if (enriched == null || !isCurrentSelection(selected)
                            || signal.isCanceled()) return;
                    cacheResolvedEpisode(enriched);
                    for (PlaybackOption option : enriched.variants)
                        AUTHORIZED_VARIANT_URLS.put(option.playbackUrl,
                                enriched.forOption(option));
                    log("nativeSourceDiscoveryComplete totalOptions="
                            + enriched.variants.size());
                    Handler main = new Handler(Looper.getMainLooper());
                    main.post(() -> {
                        Object host = hostRef.get();
                        if (host != null) updateSourcePickerButton(host);
                        NativeCatalogDetail.refreshDetailSourcePicker(routeToken);
                        if (notifyUser)
                            postSourceDiscoveryToast(context, "已找到其他播放源，可在剧集列表上方选择");
                    });
                } catch (Throwable error) {
                    if (signal.isCanceled()) {
                        log("nativeSourceDiscoveryCancelled reason=routeChanged");
                        return;
                    }
                    log("nativeSourceDiscoveryFailed error="
                            + rootCause(error).getClass().getSimpleName());
                    if (notifyUser) postSourceDiscoveryToast(context, "没有找到可用的其他线路");
                } finally {
                    ACTIVE_SOURCE_DISCOVERIES.remove(routeToken, signal);
                }
            });
        } catch (RuntimeException rejected) {
            ACTIVE_SOURCE_DISCOVERIES.remove(routeToken, signal);
            log("nativeSourceDiscoveryFailed error=ExecutorRejected");
            if (notifyUser) postSourceDiscoveryToast(context, "线路查找暂时不可用");
        }
    }

    private static EpisodeBinding mergeSourceOptions(EpisodeBinding active,
            CatalogProviderClient.ResolvedPlayback discovered) {
        ArrayList<PlaybackOption> candidates = new ArrayList<>();
        HashSet<String> urls = new HashSet<>();
        for (PlaybackOption option : active.variants)
            if (isLocalProxyUrl(option.playbackUrl) && urls.add(option.playbackUrl))
                candidates.add(option);
        for (PlaybackOption option : playbackOptions(discovered)) {
            // EpisodeBinding.forOption marks every option as a local-proxy route, so a URL that
            // does not point back at :catalog must never enter the merged list.
            if (isLocalProxyUrl(option.playbackUrl) && "web-selector".equals(option.sourceKind)
                    && urls.add(option.playbackUrl)) candidates.add(option);
        }
        ArrayList<PlaybackOption> ordered = new ArrayList<>();
        for (PlaybackOption option : candidates)
            if (option.playbackUrl.equals(active.mediaUrl)) ordered.add(option);
        for (PlaybackOption option : candidates)
            if (!option.playbackUrl.equals(active.mediaUrl)) ordered.add(option);
        // Preserve each option's own provider source index and native quality code. Renumbering
        // them here used to overwrite the index that ROUTE_SOURCE_SELECTIONS keys the user's
        // chosen source by, so a completed background discovery could silently move playback to
        // a different source than the one the user picked.
        ArrayList<PlaybackOption> merged = new ArrayList<>(ordered);
        if (merged.isEmpty()) return active;
        PlaybackOption selected = merged.get(0);
        return new EpisodeBinding(active.syntheticId, active.routeToken,
                active.subjectIdentity, active.episodeIdentity, active.title,
                selected.playbackUrl, selected.durationMs, selected.bytes, selected.format,
                selected.sourceIndex, active.localProxy, active.userAgent, active.referer,
                selected.videoCodec,
                merged, false);
    }

    /**
     * Publish discovered routes only if the selected episode's active binding is still the
     * version we merged against. A user source switch can race with the background CSS1 scan;
     * retry against its newer binding so discovery cannot roll the chosen source back.
     */
    private static EpisodeBinding mergeDiscoveredSourceOptions(EpisodeBinding selected,
            CatalogProviderClient.ResolvedPlayback discovered) throws java.io.IOException {
        for (int attempt = 0; attempt < 4; attempt++) {
            if (!isCurrentSelection(selected)) return null;
            EpisodeBinding active = AUTHORIZED_ROUTES.get(selected.routeToken);
            if (active == null || active.syntheticId != selected.syntheticId
                    || !active.episodeIdentity.equals(selected.episodeIdentity)
                    || !active.subjectIdentity.equals(selected.subjectIdentity)) return null;
            EpisodeBinding enriched = mergeSourceOptions(active, discovered);
            if (enriched.variants.size() <= active.variants.size())
                throw new java.io.IOException("no additional playable source found");
            if (AUTHORIZED_ROUTES.replace(selected.routeToken, active, enriched))
                return enriched;
        }
        throw new java.io.IOException("source selection changed during discovery");
    }

    private static void postSourceDiscoveryToast(Context context, String message) {
        Handler main = new Handler(Looper.getMainLooper());
        main.post(() -> Toast.makeText(context, message, Toast.LENGTH_SHORT).show());
    }

    private static Object currentResource(Object fullscreenWidget) {
        Object core = XposedHelpers.callMethod(fullscreenWidget, "getPlayerCoreService");
        return XposedHelpers.callMethod(core, "getMediaResource");
    }

    /** Request a source change through the official player core for the exact active episode. */
    private static void requestOfficialQualitySwitch(Object fullscreenWidget,
            EpisodeBinding expected, PlaybackOption option) {
        String stage = "validate";
        String changedRoute = null;
        EpisodeSourceSelection previousSourceSelection = null;
        EpisodeBinding previousAuthorizedBinding = null;
        try {
            Object resource = currentResource(fullscreenWidget);
            EpisodeBinding current = bridgeBinding(resource);
            if (!isAuthorizedEpisodeMedia(current)
                    || !expected.routeToken.equals(current.routeToken)
                    || !expected.episodeIdentity.equals(current.episodeIdentity)
                    || !containsAuthorizedOption(current, option)) {
                log("nativeSourceSwitchDenied reason=selectionChanged");
                return;
            }
            stage = "resolve-core";
            Object core = XposedHelpers.callMethod(fullscreenWidget, "getPlayerCoreService");
            stage = "check-quality-support";
            Object support = XposedHelpers.callMethod(core, "supportQuality",
                    option.nativeQuality);
            changedRoute = current.routeToken;
            previousSourceSelection = ROUTE_SOURCE_SELECTIONS.put(current.routeToken,
                    new EpisodeSourceSelection(current.syntheticId, option.sourceIndex));
            ROUTE_SOURCE_PREFERENCES.put(current.routeToken,
                    new RouteSourcePreference(option.sourceKey, option.sourceKind,
                            sourceOnlyLabel(option.displayLabel)));
            previousAuthorizedBinding = AUTHORIZED_ROUTES.put(
                    current.routeToken, current.forOption(option));
            if (Boolean.TRUE.equals(support)) {
                stage = "invoke-official-core-switch";
                XposedHelpers.callMethod(core, "switchQuality", option.nativeQuality);
            } else {
                stage = "build-official-source-resource";
                ArrayList<NativePlayerExperiment.AuthorizedDirectOption> directOptions =
                        new ArrayList<>(1);
                directOptions.add(new NativePlayerExperiment.AuthorizedDirectOption(
                        option.playbackUrl, option.format, option.durationMs, option.bytes,
                        option.displayLabel, option.videoCodec, option.nativeQuality));
                Object replacement = NativePlayerExperiment.buildAuthorizedDirectResource(
                        fullscreenWidget.getClass().getClassLoader(), directOptions);
                EpisodeBinding replacementBinding = current.forOption(option);
                RESOURCE_BINDINGS.put(replacement, replacementBinding);
                stage = "read-official-current-item-params";
                Object itemParams = currentMediaItemParams(core, fullscreenWidget
                        .getClass().getClassLoader());
                long positionMs = Math.max(0L, ((Number) XposedHelpers.callMethod(core,
                        "getCurrentPosition")).longValue());
                int playerState = ((Number) XposedHelpers.callMethod(core, "getState"))
                        .intValue();
                long currentDurationMs = current.durationMs > 0L
                        ? current.durationMs : option.durationMs;
                boolean reachedEnd = currentDurationMs > 0L
                        && positionMs >= Math.max(0L, currentDurationMs - 1_000L);
                if (reachedEnd) positionMs = 0L;
                XposedHelpers.callMethod(itemParams, "setStartPosition", positionMs);
                // At a completed/near-completed stale position, switching source should
                // restart the selected third-party episode. Otherwise preserve the user's
                // active/paused state exactly as reported by the official player core.
                boolean resumeAfterSwitch = playerState == 4 || reachedEnd;
                stage = "invoke-official-core-resource-replacement";
                XposedHelpers.callMethod(core, "setMediaResource", replacement,
                        resumeAfterSwitch, itemParams);
                log("nativeSourceSwitchCoreResourceApplied format=" + option.format
                        + " sourceIndex=" + option.sourceIndex
                        + " resumeAfterSwitch=" + resumeAfterSwitch
                        + " restartedAfterEnd=" + reachedEnd
                        + " positionMs=" + positionMs);
            }
            log("nativeSourceSwitchRequested format=" + option.format + " sourceIndex="
                    + option.sourceIndex + " quality=" + option.nativeQuality
                    + " path=" + (Boolean.TRUE.equals(support) ? "officialQuality" : "officialCoreResource")
                    + " service=" + core.getClass().getName());
            Handler handler = new Handler(Looper.getMainLooper());
            java.lang.ref.WeakReference<Object> widgetRef =
                    new java.lang.ref.WeakReference<>(fullscreenWidget);
            handler.postDelayed(() -> {
                Object target = widgetRef.get();
                if (target == null) return;
                updateSourcePickerButton(target);
                try {
                    EpisodeBinding selected = bridgeBinding(currentResource(target));
                    if (isAuthorizedEpisodeMedia(selected))
                        log("nativeSourceSwitchObserved format=" + selected.format
                                + " sourceIndex=" + selected.sourceIndex);
                } catch (Throwable error) {
                    log("nativeSourceSwitchObserveFailed error="
                            + rootCause(error).getClass().getSimpleName());
                }
            }, 1200L);
        } catch (Throwable error) {
            if (changedRoute != null) {
                if (previousSourceSelection == null) ROUTE_SOURCE_SELECTIONS.remove(changedRoute);
                else ROUTE_SOURCE_SELECTIONS.put(changedRoute, previousSourceSelection);
                if (previousAuthorizedBinding == null) AUTHORIZED_ROUTES.remove(changedRoute);
                else AUTHORIZED_ROUTES.put(changedRoute, previousAuthorizedBinding);
            }
            log("nativeSourceSwitchFailed stage=" + stage + " error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    /** Resolve the current official IJK parameter object by its exact framework type. */
    private static Object currentMediaItemParams(Object core, ClassLoader loader)
            throws Exception {
        Class<?> paramsType = XposedHelpers.findClass(
                "tv.danmaku.videoplayer.coreV2.transformer.MediaItemParams", loader);
        Class<?> coreType = XposedHelpers.findClass(
                "tv.danmaku.biliplayerv2.service.IPlayerCoreService", loader);
        Object found = findCurrentMediaItemParams(core, paramsType, coreType, 0,
                new IdentityHashMap<>());
        if (found == null) throw new IllegalStateException("official media item params unavailable");
        return found;
    }

    /** Theseus wraps the official core service; follow only exact core-service typed fields. */
    private static Object findCurrentMediaItemParams(Object candidate, Class<?> paramsType,
            Class<?> coreType, int depth, IdentityHashMap<Object, Boolean> visited)
            throws Exception {
        if (candidate == null || depth > 3 || visited.put(candidate, Boolean.TRUE) != null)
            return null;
        Object params = null;
        Object delegate = null;
        for (Class<?> type = candidate.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                Class<?> fieldType = field.getType();
                if (fieldType != paramsType && fieldType != coreType) continue;
                field.setAccessible(true);
                Object value = field.get(candidate);
                if (fieldType == paramsType) {
                    if (params != null)
                        throw new IllegalStateException(
                                "multiple official media item params fields");
                    params = value;
                } else if (value != candidate) {
                    if (delegate != null && delegate != value)
                        throw new IllegalStateException("multiple official core delegates");
                    delegate = value;
                }
            }
        }
        if (params != null) return params;
        return findCurrentMediaItemParams(delegate, paramsType, coreType, depth + 1, visited);
    }

    private static String shortSourceLabel(String value) {
        if (value == null || value.trim().isEmpty()) return "Animeko";
        String label = value.trim();
        return label.length() <= 24 ? label : label.substring(0, 23) + "…";
    }

    private static String sourceOnlyLabel(String displayLabel) {
        if (displayLabel == null) return "Animeko";
        String label = displayLabel.trim();
        if (label.endsWith(" · MP4")) label = label.substring(0, label.length() - 6).trim();
        else if (label.endsWith(" · HLS"))
            label = label.substring(0, label.length() - 6).trim();
        return shortSourceLabel(label);
    }

    private static PlaybackOption optionForMedia(EpisodeBinding binding, String mediaUrl) {
        if (binding == null || mediaUrl == null) return null;
        for (PlaybackOption option : binding.variants)
            if (mediaUrl.equals(option.playbackUrl)) return option;
        return null;
    }

    private static String sourceKindForMedia(EpisodeBinding binding, String mediaUrl) {
        PlaybackOption option = optionForMedia(binding, mediaUrl);
        return option == null ? "unknown" : option.sourceKind;
    }

    private static boolean containsAuthorizedOption(EpisodeBinding binding,
            PlaybackOption candidate) {
        if (binding == null || candidate == null) return false;
        for (PlaybackOption option : binding.variants) {
            if (option.nativeQuality == candidate.nativeQuality
                    && option.sourceIndex == candidate.sourceIndex
                    && option.sourceKey.equals(candidate.sourceKey)
                    && option.format.equals(candidate.format)
                    && option.playbackUrl.equals(candidate.playbackUrl)) return true;
        }
        return false;
    }

    private static String sourceDisplayLabel(EpisodeBinding binding) {
        for (PlaybackOption option : binding.variants) {
            if (option.playbackUrl.equals(binding.mediaUrl)) return option.displayLabel;
        }
        return null;
    }

    /**
     * Copy only the pinned source's non-credential request headers into the official per-item
     * IJK config. The exact current-client fields and method were verified from 8.98.0 DEX.
     */
    /** Delivered media duration of the authorized route, refreshed once per second. */
    private static final java.util.concurrent.atomic.AtomicLong PROXY_BYTES_PER_SECOND =
            new java.util.concurrent.atomic.AtomicLong();
    private static volatile java.lang.ref.WeakReference<android.widget.TextView> BUFFERING_BADGE;
    /** The badge view the player actually displays, held strongly while it is on screen. */
    private static volatile android.widget.TextView DISPLAYED_BADGE;
    /** Guards the push against re-entering the setText hook that would rewrite its own write back. */
    private static final ThreadLocal<Boolean> BADGE_WRITING = new ThreadLocal<>();
    private static final android.os.Handler MAIN_HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private static final java.util.concurrent.atomic.AtomicInteger POLL_TICKS =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger BUFFERING_TEXT_SEEN =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger THROUGHPUT_LOGGED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final int BADGE_SEARCH_MAX_DEPTH = 400;
    private static final java.util.Set<android.view.View> BADGE_WATCHED_VIEWS =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<android.view.View, Boolean>());
    private static final java.util.concurrent.atomic.AtomicInteger BADGE_CLAIMED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final int BADGE_REAPPLY_ATTEMPTS = 6;
    private static final long BADGE_REAPPLY_GAP_MS = 120L;
    private static final java.util.concurrent.atomic.AtomicInteger BADGE_REAPPLIED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger BADGE_PUSHED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger FUNCTION_WIDGET_BADGES =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger DAED_BADGE_FED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger BADGE_PUSH_MISS =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger BUFFERING_SPEED_SAMPLES =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicBoolean BUFFERING_SPEED_HOOKED =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static final java.util.concurrent.atomic.AtomicLong PROXY_BUFFERED_MS =
            new java.util.concurrent.atomic.AtomicLong();
    /** The authorized route currently feeding the official seekbar, or empty. */
    private static volatile String PROXY_BUFFER_ROUTE = "";
    private static final java.util.concurrent.atomic.AtomicBoolean SEEKBAR_BUFFER_FEED =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicInteger SEEKBAR_FEED_SAMPLES =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * Reuse the official OGV seekbar for the buffered segment of a third-party route. IJK's HLS
     * demuxer only reports its own IO buffer, so the official widget receives a few hundred
     * milliseconds and the buffered segment is invisible. The proxy knows the real delivered media
     * duration; this feeds that value into the official widget instead of drawing anything of our
     * own.
     */
    /**
     * The buffering badge measures the player's own reads, which say nothing about a loopback proxy route: it can
     * sit at 0KB/s while the proxy downloads at full speed. Only the figure is replaced, and only when the proxy
     * has a real one to offer.
     */
    private static void installBufferingSpeedHook(ClassLoader loader) {
        if (!BUFFERING_SPEED_HOOKED.compareAndSet(false, true)) return;
        try {
            XposedHelpers.findAndHookMethod(android.widget.TextView.class, "setText",
                    CharSequence.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (Boolean.TRUE.equals(BADGE_WRITING.get())) return;
                            long rate = PROXY_BYTES_PER_SECOND.get();
                            Object text = param.args[0];
                            if (!(text instanceof CharSequence)) return;
                            if (!io.github.luckylca.bilienhance.data.media.BufferingSpeedTextPolicy
                                    .isBufferingText((CharSequence) text)) return;
                            if (BUFFERING_TEXT_SEEN.incrementAndGet() <= 5)
                                log("officialBufferingBadgeSeen rate=" + rate
                                        + " view=" + param.thisObject.getClass().getName());
                            if (param.thisObject instanceof android.widget.TextView)
                                BUFFERING_BADGE = new java.lang.ref.WeakReference<>(
                                        (android.widget.TextView) param.thisObject);
                            if (rate <= 0L) return;
                            param.args[0] = io.github.luckylca.bilienhance.data.media.BufferingSpeedTextPolicy
                                    .rewrite((CharSequence) text, rate);
                            if (BUFFERING_SPEED_SAMPLES.incrementAndGet() <= 10)
                                log("officialBufferingSpeedFed bytesPerSecond=" + rate);
                        }
                    });
            // Bilibili's buffering badge is android.graphics.DaedLamoumpDriesoon, an obfuscated TextView subclass
            // created by the player's function-widget pipeline (Eh1.c.createContentView). The generic TextView hook
            // sees its setText during creation and loses the rewritten value before the widget paints, so the class
            // is also hooked directly: whatever path it takes to the screen, the argument is rewritten here.
            installDaedBadgeHook(loader);
            installFunctionWidgetHook(loader);
            log("officialBufferingSpeedFeed installed=true");
        } catch (Throwable error) {
            log("officialBufferingSpeedFeedFailed error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    /**
     * The obfuscated badge class the player actually displays. Hooking it by name is what makes the rewrite reach
     * the screen; the TextView hook alone only saw a template instance that never attached to a window.
     */
    /**
     * The player builds every overlay control through AbsFunctionWidget.getView, and that is where the badge's
     * displayed view comes from. Hooking it yields a view that is actually attached, which the intercepted template
     * instance never was.
     */
    private static void installFunctionWidgetHook(ClassLoader loader) {
        try {
            Class<?> widget = XposedHelpers.findClass(
                    "tv.danmaku.biliplayerv2.widget.AbsFunctionWidget", loader);
            XposedHelpers.findAndHookMethod(widget, "getView", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object view = param.getResult();
                    if (!(view instanceof android.view.View)) return;
                    // The badge does not exist yet when the widget is built - it is created when the stall begins -
                    // so the view is watched rather than searched once.
                    armBadgeWatch((android.view.View) view);
                    android.widget.TextView badge = findBufferingText((android.view.View) view, 0);
                    if (badge == null) return;
                    // The widget factory's view is the one that reaches the screen; holding it strongly for the
                    // life of the badge is what keeps the periodic push from finding an empty reference.
                    DISPLAYED_BADGE = badge;
                    BUFFERING_BADGE = new java.lang.ref.WeakReference<>(badge);
                    if (FUNCTION_WIDGET_BADGES.incrementAndGet() <= 3)
                        log("officialBufferingBadgeFromWidget attached=" + badge.isAttachedToWindow()
                                + " textIsBuffering=" + io.github.luckylca.bilienhance.data.media
                                        .BufferingSpeedTextPolicy.isBufferingText(badge.getText()));
                    if (PROXY_BYTES_PER_SECOND.get() > 0L)
                        refreshBufferingBadge(PROXY_BYTES_PER_SECOND.get());
                }
            });
            log("officialBufferingWidgetHook installed=true");
        } catch (Throwable unavailable) {
            log("officialBufferingWidgetHookFailed error="
                    + rootCause(unavailable).getClass().getSimpleName());
        }
    }

    private static void installDaedBadgeHook(ClassLoader loader) {
        String[] candidates = {"android.app.Pront", "android.graphics.Pront"};
        for (String name : candidates) {
            try {
                Class<?> badgeClass = XposedHelpers.findClass(name, loader);
                XposedHelpers.findAndHookMethod(badgeClass, "setText", CharSequence.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                Object text = param.args[0];
                                if (!(text instanceof CharSequence)) return;
                                if (!io.github.luckylca.bilienhance.data.media.BufferingSpeedTextPolicy
                                        .isBufferingText((CharSequence) text)) return;
                                if (param.thisObject instanceof android.widget.TextView)
                                    BUFFERING_BADGE = new java.lang.ref.WeakReference<>(
                                            (android.widget.TextView) param.thisObject);
                                long rate = PROXY_BYTES_PER_SECOND.get();
                                if (rate <= 0L) return;
                                param.args[0] = io.github.luckylca.bilienhance.data.media
                                        .BufferingSpeedTextPolicy.rewrite((CharSequence) text, rate);
                                if (DAED_BADGE_FED.incrementAndGet() <= 5)
                                    log("officialBufferingBadgeRewritten clas=" + name
                                            + " bytesPerSecond=" + rate);
                            }
                        });
                log("officialBufferingDaedHook installed=true class=" + name);
                return;
            } catch (Throwable unavailable) {
                log("officialBufferingDaedHookFailed class=" + name + " error="
                        + rootCause(unavailable).getClass().getSimpleName());
            }
        }
    }

    /**
     * The badge paints its own figure once per update and then leaves it; while the player is stalled that figure
     * stays at whatever it decided, which for a loopback route is 0KB/s even while the proxy is delivering. Once a
     * second the visible badge is re-told the real rate, and the setText hook rewrites the number.
     */
    /**
     * Falls back to the player items themselves: the header hook that normally publishes the display route does not
     * fire for every way an item can be opened, and when it does not, both the buffered seekbar and the throughput
     * badge go quiet even though the route is playing. Only our own loopback URLs can match.
     */
    private static String routeFromPlayerItems() {
        try {
            synchronized (PLAYER_ITEM_BINDINGS) {
                for (EpisodeBinding binding : PLAYER_ITEM_BINDINGS.values()) {
                    if (binding == null || !binding.localProxy) continue;
                    if (isLocalProxyUrl(binding.mediaUrl)) return binding.mediaUrl;
                }
            }
        } catch (Throwable ignored) {
            // A registry that cannot be read leaves the official values in place.
        }
        return "";
    }


    /** The setText-shaped methods a badge class declares, so its own override can be hooked by exact signature. */
    private static String describeTextMethods(Class<?> type) {
        StringBuilder methods = new StringBuilder();
        try {
            for (java.lang.reflect.Method method : type.getDeclaredMethods()) {
                if (!method.getName().toLowerCase(java.util.Locale.US).contains("text")
                        && !"setText".equals(method.getName())) continue;
                methods.append(method.getName()).append('(');
                Class<?>[] parameters = method.getParameterTypes();
                for (int index = 0; index < parameters.length; index++) {
                    if (index > 0) methods.append(',');
                    methods.append(parameters[index].getSimpleName());
                }
                methods.append(") ");
                if (methods.length() > 300) break;
            }
        } catch (Throwable unavailable) {
            return "unavailable";
        }
        return methods.length() == 0 ? "none" : methods.toString();
    }




    /**
     * Keeps looking inside a player widget for the buffering badge, and claims it the moment it exists. The widget is
     * built once and lives for the whole playback; the badge inside it appears only while the player is stalled, which
     * is after getView has already returned.
     */
    private static void armBadgeWatch(android.view.View widget) {
        if (widget == null || !BADGE_WATCHED_VIEWS.add(widget)) return;
        widget.addOnAttachStateChangeListener(new android.view.View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(android.view.View view) {
                long rate = PROXY_BYTES_PER_SECOND.get();
                android.widget.TextView found = findBufferingText(view, 0);
                if (found != null) claimDisplayedBadge(found, "widget_attach", rate);
            }

            @Override
            public void onViewDetachedFromWindow(android.view.View view) {
                if (DISPLAYED_BADGE != null && isInside(DISPLAYED_BADGE, view)) DISPLAYED_BADGE = null;
            }
        });
    }

    /**
     * Re-writes the badge a few times over the next moment. The player owns the same text and writes its own figure
     * back on its own schedule; a single write loses that race about as often as it wins it.
     */
    private static void reapplyBadgeText(android.widget.TextView badge, String text, long rate, int attempt) {
        if (badge == null || attempt > BADGE_REAPPLY_ATTEMPTS) return;
        MAIN_HANDLER.postDelayed(() -> {
            try {
                CharSequence current = badge.getText();
                if (current == null || !io.github.luckylca.bilienhance.data.media.BufferingSpeedTextPolicy
                        .isBufferingText(current)) return;
                if (text.contentEquals(current)) {
                    reapplyBadgeText(badge, text, rate, attempt + 1);
                    return;
                }
                BADGE_WRITING.set(Boolean.TRUE);
                try {
                    badge.setText(text);
                } finally {
                    BADGE_WRITING.remove();
                }
                if (BADGE_REAPPLIED.incrementAndGet() <= 6)
                    log("officialBufferingBadgeReapplied attempt=" + attempt + " text=" + text);
            } catch (Throwable ignored) {
                // A view collected mid-flight simply stops being updated.
            }
        }, BADGE_REAPPLY_GAP_MS * attempt);
    }

    /** Records the badge the player is displaying and tells it the rate straight away when one is known. */
    private static void claimDisplayedBadge(android.widget.TextView badge, String how, long rate) {
        if (badge == null) return;
        DISPLAYED_BADGE = badge;
        BUFFERING_BADGE = new java.lang.ref.WeakReference<>(badge);
        if (BADGE_CLAIMED.incrementAndGet() <= 5)
            log("officialBufferingBadgeClaimed by=" + how + " attached=" + badge.isAttachedToWindow()
                    + " rate=" + rate);
        if (rate > 0L) refreshBufferingBadge(rate);
    }

    private static boolean isInside(android.view.View child, android.view.View ancestor) {
        for (android.view.View current = child; current != null; ) {
            if (current == ancestor) return true;
            Object parent = current.getParent();
            current = parent instanceof android.view.View ? (android.view.View) parent : null;
        }
        return false;
    }


    /** The buffering badge inside a view, if it currently holds one. */
    private static android.widget.TextView findBufferingText(android.view.View view, int depth) {
        if (view == null || depth > BADGE_SEARCH_MAX_DEPTH) return null;
        if (view instanceof android.widget.TextView) {
            CharSequence text = ((android.widget.TextView) view).getText();
            if (text != null && io.github.luckylca.bilienhance.data.media.BufferingSpeedTextPolicy
                    .isBufferingText(text)) return (android.widget.TextView) view;
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int index = 0; index < group.getChildCount(); index++) {
                android.widget.TextView found = findBufferingText(group.getChildAt(index), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    /** The route token a loopback URL carries, or "unparsed" when it is not one of ours. */
    private static String routeTokenOf(String playbackUrl) {
        try {
            java.net.URL url = new java.net.URL(playbackUrl);
            String[] path = url.getPath().split("/");
            return path.length == 3 && path[1].matches("[0-9a-f]{32}") ? path[1] : "unparsed";
        } catch (Throwable notAUrl) {
            return "unparsed";
        }
    }

    private static void refreshBufferingBadge(long rate) {
        if (rate <= 0L) return;
        java.lang.ref.WeakReference<android.widget.TextView> reference = BUFFERING_BADGE;
        android.widget.TextView badge = DISPLAYED_BADGE != null ? DISPLAYED_BADGE
                : reference == null ? null : reference.get();
        if (badge == null) {
            if (BADGE_PUSH_MISS.incrementAndGet() % 20 == 1)
                log("officialBufferingPushSkipped reason=no_badge rate=" + rate
                        + " watched=" + BADGE_WATCHED_VIEWS.size());
            return;
        }
        if (!badge.isAttachedToWindow()) {
            if (BADGE_PUSH_MISS.incrementAndGet() % 20 == 1)
                log("officialBufferingPushSkipped reason=detached rate=" + rate);
            return;
        }
        final android.widget.TextView target = badge;
        MAIN_HANDLER.post(() -> {
            CharSequence current = target.getText();
            if (!io.github.luckylca.bilienhance.data.media.BufferingSpeedTextPolicy
                    .isBufferingText(current)) {
                if (BADGE_PUSH_MISS.incrementAndGet() % 10 == 1)
                    log("officialBufferingPushSkipped reason=text_changed rate=" + rate
                            + " text=" + (current == null ? "null"
                                    : current.length() > 18
                                            ? current.subSequence(0, 18) : current)
                            + " attached=" + target.isAttachedToWindow());
                return;
            }
            String rewritten = io.github.luckylca.bilienhance.data.media.BufferingSpeedTextPolicy
                    .rewrite(current, rate);
            if (rewritten.contentEquals(current)) return;
            BADGE_WRITING.set(Boolean.TRUE);
            try {
                target.setText(rewritten);
            } finally {
                BADGE_WRITING.remove();
            }
            // The player refreshes the badge on its own cadence and writes its own 0KB/s back. One push therefore
            // shows the real rate only until the next player update, so the write is repeated briefly.
            reapplyBadgeText(target, rewritten, rate, 1);
            if (BADGE_PUSHED.incrementAndGet() <= 6)
                log("officialBufferingBadgePushed text=" + rewritten
                        + " fromDisplayed=" + (DISPLAYED_BADGE == target)
                        + " attached=" + target.isAttachedToWindow());
            if (BUFFERING_SPEED_SAMPLES.incrementAndGet() <= 10)
                log("officialBufferingSpeedFed bytesPerSecond=" + rate);
        });
    }

    private static void installSeekbarBufferedFeed(ClassLoader loader) {
        if (!SEEKBAR_BUFFER_FEED.compareAndSet(false, true)) return;
        try {
            Class<?> progressBar = XposedHelpers.findClass("android.widget.ProgressBar", loader);
            XposedHelpers.findAndHookMethod(progressBar, "setSecondaryProgress", int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            long buffered = PROXY_BUFFERED_MS.get();
                            if (buffered <= 0L) return;
                            try {
                                Object bar = param.thisObject;
                                int viewId = ((Number) XposedHelpers.callMethod(
                                        bar, "getId")).intValue();
                                String name = (String) XposedHelpers.callMethod(
                                        XposedHelpers.callMethod(bar, "getResources"),
                                        "getResourceEntryName", viewId);
                                if (!"gemini_halfscreen_seekbar".equals(name)
                                        && !"gemini_fullscreen_seekbar".equals(name)) return;
                                long max = ((Number) XposedHelpers.callMethod(
                                        bar, "getMax")).longValue();
                                int reported = ((Number) param.args[0]).intValue();
                                if (max <= 1000L || reported >= buffered) return;
                                int fed = (int) Math.min(buffered, max);
                                param.args[0] = fed;
                                if (SEEKBAR_FEED_SAMPLES.incrementAndGet() <= 8)
                                    log("officialSeekbarBufferedFed reported=" + reported
                                            + " fed=" + fed + " max=" + max);
                            } catch (Throwable ignored) {
                                // Any view we cannot inspect keeps the official value.
                            }
                        }
                    });
            IJK_DIAGNOSTICS.scheduleAtFixedRate(new Runnable() {
                @Override
                public void run() {
                    try {
                        String route = PROXY_BUFFER_ROUTE;
                        if (route.isEmpty()) route = routeFromPlayerItems();
                        int tick = POLL_TICKS.incrementAndGet();
                        if (tick == 1)
                            log("proxyThroughputPollStarted routePresent=" + !route.isEmpty());
                        if (route.isEmpty()) {
                            PROXY_BUFFERED_MS.set(0L);
                            PROXY_BYTES_PER_SECOND.set(0L);
                            return;
                        }
                        Object application = XposedHelpers.callStaticMethod(
                                XposedHelpers.findClass("android.app.ActivityThread", loader),
                                "currentApplication");
                        if (!(application instanceof android.content.Context)) return;
                        long[] engine = CatalogMedia3Kernel.transferStats(route);
                        long buffered = engine != null ? engine[0] : CatalogProviderClient.mediaProxyBufferedMs(
                                (android.content.Context) application, route);
                        if (buffered > 0L) PROXY_BUFFERED_MS.set(buffered);
                        long rate = engine != null ? engine[1] : CatalogProviderClient.mediaProxyBytesPerSecond(
                                (android.content.Context) application, route);
                        PROXY_BYTES_PER_SECOND.set(rate);
                        // "Zero because the route is unknown" and "zero because nothing is moving" need different
                        // fixes, and from the badge alone they look identical.
                        if (rate == 0L && buffered <= 0L && tick % 20 == 0)
                            log("proxyThroughputIdle routeToken=" + routeTokenOf(route)
                                    + " replayUrl=" + (route.length() > 34
                                            ? route.substring(route.lastIndexOf('/') + 1) : route));
                        if (rate > 0L && THROUGHPUT_LOGGED.incrementAndGet() % 5 == 1)
                            log("proxyThroughput bytesPerSecond=" + rate);
                        // Bounded heartbeat: enough to tell "no traffic" apart from "the poller never ran".
                        if (tick % 40 == 0)
                            log("proxyThroughputSample tick=" + tick + " rate=" + rate
                                    + " bufferedMs=" + PROXY_BUFFERED_MS.get());
                        refreshBufferingBadge(rate);
                    } catch (Throwable ignored) {
                        // A provider that cannot answer simply leaves the official value in place.
                    }
                }
            }, 200L, 400L, TimeUnit.MILLISECONDS);
            // Twice a second rather than once: a stall on a working proxy route lasts a second or two, and the badge
            // has to be told during that window or not at all.
            log("officialSeekbarBufferedFeed installed=true");
        } catch (Throwable error) {
            log("officialSeekbarBufferedFeedFailed error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static void installSourceRequestHooks(ClassLoader loader) {
        if (!SOURCE_REQUEST_HOOKS_HOOKED.compareAndSet(false, true)) return;
        try {
            Class<?> playerItem = XposedHelpers.findClass(
                    "tv.danmaku.ijk.media.player.IjkMediaPlayerItem", loader);
            Class<?> ijkAsset = XposedHelpers.findClass(
                    "tv.danmaku.ijk.media.player.IjkMediaAsset", loader);
            Class<?> configParams = XposedHelpers.findClass(
                    "tv.danmaku.ijk.media.player.IjkMediaConfigParams", loader);
            XposedHelpers.findAndHookMethod(playerItem, "init", ijkAsset, configParams,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            EpisodeBinding binding = TRANSFORMING_EPISODE.get();
                            if (binding == null || !binding.hasMedia()) return;
                            Object config = param.args[1];
                            try {
                                String userAgent = MediaRequestHeaders.safeUserAgent(
                                        binding.userAgent);
                                String referer = MediaRequestHeaders.safeReferer(binding.referer);
                                if (!TextUtils.isEmpty(userAgent))
                                    XposedHelpers.setObjectField(config, "mUserAgent", userAgent);
                                if (!TextUtils.isEmpty(referer))
                                    XposedHelpers.setObjectField(config, "mReferer", referer);
                                synchronized (PLAYER_ITEM_BINDINGS) {
                                    PLAYER_ITEM_BINDINGS.put(param.thisObject, binding);
                                }
                                // The display feeds (buffered segment, throughput) only need to know that the
                                // player is reading one of OUR loopback routes - a URL we minted, so it cannot
                                // belong to a normal Bilibili video. Full authorization stays a separate
                                // decision: it gates playback, not what the seekbar and the buffering badge are
                                // told. Requiring it here silently switched both feeds off for site routes,
                                // which is why the buffer bar and the speed figure stayed at zero.
                                PROXY_BUFFER_ROUTE = binding.localProxy
                                        && isLocalProxyUrl(binding.mediaUrl)
                                        ? binding.mediaUrl : "";
                                log("officialSourceRequestHeadersApplied userAgent="
                                        + !TextUtils.isEmpty(userAgent) + " referer="
                                        + !TextUtils.isEmpty(referer));
                            } catch (Throwable error) {
                                log("officialSourceRequestHeadersFailed error="
                                        + rootCause(error).getClass().getSimpleName());
                            }
                            if (!binding.localProxy || !isLocalProxyUrl(binding.mediaUrl)
                                    || !isAuthorizedEpisodeMedia(binding)) return;
                            try {
                                long configuredTimeoutUs = XposedHelpers.getLongField(
                                        config, "mTcpReadWriteTimeOut");
                                long timeoutUs = AuthorizedIjkTimeoutPolicy
                                        .forSelectedLocalRoute(configuredTimeoutUs, true);
                                if (timeoutUs != configuredTimeoutUs)
                                    XposedHelpers.setLongField(config,
                                            "mTcpReadWriteTimeOut", timeoutUs);
                                log("officialAuthorizedProxyReadTimeoutApplied timeoutMs="
                                        + timeoutUs / 1_000L + " currentEpisode=true");
                            } catch (Throwable error) {
                                log("officialAuthorizedProxyReadTimeoutFailed error="
                                        + rootCause(error).getClass().getSimpleName());
                            }
                        }
                    });
            installIjkStatusDiagnostics(playerItem);
            installIjkNativeHttpDiagnostics(loader);
            XposedHelpers.findAndHookMethod(playerItem, "getDataSource", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    EpisodeBinding binding;
                    synchronized (PLAYER_ITEM_BINDINGS) {
                        binding = PLAYER_ITEM_BINDINGS.get(param.thisObject);
                    }
                    boolean licensedLocalHlsFixture = binding != null
                            && NativeCatalogTestMediaPolicy.isAuthorizedLocalHlsFixture(
                                    binding.subjectIdentity, binding.episodeIdentity,
                                    binding.mediaUrl, binding.durationMs);
                    if (binding == null || !binding.hasMedia()
                            || !isAuthorizedEpisodeMedia(binding)
                            || !(binding.mediaUrl.startsWith("https://")
                            || (binding.localProxy && isLocalProxyUrl(binding.mediaUrl))
                            || licensedLocalHlsFixture)
                            || !("mp4".equals(binding.format) || "m3u8".equals(binding.format))
                            || !(param.getResult() instanceof String)) return;
                    String dataSource = (String) param.getResult();
                    String defaultHttpWrapper = "ijkio:cache:ffio:ijkhttphook:ijkp2p:"
                            + binding.mediaUrl;
                    String directHlsWrapper = "ijkhttphook:" + binding.mediaUrl;
                    boolean expectedWrapper = defaultHttpWrapper.equals(dataSource)
                            || ("m3u8".equals(binding.format)
                            && directHlsWrapper.equals(dataSource));
                    if (!expectedWrapper) return;
                    param.setResult(binding.mediaUrl);
                    log("officialIJKThirdPartyUsesDirectSource format=" + binding.format
                            + " transport=" + (licensedLocalHlsFixture
                                    ? "licensedLocalHlsFixture" : binding.localProxy
                                            ? "isolatedProxy" : "direct")
                            + " matchedSelectedEpisode=true");
                }
            });
            log("sourceRequestHooksInstalled perItemHeaders=true exactAuthorizedHttpRoute=true");
        } catch (Throwable error) {
            SOURCE_REQUEST_HOOKS_HOOKED.set(false);
            log("sourceRequestHooksUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    /** Read only IJK's status/error Bundle for this authorized item; never read its URL or IP. */
    private static void installIjkNativeHttpDiagnostics(ClassLoader loader) {
        if (!IJK_NATIVE_HTTP_HOOKED.compareAndSet(false, true)) return;
        try {
            Class<?> binder = XposedHelpers.findClass(
                    "tv.danmaku.ijk.media.player.IjkMediaPlayerItem$IjkMediaPlayerItemBinder",
                    loader);
            XposedHelpers.findAndHookMethod(binder, "onNativeInvoke", int.class, Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (param.args == null || param.args.length != 2
                                        || !(param.args[0] instanceof Integer)
                                        || !(param.args[1] instanceof Bundle)) return;
                                Object weakItem = XposedHelpers.getObjectField(
                                        param.thisObject, "mWeakItem");
                                Object item = XposedHelpers.callMethod(weakItem, "get");
                                EpisodeBinding binding;
                                synchronized (PLAYER_ITEM_BINDINGS) {
                                    binding = PLAYER_ITEM_BINDINGS.get(item);
                                }
                                if (binding == null || !binding.hasMedia()
                                        || !isAuthorizedEpisodeMedia(binding))
                                    return;
                                int event = (Integer) param.args[0];
                                Bundle response = (Bundle) param.args[1];
                                int httpCode = response.getInt("http_code", 0);
                                int ioError = response.getInt("error", 0);
                                int retry = response.getInt("retry_counter", 0);
                                int audio = response.getInt("is_audio", 0);
                                int count;
                                synchronized (IJK_NATIVE_HTTP_EVENT_COUNTS) {
                                    count = IJK_NATIVE_HTTP_EVENT_COUNTS.getOrDefault(item, 0) + 1;
                                    IJK_NATIVE_HTTP_EVENT_COUNTS.put(item, count);
                                }
                                // IJK's bundled fork has event IDs that differ from upstream.
                                // Record a small, bounded sample for this exact authorized item
                                // instead of assuming upstream event numbers. Do not inspect or
                                // log URL/header/body fields from the Bundle.
                                if (count <= 16) {
                                    log("ijkNativeHttp event=" + event + " format="
                                            + binding.format + " audio=" + (audio != 0)
                                            + " httpCode=" + httpCode + " ioError=" + ioError
                                            + " retry=" + retry + " segmentIndex="
                                            + response.getInt("segment_index", -1));
                                }
                            } catch (Throwable error) {
                                log("ijkNativeHttpDiagnosticFailed error="
                                        + rootCause(error).getClass().getSimpleName());
                            }
                        }
                    });
            log("ijkNativeHttpDiagnosticsInstalled fields=http_code,error,retry_counter");
        } catch (Throwable error) {
            IJK_NATIVE_HTTP_HOOKED.set(false);
            log("ijkNativeHttpDiagnosticsUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    /** Observe only the selected, authorized third-party IJK item; never record URLs or IDs. */
    private static void installIjkStatusDiagnostics(Class<?> playerItem) {
        if (!IJK_DIAGNOSTIC_HOOKED.compareAndSet(false, true)) return;
        try {
            XposedHelpers.findAndHookMethod(playerItem, "start", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    EpisodeBinding binding;
                    synchronized (PLAYER_ITEM_BINDINGS) {
                        binding = PLAYER_ITEM_BINDINGS.get(param.thisObject);
                    }
                    if (isAuthorizedEpisodeMedia(binding))
                        scheduleIjkDiagnostics(param.thisObject, binding);
                }
            });
            log("ijkStatusDiagnosticsInstalled target=authorizedSourceItems durationSeconds=30");
        } catch (Throwable error) {
            IJK_DIAGNOSTIC_HOOKED.set(false);
            log("ijkStatusDiagnosticsUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static final Map<Object, EpisodeBinding> PROGRESS_ITEMS = new WeakHashMap<>();
    private static final ThreadPoolExecutor HISTORY_WRITES = new ThreadPoolExecutor(1, 1, 30L,
            TimeUnit.SECONDS, new ArrayBlockingQueue<>(8), job -> {
                Thread thread = new Thread(job, "bcf-native-history");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardOldestPolicy());

    static void onMedia3ItemStarted(Object item) {
        EpisodeBinding binding;
        synchronized (PLAYER_ITEM_BINDINGS) { binding = PLAYER_ITEM_BINDINGS.get(item); }
        if (binding != null && isAuthorizedEpisodeMedia(binding)) scheduleIjkDiagnostics(item, binding);
    }

    static void onMedia3Prepared(String routeToken) {
        Object container = NativeCatalogDanmakuBridge.findPlayerContainerForRoute(routeToken);
        log("kernelControlsPrepared container=" + (container != null)
                + " selection=" + (selectionForPlayerContainer(container) != null)
                + " foreground=" + (container != null && isControlRouteForeground(container, routeToken)));
        if (container != null) {
            // An early onStart attempt can precede the real playing/render notification.
            // Revalidate HALF_SCREEN once ready; preserve an explicit fullscreen choice.
            try {
                Object control = XposedHelpers.callMethod(container, "getControlContainerService");
                Object state = XposedHelpers.callMethod(control, "getState");
                if (state != null && "HALF_SCREEN".equals(state.toString()))
                    synchronized (THIRD_PARTY_CONTROL_ROUTES) {
                        THIRD_PARTY_CONTROL_ROUTES.remove(container, routeToken);
                    }
            } catch (Throwable unavailable) { }
            selectNativeControlsForThirdParty(container, container.getClass().getClassLoader());
        }
        // Control initialization has a 1500ms retry interval. The former 250ms retry
        // was rejected by that same gate, leaving a fast local source without controls.
        for (long delay : new long[]{1_600L, 3_200L}) MAIN_HANDLER.postDelayed(() -> {
                Object current = NativeCatalogDanmakuBridge.findPlayerContainerForRoute(routeToken);
                if (current != null) selectNativeControlsForThirdParty(current, current.getClass().getClassLoader());
            }, delay);
    }

    /** Only an exact selected, authorized loopback item can opt into the remote kernel. */
    static Bundle media3Item(Object item) {
        EpisodeBinding binding;
        synchronized (PLAYER_ITEM_BINDINGS) { binding = PLAYER_ITEM_BINDINGS.get(item); }
        // The licensed legacy fixture bypasses the Animeko transformer. Bind it only by
        // its exact existing opaque route, current registered selection and fixed identity.
        boolean normalizeFixture = binding != null && BuildConfig.DEBUG
                && NativeCatalogTestMediaPolicy.isAuthorizedLocalHlsProxyFixture(
                        binding.subjectIdentity, binding.episodeIdentity, binding.mediaUrl, binding.durationMs)
                && !isAuthorizedEpisodeMedia(binding);
        if ((binding == null || normalizeFixture) && BuildConfig.DEBUG && item != null) {
            // The fixture can attach during onCreate, before the Activity becomes foreground.
            for (String route : SELECTED_EPISODES.keySet()) {
                Long selectedId = SELECTED_EPISODES.get(route);
                EpisodeBinding registered = selectedId == null ? null : EPISODES.get(selectedId);
                EpisodeBinding candidate = authorizedSelection(registered);
                if (candidate == null || !NativeCatalogTestMediaPolicy.isAuthorizedLocalHlsProxyFixture(
                        candidate.subjectIdentity, candidate.episodeIdentity, candidate.mediaUrl, candidate.durationMs)) continue;
                try {
                    String source = binding != null && candidate.mediaUrl.equals(binding.mediaUrl)
                            && candidate.episodeIdentity.equals(binding.episodeIdentity)
                            && candidate.subjectIdentity.equals(binding.subjectIdentity)
                            ? candidate.mediaUrl : (String) XposedHelpers.callMethod(item, "getDataSource");
                    if (candidate.mediaUrl.equals(source) || ("ijkhttphook:" + candidate.mediaUrl).equals(source)
                            || ("ijkio:cache:ffio:ijkhttphook:ijkp2p:" + candidate.mediaUrl).equals(source)) {
                        binding = candidate;
                        synchronized (PLAYER_ITEM_BINDINGS) { PLAYER_ITEM_BINDINGS.put(item, binding); }
                        log("kernelFixtureItemMapped exactLocalFixture=true");
                        break;
                    }
                } catch (Throwable ignored) {}
            }
        }
        if (binding == null || !binding.localProxy || !isLocalProxyUrl(binding.mediaUrl)
                || !isAuthorizedEpisodeMedia(binding)) return null;
        boolean fixture = BuildConfig.DEBUG
                && NativeCatalogTestMediaPolicy.isAuthorizedLocalHlsProxyFixture(
                        binding.subjectIdentity, binding.episodeIdentity, binding.mediaUrl, binding.durationMs);
        if (!"animeko".equals(binding.subjectIdentity.provider) && !fixture) return null;
        Bundle media = new Bundle();
        media.putString("route", binding.mediaUrl);
        media.putString("detail_route", binding.routeToken);
        media.putString("format", binding.format);
        media.putLong("duration", binding.durationMs);
        media.putLong("position", NATIVE_INITIAL_RESUME.getOrDefault(binding.routeToken
                + "/" + binding.episodeIdentity.key, 0L));
        return media;
    }

    private static void startNativeProgressTracking(Object item, EpisodeBinding binding) {
        if (!"animeko".equals(binding.subjectIdentity.provider)) return;
        synchronized (PROGRESS_ITEMS) { if (PROGRESS_ITEMS.put(item, binding) == binding) return; }
        WeakReference<Object> reference = new WeakReference<>(item);
        IJK_DIAGNOSTICS.schedule(new Runnable() {
            @Override public void run() {
                Object current = reference.get();
                if (current == null || !isAuthorizedEpisodeMedia(binding)) return;
                synchronized (PLAYER_ITEM_BINDINGS) {
                    if (PLAYER_ITEM_BINDINGS.get(current) != binding) return;
                }
                if (FOREGROUND_LOCAL_ROUTES.contains(binding.routeToken))
                    captureNativeProgress(binding.routeToken);
                IJK_DIAGNOSTICS.schedule(this, 10L, TimeUnit.SECONDS);
            }
        }, 5L, TimeUnit.SECONDS);
    }

    private static void captureNativeProgress(String routeToken) {
        MAIN_HANDLER.post(() -> {
            Object container = NativeCatalogDanmakuBridge.findPlayerContainerForRoute(routeToken);
            PlaybackSelection selection = selectionForPlayerContainer(container);
            if (selection == null || !"animeko".equals(selection.subjectIdentity.provider)
                    || applicationContext == null) return;
            try {
                Object core = XposedHelpers.callMethod(container, "getPlayerCoreService");
                long position = ((Number) XposedHelpers.callMethod(core, "getCurrentPosition")).longValue();
                if (position <= 0) return; // An unopened/replaced item must not overwrite saved progress.
                NATIVE_POSITION_OBSERVED.add(routeToken + "/" + selection.episodeIdentity.key);
                long saved = selection.durationMs > 0 && position >= selection.durationMs - 1_000L ? 0 : position;
                HISTORY_WRITES.execute(() -> {
                    try {
                        CatalogProviderClient.catalogProgress(applicationContext, selection.subjectIdentity,
                                selection.episodeIdentity, true, saved);
                        log("nativeProgressSaved episode=" + selection.episodeIdentity.remoteKey + " positionMs=" + saved);
                    } catch (java.io.IOException unavailable) {
                        log("nativeProgressSaveFailed error=" + unavailable.getClass().getSimpleName());
                    }
                });
            } catch (Throwable unavailable) {
                log("nativeProgressUnavailable error=" + rootCause(unavailable).getClass().getSimpleName());
            }
        });
    }

    private static void scheduleIjkDiagnostics(Object item, EpisodeBinding binding) {
        startNativeProgressTracking(item, binding);
        startNativePlaybackMonitoring(item, binding);
        synchronized (DIAGNOSTIC_ITEMS) {
            if (!DIAGNOSTIC_ITEMS.add(item)) return;
        }
        IJK_DIAGNOSTICS.schedule(new Runnable() {
            private int sample;
            private final PlaybackProgressTracker progress = new PlaybackProgressTracker();
            private final io.github.luckylca.bilienhance.data.media.NativeStartupClock coreClock =
                    new io.github.luckylca.bilienhance.data.media.NativeStartupClock();
            private boolean observedProgress;

            @Override
            public void run() {
                if (sample++ >= 30 || !isAuthorizedEpisodeMedia(binding)) {
                    synchronized (DIAGNOSTIC_ITEMS) { DIAGNOSTIC_ITEMS.remove(item); }
                    return;
                }
                synchronized (PLAYER_ITEM_BINDINGS) {
                    if (PLAYER_ITEM_BINDINGS.get(item) != binding) {
                        synchronized (DIAGNOSTIC_ITEMS) { DIAGNOSTIC_ITEMS.remove(item); }
                        return;
                    }
                }
                // PlayerCore is accessed on main. Never infer a dead player from the IJK item's
                // often-static clock or spend bandwidth resolving replacements for a live core.
                MAIN_HANDLER.post(() -> {
                    if (!canObserveNativeCore(item, binding)) return;
                    try {
                        Object container = NativeCatalogDanmakuBridge.findPlayerContainerForRoute(binding.routeToken);
                        EpisodeBinding current = container == null ? null : bridgeBinding(currentResource(container));
                        if (!sameEpisodeBinding(current, binding) || !binding.mediaUrl.equals(current.mediaUrl)) return;
                        Object core = XposedHelpers.callMethod(container, "getPlayerCoreService");
                        int state = ((Number) XposedHelpers.callMethod(core, "getState")).intValue();
                        long position = ((Number) XposedHelpers.callMethod(core, "getCurrentPosition")).longValue();
                        coreClock.observe(state, position, SystemClock.elapsedRealtime());
                    } catch (Throwable unavailable) {
                        // A missing core sample cannot authorize speculative recovery.
                    }
                });
                try {
                    io.github.luckylca.bilienhance.data.media.NativeStartupClock.Snapshot core =
                            coreClock.snapshot(SystemClock.elapsedRealtime());
                    boolean connected = (Boolean) XposedHelpers.callMethod(item, "isConnected");
                    long positionMs = ((Number) XposedHelpers.callMethod(item,
                            "getPlayPosition")).longValue();
                    long bufferedMs = ((Number) XposedHelpers.callMethod(item,
                            "getPlayableDuration")).longValue();
                    long tcpBytesPerSecond = ((Number) XposedHelpers.callMethod(item,
                            "getTcpSpeed")).longValue();
                    long itemError = ((Number) XposedHelpers.callMethod(item,
                            "getItemError")).longValue();
                    long playerError = ((Number) XposedHelpers.callMethod(item,
                            "getPlayerError")).longValue();
                    boolean progressConfirmed = core.confirmed || progress.observe(connected, positionMs);
                    observedProgress |= core.started || progressConfirmed;
                    int advancingPositionSamples = progress.advancingSamples();
                    if (sample == 1 || itemError != 0 || playerError != 0) {
                        long fileType = nativePropertyLongOrUnavailable(
                                item, IJK_PROP_FILE_TYPE);
                        long itemOpenStatus = nativePropertyLongOrUnavailable(
                                item, IJK_PROP_ITEM_OPEN_STATUS);
                        log("ijkSourceOpenStage format=" + binding.format
                                + " fileType=" + fileType
                                + " itemOpenStatus=" + itemOpenStatus
                                + " itemError=" + itemError
                                + " playerError=" + playerError);
                    }
                    if (sample == 1 || sample % 5 == 0 || itemError != 0 || playerError != 0
                            || positionMs > 0) {
                        log("ijkSourceStatus format=" + binding.format
                                + " sourceIndex=" + binding.sourceIndex
                                + " sample=" + sample + " connected=" + connected
                                + " positionMs=" + positionMs + " bufferedMs=" + bufferedMs
                                + " tcpBytesPerSecond=" + tcpBytesPerSecond
                                + " advancingPositionSamples=" + advancingPositionSamples
                                + " itemError=" + itemError + " playerError=" + playerError);
                        log("nativeStartupCoreStatus sample=" + sample + " fresh=" + core.fresh
                                + " positionMs=" + core.positionMs + " state=" + core.state
                                + " started=" + core.started);
                    }
                    if (progressConfirmed) {
                        if (core.confirmed) log("nativeStartupCoreProgressConfirmed format=" + binding.format
                                + " positionMs=" + core.positionMs + " state=" + core.state);
                        else log("ijkPlaybackProgressConfirmed format=" + binding.format
                                + " sourceIndex=" + binding.sourceIndex
                                + " advancingPositionSamples=" + advancingPositionSamples
                                + " positionMs=" + positionMs + " connected=" + connected);
                        synchronized (DIAGNOSTIC_ITEMS) { DIAGNOSTIC_ITEMS.remove(item); }
                        return;
                    }
                    if (itemError != 0 || playerError != 0) {
                        // The first worker tick can precede the main-thread core sample. Keep
                        // sampling until ownership is known instead of losing error recovery.
                        if (observedProgress || core.fresh) {
                            synchronized (DIAGNOSTIC_ITEMS) { DIAGNOSTIC_ITEMS.remove(item); }
                            return;
                        }
                    }
                } catch (Throwable error) {
                    log("ijkSourceStatusUnavailable error="
                            + rootCause(error).getClass().getSimpleName());
                    synchronized (DIAGNOSTIC_ITEMS) { DIAGNOSTIC_ITEMS.remove(item); }
                    return;
                }
                IJK_DIAGNOSTICS.schedule(this, 1L, TimeUnit.SECONDS);
            }
        }, 1L, TimeUnit.SECONDS);
    }

    private static final Map<Object, EpisodeBinding> NATIVE_HEALTH_ITEMS = new WeakHashMap<>();

    /** Recovery lasts for the selected item, independently of the bounded diagnostic logger. */
    private static void startNativePlaybackMonitoring(Object item, EpisodeBinding binding) {
        if (!"animeko".equals(binding.subjectIdentity.provider)) return;
        synchronized (NATIVE_HEALTH_ITEMS) {
            if (NATIVE_HEALTH_ITEMS.put(item, binding) == binding) return;
        }
        WeakReference<Object> reference = new WeakReference<>(item);
        MAIN_HANDLER.postDelayed(new Runnable() {
            private final io.github.luckylca.bilienhance.data.media.NativeStartupClock clock =
                    new io.github.luckylca.bilienhance.data.media.NativeStartupClock();
            private long recoverAfter = SystemClock.elapsedRealtime() + 24_000L;
            private boolean resolving;
            private boolean exhausted;
            private boolean media3PolicyReported;

            @Override public void run() {
                Object currentItem = reference.get();
                if (currentItem == null || !isAuthorizedEpisodeMedia(binding)) {
                    removeNativeHealth(currentItem, binding);
                    return;
                }
                synchronized (PLAYER_ITEM_BINDINGS) {
                    if (PLAYER_ITEM_BINDINGS.get(currentItem) != binding) {
                        removeNativeHealth(currentItem, binding);
                        return;
                    }
                }
                long now = SystemClock.elapsedRealtime();
                if (!FOREGROUND_LOCAL_ROUTES.contains(binding.routeToken)
                        || CatalogMedia3Kernel.isPaused(currentItem)) {
                    clock.breakContinuity();
                    recoverAfter = now + 24_000L;
                    MAIN_HANDLER.postDelayed(this, 1_000L);
                    return;
                }
                try {
                    Object container = NativeCatalogDanmakuBridge.findPlayerContainerForRoute(binding.routeToken);
                    EpisodeBinding current = container == null ? null : bridgeBinding(currentResource(container));
                    if (!sameEpisodeBinding(current, binding) || !binding.mediaUrl.equals(current.mediaUrl)) {
                        removeNativeHealth(currentItem, binding);
                        return;
                    }
                    Object core = XposedHelpers.callMethod(container, "getPlayerCoreService");
                    int state = ((Number) XposedHelpers.callMethod(core, "getState")).intValue();
                    long position = ((Number) XposedHelpers.callMethod(core, "getCurrentPosition")).longValue();
                    if (CatalogMedia3Kernel.hasAdvanced(currentItem)) clock.noteRemotePlaybackStarted();
                    clock.observe(state, position, now);
                    boolean fatal = ((Number) XposedHelpers.callMethod(currentItem, "getItemError")).longValue() != 0L
                            || ((Number) XposedHelpers.callMethod(currentItem, "getPlayerError")).longValue() != 0L;
                    io.github.luckylca.bilienhance.data.media.NativeStartupClock.Snapshot sample = clock.snapshot(now, fatal);
                    boolean media3OwnsItem = CatalogMedia3Kernel.ownsActiveItem(currentItem);
                    if (media3OwnsItem && !media3PolicyReported) {
                        media3PolicyReported = true;
                        log("nativeRecoveryPolicy engine=media3 trigger=playerError");
                    }
                    boolean nearEnd = binding.durationMs > 0L && position >= binding.durationMs - 1_000L;
                    if (!resolving && !exhausted && !nearEnd && canReplaceFailedSource(binding)
                            && sample.allowsRecoveryForEngine(media3OwnsItem)
                            && (fatal || now >= recoverAfter)
                            && (sample.mayRecover() || sample.mayRecoverAfterStall() || sample.mayRecoverAfterError())) {
                        resolving = true;
                        log("nativePlaybackRecoveryStarted format=" + binding.format
                                + " afterStart=" + sample.started + " stationaryMs=" + sample.stationaryMs
                                + " positionMs=" + position + " fatal=" + fatal);
                        recoverFailedSource(binding, sample, retry -> {
                            resolving = false;
                            exhausted = !retry;
                            if (exhausted) CatalogMedia3Kernel.onRecoveryExhausted(currentItem);
                            recoverAfter = SystemClock.elapsedRealtime() + 30_000L;
                            clock.breakContinuity();
                        });
                    }
                } catch (Throwable unavailable) {
                    removeNativeHealth(currentItem, binding);
                    log("nativePlaybackMonitorUnavailable type=" + rootCause(unavailable).getClass().getSimpleName());
                    return;
                }
                MAIN_HANDLER.postDelayed(this, 1_000L);
            }
        }, 1_000L);
    }

    private static void removeNativeHealth(Object item, EpisodeBinding binding) {
        if (item == null) return;
        synchronized (NATIVE_HEALTH_ITEMS) { NATIVE_HEALTH_ITEMS.remove(item, binding); }
    }

    private static boolean canObserveNativeCore(Object item, EpisodeBinding binding) {
        if (!FOREGROUND_LOCAL_ROUTES.contains(binding.routeToken) || !isAuthorizedEpisodeMedia(binding))
            return false;
        synchronized (PLAYER_ITEM_BINDINGS) {
            return PLAYER_ITEM_BINDINGS.get(item) == binding;
        }
    }

    /** Query a bounded native property only for the exact authorized item; -1 means unavailable. */
    private static long nativePropertyLongOrUnavailable(Object item, int property) {
        try {
            Object value = XposedHelpers.callMethod(item, "getNativePropertyLong",
                    property, -1L);
            if (value instanceof Number) return ((Number) value).longValue();
            log("ijkNativePropertyUnavailable property=" + property
                    + " error=UnexpectedValueType");
        } catch (Throwable error) {
            log("ijkNativePropertyUnavailable property=" + property + " error="
                    + rootCause(error).getClass().getSimpleName());
        }
        return -1L;
    }

    private static Object buildPlayViewReply(ClassLoader loader, EpisodeBinding binding)
            throws Exception {
        return buildPlayViewReply(loader, binding, effectiveQuality(binding, 0));
    }

    private static Object buildPlayViewReply(ClassLoader loader, EpisodeBinding binding,
                                             int quality) throws Exception {
        Object mainVodInfo = buildTaggedVodInfo(loader, binding.format, binding.durationMs,
                quality);
        Object episodeVodInfo = buildTaggedVodInfo(loader, binding.format, binding.durationMs,
                quality);
        VOD_INFO_BINDINGS.put(mainVodInfo, binding);
        VOD_INFO_BINDINGS.put(episodeVodInfo, binding);

        Object fragmentInfo = newBuilder(loader,
                "com.bapis.bilibili.playershared.FragmentInfo");
        call(fragmentInfo, "setAid", 0L);
        call(fragmentInfo, "setCid", 0L);
        call(fragmentInfo, "setFragmentTypeValue", 2); // OGV_FRAGMENT.

        Object videoInfo = newBuilder(loader,
                "com.bapis.bilibili.playershared.FragmentVideoInfo");
        call(videoInfo, "setFragmentInfo", build(fragmentInfo));
        call(videoInfo, "setVodInfo", episodeVodInfo);
        call(videoInfo, "setTimelength", binding.durationMs);
        call(videoInfo, "setVideoTypeValue", 2); // BIZ_TYPE_PGC.
        call(videoInfo, "setPlayableStatus", true);

        Object fragmentVideo = newBuilder(loader,
                "com.bapis.bilibili.playershared.FragmentVideo");
        call(fragmentVideo, "addVideos", build(videoInfo));

        Object playArc = newBuilder(loader, "com.bapis.bilibili.playershared.PlayArc");
        call(playArc, "setAid", 0L);
        call(playArc, "setCid", 0L);
        call(playArc, "setVideoTypeValue", 2); // BIZ_TYPE_PGC.
        call(playArc, "setDuration", binding.durationMs / 1000L);
        call(playArc, "setDurationMs", binding.durationMs);
        // 8.98.0 GeminiCommonResolver treats watchTimeLength as the initial playhead, not
        // as the episode's total watchable length. Setting duration here seeks to the end.
        long resume = 0L;
        if ("animeko".equals(binding.subjectIdentity.provider) && applicationContext != null) {
            try {
                resume = CatalogProviderClient.catalogProgress(applicationContext, binding.subjectIdentity,
                        binding.episodeIdentity, false, 0L);
                if (binding.durationMs > 0 && resume >= binding.durationMs - 1_000L) resume = 0L;
            } catch (java.io.IOException unavailable) {
                log("nativeResumeUnavailable error=" + unavailable.getClass().getSimpleName());
            }
        }
        call(playArc, "setWatchTimeLength", resume);
        String resumeKey = binding.routeToken + "/" + binding.episodeIdentity.key;
        if (NATIVE_RESUME_INITIALIZED.add(resumeKey)) {
            NATIVE_INITIAL_RESUME.put(resumeKey, resume);
            if (resume > 0) NATIVE_PENDING_RESUME.put(resumeKey, resume);
        }
        if (resume > 0) log("nativeResumeApplied episode=" + binding.episodeIdentity.remoteKey + " positionMs=" + resume);

        Object business = newBuilder(loader,
                "com.bapis.bilibili.pgc.gateway.player.v2.PlayViewBusinessInfo");
        call(business, "setEpWholeDuration", (int) Math.min(Integer.MAX_VALUE,
                binding.durationMs));
        Object pgcAny = newBuilder(loader,
                "com.bapis.bilibili.app.playerunite.pgcanymodel.PGCAnyModel");
        call(pgcAny, "setBusiness", build(business));
        Object pgcAnyMessage = build(pgcAny);
        Class<?> byteString = XposedHelpers.findClass("com.google.protobuf.ByteString", loader);
        Object encodedValue = XposedHelpers.callStaticMethod(byteString, "copyFrom",
                (Object) (byte[]) XposedHelpers.callMethod(pgcAnyMessage, "toByteArray"));
        Object supplement = newBuilder(loader, "com.google.protobuf.Any");
        call(supplement, "setTypeUrl",
                "type.googleapis.com/bilibili.app.playerunite.pgcanymodel.PGCAnyModel");
        call(supplement, "setValue", encodedValue);

        Object reply = newBuilder(loader,
                "com.bapis.bilibili.app.playerunite.v1.PlayViewUniteReply");
        call(reply, "setVodInfo", mainVodInfo);
        call(reply, "setFragmentVideo", build(fragmentVideo));
        call(reply, "setPlayArc", build(playArc));
        call(reply, "setSupplement", build(supplement));
        return build(reply);
    }

    private static Object buildTaggedVodInfo(ClassLoader loader, String format, long durationMs,
                                             int quality)
            throws Exception {
        Object vodInfo = newBuilder(loader, VOD_INFO);
        call(vodInfo, "setQuality", quality > 0 ? quality : 80);
        call(vodInfo, "setFormat", format);
        call(vodInfo, "setTimelength", durationMs);
        return build(vodInfo);
    }

    private static void deliverReply(Object handler, Object reply) throws Exception {
        XposedHelpers.callMethod(handler, "onNext", reply);
        XposedHelpers.callMethod(handler, "onCompleted");
    }

    private static void deliverError(Object handler, ClassLoader loader, String message)
            throws Exception {
        if (handler == null) return;
        Class<?> errorType = XposedHelpers.findClass("com.bilibili.lib.moss.api.MossException", loader);
        Constructor<?> constructor = errorType.getConstructor(String.class, Throwable.class);
        Object error = constructor.newInstance(message, null);
        XposedHelpers.callMethod(handler, "onError", error);
    }

    private static Object newBuilder(ClassLoader loader, String className) throws Exception {
        Class<?> type = XposedHelpers.findClass(className, loader);
        return XposedHelpers.callStaticMethod(type, "newBuilder");
    }

    private static Object build(Object builder) throws Exception {
        return XposedHelpers.callMethod(builder, "build");
    }

    private static Object call(Object receiver, String method, Object... args) throws Exception {
        return XposedHelpers.callMethod(receiver, method, args);
    }

    private static String requestBvid(Object request) {
        if (request == null) return null;
        try {
            Object value = XposedHelpers.callMethod(request, "getBvid");
            return value instanceof String ? (String) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Read only the official quality selector from the protobuf request, never its contents. */
    private static int requestQuality(Object request) {
        if (request == null) return 0;
        try {
            Object vod = XposedHelpers.callMethod(request, "getVod");
            Object value = XposedHelpers.callMethod(vod, "getQn");
            if (!(value instanceof Number)) return 0;
            long quality = ((Number) value).longValue();
            return quality > 0 && quality <= 1000 ? (int) quality : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static String tokenFromBvid(String bvid) {
        if (bvid == null || !bvid.startsWith(MARKER) || bvid.length() != 36) return null;
        String token = bvid.substring(MARKER.length());
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return null;
        }
        return token;
    }

    private static void trimBindings() {
        if (EPISODES.size() <= MAX_BINDINGS) return;
        Iterator<Map.Entry<Long, EpisodeBinding>> iterator = EPISODES.entrySet().iterator();
        while (EPISODES.size() > MAX_BINDINGS && iterator.hasNext()) {
            Map.Entry<Long, EpisodeBinding> entry = iterator.next();
            EpisodeBinding value = entry.getValue();
            if (EPISODES.remove(entry.getKey(), value)) {
                SELECTED_EPISODES.remove(value.routeToken, entry.getKey());
            }
        }
    }

    private static void removeBindingsForRoute(Map<Object, EpisodeBinding> bindings,
                                               String routeToken) {
        Iterator<Map.Entry<Object, EpisodeBinding>> iterator = bindings.entrySet().iterator();
        while (iterator.hasNext()) {
            if (routeToken.equals(iterator.next().getValue().routeToken)) iterator.remove();
        }
    }

    private static Throwable rootCause(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        return cause;
    }

    private static void log(String message) {
        XposedBridge.log(TAG + ": " + message);
    }

    private static final class EpisodeBinding {
        final long syntheticId;
        final EpisodeRouteKey routeKey;
        final String routeToken;
        final CatalogIdentity subjectIdentity;
        final CatalogIdentity episodeIdentity;
        final String title;
        final String mediaUrl;
        final long durationMs;
        final long bytes;
        final String format;
        final int sourceIndex;
        final boolean localProxy;
        final String userAgent;
        final String referer;
        final String videoCodec;
        final List<PlaybackOption> variants;
        final boolean selectorScanSkipped;

        EpisodeBinding(long syntheticId, String routeToken, CatalogIdentity subjectIdentity,
                       CatalogIdentity episodeIdentity, String title, String mediaUrl,
                       long durationMs, long bytes, String format, int sourceIndex,
                       boolean localProxy, String userAgent,
                       String referer) {
            this(syntheticId, routeToken, subjectIdentity, episodeIdentity, title, mediaUrl,
                    durationMs, bytes, format, sourceIndex, localProxy, userAgent, referer,
                    "unknown", Collections.emptyList());
        }

        EpisodeBinding(long syntheticId, String routeToken, CatalogIdentity subjectIdentity,
                       CatalogIdentity episodeIdentity, String title, String mediaUrl,
                       long durationMs, long bytes, String format, int sourceIndex,
                       boolean localProxy, String userAgent, String referer, String videoCodec) {
            this(syntheticId, routeToken, subjectIdentity, episodeIdentity, title, mediaUrl,
                    durationMs, bytes, format, sourceIndex, localProxy, userAgent, referer,
                    videoCodec, Collections.emptyList());
        }

        EpisodeBinding(long syntheticId, String routeToken, CatalogIdentity subjectIdentity,
                       CatalogIdentity episodeIdentity, String title, String mediaUrl,
                       long durationMs, long bytes, String format, int sourceIndex,
                       boolean localProxy, String userAgent, String referer, String videoCodec,
                       List<PlaybackOption> variants) {
            this(syntheticId, routeToken, subjectIdentity, episodeIdentity, title, mediaUrl,
                    durationMs, bytes, format, sourceIndex, localProxy, userAgent, referer,
                    videoCodec, variants, false);
        }

        EpisodeBinding(long syntheticId, String routeToken, CatalogIdentity subjectIdentity,
                       CatalogIdentity episodeIdentity, String title, String mediaUrl,
                       long durationMs, long bytes, String format, int sourceIndex,
                       boolean localProxy, String userAgent, String referer, String videoCodec,
                       List<PlaybackOption> variants, boolean selectorScanSkipped) {
            this.syntheticId = syntheticId;
            this.routeToken = routeToken;
            this.subjectIdentity = subjectIdentity;
            this.episodeIdentity = episodeIdentity;
            this.routeKey = new EpisodeRouteKey(syntheticId, routeToken,
                    subjectIdentity, episodeIdentity);
            this.title = title;
            this.mediaUrl = mediaUrl;
            this.durationMs = durationMs;
            this.bytes = bytes;
            this.format = format == null ? "mp4" : format;
            this.sourceIndex = sourceIndex;
            this.localProxy = localProxy;
            this.userAgent = userAgent == null ? "" : userAgent;
            this.referer = referer == null ? "" : referer;
            this.videoCodec = "h264".equals(videoCodec) || "h265".equals(videoCodec)
                    || "av1".equals(videoCodec)
                    ? videoCodec : "unknown";
            this.variants = variants == null || variants.isEmpty()
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(variants));
            this.selectorScanSkipped = selectorScanSkipped;
        }

        EpisodeBinding forOption(PlaybackOption option) {
            return new EpisodeBinding(syntheticId, routeToken, subjectIdentity,
                    episodeIdentity, title, option.playbackUrl, option.durationMs, option.bytes,
                    option.format, option.sourceIndex, true, "", "", option.videoCodec,
                    variants, selectorScanSkipped);
        }

        EpisodeBinding forSyntheticEpisode(long id) {
            return new EpisodeBinding(id, routeToken, subjectIdentity, episodeIdentity, title,
                    mediaUrl, durationMs, bytes, format, sourceIndex, localProxy, userAgent,
                    referer, videoCodec, variants, selectorScanSkipped);
        }

        boolean hasMedia() {
            return !TextUtils.isEmpty(mediaUrl) && (durationMs > 0
                    || CatalogPlaybackCapabilities.hasNativeResolver(subjectIdentity.provider));
        }

        boolean canResolve() {
            return !OFFLINE_ROUTES.contains(routeToken) && CatalogPlaybackCapabilities.hasNativeResolver(subjectIdentity.provider)
                    && "subject".equals(subjectIdentity.kind)
                    && "episode".equals(episodeIdentity.kind);
        }
    }

    private static final class PlaybackOption {
        final String playbackUrl;
        final String format;
        final long durationMs;
        final long bytes;
        final int sourceIndex;
        final String sourceKey;
        final String sourceKind;
        final String videoCodec;
        final String displayLabel;
        final int nativeQuality;

        PlaybackOption(String playbackUrl, String format, long durationMs, long bytes,
                int sourceIndex, String sourceKey, String sourceKind, String videoCodec,
                String displayLabel, int nativeQuality) {
            this.playbackUrl = playbackUrl;
            this.format = format;
            this.durationMs = durationMs;
            this.bytes = bytes;
            this.sourceIndex = sourceIndex;
            this.sourceKey = sourceKey == null ? "" : sourceKey;
            this.sourceKind = sourceKind;
            this.videoCodec = videoCodec;
            this.displayLabel = displayLabel;
            this.nativeQuality = nativeQuality;
        }
    }

    static final class PlaybackScope {
        final EpisodeBinding previous;
        PlaybackScope(EpisodeBinding previous) { this.previous = previous; }
    }

    static final class DetailSourceState {
        final String label;
        final List<DetailSourceChoice> choices;
        final boolean canDiscover;
        final boolean visible;
        final boolean resolving;

        DetailSourceState(String label, List<DetailSourceChoice> choices,
                          boolean canDiscover, boolean visible, boolean resolving) {
            this.label = label;
            this.choices = Collections.unmodifiableList(new ArrayList<>(choices));
            this.canDiscover = canDiscover;
            this.visible = visible;
            this.resolving = resolving;
        }
    }

    static final class DetailSourceChoice {
        final String label;
        final String format;
        final boolean selected;
        private final String routeToken;
        private final long syntheticEpisodeId;
        private final CatalogIdentity episodeIdentity;
        private final PlaybackOption option;

        DetailSourceChoice(String routeToken, long syntheticEpisodeId,
                           CatalogIdentity episodeIdentity, PlaybackOption option,
                           boolean selected) {
            this.routeToken = routeToken;
            this.syntheticEpisodeId = syntheticEpisodeId;
            this.episodeIdentity = episodeIdentity;
            this.option = option;
            this.format = option.format;
            this.selected = selected;
            this.label = sourceOnlyLabel(option.displayLabel);
        }
    }

    private static final class RouteSourcePreference {
        final String sourceKey;
        final String sourceKind;
        final String displayLabel;

        RouteSourcePreference(String sourceKey, String sourceKind, String displayLabel) {
            this.sourceKey = sourceKey;
            this.sourceKind = sourceKind;
            this.displayLabel = displayLabel == null || displayLabel.isEmpty()
                    ? "Animeko" : shortSourceLabel(displayLabel);
        }
    }

    private static final class ControlAttempt {
        final String routeToken;
        final int count;
        final long lastAttemptMs;

        ControlAttempt(String routeToken, int count, long lastAttemptMs) {
            this.routeToken = routeToken;
            this.count = count;
            this.lastAttemptMs = lastAttemptMs;
        }
    }

    /**
     * Episode ordinal by episode identity, filled from the detail page's own episode rows.
     *
     * <p>Without it a mapping written from the player carried no ordinal, so it served only exact lookups and
     * never took part in cross-source reuse by position.
     */
    private static final java.util.Map<String, Double> EPISODE_SORTS =
            new java.util.concurrent.ConcurrentHashMap<>();

    static void rememberEpisodeSort(CatalogIdentity episode, double sort) {
        if (episode == null || !"episode".equals(episode.kind)) return;
        if (Double.isNaN(sort) || Double.isInfinite(sort) || sort <= 0) return;
        String key = episode.provider + ":" + episode.kind + ":" + episode.remoteKey;
        EPISODE_SORTS.put(key, sort);
    }

    static double episodeSortFor(CatalogIdentity episode) {
        if (episode == null) return Double.NaN;
        Double sort = EPISODE_SORTS.get(episode.provider + ":" + episode.kind + ":" + episode.remoteKey);
        return sort == null ? Double.NaN : sort;
    }

    static final class PlaybackSelection {
        final String routeToken;
        final CatalogIdentity subjectIdentity;
        final CatalogIdentity episodeIdentity;
        final String title;
        final long durationMs;
        /** Episode ordinal in its source's own numbering, or NaN when the detail page never told us. */
        final double sort;

        PlaybackSelection(String routeToken, CatalogIdentity subjectIdentity,
                          CatalogIdentity episodeIdentity, String title, long durationMs) {
            this(routeToken, subjectIdentity, episodeIdentity, title, durationMs, Double.NaN);
        }

        PlaybackSelection(String routeToken, CatalogIdentity subjectIdentity,
                          CatalogIdentity episodeIdentity, String title, long durationMs,
                          double sort) {
            this.routeToken = routeToken;
            this.subjectIdentity = subjectIdentity;
            this.episodeIdentity = episodeIdentity;
            this.title = title;
            this.durationMs = durationMs;
            this.sort = sort;
        }

        boolean sameAs(PlaybackSelection other) {
            return other != null && routeToken.equals(other.routeToken)
                    && subjectIdentity.equals(other.subjectIdentity)
                    && episodeIdentity.equals(other.episodeIdentity);
        }
    }
}
