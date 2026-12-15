package io.github.luckylca.bilienhance;

import android.content.Context;
import android.os.CancellationSignal;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;
import io.github.luckylca.bilienhance.data.catalog.SiteSourceQueryRegistry;
import io.github.luckylca.bilienhance.data.danmaku.DanmakuTimeline;
import io.github.luckylca.bilienhance.data.danmaku.DanmakuVisibilityIntents;
import io.github.luckylca.bilienhance.data.danmaku.NativeDanmakuVisibilityPolicy;
import io.github.luckylca.bilienhance.data.danmaku.PlaybackRatePolicy;
import io.github.luckylca.bilienhance.data.danmaku.ThirdPartyDanmaku;
import io.github.luckylca.bilienhance.data.media.PlaybackClockStallTracker;
import io.github.luckylca.bilienhance.data.media.PlaybackProgressTracker;
import io.github.luckylca.bilienhance.data.media.PlayerBufferingReason;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Exact Animeko episode to Bilibili's local Chronos RPC bridge. */
final class NativeCatalogDanmakuBridge {
    private static final String TAG = "BiliCacheFix/NativeCatalogDanmaku";
    private static final String REMOTE_HANDLER =
            "tv.danmaku.biliplayerv2.service.interact.biz.chronos.chronosrpc.remote.RemoteServiceHandler";
    private static final String INTERACT_LAYER_SERVICE =
            "tv.danmaku.biliplayerv2.service.interact.biz.InteractLayerService";
    private static final String RUNNER = "com.bilibili.common.chronoscommon.EnhancedChronosPackageRunner";
    private static final String RUNNER_MESSAGE_HANDLER = RUNNER + "$a";
    private static final String RUNNER_CALLBACK =
            "com.bilibili.cron.ChronosPackageRunner$MessageHandledCallback";
    private static final String CHRONOS_REQUEST =
            "com.bilibili.common.chronoscommon.message.Request";
    private static final String CHRONOS_REQUEST_PARSER =
            "com.bilibili.common.chronoscommon.message.b0";
    private static final String CHRONOS_RESPONSE =
            "com.bilibili.common.chronoscommon.message.Response";
    private static final String FASTJSON = "com.alibaba.fastjson.JSON";
    private static final String PACKAGE_MANAGER =
            "com.bilibili.common.chronoscommon.ChronosPackageManager";
    private static final String PACKAGE_SERVICE =
            "com.bilibili.common.chronoscommon.ChronosPackageManager$Service";
    private static final String CHRONOS_PACKAGE = "com.bilibili.cron.ChronosPackage";
    private static final String CHRONOS_FILE_MANAGER =
            "com.bilibili.common.chronoscommon.pkg.FileManager";
    private static final String CHRONOS_MAIN_DFM = "service_danmaku";
    private static final int MAX_CACHED_PACKAGE_BYTES = 20 * 1024 * 1024;
    private static final int MAX_ITEMS = io.github.luckylca.bilienhance.data.danmaku.DanmakuSources.MAX_ITEMS;
    private static final int CHRONOS_LIVE_TYPE = 103;
    private static final long MIN_DFM_BOOTSTRAP_MS = 3_000L;
    private static final long FIXTURE_DURATION_MS = 30_000L;

    private static final AtomicBoolean HOOKED = new AtomicBoolean();
    private static final AtomicBoolean READ_ONLY_CONTROLS_HOOKED = new AtomicBoolean();
    private static final AtomicBoolean PLAYER_CONTAINER_HOOKED = new AtomicBoolean();
    private static final AtomicBoolean CONTROL_LAZY_SERVICE_HOOKED = new AtomicBoolean();
    /** Bounded log counter for the official danmaku toggle passing through untouched. */
    private static final java.util.concurrent.atomic.AtomicInteger TOGGLE_PASSES =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final ExecutorService WORK = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "BiliCacheFix-ChronosBridge");
        thread.setDaemon(true);
        return thread;
    });
    private static final Map<String, CancellationSignal> ACTIVE_REQUESTS =
            new ConcurrentHashMap<>();
    private static final Map<String, List<ThirdPartyDanmaku>> CACHE =
            Collections.synchronizedMap(new LinkedHashMap<String, List<ThirdPartyDanmaku>>(
                    8, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, List<ThirdPartyDanmaku>> eldest) {
                    return size() > 4;
                }
            });
    private static final Map<Object, Boolean> HANDLERS =
            Collections.synchronizedMap(new WeakHashMap<>());
    /** Enhanced runner instance -> the owning player-side RPC provider. */
    private static final Map<Object, Object> REMOTE_HANDLERS_BY_RUNNER =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, String> SCHEDULED =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, String> CATALOG_FIXTURE_STATES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Boolean> CHECK_RETRY_SCHEDULED =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, PlaybackClock> PLAYBACK_CLOCKS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, DanmakuTimeline> TIMELINES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, AnimekoTimelinePoll> ANIMEKO_POLLS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, AnimekoWorkInfoState> ANIMEKO_WORK_INFO =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Boolean> DEFAULT_RENDERER_READY =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Long> DEFAULT_RENDERER_READY_AT =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Boolean> DEFAULT_RENDERER_LOADING =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Boolean> NATIVE_LAYERS_INITIALIZED =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Boolean> PLAYER_CONTAINERS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Integer> PLAYER_CONTAINER_PROBE_STATES =
            Collections.synchronizedMap(new WeakHashMap<>());
    /** How the official renderer was declared ready: matched md5 or matched sandbox dir. */
    private static final Map<Object, String> DEFAULT_RENDERER_READY_VIA =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Boolean> INITIALIZING_CONTAINERS =
            Collections.synchronizedMap(new WeakHashMap<>());
    /** Route token -> the standard Animeko episode Chronos renders for a site-source route. */
    private static final Map<String, CatalogIdentity> DANMAKU_EPISODES =
            Collections.synchronizedMap(new LinkedHashMap<String, CatalogIdentity>(8, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, CatalogIdentity> eldest) {
                    return size() > 8;
                }
            });
    /** Route token -> when its last standard-identity attempt started (ms), bounding retries. */
    private static final Map<String, Long> DANMAKU_EPISODE_REQUESTS =
            Collections.synchronizedMap(new LinkedHashMap<String, Long>(8, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, Long> eldest) {
                    return size() > 8;
                }
            });
    /** Route token -> the last miss status already logged, so a poll cannot repeat a line. */
    private static final Map<String, String> DANMAKU_EPISODE_MISSES =
            Collections.synchronizedMap(new LinkedHashMap<String, String>(8, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, String> eldest) {
                    return size() > 8;
                }
            });
    private static final ThreadLocal<Boolean> PLAYER_CONTAINER_OBSERVER_ACTIVE =
            new ThreadLocal<>();
    private static final Map<Object, Long> DEFAULT_RENDERER_RETRY_AFTER =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, String> DEFAULT_RENDERER_EXPECTED_DIR =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, String> DEFAULT_RENDERER_EXPECTED_MD5 =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, List<Runnable>> DEFAULT_RENDERER_CALLBACKS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Boolean> FIXTURE_PENDING =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, ThirdPartyDanmaku> FIXTURE_ITEMS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Object> FIXTURE_PLAYER_CORES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Long> FIXTURE_STARTED_AT =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Boolean> FIXTURE_CHECK_SCHEDULED =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Long> FIXTURE_LAST_CHECK_SECOND =
            Collections.synchronizedMap(new WeakHashMap<>());
    /** A failed standard match is retried at most this often, per route. */
    private static final long IDENTITY_RETRY_INTERVAL_MS = 60_000L;
    /** When the throttle was last reported, so an every-frame caller cannot flood the log. */
    private static final java.util.Map<String, Long> IDENTITY_THROTTLE_LOGGED =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Containers whose attach-time ordinal has already been reported. */
    private static final java.util.Set<Object> ORDINAL_LOGGED =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    /** Containers already reported as skipped for a non-foreground route. */
    private static final java.util.Set<Object> ATTACH_SKIP_LOGGED =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile Context applicationContext;

    private NativeCatalogDanmakuBridge() {}

    /** Persisted site-episode -> standard-episode mappings; loaded once per process. */
    private static io.github.luckylca.bilienhance.data.catalog.StandardEpisodeMappingStore standardEpisodes() {
        synchronized (DANMAKU_EPISODES) {
            if (STANDARD_EPISODE_STORE == null && applicationContext != null) {
                STANDARD_EPISODE_STORE = new io.github.luckylca.bilienhance.data.catalog
                        .StandardEpisodeMappingStore(new java.io.File(
                        applicationContext.getFilesDir(), "catalog-mappings"));
                STANDARD_EPISODE_STORE.load();
            }
            return STANDARD_EPISODE_STORE;
        }
    }

    private static volatile io.github.luckylca.bilienhance.data.catalog.StandardEpisodeMappingStore
            STANDARD_EPISODE_STORE;

    static void setApplicationContext(Context context) {
        if (context == null) {
            log("danmakuBridgeContextSet hasContext=false");
            return;
        }
        Context app = context.getApplicationContext();
        applicationContext = app == null ? context : app;
        log("danmakuBridgeContextSet hasContext=true package=" + applicationContext.getPackageName());
    }

    private static boolean initializeNativeLayer(Object container,
                                                 NativeCatalogPlaybackBridge.PlaybackSelection selection,
                                                 boolean testFixture, int attempt) {
        try {
            Object interactService = XposedHelpers.callMethod(
                    container, "getInteractLayerService");
            synchronized (NATIVE_LAYERS_INITIALIZED) {
                if (NATIVE_LAYERS_INITIALIZED.containsKey(interactService)) return true;
            }
            Object interactContainer = XposedHelpers.getObjectField(interactService, "g");
            Object existingRemote = XposedHelpers.getObjectField(interactContainer, "P");
            Object existingRunner = existingRemote == null ? null
                    : XposedHelpers.getObjectField(existingRemote, "k");
            if (existingRunner != null && Boolean.TRUE.equals(
                    XposedHelpers.callMethod(existingRunner, "isValid"))) {
                synchronized (NATIVE_LAYERS_INITIALIZED) {
                    NATIVE_LAYERS_INITIALIZED.put(interactService, Boolean.TRUE);
                }
                return true;
            }
            Object params = XposedHelpers.callMethod(interactService, "getDanmakuParams");
            // A third-party route starts with the host's danmaku switch closed (the page is
            // synthetic and never had danmaku behind it), which would leave the 83 rows we just
            // loaded invisible. Show the layer for third-party content and let the user's own
            // toggle turn it off afterwards; the read-only guards keep the composer shut, so this
            // cannot turn into a write path.
            boolean thirdParty = ThirdPartyDanmakuActionPolicy.isThirdPartyProvider(
                    selection.episodeIdentity.provider);
            boolean show = testFixture || thirdParty || (params != null
                    && !Boolean.TRUE.equals(XposedHelpers.callMethod(
                    params, "isDanmakuClosed")));
            ClassLoader loader = container.getClass().getClassLoader();
            Class<?> viewReply = XposedHelpers.findClass(
                    "com.bapis.bilibili.community.service.dm.v1.DmViewReply", loader);
            Object emptyReply = XposedHelpers.callStaticMethod(
                    viewReply, "getDefaultInstance");
            XposedHelpers.callMethod(interactService, "setDmViewReply", emptyReply);
            XposedHelpers.callMethod(interactService, "showDanmaku", show);
            XposedHelpers.callMethod(interactContainer, "l");
            synchronized (NATIVE_LAYERS_INITIALIZED) {
                NATIVE_LAYERS_INITIALIZED.put(interactService, Boolean.TRUE);
            }
            String readyVia;
            synchronized (DEFAULT_RENDERER_READY_VIA) {
                readyVia = DEFAULT_RENDERER_READY_VIA.remove(existingRemote);
            }
            log("catalogChronosLayerInitialized provider="
                    + selection.episodeIdentity.provider + " userDanmakuEnabled=" + show
                    + " rendererReadyVia=" + (readyVia == null ? "unknown" : readyVia)
                    + " testFixture=" + testFixture);
            return true;
        } catch (Throwable error) {
            if (attempt == 0 || attempt == 40)
                log("catalogChronosLayerInitFailed error="
                        + rootCause(error).getClass().getSimpleName());
            return false;
        }
    }

    static boolean install(ClassLoader loader) {
        if (!HOOKED.compareAndSet(false, true)) return true;
        try {
            Class<?> runner = XposedHelpers.findClass(RUNNER, loader);
            XposedHelpers.findAndHookMethod(REMOTE_HANDLER, loader, "initChronosView", runner,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            synchronized (REMOTE_HANDLERS_BY_RUNNER) {
                                REMOTE_HANDLERS_BY_RUNNER.put(param.args[0], param.thisObject);
                            }
                            log("chronosViewConnected");
                            scheduleCheck(param.thisObject, loader);
                        }
                    });
            XposedHelpers.findAndHookMethod(REMOTE_HANDLER, loader, "onPlayerClockChanged",
                        float.class, long.class, Map.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            recordPlaybackClock(param.thisObject, param.args);
                            scheduleFixtureCheck(param.thisObject);
                            scheduleCheck(param.thisObject, loader);
                        }
                    });
            Class<?> callback = XposedHelpers.findClass(RUNNER_CALLBACK, loader);
            XposedHelpers.findAndHookMethod(RUNNER_MESSAGE_HANDLER, loader, "handleMessage",
                    byte[].class, callback, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            replyToSyntheticGetWorkInfo(param, loader);
                        }
                    });
            installReadOnlyDanmakuControlHooks(loader);
            installPlayerContainerHooks(loader);
            installDanmakuToggleSyncHook(loader);
            log("installed initChronosView=true playbackClockHook=true"
                    + " fixtureGetWorkInfoRpc=true");
            return true;
        } catch (Throwable error) {
            HOOKED.set(false);
            log("installUnavailable error=" + rootCause(error).getClass().getSimpleName());
            return false;
        }
    }

    /** Keep the native read toggle usable while preventing writes to an unrelated Bilibili item. */
    private static void installReadOnlyDanmakuControlHooks(ClassLoader loader) {
        if (!READ_ONLY_CONTROLS_HOOKED.compareAndSet(false, true)) return;
        int installed = 0;
        try {
            Class<?> interact = XposedHelpers.findClass(INTERACT_LAYER_SERVICE, loader);
            Class<?> viewReply = XposedHelpers.findClass(
                    "com.bapis.bilibili.community.service.dm.v1.DmViewReply", loader);
            XposedHelpers.findAndHookMethod(interact, "setDmViewReply", viewReply,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Object container = XposedHelpers.getObjectField(
                                        param.thisObject, "f");
                                NativeCatalogPlaybackBridge.PlaybackSelection selection =
                                        NativeCatalogPlaybackBridge
                                                .selectionForPlayerContainer(container);
                                if (danmakuEpisodeFor(selection) == null) return;
                                // The native input/control container samples reply permission
                                // while setDmViewReply dispatches its observers, so prime the
                                // exact third-party player before calling through.
                                XposedHelpers.callMethod(param.thisObject, "enableReply",
                                        Boolean.TRUE);
                                Object reply = param.args[0];
                                if (reply == null) return;
                                boolean closed = Boolean.TRUE.equals(
                                        XposedHelpers.callMethod(reply, "getClosed"));
                                boolean allow = Boolean.TRUE.equals(
                                        XposedHelpers.callMethod(reply, "getAllow"));
                                log("animekoDmViewReplyObserved closed=" + closed
                                        + " allow=" + allow + " exactEpisode=true");
                                String placeholder = String.valueOf(XposedHelpers.callMethod(
                                        reply, "getInputPlaceholder"));
                                if (!closed && !allow && "第三方内容仅支持查看弹幕".equals(
                                        placeholder)) return;
                                Object builder = XposedHelpers.callMethod(reply, "toBuilder");
                                XposedHelpers.callMethod(builder, "setClosed", Boolean.FALSE);
                                // `allow` controls sending permission. Keep third-party episodes
                                // read-only; closed=false independently permits native rendering.
                                XposedHelpers.callMethod(builder, "setAllow", Boolean.FALSE);
                                try {
                                    XposedHelpers.callMethod(builder, "setInputPlaceholder",
                                            "第三方内容仅支持查看弹幕");
                                } catch (Throwable unavailable) {
                                    // Keep the write guards below even if this proto version
                                    // does not expose an input-placeholder setter.
                                }
                                param.args[0] = XposedHelpers.callMethod(builder, "build");
                                log("animekoDanmakuReadOnlyReplyAdapted originalClosed=" + closed
                                        + " originalAllow=" + allow
                                        + " resultClosed=false resultAllow=false exactEpisode=true");
                            } catch (Throwable error) {
                                log("animekoDanmakuControlAdaptFailed error="
                                        + rootCause(error).getClass().getSimpleName());
                            }
                        }

                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object container = XposedHelpers.getObjectField(
                                        param.thisObject, "f");
                                NativeCatalogPlaybackBridge.PlaybackSelection selection =
                                        NativeCatalogPlaybackBridge
                                                .selectionForPlayerContainer(container);
                                if (danmakuEpisodeFor(selection) == null) return;
                                Object service = param.thisObject;
                                Object actual = XposedHelpers.callMethod(
                                        XposedHelpers.callMethod(service, "getDanmakuParams"),
                                        "getDmViewReply");
                                if (actual == null) {
                                    log("animekoDmViewReplyApplied missing=true exactEpisode=true");
                                    return;
                                }
                                Object closed = XposedHelpers.callMethod(actual, "getClosed");
                                Object allow = XposedHelpers.callMethod(actual, "getAllow");
                                Object placeholder = XposedHelpers.callMethod(actual,
                                        "getInputPlaceholder");
                                Object forbidden = XposedHelpers.callMethod(service,
                                        "isDanmakuForbidden");
                                Object visible = XposedHelpers.callMethod(service,
                                        "isDanmakuVisible");
                                Object replyEnabled = XposedHelpers.callMethod(service,
                                        "isEnableReply");
                                log("animekoDmViewReplyApplied closed=" + closed
                                        + " allow=" + allow + " forbidden=" + forbidden
                                        + " visible=" + visible + " replyEnabled="
                                        + replyEnabled + " readOnlyPlaceholder="
                                        + "第三方内容仅支持查看弹幕".contentEquals(
                                                String.valueOf(placeholder))
                                        + " exactEpisode=true");
                            } catch (Throwable error) {
                                log("animekoDmViewReplyApplyCheckFailed error="
                                        + rootCause(error).getClass().getSimpleName());
                            }
                        }
                    });
            installed++;
            installed += hookDanmakuWrite(interact, "sendDanmaku", loader,
                    "tv.danmaku.biliplayerv2.service.interact.core.sender.DanmakuSendParams");
            installed += hookDanmakuWrite(interact, "sendDanmakuV2", loader,
                    "tv.danmaku.biliplayerv2.service.interact.core.sender.DanmakuSendParams");
            installed += hookCommandDanmakuWrite(interact, loader);
            installed += hookDanmakuWrite(interact, "sendUpDanmaku", loader, String.class);
            installed += hookOnlineInfoDanmakuWrite(interact, loader);
            installed += hookAnimekoDanmakuInputEligibility(loader);
            installed += hookAnimekoReadOnlyInputAction(loader);
            log("readOnlyDanmakuControlsHooksInstalled count=" + installed);
        } catch (Throwable error) {
            READ_ONLY_CONTROLS_HOOKED.set(false);
            log("readOnlyDanmakuControlsHooksUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    /** Allow only the local Animeko episode through the native OGV input-bar eligibility gate. */
    private static int hookAnimekoDanmakuInputEligibility(ClassLoader loader) {
        try {
            Class<?> inputService = XposedHelpers.findClass(
                    "com.bilibili.ship.theseus.united.page.danmaku.HalfScreenDanmakuInputService",
                    loader);
            XposedHelpers.findAndHookMethod(inputService, "b", inputService,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Object repository = XposedHelpers.getObjectField(param.args[0], "i");
                                Object interact = XposedHelpers.getObjectField(repository, "c");
                                if (!isAnimekoSelection(interact)) return;
                                Object eligible = XposedHelpers.getObjectField(repository, "q");
                                Object current = XposedHelpers.callMethod(eligible, "getValue");
                                if (Boolean.TRUE.equals(current)) {
                                    XposedHelpers.callMethod(eligible, "setValue", Boolean.FALSE);
                                    log("animekoNativeInputBarGateCleared=true"
                                            + " readOnly=true exactEpisode=true");
                                }
                            } catch (Throwable error) {
                                log("animekoInputEligibilityCheckFailed error="
                                        + rootCause(error).getClass().getSimpleName());
                            }
                        }
                    });
            return 1;
        } catch (Throwable error) {
            log("animekoInputEligibilityHookUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
            return 0;
        }
    }

    /** Keep the native toggle active while preventing the third-party input panel from opening. */
    private static int hookAnimekoReadOnlyInputAction(ClassLoader loader) {
        try {
            Class<?> inputService = XposedHelpers.findClass(
                    "com.bilibili.ship.theseus.united.page.danmaku.HalfScreenDanmakuInputService",
                    loader);
            Method actionMethod = null;
            for (Method method : inputService.getDeclaredMethods()) {
                Class<?>[] parameters = method.getParameterTypes();
                if (!Modifier.isStatic(method.getModifiers()) || !"a".equals(method.getName())
                        || parameters.length != 2 || parameters[0] != inputService
                        || !parameters[1].isInterface()
                        || !parameters[1].getName().endsWith("HalfScreenDanmakuInputService$b")) {
                    continue;
                }
                actionMethod = method;
                break;
            }
            if (actionMethod == null) {
                log("animekoReadOnlyInputActionUnavailable error=ExactActionMethodNotFound");
                return 0;
            }
            XposedBridge.hookMethod(actionMethod, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object service = param.args[0];
                        Object interact = XposedHelpers.getObjectField(service, "t");
                        if (!isAnimekoSelection(interact)) return;
                        if (!isDanmakuInputAction(param.args[1])) {
                            // The danmaku on/off toggle is deliberately never swallowed so the
                            // official renderer keeps control of visibility. Recording the
                            // pass-through is the only log-side proof that the module saw the
                            // toggle on a third-party episode and let it reach the official layer.
                            if (isDanmakuToggleAction(param.args[1])
                                    && TOGGLE_PASSES.incrementAndGet() <= 4)
                                log("thirdPartyDanmakuTogglePassed provider=animeko action=toggle");
                            return;
                        }
                        Object context = XposedHelpers.getObjectField(service, "b");
                        if (context instanceof Context) {
                            Toast.makeText((Context) context, "第三方内容仅支持查看弹幕",
                                    Toast.LENGTH_SHORT).show();
                        }
                        param.setResult(null);
                        log("thirdPartyDanmakuInputOpenBlocked provider=animeko"
                                + " exactEpisode=true readOnly=true");
                    } catch (Throwable error) {
                        log("animekoReadOnlyInputActionCheckFailed error="
                                + rootCause(error).getClass().getSimpleName());
                    }
                }
            });
            return 1;
        } catch (Throwable error) {
            log("animekoReadOnlyInputActionUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
            return 0;
        }
    }

    /** True only for the field-less singleton the official dispatcher turns into the toggle. */
    private static boolean isDanmakuToggleAction(Object action) {
        return action != null
                && ThirdPartyDanmakuActionPolicy.TOGGLE_ACTION.equals(action.getClass().getName());
    }

    private static boolean isDanmakuInputAction(Object action) {
        if (action == null) return false;
        Class<?> type = action.getClass();
        boolean carriesBoolean = false;
        try {
            for (Field field : type.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && field.getType() == boolean.class) {
                    carriesBoolean = true;
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        return ThirdPartyDanmakuActionPolicy.isInputPanelAction(type.getName(), carriesBoolean);
    }

    private static int hookDanmakuWrite(Class<?> interact, String methodName,
                                         ClassLoader loader, String paramsClassName) {
        try {
            Class<?> params = XposedHelpers.findClass(paramsClassName, loader);
            XposedHelpers.findAndHookMethod(interact, methodName, Context.class, params,
                    blockThirdPartyDanmakuWrite(methodName));
            return 1;
        } catch (Throwable error) {
            log("danmakuWriteGuardUnavailable operation=" + methodName
                    + " error=" + rootCause(error).getClass().getSimpleName());
            return 0;
        }
    }

    private static int hookCommandDanmakuWrite(Class<?> interact, ClassLoader loader) {
        try {
            XposedHelpers.findAndHookMethod(interact, "sendCommandDanmaku",
                    Context.class, int.class, Map.class,
                    blockThirdPartyDanmakuWrite("sendCommandDanmaku"));
            return 1;
        } catch (Throwable error) {
            log("danmakuWriteGuardUnavailable operation=sendCommandDanmaku error="
                    + rootCause(error).getClass().getSimpleName());
            return 0;
        }
    }

    private static int hookDanmakuWrite(Class<?> interact, String methodName,
                                         ClassLoader loader, Class<?> parameterType) {
        try {
            XposedHelpers.findAndHookMethod(interact, methodName, Context.class, parameterType,
                    blockThirdPartyDanmakuWrite(methodName));
            return 1;
        } catch (Throwable error) {
            log("danmakuWriteGuardUnavailable operation=" + methodName
                    + " error=" + rootCause(error).getClass().getSimpleName());
            return 0;
        }
    }

    private static int hookOnlineInfoDanmakuWrite(Class<?> interact, ClassLoader loader) {
        try {
            XposedHelpers.findAndHookMethod(interact, "sendOnlineInfoDanmaku",
                    long.class, long.class, String.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            if (!isAnimekoSelection(param.thisObject)) return;
                            param.setResult(null);
                            log("thirdPartyDanmakuWriteBlocked provider=animeko"
                                    + " operation=sendOnlineInfoDanmaku exactEpisode=true");
                        }
                    });
            return 1;
        } catch (Throwable error) {
            log("danmakuWriteGuardUnavailable operation=sendOnlineInfoDanmaku error="
                    + rootCause(error).getClass().getSimpleName());
            return 0;
        }
    }

    private static XC_MethodHook blockThirdPartyDanmakuWrite(String operation) {
        return new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (!isAnimekoSelection(param.thisObject)) return;
                    param.setResult(Boolean.FALSE);
                    log("thirdPartyDanmakuWriteBlocked provider=animeko operation="
                            + operation + " exactEpisode=true");
                } catch (Throwable error) {
                    log("danmakuWriteGuardCheckFailed operation=" + operation
                            + " error=" + rootCause(error).getClass().getSimpleName());
                }
            }
        };
    }

    private static final DanmakuVisibilityIntents VISIBILITY_INTENTS = new DanmakuVisibilityIntents();
    private static final java.util.Set<Method> VISIBILITY_HOOKED = new java.util.HashSet<>();

    /**
     * Record the host's own danmaku switch so the toggle can be followed from the log.
     *
     * <p>The interact layer is initialized with {@code showDanmaku(true)} for third-party routes so
     * the loaded rows are visible; from then on the user's own switch must win. This hook only
     * observes, so a hidden layer stays hidden and nothing here can re-open it.
     */
    private static void observeDanmakuVisibility(Object interactService) {
        Class<?> type = interactService.getClass();
        for (String name : new String[]{"showDanmaku", "hideDanmaku"}) {
            Method method = null;
            try {
                method = type.getMethod(name, boolean.class);
                synchronized (VISIBILITY_HOOKED) {
                    if (!VISIBILITY_HOOKED.add(method)) continue;
                }
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        if (param.args == null || param.args.length != 1
                                || !(param.args[0] instanceof Boolean)) return;
                        String selection = visibilitySelection(param.thisObject);
                        if (selection == null) return;
                        boolean visible = "showDanmaku".equals(name);
                        VISIBILITY_INTENTS.record(param.thisObject, selection, visible,
                                SystemClock.elapsedRealtime());
                        log("nativeDanmakuVisibility via=" + name
                                + " requestedVisible=" + visible
                                + " argument=" + param.args[0] + " thirdParty=true");
                    }
                });
            } catch (Throwable unavailable) {
                if (method != null) synchronized (VISIBILITY_HOOKED) {
                    VISIBILITY_HOOKED.remove(method);
                }
                log("nativeDanmakuVisibilityHookUnavailable method=" + name);
            }
        }
    }

    private static String visibilitySelection(Object layer) {
        try {
            Object container = XposedHelpers.getObjectField(layer, "f");
            NativeCatalogPlaybackBridge.PlaybackSelection selection =
                    NativeCatalogPlaybackBridge.selectionForPlayerContainer(container);
            return selection != null && ThirdPartyDanmakuActionPolicy.isThirdPartyProvider(
                    selection.episodeIdentity.provider)
                    ? selection.routeToken + "/" + selection.episodeIdentity.key : null;
        } catch (Throwable unavailable) {
            return null;
        }
    }

    private static boolean isAnimekoSelection(Object interactService) {
        try {
            Object container = XposedHelpers.getObjectField(interactService, "f");
            NativeCatalogPlaybackBridge.PlaybackSelection selection =
                    NativeCatalogPlaybackBridge.selectionForPlayerContainer(container);
            return selection != null && ThirdPartyDanmakuActionPolicy.isThirdPartyProvider(
                    selection.episodeIdentity.provider);
        } catch (Throwable error) {
            return false;
        }
    }

    private static void installPlayerContainerHooks(ClassLoader loader) {
        if (!PLAYER_CONTAINER_HOOKED.compareAndSet(false, true)) return;
        try {
            Class<?> container = XposedHelpers.findClass("Ch1.g", loader);
            XC_MethodHook observer = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    observePlayerContainer(param.thisObject);
                }
            };
            XC_MethodHook interactObserver = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    observePlayerContainer(param.thisObject);
                    if (param.getResult() != null) observeDanmakuVisibility(param.getResult());
                }
            };
            boolean coreHook = false;
            boolean interactHook = false;
            boolean viewRootHook = false;
            boolean initialControlHook = false;
            for (Class<?> current = container;
                    current != null && current != Object.class && !initialControlHook;
                    current = current.getSuperclass()) {
                for (java.lang.reflect.Method method : current.getDeclaredMethods()) {
                    Class<?>[] parameters = method.getParameterTypes();
                    if ("onViewCreated".equals(method.getName())
                            && parameters.length == 2
                            && parameters[0] == android.view.View.class
                            && parameters[1] == Bundle.class
                            && method.getReturnType() == void.class) {
                        XposedBridge.hookMethod(method, new XC_MethodHook() {
                            @Override protected void afterHookedMethod(MethodHookParam param) {
                                NativeCatalogPlaybackBridge.selectNativeControlsForThirdParty(
                                        param.thisObject, loader);
                            }
                        });
                        initialControlHook = true;
                        break;
                    }
                }
            }
            for (java.lang.reflect.Method method : container.getMethods()) {
                if ("onCreateView".equals(method.getName())
                        && method.getParameterTypes().length == 3
                        && android.view.View.class.isAssignableFrom(method.getReturnType())) {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            if (param.getResult() instanceof android.view.View)
                                NativeCatalogPlaybackBridge.onPlayerContainerViewCreated(
                                        param.thisObject, (android.view.View) param.getResult());
                        }
                    });
                    viewRootHook = true;
                }
                if (method.getParameterTypes().length != 0) continue;
                if ("getPlayerCoreService".equals(method.getName())) {
                    XposedBridge.hookMethod(method, observer);
                    coreHook = true;
                } else if ("getInteractLayerService".equals(method.getName())) {
                    XposedBridge.hookMethod(method, interactObserver);
                    interactHook = true;
                }
            }
            if (!coreHook || !interactHook)
                throw new NoSuchMethodException("Ch1.g player service accessors");
            installControlLazyServiceHook(loader);
            log("nativePlayerContainerHooksInstalled class=Ch1.g viewRoot=" + viewRootHook
                    + " initialControls=" + initialControlHook);
        } catch (Throwable error) {
            PLAYER_CONTAINER_HOOKED.set(false);
            log("nativePlayerContainerHooksUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static final AtomicBoolean DANMAKU_TOGGLE_SYNC_HOOKED = new AtomicBoolean();

    /**
     * Keep the host's own danmaku switch in step with the layer we forced visible.
     *
     * <p>{@code HalfScreenDanmakuInputService.a(service, b)} toggles by reading a derived state flow
     * whose only writer is the layer's visibility, and on a synthetic third-party page that flow is
     * initialised from {@code isDanmakuVisible()} and then never updated again - so after the first
     * tap every later tap reads "still visible" and calls {@code hideDanmaku(true)} again, leaving
     * the switch one-way. This after-hook pushes what the layer actually shows back into that flow,
     * which costs nothing when the host already keeps it current and repairs it when it does not.
     */
    private static void installDanmakuToggleSyncHook(ClassLoader loader) {
        if (!DANMAKU_TOGGLE_SYNC_HOOKED.compareAndSet(false, true)) return;
        try {
            Class<?> service = XposedHelpers.findClass(
                    "com.bilibili.ship.theseus.united.page.danmaku.HalfScreenDanmakuInputService",
                    loader);
            Class<?> action = XposedHelpers.findClass(
                    "com.bilibili.ship.theseus.united.page.danmaku.HalfScreenDanmakuInputService$b",
                    loader);
            XposedHelpers.findAndHookMethod(service, "a", service, action, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length != 2
                            || !service.isInstance(param.args[0])
                            || !isDanmakuToggleAction(param.args[1])) return;
                    syncDanmakuShowState(param.args[0]);
                }
            });
            log("danmakuToggleSyncHookInstalled");
        } catch (Throwable unavailable) {
            DANMAKU_TOGGLE_SYNC_HOOKED.set(false);
            log("danmakuToggleSyncHookUnavailable error="
                    + rootCause(unavailable).getClass().getSimpleName());
        }
    }

    private static void syncDanmakuShowState(Object service) {
        try {
            Object repository = XposedHelpers.getObjectField(service, "i");
            Object layer = XposedHelpers.getObjectField(repository, "c");
            String selection = visibilitySelection(layer);
            if (selection == null) return;
            // The getter can stay stale on synthetic pages. Only this layer's actual call
            // during this toggle can authorize a write back into the host's state flow.
            Boolean intent = VISIBILITY_INTENTS.consume(layer, selection, SystemClock.elapsedRealtime());
            if (intent == null) return;
            Object flow = XposedHelpers.getObjectField(repository, "t");
            XposedHelpers.callMethod(flow, "setValue", intent);
            log("danmakuToggleStateSynced visible=" + intent + " fromRecentCall=true");
        } catch (Throwable error) {
            log("danmakuToggleStateSyncSkipped error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static void installControlLazyServiceHook(ClassLoader loader) {
        if (!CONTROL_LAZY_SERVICE_HOOKED.compareAndSet(false, true)) return;
        try {
            Class<?> lazyService = XposedHelpers.findClass(
                    "com.bilibili.ship.theseus.united.player.oldway.ControlContainerLazyService",
                    loader);
            XposedBridge.hookAllConstructors(lazyService, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object control = XposedHelpers.getObjectField(param.thisObject, "c");
                        NativeCatalogPlaybackBridge.rememberControlContainerLazyService(
                                control, param.thisObject);
                    } catch (Throwable error) {
                        log("nativeControlLazyConfigServiceCaptureFailed error="
                                + rootCause(error).getClass().getSimpleName());
                    }
                }
            });
            log("nativeControlLazyConfigServiceHookInstalled target=Theseus");
        } catch (Throwable error) {
            CONTROL_LAZY_SERVICE_HOOKED.set(false);
            log("nativeControlLazyConfigServiceHookUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    /**
     * The module's application-level hook ran before the host had an Application, and reflection on
     * ActivityThread.currentApplication is blocked, so the bridge had no Context at all - which silently turned
     * every standardEpisodes() call into null and lost the identity mapping. The player container always has a
     * Context, so take it from there the first time a container shows up.
     */
    private static void ensureContextFromContainer(Object container) {
        if (applicationContext != null) return;
        try {
            if (container instanceof android.view.View) {
                setApplicationContext(((android.view.View) container).getContext());
                return;
            }
            Object context = XposedHelpers.callMethod(container, "getContext");
            if (context instanceof Context) setApplicationContext((Context) context);
        } catch (Throwable unavailable) {
            log("danmakuBridgeContextUnavailable error="
                    + rootCause(unavailable).getClass().getSimpleName());
        }
    }

    private static void observePlayerContainer(Object container) {
        if (container == null) return;
        ensureContextFromContainer(container);
        if (Boolean.TRUE.equals(PLAYER_CONTAINER_OBSERVER_ACTIVE.get())) return;
        PLAYER_CONTAINER_OBSERVER_ACTIVE.set(Boolean.TRUE);
        try {
            synchronized (PLAYER_CONTAINERS) { PLAYER_CONTAINERS.put(container, Boolean.TRUE); }
            NativeCatalogPlaybackBridge.PlaybackSelection selection =
                    NativeCatalogPlaybackBridge.selectionForPlayerContainer(container);
            boolean foreground = NativeCatalogPlaybackBridge.hasForegroundLocalRoute();
            // Foreground belongs in the transition key: a container first seen while the bridge did not
            // consider it foreground, then becoming foreground, used to log nothing at all.
            int state = (selection == null ? 0 : 1) | (foreground ? 2 : 0);
            Integer previous;
            synchronized (PLAYER_CONTAINER_PROBE_STATES) {
                previous = PLAYER_CONTAINER_PROBE_STATES.put(container, state);
            }
            // Record why the Chronos layer is or is not attached. Without the provider name a
            // missing danmaku layer for a site source cannot be told apart from a missing route.
            if (previous == null || previous.intValue() != state)
                log("nativePlayerContainerObserved class=" + container.getClass().getName()
                        + " thirdPartySelectionMatched=" + (selection != null)
                        + " foreground=" + foreground
                        + " provider=" + (selection == null
                                ? "none" : selection.episodeIdentity.provider));
            if (!foreground) {
                // The player can be visibly playing while this bridge's own foreground bookkeeping says
                // otherwise, and this gate is what then keeps the danmaku layer off. Name the gate instead of
                // leaving a silent no-attach.
                if (selection != null && ATTACH_SKIP_LOGGED.add(container)) {
                    log("nativeChronosAttachSkipped reason=not_foreground provider="
                            + selection.episodeIdentity.provider);
                }
                return;
            }
            if (selection != null) {
                if (ORDINAL_LOGGED.add(container)) {
                    log("nativeChronosAttachOrdinal provider=" + selection.episodeIdentity.provider
                            + " sort=" + selection.sort);
                }
                NativeCatalogPlaybackBridge.selectNativeControlsForThirdParty(
                        container, container.getClass().getClassLoader());
                requestSiteDanmakuEpisode(selection);
                tryInitializeNativeLayer(container, selection);
            }
        } catch (Throwable error) {
            log("nativePlayerContainerProbeFailed error="
                    + rootCause(error).getClass().getSimpleName());
        } finally {
            PLAYER_CONTAINER_OBSERVER_ACTIVE.remove();
        }
    }

    /** Find the live official container that owns a core service used by a player widget. */
    static Object findPlayerContainerForCore(Object targetCore) {
        if (targetCore == null) return null;
        ArrayList<Object> containers;
        synchronized (PLAYER_CONTAINERS) {
            containers = new ArrayList<>(PLAYER_CONTAINERS.keySet());
        }
        Boolean wasObserving = PLAYER_CONTAINER_OBSERVER_ACTIVE.get();
        PLAYER_CONTAINER_OBSERVER_ACTIVE.set(Boolean.TRUE);
        try {
            for (Object container : containers) {
                if (container == null) continue;
                try {
                    if (XposedHelpers.callMethod(container, "getPlayerCoreService")
                            == targetCore) return container;
                } catch (Throwable ignored) {
                    // A stale weak-map entry or a changed client signature is ignored.
                }
            }
        } finally {
            if (wasObserving == null) PLAYER_CONTAINER_OBSERVER_ACTIVE.remove();
            else PLAYER_CONTAINER_OBSERVER_ACTIVE.set(wasObserving);
        }
        return null;
    }

    static ArrayList<Object> trackedPlayerContainers() {
        synchronized (PLAYER_CONTAINERS) {
            return new ArrayList<>(PLAYER_CONTAINERS.keySet());
        }
    }

    static Object findPlayerContainerForRoute(String routeToken) {
        if (routeToken == null) return null;
        for (Object container : trackedPlayerContainers()) {
            if (container == null) continue;
            NativeCatalogPlaybackBridge.PlaybackSelection selection =
                    NativeCatalogPlaybackBridge.selectionForPlayerContainer(container);
            if (selection != null && routeToken.equals(selection.routeToken)) return container;
            if (selection == null) try {
                Object view = XposedHelpers.callMethod(container, "getView");
                if (!(view instanceof android.view.View) || !((android.view.View) view).isAttachedToWindow())
                    continue;
                Object activity = XposedHelpers.callMethod(container, "getActivity");
                if (activity instanceof android.app.Activity && NativeCatalogDetail.isForegroundRoute(
                        (android.app.Activity) activity, routeToken)) return container;
            } catch (Throwable unavailable) { }
        }
        return null;
    }

    static void onMediaResourceBound() {
        MAIN.post(() -> {
            initializeTrackedContainers(0);
            NativeCatalogPlaybackBridge.showSourcePickerForAuthorizedResources();
        });
    }

    private static void initializeTrackedContainers(int attempt) {
        if (!NativeCatalogPlaybackBridge.hasForegroundLocalRoute()) return;
        ArrayList<Object> containers;
        synchronized (PLAYER_CONTAINERS) {
            containers = new ArrayList<>(PLAYER_CONTAINERS.keySet());
        }
        boolean initialized = false;
        for (Object container : containers) {
            if (container != null && tryInitializeNativeLayer(container)) initialized = true;
        }
        if (!initialized && attempt < 20)
            MAIN.postDelayed(() -> initializeTrackedContainers(attempt + 1), 250L);
    }

    private static boolean tryInitializeNativeLayer(Object container) {
        return tryInitializeNativeLayer(container, null);
    }

    private static boolean tryInitializeNativeLayer(Object container,
            NativeCatalogPlaybackBridge.PlaybackSelection knownSelection) {
        synchronized (INITIALIZING_CONTAINERS) {
            if (INITIALIZING_CONTAINERS.containsKey(container)) return false;
            INITIALIZING_CONTAINERS.put(container, Boolean.TRUE);
        }
        try {
            NativeCatalogPlaybackBridge.PlaybackSelection selection = knownSelection != null
                    ? knownSelection
                    : NativeCatalogPlaybackBridge.selectionForPlayerContainer(container);
            requestSiteDanmakuEpisode(selection);
            boolean animeko = danmakuEpisodeFor(selection) != null;
            boolean fixture = NativeCatalogPlaybackBridge.isLocalHlsTestSelection(selection);
            if (!animeko && !fixture) return false;
            boolean mediaIdentityFree = hasNoBilibiliMediaIdentity(container);
            logCatalogFixtureState(container, fixture
                    ? "eligibilityFixture mediaIdentityFree=" + mediaIdentityFree
                    : "eligibilityAnimeko mediaIdentityFree=" + mediaIdentityFree);
            return mediaIdentityFree
                    && initializeNativeLayer(container, selection, fixture, 0);
        } catch (Throwable error) {
            log("catalogChronosInitProbeFailed error="
                    + rootCause(error).getClass().getSimpleName());
            return false;
        } finally {
            synchronized (INITIALIZING_CONTAINERS) {
                INITIALIZING_CONTAINERS.remove(container);
            }
        }
    }

    /**
     * The ordinary player supplies GetWorkInfo through its business observer. The isolated
     * local test PlayerContainer has no such observer, so the official DFM remains unready
     * even after WorkInfoChange is sent. Answer only this exact local HLS fixture request.
     */
    private static void replyToSyntheticGetWorkInfo(XC_MethodHook.MethodHookParam hook,
                                                    ClassLoader loader) {
        try {
            if (hook.args == null || hook.args.length < 2 || !(hook.args[0] instanceof byte[]))
                return;
            Object enhancedRunner = XposedHelpers.getObjectField(hook.thisObject, "a");
            Object remoteHandler;
            synchronized (REMOTE_HANDLERS_BY_RUNNER) {
                remoteHandler = REMOTE_HANDLERS_BY_RUNNER.get(enhancedRunner);
            }
            if (remoteHandler == null) return;
            Object container = XposedHelpers.getObjectField(remoteHandler, "b");
            boolean playerFixture = NativePlayerExperiment.isActiveDanmakuRenderFixture(container);
            NativeCatalogPlaybackBridge.PlaybackSelection selection = playerFixture ? null
                    : NativeCatalogPlaybackBridge.selectionForPlayerContainer(container);
            boolean catalogFixture = NativeCatalogPlaybackBridge.isLocalHlsTestSelection(selection);
            requestSiteDanmakuEpisode(selection);
            boolean animeko = danmakuEpisodeFor(selection) != null;
            if ((!playerFixture && !catalogFixture && !animeko)
                    || !hasNoBilibiliMediaIdentity(container)) return;

            Class<?> parser = XposedHelpers.findClass(CHRONOS_REQUEST_PARSER, loader);
            Object request = XposedHelpers.callStaticMethod(parser, "b",
                    (Object) hook.args[0]);
            if (request == null || !"GetWorkInfo".equals(
                    XposedHelpers.callMethod(request, "getMethod"))) return;

            byte[] encoded = playerFixture || catalogFixture ? encodeFixtureWorkInfo(loader)
                    : encodeAnimekoWorkInfo(loader, selection, cachedDanmakuCount(
                    danmakuEpisodeFor(selection)));
            XposedHelpers.callMethod(hook.args[1], "onComplete", (Object) encoded);
            hook.setResult(null);
            log(playerFixture ? "fixtureGetWorkInfoReplied source=localAuthorizedHls"
                    : catalogFixture ? "fixtureGetWorkInfoReplied source=nativeCatalogHls"
                    : "animekoGetWorkInfoReplied exactEpisode=true syntheticIds=true");
        } catch (Throwable error) {
            // If the installed build differs from the analyzed RPC contract, leave the native
            // handler untouched and let its own error path run.
            log("syntheticGetWorkInfoUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    /** Encode the exact Response envelope used by EnhancedChronosPackageRunner's dispatcher. */
    private static byte[] encodeFixtureWorkInfo(ClassLoader loader) throws Exception {
        return encodeWorkInfo(loader, "Local authorized test media",
                "Local authorized test media", FIXTURE_DURATION_MS, 1);
    }

    private static byte[] encodeAnimekoWorkInfo(ClassLoader loader,
                                                 NativeCatalogPlaybackBridge.PlaybackSelection selection,
                                                 int danmakuCount) throws Exception {
        String episodeTitle = io.github.luckylca.bilienhance.data.danmaku.ChronosWorkInfoPolicy.title(
                selection.title, "第三方番剧剧集");
        // The renderer schedules rows against this duration. A site-source route often has none, and passing
        // zero leaves the timeline with no span, so the policy substitutes a documented default instead.
        long durationMs = io.github.luckylca.bilienhance.data.danmaku.ChronosWorkInfoPolicy
                .durationMs(selection.durationMs);
        if (io.github.luckylca.bilienhance.data.danmaku.ChronosWorkInfoPolicy
                .durationWasDefaulted(selection.durationMs))
            log("workInfoDurationDefaulted routeDurationMs=" + selection.durationMs
                    + " substituted=" + durationMs);
        return encodeWorkInfo(loader, "第三方番剧", episodeTitle, durationMs, danmakuCount);
    }

    private static int cachedDanmakuCount(CatalogIdentity episodeIdentity) {
        if (episodeIdentity == null) return 0;
        synchronized (CACHE) {
            List<ThirdPartyDanmaku> cached = CACHE.get(identityKey(episodeIdentity));
            return cached == null ? 0 : cached.size();
        }
    }

    private static byte[] encodeWorkInfo(ClassLoader loader, String workTitle,
                                         String videoTitle, long durationMs,
                                         int danmakuCount) throws Exception {
        Class<?> workInfoClass = XposedHelpers.findClass(
                "tv.danmaku.biliplayerv2.service.interact.biz.chronos.chronosrpc.methods.receive.GetWorkInfo$Response",
                loader);
        Object workInfo = XposedHelpers.newInstance(workInfoClass);
        XposedHelpers.callMethod(workInfo, "setWorkId", "0");
        XposedHelpers.callMethod(workInfo, "setVideoId", "0");
        XposedHelpers.callMethod(workInfo, "setWorkTitle", workTitle);
        XposedHelpers.callMethod(workInfo, "setVideoTitle", videoTitle);
        XposedHelpers.callMethod(workInfo, "setVideoList", (Object) new String[]{"0"});
        XposedHelpers.callMethod(workInfo, "setDuration", Long.valueOf(durationMs));
        XposedHelpers.callMethod(workInfo, "setDmCount", Integer.valueOf(
                io.github.luckylca.bilienhance.data.danmaku.ChronosWorkInfoPolicy.dmCount(danmakuCount)));

        Class<?> jsonClass = XposedHelpers.findClass(FASTJSON, loader);
        Object json = XposedHelpers.callStaticMethod(jsonClass, "toJSON", workInfo);
        Class<?> responseClass = XposedHelpers.findClass(CHRONOS_RESPONSE, loader);
        Object response = XposedHelpers.newInstance(responseClass, json);
        XposedHelpers.callMethod(response, "setExtra", Collections.emptyMap());
        Object encoded = XposedHelpers.callMethod(response, "toByteArray");
        if (!(encoded instanceof byte[]) || ((byte[]) encoded).length == 0)
            throw new IllegalStateException("empty Chronos response");
        return (byte[]) encoded;
    }

    /**
     * The Animeko episode Chronos renders for this selection.
     *
     * <p>A native Animeko selection already carries that identity. A CSS1 site row carries
     * {@code animeko_src_<slug>}, which no danmaku endpoint knows, so the only identity the layer
     * may be given is the standard episode this site episode was matched to. Until that match
     * lands there is nothing honest to attach and this returns {@code null}, which keeps the layer
     * off exactly as it was before.
     */
    static CatalogIdentity danmakuEpisodeFor(
            NativeCatalogPlaybackBridge.PlaybackSelection selection) {
        if (selection == null || selection.episodeIdentity == null) return null;
        if ("animeko".equals(selection.episodeIdentity.provider)
                && "episode".equals(selection.episodeIdentity.kind))
            return selection.episodeIdentity;
        if (!ThirdPartyDanmakuActionPolicy.isThirdPartyProvider(
                selection.episodeIdentity.provider)) return null;
        CatalogIdentity inMemory = DANMAKU_EPISODES.get(selection.routeToken);
        if (inMemory != null) return inMemory;
        io.github.luckylca.bilienhance.data.catalog.StandardEpisodeMappingStore store = standardEpisodes();
        if (store == null) return null;
        CatalogIdentity persisted = store.standardFor(selection.episodeIdentity);
        if (persisted == null) persisted = lookupStandardThroughProvider(selection);
        if (persisted != null) {
            DANMAKU_EPISODES.put(selection.routeToken, persisted);
            log("danmakuIdentityRestored provider=" + selection.episodeIdentity.provider
                    + " standardEpisodeId=" + persisted.remoteId);
            return persisted;
        }
        // Reuse only within the same proven site work. Another site's ordinal needs its own canonical match.
        if (!Double.isNaN(selection.sort) && selection.sort > 0) {
            CatalogIdentity byOrdinal = store.standardEpisodeAtSort(selection.subjectIdentity, selection.sort,
                    selection.title, selection.durationMs);
            if (byOrdinal != null) {
                DANMAKU_EPISODES.put(selection.routeToken, byOrdinal);
                log("danmakuIdentityReusedByOrdinal provider=" + selection.episodeIdentity.provider
                        + " sort=" + selection.sort
                        + " standardEpisodeId=" + byOrdinal.remoteId);
                return byOrdinal;
            }
        }
        return null;
    }

    /**
     * The hook runs under the target app's UID and cannot read the module's private store, so a local lookup
     * always misses; ask the provider process, which owns that store, for the exact row and then for the
     * ordinal.
     */
    private static CatalogIdentity lookupStandardThroughProvider(
            NativeCatalogPlaybackBridge.PlaybackSelection selection) {
        Context context = applicationContext;
        if (context == null) return null;
        double sort = selection.sort;
        try {
            CatalogIdentity found = io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient
                    .lookupStandardEpisode(context, selection.episodeIdentity, selection.subjectIdentity, sort,
                            selection.title, selection.durationMs);
            if (found != null) {
                log("danmakuIdentityFromProvider standardEpisodeId=" + found.remoteId
                        + " sort=" + sort);
            }
            return found;
        } catch (java.io.IOException unavailable) {
            log("danmakuIdentityLookupFailed type="
                    + rootCause(unavailable).getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Resolve the standard episode for a site-source route, once, in the module process.
     *
     * <p>The site adapters cannot answer {@code detail()}/{@code episodes()} without the query
     * that produced the row, so the keyword recorded at search time is replayed here. A missing
     * keyword or a non-unique match leaves the route without a mapping: the site identity stays
     * independent and no other work's danmaku is borrowed.
     */
    private static void requestSiteDanmakuEpisode(
            NativeCatalogPlaybackBridge.PlaybackSelection selection) {
        if (selection == null || selection.episodeIdentity == null) return;
        String provider = selection.episodeIdentity.provider;
        if (!SiteSourceQueryRegistry.isSiteProvider(provider)
                || !"episode".equals(selection.episodeIdentity.kind)) {
            // Silent returns here made "the request never fired" indistinguishable from "the match
            // returned nothing" when a second source's episode showed no danmaku at all.
            long now = SystemClock.elapsedRealtime();
            synchronized (DANMAKU_EPISODE_REQUESTS) {
                Long lastLog = IDENTITY_THROTTLE_LOGGED.get(selection.routeToken);
                if (lastLog == null || now - lastLog >= IDENTITY_RETRY_INTERVAL_MS) {
                    IDENTITY_THROTTLE_LOGGED.put(selection.routeToken, now);
                    log("siteDanmakuIdentityRequestSkipped provider=" + provider
                            + " reason=" + (SiteSourceQueryRegistry.isSiteProvider(provider)
                            ? "not_episode" : "not_site_provider"));
                }
            }
            return;
        }
        if (DANMAKU_EPISODES.containsKey(selection.routeToken)) return;
        long now = SystemClock.elapsedRealtime();
        synchronized (DANMAKU_EPISODE_REQUESTS) {
            Long last = DANMAKU_EPISODE_REQUESTS.get(selection.routeToken);
            if (last != null && now - last < IDENTITY_RETRY_INTERVAL_MS) {
                // The layer asks on every container touch, so this used to print once per call - thousands of
                // identical lines per episode, which buried everything else in the log. Report at most once per
                // retry interval per route.
                Long lastLog = IDENTITY_THROTTLE_LOGGED.get(selection.routeToken);
                if (lastLog == null || now - lastLog >= IDENTITY_RETRY_INTERVAL_MS) {
                    IDENTITY_THROTTLE_LOGGED.put(selection.routeToken, now);
                    log("siteDanmakuIdentityRequestThrottled provider=" + provider
                            + " sinceLastMs=" + (now - last));
                }
                return;
            }
            DANMAKU_EPISODE_REQUESTS.put(selection.routeToken, now);
        }
        Context context = applicationContext;
        // A route opened from Bilibili's own third-party list never went through the catalog search, so the
        // recorded keyword is absent; the selection's title names the work and is a valid query.
        io.github.luckylca.bilienhance.data.danmaku.IdentityQueryPolicy.Query resolved =
                io.github.luckylca.bilienhance.data.danmaku.IdentityQueryPolicy.resolve(
                        SiteSourceQueryRegistry.queryFor(selection.subjectIdentity), selection.title);
        String query = resolved.text;
        log("siteDanmakuIdentityRequested provider=" + provider
                + " querySource=" + resolved.source
                + " episodeKey=" + selection.episodeIdentity.key);
        if (context == null || query.isEmpty()) {
            logIdentityMiss(selection.routeToken, provider,
                    context == null ? "no_context" : "keyword_not_recorded");
            return;
        }
        CancellationSignal signal = new CancellationSignal();
        try {
            WORK.execute(() -> {
                try {
                    // Bracket the cross-process call: without these two lines a hung catalog process and a
                    // match that simply returned nothing looked identical - both produced silence.
                    log("siteDanmakuIdentityMatchStarted provider=" + provider);
                    long matchStartedMs = SystemClock.elapsedRealtime();
                    CatalogProviderClient.CanonicalEpisodeMatch match =
                            CatalogProviderClient.matchCanonicalEpisode(context,
                                    selection.subjectIdentity, selection.episodeIdentity,
                                    query, signal);
                    log("siteDanmakuIdentityMatchReturned provider=" + provider
                            + " status=" + (match == null ? "null" : safeMatchStatus(match.status))
                            + " tookMs=" + (SystemClock.elapsedRealtime() - matchStartedMs));
                    if (match == null || match.episode == null) {
                        logIdentityMiss(selection.routeToken, provider,
                                match == null ? "no_result" : match.status);
                        return;
                    }
                    DANMAKU_EPISODES.put(selection.routeToken, match.episode);
                    // Persist through the provider process, which shares the module's storage. Writing
                    // locally put the row in the target app's private files, where the module page and the
                    // lab could never read it back.
                    try {
                        int mappings = io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient
                                .putStandardEpisodeMapping(context, selection.episodeIdentity,
                                        selection.subjectIdentity, selection.sort,
                                        match.episode, selection.title, selection.durationMs);
                        log("standardEpisodeMappingPersisted via=provider mappings=" + mappings);
                    } catch (java.io.IOException persistFailed) {
                        log("standardEpisodeMappingPersistFailed type="
                                + rootCause(persistFailed).getClass().getSimpleName()
                                + " detail=" + safeMatchStatus(persistFailed.getMessage()));
                    }
                    log("siteDanmakuIdentityMatched provider=" + provider
                            + " standardSubjectId=" + match.subject.remoteId
                            + " standardEpisodeId=" + match.episode.remoteId
                            + " matchSource=" + (match.matchSource.isEmpty()
                            ? "unknown" : match.matchSource));
                    prefetch(selection.routeToken, match.subject, match.episode, selection.durationMs);
                    MAIN.post(() -> initializeTrackedContainers(0));
                } catch (Throwable error) {
                    if (!signal.isCanceled())
                        log("siteDanmakuIdentityFailed provider=" + provider
                                + " error=" + rootCause(error).getClass().getSimpleName());
                }
            });
        } catch (RuntimeException rejected) {
            log("siteDanmakuIdentityRejected provider=" + provider
                    + " error=" + rejected.getClass().getSimpleName());
        }
    }

    /** Keeps a provider-supplied status from putting arbitrary text into the log. */
    private static String safeMatchStatus(String status) {
        if (status == null || status.isEmpty()) return "empty";
        return status.matches("[a-z_]{1,64}") ? status : "invalid";
    }

    /** One line per route and status: a 250 ms player poll must not rewrite the same miss. */
    private static void logIdentityMiss(String routeToken, String provider, String status) {
        synchronized (DANMAKU_EPISODE_MISSES) {
            if (status.equals(DANMAKU_EPISODE_MISSES.put(routeToken, status))) return;
        }
        log("siteDanmakuIdentityMiss status=" + status + " provider=" + provider);
    }

    /** True while this identity still belongs to the route the player is playing. */
    private static boolean isDanmakuRouteSelection(String routeToken, CatalogIdentity identity) {
        if (NativeCatalogPlaybackBridge.isRouteSelection(routeToken, identity)) return true;
        // A matched standard identity stands in for its site route, which keeps the site identity.
        return identity != null && identity.equals(DANMAKU_EPISODES.get(routeToken));
    }

    /** Called after a user selects an Animeko catalog episode, before playback starts. */
    static void prefetch(String routeToken, CatalogIdentity subject, CatalogIdentity episode, long durationMs) {
        if (routeToken == null || episode == null || !"animeko".equals(episode.provider)
                || !"episode".equals(episode.kind) || episode.remoteId <= 0) return;
        String key = identityKey(episode);
        synchronized (CACHE) {
            if (CACHE.containsKey(key)) return;
        }
        CancellationSignal signal = new CancellationSignal();
        CancellationSignal previous = ACTIVE_REQUESTS.put(routeToken, signal);
        if (previous != null) previous.cancel();
        Context context = applicationContext;
        if (context == null) {
            ACTIVE_REQUESTS.remove(routeToken, signal);
            return;
        }
        try {
            WORK.execute(() -> {
                try {
                    if (!isDanmakuRouteSelection(routeToken, episode)) return;
                    CatalogProviderClient.loadDanmakuSources(context, subject, episode, durationMs, signal, loaded -> {
                        if (signal.isCanceled() || !isDanmakuRouteSelection(routeToken, episode)) return;
                        List<ThirdPartyDanmaku> immutable = loaded.items;
                        synchronized (CACHE) { CACHE.put(key, immutable); }
                        log("sourceItemsReady count=" + immutable.size() + " incomplete=" + loaded.incomplete
                                + " animeko=" + loaded.counts.getOrDefault("animeko", 0)
                                + " dandanplay=" + loaded.counts.getOrDefault("dandanplay", 0)
                                + " dandanplayState=" + loaded.statuses.getOrDefault("dandanplay", "pending"));
                        scheduleMatchingHandlers(key);
                    });
                } catch (Throwable error) {
                    if (!signal.isCanceled())
                        log("sourceFetchFailed error="
                                + rootCause(error).getClass().getSimpleName());
                } finally {
                    ACTIVE_REQUESTS.remove(routeToken, signal);
                }
            });
        } catch (RuntimeException rejected) {
            ACTIVE_REQUESTS.remove(routeToken, signal);
            signal.cancel();
            log("sourceFetchRejected error=" + rejected.getClass().getSimpleName());
        }
    }

    static void cancelRoute(String routeToken) {
        if (routeToken == null) return;
        CancellationSignal signal = ACTIVE_REQUESTS.remove(routeToken);
        if (signal != null) signal.cancel();
    }

    static void clearRoute(String routeToken) {
        cancelRoute(routeToken);
        synchronized (TIMELINES) {
            TIMELINES.entrySet().removeIf(entry -> entry.getValue().hasRoute(routeToken));
        }
        synchronized (ANIMEKO_POLLS) {
            ANIMEKO_POLLS.entrySet().removeIf(entry ->
                    routeToken.equals(entry.getValue().selection.routeToken));
        }
        synchronized (ANIMEKO_WORK_INFO) {
            ANIMEKO_WORK_INFO.entrySet().removeIf(entry ->
                    routeToken.equals(entry.getValue().routeToken));
        }
    }

    /** Action-gated renderer smoke test; never called from the normal playback route. */
    static boolean sendFixtureDanmaku(Object playerContainer, Object playerCore) {
        try {
            Object handler = remoteHandler(playerContainer);
            if (handler == null) {
                log("fixtureRequestRejected reason=missingHandler");
                return false;
            }
            if (!runnerValid(handler)) {
                log("fixtureRequestRejected reason=runnerInvalid");
                return false;
            }
            if (!hasNoBilibiliMediaIdentity(playerContainer)) {
                log("fixtureRequestRejected reason=mediaIdentityPresent");
                return false;
            }
            synchronized (FIXTURE_PENDING) {
                if (FIXTURE_PENDING.containsKey(handler)) return true;
                FIXTURE_PENDING.put(handler, Boolean.TRUE);
            }
            synchronized (FIXTURE_PLAYER_CORES) {
                FIXTURE_PLAYER_CORES.put(handler, playerCore);
            }
            boolean rendererReady = isDefaultRendererReady(handler);
            log("fixtureRequestAccepted rendererReady=" + rendererReady);
            Runnable waitForSurface = () -> waitForFixtureSurface(
                    handler, playerContainer, playerCore, 0);
            if (rendererReady) MAIN.post(waitForSurface);
            else ensureDefaultRenderer(handler, waitForSurface);
            return true;
        } catch (Throwable error) {
            log("fixtureSendFailed error=" + rootCause(error).getClass().getSimpleName());
            return false;
        }
    }

    private static void sendCatalogHlsFixture(Object handler, Object playerContainer) {
        try {
            NativeCatalogPlaybackBridge.PlaybackSelection selection =
                    NativeCatalogPlaybackBridge.selectionForPlayerContainer(playerContainer);
            if (!NativeCatalogPlaybackBridge.isLocalHlsTestSelection(selection)
                    || !hasNoBilibiliMediaIdentity(playerContainer) || !runnerValid(handler)) return;
            synchronized (FIXTURE_PENDING) {
                if (FIXTURE_PENDING.containsKey(handler)) return;
                FIXTURE_PENDING.put(handler, Boolean.TRUE);
            }
            Object playerCore = XposedHelpers.callMethod(
                    playerContainer, "getPlayerCoreService");
            Object rawPosition = XposedHelpers.callMethod(playerCore, "getCurrentPosition");
            if (rawPosition instanceof Number
                    && ((Number) rawPosition).longValue() >= FIXTURE_DURATION_MS - 250L) {
                synchronized (FIXTURE_PENDING) { FIXTURE_PENDING.remove(handler); }
                logCatalogFixtureState(handler, "fixtureSkippedAtEndOfMedia");
                return;
            }
            synchronized (FIXTURE_PLAYER_CORES) {
                FIXTURE_PLAYER_CORES.put(handler, playerCore);
            }
            Runnable waitForSurface = () -> waitForFixtureSurface(
                    handler, playerContainer, playerCore, 0);
            if (isDefaultRendererReady(handler)) MAIN.post(waitForSurface);
            else ensureDefaultRenderer(handler, waitForSurface);
            log("catalogFixtureRequestAccepted rendererReady="
                    + isDefaultRendererReady(handler));
        } catch (Throwable error) {
            log("catalogFixtureSendFailed error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static boolean isActiveFixtureSession(Object container) {
        if (NativePlayerExperiment.isActiveDanmakuRenderFixture(container)) return true;
        NativeCatalogPlaybackBridge.PlaybackSelection selection =
                NativeCatalogPlaybackBridge.selectionForPlayerContainer(container);
        return NativeCatalogPlaybackBridge.isLocalHlsTestSelection(selection);
    }

    private static void waitForFixtureSurface(Object handler, Object playerContainer,
                                              Object playerCore, int attempt) {
        synchronized (FIXTURE_PENDING) {
            if (!FIXTURE_PENDING.containsKey(handler)) return;
        }
        if (!runnerValid(handler) || !hasNoBilibiliMediaIdentity(playerContainer)) {
            synchronized (FIXTURE_PENDING) { FIXTURE_PENDING.remove(handler); }
            log("fixtureSendFailed error=PlayerSessionChanged");
            return;
        }
        if (!isDefaultRendererReady(handler)) {
            synchronized (FIXTURE_PENDING) { FIXTURE_PENDING.remove(handler); }
            log("fixtureSendFailed error=RendererUnavailable");
            return;
        }
        if (!isDefaultRendererDispatchReady(handler)) {
            MAIN.postDelayed(() -> waitForFixtureSurface(
                    handler, playerContainer, playerCore, attempt), 250L);
            return;
        }
        if (!isChronosSurfaceDrawable(handler)) {
            if (attempt >= 40 && attempt >= 0) {
                synchronized (FIXTURE_PENDING) { FIXTURE_PENDING.remove(handler); }
                log("fixtureSendFailed error=SurfaceLayoutTimeout");
                return;
            }
            MAIN.postDelayed(() -> waitForFixtureSurface(
                    handler, playerContainer, playerCore, attempt < 0 ? -1 : attempt + 1), 250L);
            return;
        }
        if (attempt >= 0) {
            if (!prepareFixtureWorkInfo(handler)) {
                synchronized (FIXTURE_PENDING) { FIXTURE_PENDING.remove(handler); }
                log("fixtureSendFailed error=LocalWorkInfoUnavailable");
                return;
            }
            log("fixtureWorkerBootstrapWaitMs=1500");
            MAIN.postDelayed(() -> waitForFixtureSurface(
                    handler, playerContainer, playerCore, -1), 1_500L);
            return;
        }
        try {
            if (!isActiveFixtureSession(playerContainer))
                throw new IllegalStateException("fixture session no longer active");
            boolean catalogFixture = NativeCatalogPlaybackBridge.isLocalHlsTestSelection(
                    NativeCatalogPlaybackBridge.selectionForPlayerContainer(playerContainer));
            ThirdPartyDanmaku fixture = new ThirdPartyDanmaku("chronos-fixture-timed", "",
                    10_000L, 0xFFFFFF,
                    catalogFixture ? "BCF CATALOG CHRONOS" : "BCF TIMED CHRONOS",
                    ThirdPartyDanmaku.Location.NORMAL);
            synchronized (FIXTURE_ITEMS) { FIXTURE_ITEMS.put(handler, fixture); }
            synchronized (FIXTURE_STARTED_AT) {
                FIXTURE_STARTED_AT.put(handler, SystemClock.elapsedRealtime());
            }
            log(catalogFixture
                    ? "catalogFixtureDanmakuQueued source=test-only targetPlaybackMs=10000"
                    : "fixtureDanmakuQueued source=test-only targetPlaybackMs=10000");
            scheduleFixtureCheck(handler);
        } catch (Throwable error) {
            synchronized (FIXTURE_PENDING) { FIXTURE_PENDING.remove(handler); }
            log("fixtureSendFailed error=" + rootCause(error).getClass().getSimpleName());
        }
    }

    /**
     * A real Bilibili play session receives WorkInfoChange before its DFM provider processes
     * custom danmaku. The isolated local test player has no server response, so seed the same
     * Chronos-only context using zero IDs. This never edits MediaResource or calls a Bilibili API.
     */
    private static boolean prepareFixtureWorkInfo(Object handler) {
        try {
            Object container = XposedHelpers.getObjectField(handler, "b");
            if (!hasNoBilibiliMediaIdentity(container)) return false;
            Object interactService = XposedHelpers.callMethod(
                    container, "getInteractLayerService");
            Object danmakuParams = XposedHelpers.callMethod(
                    interactService, "getDanmakuParams");
            // The isolated player installed its empty DmViewReply before the official DFM
            // package was available. Resend the current native config now, after load, so the
            // default provider receives the same initialization sequence as an ordinary page.
            XposedHelpers.callMethod(handler, "updateDanmakuParam", danmakuParams, false);
            log("fixtureDanmakuParamsResent syntheticMediaOnly=true");
            XposedHelpers.callMethod(handler, "updateCurrentWorkChanged", "0", "0");
            ClassLoader loader = handler.getClass().getClassLoader();
            Class<?> responseClass = XposedHelpers.findClass(
                    "tv.danmaku.biliplayerv2.service.interact.biz.chronos.chronosrpc.methods.receive.GetWorkInfo$Response",
                    loader);
            Object workInfo = XposedHelpers.newInstance(responseClass);
            XposedHelpers.callMethod(workInfo, "setWorkId", "0");
            XposedHelpers.callMethod(workInfo, "setVideoId", "0");
            XposedHelpers.callMethod(workInfo, "setWorkTitle", "Local authorized test media");
            XposedHelpers.callMethod(workInfo, "setVideoTitle", "Local authorized test media");
            XposedHelpers.callMethod(workInfo, "setDuration", Long.valueOf(FIXTURE_DURATION_MS));
            XposedHelpers.callMethod(workInfo, "setDmCount", Integer.valueOf(3));
            XposedHelpers.callMethod(handler, "updateCurrentWorkInfo", workInfo);
            log("fixtureWorkInfoSent syntheticZeroIds=true durationMs=" + FIXTURE_DURATION_MS);
            return true;
        } catch (Throwable error) {
            log("fixtureWorkInfoFailed error="
                    + rootCause(error).getClass().getSimpleName());
            return false;
        }
    }

    private static void scheduleCheck(Object handler, ClassLoader loader) {
        if (handler == null) return;
        NativeCatalogPlaybackBridge.PlaybackSelection selection;
        try {
            Object container = XposedHelpers.getObjectField(handler, "b");
            selection = NativeCatalogPlaybackBridge.selectionForPlayerContainer(container);
        } catch (Throwable ignored) {
            return;
        }
        requestSiteDanmakuEpisode(selection);
        boolean animeko = danmakuEpisodeFor(selection) != null;
        boolean catalogFixture = NativeCatalogPlaybackBridge.isLocalHlsTestSelection(selection);
        if (!animeko && !catalogFixture) return;
        boolean firstHandlerObservation;
        synchronized (HANDLERS) {
            firstHandlerObservation = !HANDLERS.containsKey(handler);
            HANDLERS.put(handler, Boolean.TRUE);
        }
        if (catalogFixture && firstHandlerObservation)
            logCatalogFixtureState(handler, "chronosHandlerMatched");
        synchronized (SCHEDULED) {
            if (SCHEDULED.containsKey(handler)) return;
            SCHEDULED.put(handler, "checking");
        }
        try {
            WORK.execute(() -> {
                try {
                    dispatchIfReady(handler, loader);
                } finally {
                    synchronized (SCHEDULED) { SCHEDULED.remove(handler); }
                }
            });
        } catch (RuntimeException rejected) {
            synchronized (SCHEDULED) { SCHEDULED.remove(handler); }
        }
    }

    private static void scheduleMatchingHandlers(String key) {
        ArrayList<Object> handlers = new ArrayList<>();
        synchronized (HANDLERS) { handlers.addAll(HANDLERS.keySet()); }
        for (Object handler : handlers) {
            if (handler != null) scheduleCheck(handler,
                    handler.getClass().getClassLoader());
        }
    }

    private static void dispatchIfReady(Object handler, ClassLoader loader) {
        try {
            Object container = XposedHelpers.getObjectField(handler, "b");
            NativeCatalogPlaybackBridge.PlaybackSelection selection =
                    NativeCatalogPlaybackBridge.selectionForPlayerContainer(container);
            boolean catalogFixture = NativeCatalogPlaybackBridge.isLocalHlsTestSelection(selection);
            if (catalogFixture) {
                if (!hasNoBilibiliMediaIdentity(container)) {
                    logCatalogFixtureState(handler, "blockedMediaIdentity");
                    return;
                }
                if (!runnerValid(handler)) {
                    logCatalogFixtureState(handler, "blockedRunner");
                    return;
                }
                if (!isDefaultRendererReady(handler)) {
                    logCatalogFixtureState(handler, "loadingDfm");
                    ensureDefaultRenderer(handler, () -> scheduleCheck(handler, loader));
                    return;
                }
                if (!isDefaultRendererDispatchReady(handler)) {
                    logCatalogFixtureState(handler, "waitingDfmBootstrap");
                    scheduleCheckAfter(handler, loader, defaultRendererBootstrapDelay(handler));
                    return;
                }
                if (!isChronosSurfaceDrawable(handler)) {
                    logCatalogFixtureState(handler, "waitingChronosSurface");
                    scheduleCheckAfter(handler, loader, 250L);
                    return;
                }
                logCatalogFixtureState(handler, "readyToSend");
                sendCatalogHlsFixture(handler, container);
                return;
            }
            CatalogIdentity danmakuEpisode = danmakuEpisodeFor(selection);
            if (danmakuEpisode == null) return;
            String key = identityKey(danmakuEpisode);
            List<ThirdPartyDanmaku> items;
            synchronized (CACHE) { items = CACHE.get(key); }
            if (items == null || items.isEmpty()
                    || !NativeCatalogPlaybackBridge.isSelectionCurrentForPlayerContainer(
                    container, selection) || !runnerValid(handler)) return;
            if (!hasNoBilibiliMediaIdentity(container)) return;

            if (!isDefaultRendererReady(handler)) {
                ensureDefaultRenderer(handler, () -> scheduleCheck(handler, loader));
                return;
            }
            if (!isDefaultRendererDispatchReady(handler)) {
                MAIN.postDelayed(() -> scheduleCheck(handler, loader), 250L);
                return;
            }
            if (!ensureAnimekoWorkInfo(handler, container, selection, items, loader)) return;
            String timelineScope = selection.routeToken + "|" + key;
            DanmakuTimeline timeline;
            synchronized (TIMELINES) {
                timeline = TIMELINES.computeIfAbsent(handler, ignored -> new DanmakuTimeline());
            }
            ensureAnimekoTimelinePoll(handler, container, selection, key, timelineScope,
                    items, timeline);
        } catch (Throwable error) {
            log("nativeChronosLookupFailed error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static long defaultRendererBootstrapDelay(Object handler) {
        Long loadedAt;
        synchronized (DEFAULT_RENDERER_READY_AT) {
            loadedAt = DEFAULT_RENDERER_READY_AT.get(handler);
        }
        if (loadedAt == null) return 250L;
        long remaining = MIN_DFM_BOOTSTRAP_MS
                - (System.currentTimeMillis() - loadedAt.longValue());
        return Math.max(1L, Math.min(1_000L, remaining));
    }

    private static void scheduleCheckAfter(Object handler, ClassLoader loader, long delayMs) {
        if (handler == null) return;
        synchronized (CHECK_RETRY_SCHEDULED) {
            if (CHECK_RETRY_SCHEDULED.containsKey(handler)) return;
            CHECK_RETRY_SCHEDULED.put(handler, Boolean.TRUE);
        }
        boolean posted = MAIN.postDelayed(() -> {
            synchronized (CHECK_RETRY_SCHEDULED) {
                CHECK_RETRY_SCHEDULED.remove(handler);
            }
            scheduleCheck(handler, loader);
        }, Math.max(1L, delayMs));
        if (!posted) {
            synchronized (CHECK_RETRY_SCHEDULED) {
                CHECK_RETRY_SCHEDULED.remove(handler);
            }
        }
    }

    /** Seed the official DFM with local zero-ID metadata for this exact Animeko episode. */
    private static boolean ensureAnimekoWorkInfo(
            Object handler, Object container,
            NativeCatalogPlaybackBridge.PlaybackSelection selection,
            List<ThirdPartyDanmaku> items, ClassLoader loader) {
        synchronized (ANIMEKO_WORK_INFO) {
            AnimekoWorkInfoState current = ANIMEKO_WORK_INFO.get(handler);
            if (current != null && current.matches(selection)) {
                if (current.ready) return true;
                if (current.scheduled) return false;
            }
            ANIMEKO_WORK_INFO.put(handler, new AnimekoWorkInfoState(selection, false, true));
        }
        boolean posted = MAIN.post(() -> {
            try {
                NativeCatalogPlaybackBridge.PlaybackSelection current =
                        NativeCatalogPlaybackBridge.selectionForPlayerContainer(container);
                if (!selection.sameAs(current)
                        || !NativeCatalogPlaybackBridge.isSelectionCurrentForPlayerContainer(
                        container, selection)
                        || !hasNoBilibiliMediaIdentity(container)
                        || !runnerValid(handler)
                        || !isDefaultRendererReady(handler)
                        || !isChronosSurfaceDrawable(handler)) {
                    setAnimekoWorkInfoState(handler, selection, false, false);
                    MAIN.postDelayed(() -> scheduleCheck(handler, loader), 500L);
                    return;
                }
                Object interactService = XposedHelpers.callMethod(
                        container, "getInteractLayerService");
                Object danmakuParams = XposedHelpers.callMethod(
                        interactService, "getDanmakuParams");
                XposedHelpers.callMethod(handler, "updateDanmakuParam", danmakuParams, false);
                XposedHelpers.callMethod(handler, "updateCurrentWorkChanged", "0", "0");
                Object workInfo = buildAnimekoWorkInfo(loader, selection,
                        Math.min(items.size(), MAX_ITEMS));
                XposedHelpers.callMethod(handler, "updateCurrentWorkInfo", workInfo);
                setAnimekoWorkInfoState(handler, selection, true, false);
                log("animekoChronosWorkInfoReady exactEpisode=true syntheticIds=true"
                        + " danmakuCount=" + Math.min(items.size(), MAX_ITEMS));
                MAIN.postDelayed(() -> scheduleCheck(handler, loader), 1_500L);
            } catch (Throwable error) {
                setAnimekoWorkInfoState(handler, selection, false, false);
                log("animekoChronosWorkInfoFailed error="
                        + rootCause(error).getClass().getSimpleName());
                MAIN.postDelayed(() -> scheduleCheck(handler, loader), 1_000L);
            }
        });
        if (!posted) setAnimekoWorkInfoState(handler, selection, false, false);
        return false;
    }

    private static Object buildAnimekoWorkInfo(
            ClassLoader loader, NativeCatalogPlaybackBridge.PlaybackSelection selection,
            int count) throws Exception {
        Class<?> type = XposedHelpers.findClass(
                "tv.danmaku.biliplayerv2.service.interact.biz.chronos.chronosrpc.methods.receive.GetWorkInfo$Response",
                loader);
        Object workInfo = XposedHelpers.newInstance(type);
        String title = selection.title == null || selection.title.trim().isEmpty()
                ? "第三方番剧剧集" : selection.title;
        XposedHelpers.callMethod(workInfo, "setWorkId", "0");
        XposedHelpers.callMethod(workInfo, "setVideoId", "0");
        XposedHelpers.callMethod(workInfo, "setWorkTitle", "第三方番剧");
        XposedHelpers.callMethod(workInfo, "setVideoTitle", title);
        XposedHelpers.callMethod(workInfo, "setVideoList", (Object) new String[]{"0"});
        XposedHelpers.callMethod(workInfo, "setDuration", Long.valueOf(selection.durationMs));
        XposedHelpers.callMethod(workInfo, "setDmCount", Integer.valueOf(
                Math.max(0, Math.min(MAX_ITEMS, count))));
        return workInfo;
    }

    private static void setAnimekoWorkInfoState(
            Object handler, NativeCatalogPlaybackBridge.PlaybackSelection selection,
            boolean ready, boolean scheduled) {
        synchronized (ANIMEKO_WORK_INFO) {
            AnimekoWorkInfoState current = ANIMEKO_WORK_INFO.get(handler);
            if (current != null && current.matches(selection))
                ANIMEKO_WORK_INFO.put(handler,
                        new AnimekoWorkInfoState(selection, ready, scheduled));
        }
    }

    private static void dispatchLiveItems(Object handler, List<ThirdPartyDanmaku> items,
                                          String identityScope) throws Exception {
        Object container = XposedHelpers.getObjectField(handler, "b");
        if (!hasNoBilibiliMediaIdentity(container))
            throw new IllegalStateException("Bilibili media identity present");
        Object interactService = XposedHelpers.callMethod(container, "getInteractLayerService");
        int count = Math.min(items.size(), DanmakuTimeline.MAX_ITEMS_PER_TICK);
        for (int index = 0; index < count; index++) {
            ThirdPartyDanmaku source = items.get(index);
            String localId = source.localChronosId(identityScope);
            Map<String, Object> extra = new LinkedHashMap<>(source.chronosLiveExtra());
            // Keep the authorized render fixture visually unambiguous on device. Real source
            // items retain the mapped source font size.
            if (identityScope.startsWith("fixture:")) extra.put("font_size", 48);
            XposedHelpers.callMethod(interactService, "addDanmaku",
                    localId, CHRONOS_LIVE_TYPE, extra, (Object) null);
        }
    }

    private static void ensureAnimekoTimelinePoll(Object handler, Object container,
                                                   NativeCatalogPlaybackBridge.PlaybackSelection selection,
                                                   String key, String timelineScope,
                                                   List<ThirdPartyDanmaku> items,
                                                   DanmakuTimeline timeline) {
        AnimekoTimelinePoll state;
        AnimekoTimelinePoll replaced = null;
        synchronized (ANIMEKO_POLLS) {
            state = ANIMEKO_POLLS.get(handler);
            if (state == null || !state.selection.sameAs(selection)
                    || !state.key.equals(key)) {
                replaced = state;
                state = new AnimekoTimelinePoll(container, selection, key, timelineScope,
                        items, timeline);
                ANIMEKO_POLLS.put(handler, state);
            } else {
                state.items = items;
            }
        }
        if (replaced != null) unregisterAnimekoBufferingObserver(replaced);
        postAnimekoTimelinePoll(handler, state, 0L);
    }

    private static void postAnimekoTimelinePoll(Object handler,
                                                AnimekoTimelinePoll state,
                                                long delayMs) {
        synchronized (ANIMEKO_POLLS) {
            if (ANIMEKO_POLLS.get(handler) != state || state.scheduled) return;
            state.scheduled = true;
        }
        boolean posted = MAIN.postDelayed(() -> runAnimekoTimelinePoll(handler, state), delayMs);
        if (!posted) {
            synchronized (ANIMEKO_POLLS) {
                if (ANIMEKO_POLLS.get(handler) == state) state.scheduled = false;
            }
        }
    }

    /** Read the installed client's speed directly; keep Chronos timing tied to native controls. */
    private static float readOfficialPlaybackRate(Object playerCore,
            AnimekoTimelinePoll state, float fallbackRate) {
        try {
            Object rawRate = XposedHelpers.callMethod(playerCore, "getPlaySpeed", false);
            if (rawRate instanceof Number) {
                float rate = ((Number) rawRate).floatValue();
                if (PlaybackRatePolicy.isValid(rate)) {
                    state.playbackRateReadFailureLogged = false;
                    return rate;
                }
            }
            if (!state.playbackRateReadFailureLogged)
                log("animekoChronosPlaybackRateReadFailed reason=invalidNativeValue");
        } catch (Throwable error) {
            if (!state.playbackRateReadFailureLogged)
                log("animekoChronosPlaybackRateReadFailed error="
                        + rootCause(error).getClass().getSimpleName());
        }
        state.playbackRateReadFailureLogged = true;
        return PlaybackRatePolicy.normalize(fallbackRate, 1.0f);
    }

    /** Poll only a selected, synthetic Animeko session; all renderer calls stay on main. */
    private static void runAnimekoTimelinePoll(Object handler, AnimekoTimelinePoll state) {
        synchronized (ANIMEKO_POLLS) {
            if (ANIMEKO_POLLS.get(handler) != state) return;
            state.scheduled = false;
        }
        Object container = state.container.get();
        if (container == null) {
            stopAnimekoTimelinePoll(handler, state);
            return;
        }
        long nextDelayMs = 500L;
        try {
            NativeCatalogPlaybackBridge.PlaybackSelection current =
                    NativeCatalogPlaybackBridge.selectionForPlayerContainer(container);
            if (current == null || !state.selection.sameAs(current)
                    || !hasNoBilibiliMediaIdentity(container)) {
                stopAnimekoTimelinePoll(handler, state);
                return;
            }
            if (!runnerValid(handler) || !isDefaultRendererReady(handler)
                    || !isDefaultRendererDispatchReady(handler)
                    || !isChronosSurfaceDrawable(handler)) {
                postAnimekoTimelinePoll(handler, state, 250L);
                return;
            }
            Object playerCore = XposedHelpers.callMethod(container, "getPlayerCoreService");
            Object rawPosition = XposedHelpers.callMethod(playerCore, "getCurrentPosition");
            if (!(rawPosition instanceof Number)) {
                postAnimekoTimelinePoll(handler, state, 500L);
                return;
            }
            long positionMs = ((Number) rawPosition).longValue();
            state.latestPositionMs = positionMs;
            PlaybackClock previous;
            synchronized (PLAYBACK_CLOCKS) { previous = PLAYBACK_CLOCKS.get(handler); }
            float fallbackRate = previous == null ? 1.0f : previous.playbackRate;
            float rate = readOfficialPlaybackRate(playerCore, state, fallbackRate);
            PlaybackClock clock = new PlaybackClock(positionMs, rate,
                    SystemClock.elapsedRealtime());
            synchronized (PLAYBACK_CLOCKS) { PLAYBACK_CLOCKS.put(handler, clock); }

            Object rawState = XposedHelpers.callMethod(playerCore, "getState");
            boolean playing = "4".equals(String.valueOf(rawState));
            registerAnimekoBufferingObserver(playerCore,
                    container.getClass().getClassLoader(), state);
            String safeState = rawState instanceof Number
                    ? String.valueOf(((Number) rawState).intValue())
                    : rawState == null ? "null" : rawState.getClass().getSimpleName();
            if (!safeState.equals(state.lastPlayerState)) {
                state.lastPlayerState = safeState;
                log("animekoPlayerCoreStateChanged state=" + safeState
                        + " positionMs=" + positionMs);
            }
            long observedAtMs = SystemClock.elapsedRealtime();
            PlaybackClockStallTracker.Event stallEvent = state.stallTracker.observe(
                    playing, positionMs, state.selection.durationMs, observedAtMs);
            if (stallEvent == PlaybackClockStallTracker.Event.STALLED) {
                log("animekoPlayerClockStalled positionMs=" + positionMs
                        + " durationMs=" + state.selection.durationMs
                        + " stalledForMs=" + state.stallTracker.stalledForMs(observedAtMs)
                        + " state=" + safeState);
            } else if (stallEvent == PlaybackClockStallTracker.Event.RECOVERED) {
                log("animekoPlayerClockAdvancedAfterStall positionMs=" + positionMs
                        + " state=" + safeState);
            }
            if (state.progress.observe(playing, positionMs) && !state.progressConfirmed) {
                state.progressConfirmed = true;
                log("officialPlaybackProgressConfirmed provider=animeko playerCore=official"
                        + " advancingPositionSamples=" + state.progress.advancingSamples()
                        + " playbackPositionMs=" + positionMs + " state=4");
            }
            if (!playing) {
                if (state.wasPlaying) log("animekoChronosPausedPolling noNewItemsSent=true");
                state.wasPlaying = false;
                postAnimekoTimelinePoll(handler, state, 750L);
                return;
            }
            state.wasPlaying = true;
            nextDelayMs = 250L;
            if (!nativeDanmakuVisible(container, state)) {
                postAnimekoTimelinePoll(handler, state, nextDelayMs);
                return;
            }
            DanmakuTimeline.Batch batch = state.timeline.poll(state.timelineScope,
                    state.items, positionMs, rate);
            if (state.lastTimelineGeneration != batch.generation) {
                state.lastTimelineGeneration = batch.generation;
                log("animekoChronosTimelineGenerationChanged generation="
                        + batch.generation + " playbackPositionMs=" + positionMs);
            }
            if (batch.expiredCount > 0) {
                log("animekoChronosItemsSkippedLate count=" + batch.expiredCount
                        + " generation=" + batch.generation
                        + " playbackPositionMs=" + positionMs
                        + " playbackRate=" + rate);
            }
            if (!batch.items.isEmpty()) {
                try {
                    dispatchLiveItems(handler, batch.items,
                            state.key + "|seek:" + batch.generation);
                    long firstSourceTimeMs = Long.MAX_VALUE;
                    long lastSourceTimeMs = Long.MIN_VALUE;
                    for (ThirdPartyDanmaku item : batch.items) {
                        if (item == null) continue;
                        firstSourceTimeMs = Math.min(firstSourceTimeMs, item.playTimeMillis);
                        lastSourceTimeMs = Math.max(lastSourceTimeMs, item.playTimeMillis);
                    }
                    long maxDispatchLatenessMs = firstSourceTimeMs == Long.MAX_VALUE
                            ? 0L : Math.max(0L, positionMs - firstSourceTimeMs);
                    log("nativeChronosItemsSent count=" + batch.items.size()
                            + " source=animeko adapter=officialLiveCommonModel"
                            + " skippedLate=" + batch.expiredCount
                            + " generation=" + batch.generation
                            + " playbackPositionMs=" + positionMs
                            + " playbackRate=" + rate
                            + " sourceTimeMinMs=" + firstSourceTimeMs
                            + " sourceTimeMaxMs=" + lastSourceTimeMs
                            + " maxDispatchLatenessMs=" + maxDispatchLatenessMs);
                } catch (Throwable error) {
                    state.timeline.retry(batch);
                    log("nativeChronosSendFailed error="
                            + rootCause(error).getClass().getSimpleName());
                }
            }
        } catch (Throwable error) {
            log("nativeChronosPollFailed error="
                    + rootCause(error).getClass().getSimpleName());
        }
        postAnimekoTimelinePoll(handler, state, nextDelayMs);
    }

    /** Respect the target client's switch, availability, and restriction state for this route. */
    private static boolean nativeDanmakuVisible(Object container, AnimekoTimelinePoll state) {
        try {
            Object service = XposedHelpers.callMethod(container, "getInteractLayerService");
            Object enabledValue = XposedHelpers.callMethod(service, "isDanmakuEnable");
            Object forbiddenValue = XposedHelpers.callMethod(service, "isDanmakuForbidden");
            Object visibleValue = XposedHelpers.callMethod(service, "isDanmakuVisible");
            if (!(enabledValue instanceof Boolean) || !(forbiddenValue instanceof Boolean)
                    || !(visibleValue instanceof Boolean))
                throw new IllegalStateException("unexpected native danmaku state type");
            boolean allowed = NativeDanmakuVisibilityPolicy.shouldDispatch(
                    (Boolean) enabledValue, (Boolean) forbiddenValue, (Boolean) visibleValue);
            state.nativeVisibilityReadFailureLogged = false;
            if (state.lastNativeDanmakuVisible == null
                    || state.lastNativeDanmakuVisible.booleanValue() != allowed) {
                state.lastNativeDanmakuVisible = allowed;
                log("animekoChronosNativeDisplayGate allowed=" + allowed);
            }
            return allowed;
        } catch (Throwable error) {
            state.lastNativeDanmakuVisible = null;
            if (!state.nativeVisibilityReadFailureLogged) {
                state.nativeVisibilityReadFailureLogged = true;
                log("animekoChronosNativeDisplayGateUnavailable error="
                        + rootCause(error).getClass().getSimpleName() + " failClosed=true");
            }
            return false;
        }
    }

    private static void stopAnimekoTimelinePoll(Object handler, AnimekoTimelinePoll expected) {
        AnimekoTimelinePoll stopped = null;
        synchronized (ANIMEKO_POLLS) {
            AnimekoTimelinePoll current = ANIMEKO_POLLS.get(handler);
            if (expected == null || current == expected) {
                stopped = ANIMEKO_POLLS.remove(handler);
                if (stopped == null) stopped = expected;
            }
        }
        if (stopped != null) unregisterAnimekoBufferingObserver(stopped);
    }

    /** Register the installed client's exact buffering callbacks only for this Animeko session. */
    private static void registerAnimekoBufferingObserver(Object playerCore, ClassLoader loader,
                                                           AnimekoTimelinePoll state) {
        synchronized (state) {
            if (state.bufferingRegistrationAttempted || state.bufferingClosed) return;
            state.bufferingRegistrationAttempted = true;
        }
        Object observer = null;
        try {
            Class<?> observerType = XposedHelpers.findClass(
                    "tv.danmaku.biliplayerv2.service.BufferingObserver", loader);
            if (!observerType.isInterface()
                    || !hasBufferingObserverContract(observerType)) {
                throw new NoSuchMethodException("BufferingObserver contract mismatch");
            }
            observer = java.lang.reflect.Proxy.newProxyInstance(observerType.getClassLoader(),
                    new Class<?>[]{observerType}, (proxy, method, args) -> {
                        String name = method.getName();
                        if (method.getDeclaringClass() == Object.class) {
                            if ("toString".equals(name))
                                return "BiliCacheFixAnimekoBufferingObserver";
                            if ("hashCode".equals(name))
                                return System.identityHashCode(proxy);
                            if ("equals".equals(name))
                                return args != null && args.length == 1 && proxy == args[0];
                        }
                        if ("onBufferingStart".equals(name) && args != null
                                && args.length == 1 && args[0] instanceof Number) {
                            int reason = ((Number) args[0]).intValue();
                            long now = SystemClock.elapsedRealtime();
                            synchronized (state) {
                                if (state.bufferingClosed) return null;
                                state.bufferingStartAtMs = now;
                                state.bufferingReason = reason;
                            }
                            log("animekoOfficialBufferingStarted reason="
                                    + PlayerBufferingReason.label(reason)
                                    + " reasonCode=" + reason
                                    + " playbackPositionMs=" + state.latestPositionMs);
                        } else if ("onBufferingEnd".equals(name)) {
                            long now = SystemClock.elapsedRealtime();
                            long startedAt;
                            int reason;
                            synchronized (state) {
                                if (state.bufferingClosed) return null;
                                startedAt = state.bufferingStartAtMs;
                                reason = state.bufferingReason;
                                state.bufferingStartAtMs = -1L;
                                state.bufferingReason = -1;
                            }
                            log("animekoOfficialBufferingEnded reason="
                                    + PlayerBufferingReason.label(reason)
                                    + " reasonCode=" + reason
                                    + " bufferingDurationMs="
                                    + (startedAt < 0L ? -1L : Math.max(0L, now - startedAt))
                                    + " playbackPositionMs=" + state.latestPositionMs);
                        }
                        return null;
                    });
            XposedHelpers.callMethod(playerCore, "registerBufferingState", observer);
            synchronized (state) {
                if (state.bufferingClosed) {
                    XposedHelpers.callMethod(playerCore, "unregisterBufferingState", observer);
                    return;
                }
                state.playerCore = new WeakReference<>(playerCore);
                state.bufferingObserver = observer;
            }
            log("animekoOfficialBufferingObserverRegistered api=BufferingObserver");
        } catch (Throwable error) {
            synchronized (state) {
                state.bufferingObserver = null;
                state.playerCore = null;
            }
            log("animekoOfficialBufferingObserverUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static boolean hasBufferingObserverContract(Class<?> observerType) {
        boolean start = false;
        boolean end = false;
        for (Method method : observerType.getMethods()) {
            if ("onBufferingStart".equals(method.getName())
                    && method.getParameterTypes().length == 1
                    && method.getParameterTypes()[0] == int.class
                    && method.getReturnType() == void.class) start = true;
            if ("onBufferingEnd".equals(method.getName())
                    && method.getParameterTypes().length == 0
                    && method.getReturnType() == void.class) end = true;
        }
        return start && end;
    }

    private static void unregisterAnimekoBufferingObserver(AnimekoTimelinePoll state) {
        if (state == null) return;
        Object playerCore;
        Object observer;
        synchronized (state) {
            if (state.bufferingClosed) return;
            state.bufferingClosed = true;
            playerCore = state.playerCore == null ? null : state.playerCore.get();
            observer = state.bufferingObserver;
            state.playerCore = null;
            state.bufferingObserver = null;
        }
        if (playerCore == null || observer == null) return;
        try {
            XposedHelpers.callMethod(playerCore, "unregisterBufferingState", observer);
            log("animekoOfficialBufferingObserverUnregistered");
        } catch (Throwable error) {
            log("animekoOfficialBufferingObserverUnregisterFailed error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static final class AnimekoTimelinePoll {
        final WeakReference<Object> container;
        final NativeCatalogPlaybackBridge.PlaybackSelection selection;
        final String key;
        final String timelineScope;
        final DanmakuTimeline timeline;
        volatile long latestPositionMs = -1L;
        volatile List<ThirdPartyDanmaku> items;
        boolean scheduled;
        boolean wasPlaying;
        boolean progressConfirmed;
        boolean playbackRateReadFailureLogged;
        boolean nativeVisibilityReadFailureLogged;
        Boolean lastNativeDanmakuVisible;
        String lastPlayerState = "";
        boolean bufferingRegistrationAttempted;
        boolean bufferingClosed;
        long bufferingStartAtMs = -1L;
        int bufferingReason = -1;
        WeakReference<Object> playerCore;
        Object bufferingObserver;
        long lastTimelineGeneration = -1L;
        final PlaybackProgressTracker progress = new PlaybackProgressTracker();
        final PlaybackClockStallTracker stallTracker = new PlaybackClockStallTracker();

        AnimekoTimelinePoll(Object container,
                            NativeCatalogPlaybackBridge.PlaybackSelection selection,
                            String key, String timelineScope, List<ThirdPartyDanmaku> items,
                            DanmakuTimeline timeline) {
            this.container = new WeakReference<>(container);
            this.selection = selection;
            this.key = key;
            this.timelineScope = timelineScope;
            this.items = items;
            this.timeline = timeline;
        }
    }

    private static void recordPlaybackClock(Object handler, Object[] args) {
        if (handler == null || args == null || args.length < 2
                || !(args[0] instanceof Number) || !(args[1] instanceof Number)) return;
        float rate = ((Number) args[0]).floatValue();
        long positionMs = ((Number) args[1]).longValue();
        if (positionMs < 0L || Float.isNaN(rate) || Float.isInfinite(rate)) return;
        synchronized (PLAYBACK_CLOCKS) {
            PLAYBACK_CLOCKS.put(handler,
                    new PlaybackClock(positionMs, rate, SystemClock.elapsedRealtime()));
        }
    }

    private static void scheduleFixtureCheck(Object handler) {
        if (handler == null) return;
        synchronized (FIXTURE_ITEMS) {
            if (!FIXTURE_ITEMS.containsKey(handler)) return;
        }
        synchronized (FIXTURE_CHECK_SCHEDULED) {
            if (FIXTURE_CHECK_SCHEDULED.containsKey(handler)) return;
            FIXTURE_CHECK_SCHEDULED.put(handler, Boolean.TRUE);
        }
        boolean posted = MAIN.post(() -> {
            try {
                refreshFixturePlaybackClock(handler);
                dispatchFixtureIfDue(handler);
            } finally {
                synchronized (FIXTURE_CHECK_SCHEDULED) {
                    FIXTURE_CHECK_SCHEDULED.remove(handler);
                }
                if (hasPendingFixture(handler)) {
                    Long started;
                    synchronized (FIXTURE_STARTED_AT) { started = FIXTURE_STARTED_AT.get(handler); }
                    if (started == null || SystemClock.elapsedRealtime() - started < 120_000L)
                        MAIN.postDelayed(() -> scheduleFixtureCheck(handler), 100L);
                    else {
                        clearFixture(handler);
                        log("fixtureScheduledDanmakuSkipped reason=wallClockTimeout");
                    }
                }
            }
        });
        if (!posted) {
            synchronized (FIXTURE_CHECK_SCHEDULED) {
                FIXTURE_CHECK_SCHEDULED.remove(handler);
            }
        }
    }

    private static void dispatchFixtureIfDue(Object handler) {
        try {
            ThirdPartyDanmaku fixture;
            synchronized (FIXTURE_ITEMS) { fixture = FIXTURE_ITEMS.get(handler); }
            if (fixture == null) return;
            Object container = XposedHelpers.getObjectField(handler, "b");
            if (!isActiveFixtureSession(container)
                    || !hasNoBilibiliMediaIdentity(container)) {
                clearFixture(handler);
                return;
            }
            PlaybackClock clock;
            synchronized (PLAYBACK_CLOCKS) { clock = PLAYBACK_CLOCKS.get(handler); }
            String gate = "ready";
            if (!runnerValid(handler)) gate = "runner";
            else if (!isDefaultRendererReady(handler)) gate = "dfm";
            else if (!isDefaultRendererDispatchReady(handler)) gate = "bootstrap";
            else if (!isChronosSurfaceDrawable(handler)) gate = "surface";
            if (!"ready".equals(gate)) {
                logFixtureCheck(handler, clock, "blocked=" + gate);
                return;
            }
            if (clock == null || SystemClock.elapsedRealtime() - clock.capturedAtMs > 2_000L) {
                logFixtureCheck(handler, clock, "blocked=clockStale");
                return;
            }
            DanmakuTimeline timeline;
            synchronized (TIMELINES) {
                timeline = TIMELINES.computeIfAbsent(handler, ignored -> new DanmakuTimeline());
            }
            NativeCatalogPlaybackBridge.PlaybackSelection selection =
                    NativeCatalogPlaybackBridge.selectionForPlayerContainer(container);
            boolean catalogFixture = NativeCatalogPlaybackBridge.isLocalHlsTestSelection(selection);
            String timelineScope = catalogFixture ? "fixture:catalog-hls" : "fixture:hls";
            DanmakuTimeline.Batch batch = timeline.poll(timelineScope,
                    Collections.singletonList(fixture), clock.positionMs, clock.playbackRate);
            if (batch.items.isEmpty()) {
                if (batch.expiredCount > 0) {
                    log("fixtureScheduledDanmakuSkipped reason=playbackTimePassed");
                    clearFixture(handler);
                } else logFixtureCheck(handler, clock, "waiting=target");
                return;
            }
            try {
                dispatchLiveItems(handler, batch.items,
                        timelineScope + "|seek:" + batch.generation);
                log("fixtureScheduledDanmakuSent count=1 adapter=officialLiveCommonModel"
                        + " fixture=" + (catalogFixture ? "nativeCatalogHls" : "nativePlayerHls")
                        + " playbackPositionMs=" + clock.positionMs
                        + " targetPlaybackMs=" + fixture.playTimeMillis);
                clearFixture(handler);
            } catch (Throwable dispatchError) {
                timeline.retry(batch);
                throw dispatchError;
            }
        } catch (Throwable error) {
            log("fixtureScheduledDanmakuFailed error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static void logFixtureCheck(Object handler, PlaybackClock clock, String state) {
        long positionMs = clock == null ? -1L : clock.positionMs;
        long second = positionMs < 0L ? -1L : positionMs / 1000L;
        synchronized (FIXTURE_LAST_CHECK_SECOND) {
            Long previous = FIXTURE_LAST_CHECK_SECOND.get(handler);
            if (previous != null && previous == second) return;
            FIXTURE_LAST_CHECK_SECOND.put(handler, second);
        }
        log("fixtureCheck playbackPositionMs=" + positionMs + " state=" + state);
    }

    private static void logCatalogFixtureState(Object key, String state) {
        if (key == null || state == null) return;
        String previous;
        synchronized (CATALOG_FIXTURE_STATES) {
            previous = CATALOG_FIXTURE_STATES.put(key, state);
        }
        if (!state.equals(previous)) log("catalogChronosState " + state);
    }

    private static void clearFixture(Object handler) {
        synchronized (FIXTURE_ITEMS) { FIXTURE_ITEMS.remove(handler); }
        synchronized (FIXTURE_PLAYER_CORES) { FIXTURE_PLAYER_CORES.remove(handler); }
        synchronized (FIXTURE_STARTED_AT) { FIXTURE_STARTED_AT.remove(handler); }
        synchronized (FIXTURE_PENDING) { FIXTURE_PENDING.remove(handler); }
        synchronized (FIXTURE_LAST_CHECK_SECOND) {
            FIXTURE_LAST_CHECK_SECOND.remove(handler);
        }
    }

    private static boolean hasPendingFixture(Object handler) {
        synchronized (FIXTURE_ITEMS) { return FIXTURE_ITEMS.containsKey(handler); }
    }

    private static void refreshFixturePlaybackClock(Object handler) {
        try {
            Object playerCore;
            synchronized (FIXTURE_PLAYER_CORES) { playerCore = FIXTURE_PLAYER_CORES.get(handler); }
            if (playerCore == null) return;
            Object result = XposedHelpers.callMethod(playerCore, "getCurrentPosition");
            if (!(result instanceof Number)) return;
            PlaybackClock previous;
            synchronized (PLAYBACK_CLOCKS) { previous = PLAYBACK_CLOCKS.get(handler); }
            float rate = previous == null ? 1.0f : previous.playbackRate;
            recordPlaybackClock(handler, new Object[]{rate, ((Number) result).longValue()});
        } catch (Throwable error) {
            logFixtureCheck(handler, null,
                    "blocked=playerClock:" + rootCause(error).getClass().getSimpleName());
        }
    }

    private static final class AnimekoWorkInfoState {
        final String routeToken;
        final CatalogIdentity episodeIdentity;
        final boolean ready;
        final boolean scheduled;

        AnimekoWorkInfoState(
                NativeCatalogPlaybackBridge.PlaybackSelection selection,
                boolean ready, boolean scheduled) {
            this.routeToken = selection.routeToken;
            this.episodeIdentity = selection.episodeIdentity;
            this.ready = ready;
            this.scheduled = scheduled;
        }

        boolean matches(NativeCatalogPlaybackBridge.PlaybackSelection selection) {
            return selection != null && routeToken.equals(selection.routeToken)
                    && episodeIdentity.equals(selection.episodeIdentity);
        }
    }

    private static final class PlaybackClock {
        final long positionMs;
        final float playbackRate;
        final long capturedAtMs;

        PlaybackClock(long positionMs, float playbackRate, long capturedAtMs) {
            this.positionMs = positionMs;
            this.playbackRate = playbackRate;
            this.capturedAtMs = capturedAtMs;
        }
    }

    /** Load Bilibili's generic DFM package for the synthetic zero-aid/zero-cid media route. */
    private static void ensureDefaultRenderer(Object handler, Runnable onReady) {
        if (handler == null || !runnerValid(handler)) return;
        if (isDefaultRendererReady(handler)) {
            if (onReady != null) MAIN.post(onReady);
            return;
        }
        long now = System.currentTimeMillis();
        synchronized (DEFAULT_RENDERER_LOADING) {
            if (onReady != null) {
                synchronized (DEFAULT_RENDERER_CALLBACKS) {
                    DEFAULT_RENDERER_CALLBACKS.computeIfAbsent(handler,
                            ignored -> new ArrayList<>()).add(onReady);
                }
            }
            if (Boolean.TRUE.equals(DEFAULT_RENDERER_LOADING.get(handler))) return;
            Long retryAfter = DEFAULT_RENDERER_RETRY_AFTER.get(handler);
            if (retryAfter != null && retryAfter > now) {
                finishRendererLoad(handler, false, "retryBackoff");
                return;
            }
            DEFAULT_RENDERER_LOADING.put(handler, Boolean.TRUE);
        }
        try {
            WORK.execute(() -> obtainDefaultRenderer(handler));
        } catch (RuntimeException rejected) {
            finishRendererLoad(handler, false,
                    "executor:" + rejected.getClass().getSimpleName());
        }
    }

    private static void obtainDefaultRenderer(Object handler) {
        try {
            ClassLoader loader = handler.getClass().getClassLoader();
            final Object cachedPackage = loadCachedMainDfmPackage(loader, handler);
            if (cachedPackage != null) {
                String packageDir = (String) XposedHelpers.callMethod(
                        cachedPackage, "getSandBoxDirectory");
                String packageMd5;
                synchronized (DEFAULT_RENDERER_EXPECTED_DIR) {
                    DEFAULT_RENDERER_EXPECTED_DIR.put(handler, packageDir);
                }
                synchronized (DEFAULT_RENDERER_EXPECTED_MD5) {
                    packageMd5 = DEFAULT_RENDERER_EXPECTED_MD5.get(handler);
                }
                log("defaultDfmPackage source=officialMainCache");
                MAIN.post(() -> runDefaultRenderer(handler, cachedPackage, packageMd5));
                return;
            }
            log("defaultDfmCacheUnavailable reason=validatedMainCacheMiss");
            Object manager = XposedHelpers.getStaticObjectField(
                    XposedHelpers.findClass(PACKAGE_MANAGER, loader), "INSTANCE");
            Class<?> serviceClass = XposedHelpers.findClass(PACKAGE_SERVICE, loader);
            Object dfmService = XposedHelpers.callStaticMethod(serviceClass, "valueOf", "DFM");
            final Object remotePackage = XposedHelpers.callMethod(manager, "obtain",
                    new Object[]{dfmService, null});
            if (remotePackage == null) {
                finishRendererLoad(handler, false, "packageUnavailableNoMainCache");
                return;
            }
            String packageDir = (String) XposedHelpers.callMethod(
                    remotePackage, "getSandBoxDirectory");
            synchronized (DEFAULT_RENDERER_EXPECTED_DIR) {
                DEFAULT_RENDERER_EXPECTED_DIR.put(handler, packageDir);
            }
            MAIN.post(() -> runDefaultRenderer(handler, remotePackage, null));
        } catch (Throwable error) {
            finishRendererLoad(handler, false,
                    "obtain:" + rootCause(error).getClass().getSimpleName());
        }
    }

    /**
     * Bilibili copies its signed, verified generic DFM archive into this main-cache slot.
     * Reuse that exact app-owned archive offline; require its matching MD5-keyed Chronos cache
     * copy and identical SHA-256 bytes before loading it through Bilibili's ChronosPackage API.
     */
    private static Object loadCachedMainDfmPackage(ClassLoader loader, Object handler) {
        Context context = applicationContext;
        if (context == null) return null;
        Object chronosPackage = null;
        try {
            Class<?> fileManager = XposedHelpers.findClass(CHRONOS_FILE_MANAGER, loader);
            File mainFile = (File) XposedHelpers.callStaticMethod(
                    fileManager, "d", context, CHRONOS_MAIN_DFM);
            if (mainFile == null || !mainFile.isFile()
                    || mainFile.length() < 1024
                    || mainFile.length() > MAX_CACHED_PACKAGE_BYTES) return null;

            File cacheRoot = new File(context.getCacheDir(), "main_chronos_pkg")
                    .getCanonicalFile();
            File canonicalMain = mainFile.getCanonicalFile();
            if (!CHRONOS_MAIN_DFM.equals(canonicalMain.getName())
                    || canonicalMain.getParentFile() == null
                    || !cacheRoot.equals(canonicalMain.getParentFile())) return null;

            String md5 = digest(canonicalMain, "MD5");
            File officialCacheCopy = new File(new File(context.getCacheDir(), "chronos_pkg"), md5);
            if (!officialCacheCopy.isFile()
                    || officialCacheCopy.length() != canonicalMain.length()
                    || !MessageDigest.isEqual(digest(canonicalMain, "SHA-256")
                    .getBytes(StandardCharsets.US_ASCII),
                    digest(officialCacheCopy, "SHA-256").getBytes(StandardCharsets.US_ASCII)))
                return null;
            if (!isOfficialMainDfmArchive(canonicalMain)) return null;

            synchronized (DEFAULT_RENDERER_EXPECTED_MD5) {
                DEFAULT_RENDERER_EXPECTED_MD5.put(handler, md5);
            }

            Class<?> packageClass = XposedHelpers.findClass(CHRONOS_PACKAGE, loader);
            chronosPackage = XposedHelpers.callStaticMethod(packageClass,
                    "createPackageFromFile", context, canonicalMain);
            if (chronosPackage == null) return null;

            String packageInfo = (String) XposedHelpers.callMethod(chronosPackage, "getInfo");
            if (!isMainDanmakuPackageInfo(packageInfo)) {
                XposedHelpers.callMethod(chronosPackage, "release");
                return null;
            }
            return chronosPackage;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            releasePackage(chronosPackage);
            return null;
        } catch (Throwable error) {
            releasePackage(chronosPackage);
            log("defaultDfmCacheUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
            return null;
        }
    }

    private static boolean isOfficialMainDfmArchive(File file) throws IOException {
        try (ZipFile archive = new ZipFile(file)) {
            ZipEntry entry = archive.getEntry("info.json");
            if (entry == null || entry.getSize() <= 0 || entry.getSize() > 32 * 1024)
                return false;
            try (InputStream input = archive.getInputStream(entry)) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[2048];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (bytes.size() + count > 32 * 1024) return false;
                    bytes.write(buffer, 0, count);
                }
                return isMainDanmakuPackageInfo(
                        new String(bytes.toByteArray(), StandardCharsets.UTF_8));
            }
        }
    }

    private static boolean isMainDanmakuPackageInfo(String rawInfo) {
        if (rawInfo == null || rawInfo.length() > 32 * 1024) return false;
        try {
            org.json.JSONObject info = new org.json.JSONObject(rawInfo);
            return "danmaku-flame-master".equals(info.optString("name", ""))
                    && info.optBoolean("is_main_package", false);
        } catch (org.json.JSONException invalid) {
            return false;
        }
    }

    private static String digest(File file, String algorithm) throws Exception {
        MessageDigest digest = MessageDigest.getInstance(algorithm);
        try (InputStream input = new java.io.FileInputStream(file)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        byte[] hash = digest.digest();
        StringBuilder hex = new StringBuilder(hash.length * 2);
        for (byte value : hash) hex.append(String.format(java.util.Locale.ROOT, "%02x", value));
        return hex.toString();
    }

    private static void releasePackage(Object chronosPackage) {
        if (chronosPackage == null) return;
        try { XposedHelpers.callMethod(chronosPackage, "release"); }
        catch (Throwable ignored) { }
    }

    private static void runDefaultRenderer(Object handler, Object chronosPackage,
                                           String expectedMd5) {
        try {
            if (!runnerValid(handler)) {
                finishRendererLoad(handler, false, "runnerInvalid");
                return;
            }
            Object runner = XposedHelpers.getObjectField(handler, "k");
            Object accepted = expectedMd5 == null
                    ? XposedHelpers.callMethod(runner, "runPackage", chronosPackage)
                    : XposedHelpers.callMethod(runner, "runPackage",
                    chronosPackage, expectedMd5);
            log("defaultDfmRunRequested accepted=" + Boolean.TRUE.equals(accepted));
            if (!Boolean.TRUE.equals(accepted)) {
                finishRendererLoad(handler, false, "runRejected");
                return;
            }
            pollDefaultRenderer(handler, expectedMd5, 0);
        } catch (Throwable error) {
            finishRendererLoad(handler, false,
                    "run:" + rootCause(error).getClass().getSimpleName());
        }
    }

    private static void pollDefaultRenderer(Object handler, String expectedMd5, int attempt) {
        try {
            Object runner = XposedHelpers.getObjectField(handler, "k");
            Object currentPackage = XposedHelpers.callMethod(runner, "getCurrentPackage");
            String expectedDir;
            synchronized (DEFAULT_RENDERER_EXPECTED_DIR) {
                expectedDir = DEFAULT_RENDERER_EXPECTED_DIR.get(handler);
            }
            String currentDir = currentPackage == null ? null
                    : (String) XposedHelpers.callMethod(currentPackage, "getSandBoxDirectory");
            String loadedMd5 = (String) XposedHelpers.callMethod(
                    runner, "getCurrentPackageMd5");
            boolean packageDirectoryReady = expectedDir != null
                    && expectedDir.equals(currentDir);
            String loadedPackageMd5 = loadedMd5;
            boolean packageLoadComplete = expectedMd5 == null
                    ? loadedMd5 != null : expectedMd5.equals(loadedMd5);
            // The sandbox directory the runner reports is not always the string the package cache
            // handed back (a trailing separator or a versioned child differs), while the MD5 of the
            // loaded package is the identity that actually matters: it proves the runner loaded the
            // exact package we asked for. Directory equality stays as the fallback for a package
            // whose MD5 the cache could not report.
            // Ready means the runner reports a loaded package for the archive we handed it. The
            // strongest signal is an md5 match; the sandbox-directory string is the weakest (it
            // differs by a trailing separator or a versioned child for the same archive), so a
            // non-null loaded md5 with no expected md5 to compare is still a loaded package. The
            // alternative was refusing a renderer that the runner had in fact accepted, waiting
            // 30 s and retrying with a 60 s backoff, which left every third-party route on an empty
            // DmViewReply even though 83 rows were ready.
            String readyVia = null;
            if (expectedMd5 != null && packageLoadComplete) readyVia = "md5";
            else if (packageDirectoryReady && packageLoadComplete) readyVia = "directory";
            else if (loadedPackageMd5 != null) readyVia = "runnerMd5";
            // The runner reports the md5 of the package it has mounted before it exposes the
            // package object itself (`getCurrentPackage()` stays null until the sandbox is
            // registered), so the md5 is the last usable readiness signal. A false positive here
            // shows up immediately as a layer that draws nothing, not as a silent wrong mapping.
            if (readyVia != null) {
                DEFAULT_RENDERER_READY_VIA.put(handler, readyVia);
                finishRendererLoad(handler, true, "ready");
                return;
            }
            // The official package is loaded by the host's own DFM runner, so how long it takes is
            // not ours to bound tightly: a cold sandbox load was measured past 10 s on this device.
            // Keep polling for 30 s and record which of the two readiness signals is missing, so a
            // timeout names the actual stage instead of only saying "timeout".
            if (attempt % 20 == 0)
                log("defaultDfmLoadPending dir=" + packageDirectoryReady
                        + " load=" + packageLoadComplete
                        + " md5Known=" + (loadedPackageMd5 != null)
                        + " pkg=" + (currentPackage != null)
                        + " attempt=" + attempt);
            if (attempt >= 120) {
                finishRendererLoad(handler, false, "loadTimeout");
                return;
            }
            MAIN.postDelayed(() -> pollDefaultRenderer(handler, expectedMd5, attempt + 1), 250L);
        } catch (Throwable error) {
            finishRendererLoad(handler, false,
                    "poll:" + rootCause(error).getClass().getSimpleName());
        }
    }

    private static void finishRendererLoad(Object handler, boolean ready, String reason) {
        ArrayList<Runnable> callbacks;
        synchronized (DEFAULT_RENDERER_LOADING) {
            DEFAULT_RENDERER_LOADING.remove(handler);
            if (ready) {
                DEFAULT_RENDERER_READY.put(handler, Boolean.TRUE);
                DEFAULT_RENDERER_READY_AT.put(handler, System.currentTimeMillis());
                DEFAULT_RENDERER_RETRY_AFTER.remove(handler);
            } else {
                DEFAULT_RENDERER_READY.remove(handler);
                DEFAULT_RENDERER_READY_AT.remove(handler);
                DEFAULT_RENDERER_EXPECTED_DIR.remove(handler);
                synchronized (DEFAULT_RENDERER_EXPECTED_MD5) {
                    DEFAULT_RENDERER_EXPECTED_MD5.remove(handler);
                }
                DEFAULT_RENDERER_RETRY_AFTER.put(handler,
                        System.currentTimeMillis() + 60_000L);
            }
        }
        if (ready) {
            synchronized (DEFAULT_RENDERER_EXPECTED_MD5) {
                DEFAULT_RENDERER_EXPECTED_MD5.remove(handler);
            }
        }
        synchronized (DEFAULT_RENDERER_CALLBACKS) {
            List<Runnable> waiting = DEFAULT_RENDERER_CALLBACKS.remove(handler);
            callbacks = waiting == null ? new ArrayList<>() : new ArrayList<>(waiting);
        }
        log("defaultDfmRenderer=" + (ready ? "ready" : "unavailable") + " reason=" + reason);
        if (ready) {
            for (Runnable callback : callbacks) {
                try { callback.run(); }
                catch (Throwable error) {
                    log("defaultDfmCallbackFailed error="
                            + rootCause(error).getClass().getSimpleName());
                }
            }
        }
    }

    private static boolean isDefaultRendererReady(Object handler) {
        synchronized (DEFAULT_RENDERER_READY) {
            return Boolean.TRUE.equals(DEFAULT_RENDERER_READY.get(handler));
        }
    }

    private static boolean isDefaultRendererDispatchReady(Object handler) {
        Long loadedAt;
        synchronized (DEFAULT_RENDERER_READY_AT) {
            loadedAt = DEFAULT_RENDERER_READY_AT.get(handler);
        }
        return loadedAt != null
                && System.currentTimeMillis() - loadedAt >= MIN_DFM_BOOTSTRAP_MS;
    }

    /**
     * Third-party resources built by this module contain only a direct URL/format/segment and
     * are identity-mapped to the selected provider episode. That exact mapping is stronger than
     * querying VideoPlayDirectorService, which is not implemented by the 8.98 OGV container.
     * Ordinary Bilibili sessions still use the native director identity check and fail closed.
     */
    private static boolean hasNoBilibiliMediaIdentity(Object container) {
        if (container == null) return false;
        try {
            if (NativeCatalogPlaybackBridge.selectionForPlayerContainer(container) != null)
                return true;
            if (NativePlayerExperiment.isActiveDanmakuRenderFixture(container)) return true;
        } catch (Throwable ignored) {
            // Fall back to the installed client's media identity check below.
        }
        try {
            Object director = XposedHelpers.callMethod(container, "getVideoPlayDirectorService");
            Object playable = XposedHelpers.callMethod(director, "getCurrentPlayableParams");
            if (playable == null) return true;
            Object display = XposedHelpers.callMethod(playable, "getDisplayParams");
            if (display == null) return true;
            long avid = ((Number) XposedHelpers.callMethod(display, "getAvid")).longValue();
            long cid = ((Number) XposedHelpers.callMethod(display, "getCid")).longValue();
            return avid == 0L && cid == 0L;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object remoteHandler(Object playerContainer) {
        Object interactService = XposedHelpers.callMethod(
                playerContainer, "getInteractLayerService");
        Object interactContainer = XposedHelpers.getObjectField(interactService, "g");
        return XposedHelpers.getObjectField(interactContainer, "P");
    }

    private static boolean runnerValid(Object handler) {
        Object runner = XposedHelpers.getObjectField(handler, "k");
        return runner != null && Boolean.TRUE.equals(XposedHelpers.callMethod(runner, "isValid"));
    }

    private static boolean isChronosSurfaceDrawable(Object handler) {
        try {
            Object runner = XposedHelpers.getObjectField(handler, "k");
            if (runner == null) return false;
            Object nativeView = XposedHelpers.callMethod(runner,
                    "getInstance$chronoscommon_release");
            if (nativeView == null) return false;
            Object parent = XposedHelpers.callMethod(nativeView, "getParent");
            int width = ((Number) XposedHelpers.callMethod(nativeView, "getWidth")).intValue();
            int height = ((Number) XposedHelpers.callMethod(nativeView, "getHeight")).intValue();
            boolean shown = Boolean.TRUE.equals(
                    XposedHelpers.callMethod(nativeView, "isShown"));
            return parent != null && width > 0 && height > 0 && shown;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    private static String identityKey(CatalogIdentity identity) {
        return identity.provider + ":" + identity.kind + ":" + identity.remoteKey;
    }

    private static Throwable rootCause(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        return cause;
    }

    private static void log(String message) {
        try {
            XposedBridge.log(TAG + ": " + message);
        } catch (Throwable notInjected) {
            // The same code runs in instrumentation, where the framework classes are absent. Logging must not
            // be the thing that throws.
            android.util.Log.i(TAG, message);
        }
    }
}
