package io.github.luckylca.bilienhance;

import android.app.Activity;
import android.app.Application;
import android.content.pm.ActivityInfo;
import android.content.Context;
import android.content.res.Configuration;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Explicit, fixed-input phase-one experiment. It is inactive during ordinary Bilibili use.
 * No Bilibili aid/cid, account endpoint, cookie, or caller-supplied URL is used.
 */
public final class NativePlayerExperiment {
    public static final String ACTION_TEST = "io.github.luckylca.bilienhance.action.NATIVE_PLAYER_TEST";
    public static final String ACTION_HLS_TEST = "io.github.luckylca.bilienhance.action.NATIVE_PLAYER_HLS_TEST";
    public static final String ACTION_HLS_UNKNOWN_DURATION_TEST =
            "io.github.luckylca.bilienhance.action.NATIVE_PLAYER_HLS_UNKNOWN_DURATION_TEST";
    public static final String ACTION_DANMAKU_RENDER_TEST =
            "io.github.luckylca.bilienhance.action.NATIVE_DANMAKU_RENDER_TEST";

    private static final String TAG = "BiliCacheFix/NativePlayerTest";
    private static final String BILI_PACKAGE = "tv.danmaku.bili";
    private static final String HOST_ACTIVITY = "tv.danmaku.bili.ui.intent.IntentHandlerActivity";
    private static final String TEST_EXTRA = "io.github.luckylca.bilienhance.extra.NATIVE_PLAYER_TEST";
    private static final String VIDEO_URL =
            "https://test-videos.co.uk/vids/bigbuckbunny/mp4/h264/720/Big_Buck_Bunny_720_10s_1MB.mp4";
    private static final long VIDEO_DURATION_MS = 10_000L;
    private static final long VIDEO_BYTES = 969_201L;
    // Local HLS remux of the CC BY Big Buck Bunny test MP4. The device reaches
    // the host-only test server through adb reverse on TCP port 18765.
    private static final String HLS_URL = NativeCatalogTestMediaPolicy.BIG_BUCK_BUNNY_HLS_URL;
    private static final long HLS_DURATION_MS = 30_000L;

    private static final Set<Activity> ROUTING_HOSTS =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Map<Activity, Session> SESSIONS = new WeakHashMap<>();
    private static volatile Session ACTIVE_SESSION;
    private static volatile long pendingRotationPositionMs = -1L;
    private static volatile boolean pendingRotationWasPlaying;
    private static final AtomicBoolean LIFECYCLE_HOOK_INSTALLED = new AtomicBoolean();
    private static final AtomicBoolean IJK_HOOK_INSTALLED = new AtomicBoolean();
    private static final AtomicBoolean IJK_DATA_SOURCE_HOOK_INSTALLED = new AtomicBoolean();
    private static final AtomicBoolean FULLSCREEN_WIDGET_HOOK_INSTALLED = new AtomicBoolean();
    private static final AtomicBoolean FULLSCREEN_BACK_WIDGET_HOOK_INSTALLED = new AtomicBoolean();

    private NativePlayerExperiment() {}

    public static void install(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!BILI_PACKAGE.equals(lpparam.packageName)
                || !BILI_PACKAGE.equals(lpparam.processName)) return;

        XposedHelpers.findAndHookMethod(HOST_ACTIVITY, lpparam.classLoader, "onCreate",
                Bundle.class, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Activity activity = (Activity) param.thisObject;
                        if (!isTestRequest(activity.getIntent())) return;
                        synchronized (ROUTING_HOSTS) {
                            ROUTING_HOSTS.add(activity);
                        }
                        log("routeAccepted host=" + activity.getClass().getName());
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Activity activity = (Activity) param.thisObject;
                        boolean isTestHost;
                        synchronized (ROUTING_HOSTS) {
                            isTestHost = ROUTING_HOSTS.remove(activity);
                        }
                        if (!isTestHost) return;
                        log("routeStarting host=" + activity.getClass().getName());
                        startNativePlayer(activity, lpparam.classLoader);
                    }
                });

        XposedHelpers.findAndHookMethod(HOST_ACTIVITY, lpparam.classLoader, "finish",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Activity activity = (Activity) param.thisObject;
                        synchronized (ROUTING_HOSTS) {
                            if (ROUTING_HOSTS.contains(activity)) {
                                // The normal deep-link router has no route for this private action.
                                // Keep the Bilibili Activity alive long enough to host its player.
                                param.setResult(null);
                            }
                        }
                    }
                });

        installLifecycleCallback();
        installIjkEvidenceHook(lpparam.classLoader);
        installFullscreenWidgetEvidenceHook(lpparam.classLoader);
        installFullscreenBackWidgetHook(lpparam.classLoader);
        log("hooksInstalled packageVersionTarget=8.98.0 playerExperimentBuild=chronos-local-hls-loopback-1");
    }

    private static boolean isTestRequest(Intent intent) {
        return intent != null && (ACTION_TEST.equals(intent.getAction())
                || ACTION_HLS_TEST.equals(intent.getAction())
                || ACTION_HLS_UNKNOWN_DURATION_TEST.equals(intent.getAction())
                || ACTION_DANMAKU_RENDER_TEST.equals(intent.getAction()));
    }

    private static void installLifecycleCallback() {
        if (!LIFECYCLE_HOOK_INSTALLED.compareAndSet(false, true)) return;
        XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Context base = (Context) param.args[0];
                        if (base == null || !BILI_PACKAGE.equals(base.getPackageName())) return;
                        Application application = (Application) param.thisObject;
                        application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                            @Override
                            public void onActivityCreated(Activity activity, Bundle state) {}

                            @Override
                            public void onActivityStarted(Activity activity) {
                                withSession(activity, "onStart");
                            }

                            @Override
                            public void onActivityResumed(Activity activity) {
                                withSession(activity, "onResume");
                                Session session = getSession(activity);
                                if (session != null) startStateMonitor(activity, session);
                            }

                            @Override
                            public void onActivityPaused(Activity activity) {
                                withSession(activity, "onPause");
                            }

                            @Override
                            public void onActivityStopped(Activity activity) {
                                withSession(activity, "onStop");
                            }

                            @Override
                            public void onActivitySaveInstanceState(Activity activity, Bundle state) {}

                            @Override
                            public void onActivityDestroyed(Activity activity) {
                                Session session = removeSession(activity);
                                if (session == null) return;
                                if (ACTIVE_SESSION == session) ACTIVE_SESSION = null;
                                callLifecycle(session.container, "onDestroyView");
                                callLifecycle(session.container, "onDestroy");
                                log("hostDestroyed container=" + session.container.getClass().getName());
                            }
                        });
                        log("activityLifecycleCallbackRegistered");
                    }
                });
    }

    private static void installIjkEvidenceHook(ClassLoader classLoader) {
        if (!IJK_HOOK_INSTALLED.compareAndSet(false, true)) return;
        try {
            Class<?> resourceClass = XposedHelpers.findClass(
                    "com.bilibili.lib.media.resource.MediaResource", classLoader);
            Class<?> paramsClass = XposedHelpers.findClass(
                    "tv.danmaku.videoplayer.coreV2.transformer.MediaItemParams", classLoader);
            Class<?> listenerClass = XposedHelpers.findClass(
                    "tv.danmaku.videoplayer.coreV2.MediaItem$IStatusListener", classLoader);
            XposedHelpers.findAndHookMethod(
                    "tv.danmaku.videoplayer.coreV2.transformer.IjkMediaItemTransformer",
                    classLoader, "createMediaItem", resourceClass, paramsClass, listenerClass,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (!isActiveTestResource(param.args[0])) return;
                            Object item = param.getResult();
                            log("officialTransformerReturned item="
                                    + (item == null ? "null" : item.getClass().getName()));
                        }
                    });
        } catch (Throwable error) {
            log("ijkEvidenceHookUnavailable error=" + rootCause(error).getClass().getSimpleName());
        }
    }

    /** Direct HLS ingress is restricted to the fixed, action-gated local test stream. */
    private static void installHlsDirectSourceExperimentHook(ClassLoader classLoader) {
        if (!IJK_DATA_SOURCE_HOOK_INSTALLED.compareAndSet(false, true)) return;
        try {
            Class<?> itemClass = XposedHelpers.findClass(
                    "tv.danmaku.ijk.media.player.IjkMediaPlayerItem", classLoader);
            XposedHelpers.findAndHookMethod(itemClass, "getDataSource", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Session session = ACTIVE_SESSION;
                    String action = session == null ? null : session.activity.getIntent().getAction();
                    if (session == null
                            || !(ACTION_HLS_TEST.equals(action)
                            || ACTION_DANMAKU_RENDER_TEST.equals(action))
                            || !isActiveHlsTestResource(session.resource)) return;
                    Object source = param.getResult();
                    if (!(source instanceof String) || !("ijkhttphook:" + HLS_URL).equals(source)) return;
                    param.setResult(HLS_URL);
                    if (session.directHlsSourceSubstituted.compareAndSet(false, true)) {
                        log("hlsDirectSourceExperiment applied=raw_http exactTestResource=true wrapper=ijkhttphook");
                    }
                }
            });
            log("hlsDirectSourceHookInstalled class=" + itemClass.getName());
        } catch (Throwable error) {
            log("hlsDirectSourceHookUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static void startNativePlayer(Activity activity, ClassLoader classLoader) {
        try {
            NativeCatalogDanmakuBridge.setApplicationContext(activity);
            Session old = removeSession(activity);
            if (old != null) destroy(old);

            activity.getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));
            activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

            Class<?> paramsClass = XposedHelpers.findClass(
                    "tv.danmaku.biliplayerv2.PlayerParamsV2", classLoader);
            Object playerParams = XposedHelpers.newInstance(paramsClass);
            Object playerConfiguration = XposedHelpers.callMethod(playerParams, "getConfig");
            XposedHelpers.callMethod(playerConfiguration,
                    "setControlContainerInheritsVisibility", false);
            XposedHelpers.callMethod(playerConfiguration, "setControlContainerShowForever", true);
            HashMap<Object, Object> controlConfigs = buildNativeControlConfigs(activity, classLoader);
            Object builder = XposedHelpers.newInstance(XposedHelpers.findClass(
                    "tv.danmaku.biliplayerv2.IPlayerContainer$Builder", classLoader));
            XposedHelpers.callMethod(builder, "setContext", activity);
            XposedHelpers.callMethod(builder, "setPlayerParams", playerParams);
            XposedHelpers.callMethod(builder, "setControlContainerConfig", controlConfigs);
            Object container = XposedHelpers.callMethod(builder, "build");

            XposedHelpers.callMethod(container, "onCreate", new Object[]{null});

            Session session = new Session(activity, container, classLoader);
            session.manager = XposedHelpers.callMethod(container, "getPlayerServiceManager");
            session.core = XposedHelpers.callMethod(container, "getPlayerCoreService");
            if (session.core == null) throw new IllegalStateException("native core service unavailable");
            session.activityStateService = XposedHelpers.callMethod(container, "getActivityStateService");
            session.reporter = XposedHelpers.callMethod(container, "getReporterService");
            session.controlService = XposedHelpers.callMethod(container, "getControlContainerService");
            installNativeOrientationBridge(session);
            session.playDirector = XposedHelpers.callMethod(container, "getVideoPlayDirectorService");
            session.playerSettingService = XposedHelpers.callMethod(container, "getPlayerSettingService");
            session.statistics = resolveStatisticsService(session);
            session.seekService = bindPlayerService(session,
                    "tv.danmaku.biliplayerv2.service.SeekService");
            session.gestureService = bindPlayerService(session,
                    "com.bilibili.playerbizcommon.gesture.GestureService");
            session.functionWidgetService = XposedHelpers.callMethod(container, "getFunctionWidgetService");
            session.toastService = XposedHelpers.callMethod(container, "getToastService");
            session.delegateStore = createDelegateStore(classLoader);
            session.playStateFlow = createMutableStateFlow(classLoader, Boolean.FALSE);
            session.suppressiblePlayer = createSuppressiblePlayer(session);
            installNativeWidgetInjector(session);
            synchronized (SESSIONS) {
                SESSIONS.put(activity, session);
            }
            ACTIVE_SESSION = session;

            View playerView = (View) XposedHelpers.callMethod(container, "onCreateView",
                    activity.getLayoutInflater(), null, null);
            if (playerView == null) throw new IllegalStateException("native container returned no view");
            activity.setContentView(playerView);
            XposedHelpers.callMethod(container, "onViewCreated", playerView, null);

            String action = activity.getIntent().getAction();
            boolean danmakuRenderTest = ACTION_DANMAKU_RENDER_TEST.equals(action);
            boolean hls = ACTION_HLS_TEST.equals(action) || danmakuRenderTest
                    || ACTION_HLS_UNKNOWN_DURATION_TEST.equals(action);
            String testUrl = hls ? HLS_URL : VIDEO_URL;
            String testFormat = hls ? "m3u8" : "mp4";
            long testDurationMs = ACTION_HLS_UNKNOWN_DURATION_TEST.equals(action)
                    ? 0L : (hls ? HLS_DURATION_MS : VIDEO_DURATION_MS);
            Object resource = buildMediaResource(classLoader, testUrl, testFormat, testDurationMs);
            session.resource = resource;
            if (!Boolean.TRUE.equals(XposedHelpers.callMethod(resource, "isPlayable"))) {
                throw new IllegalStateException("Bilibili MediaResource rejected the test item");
            }
            if (hls) installHlsDirectSourceExperimentHook(classLoader);

            Class<?> playerContainerClass = XposedHelpers.findClass(
                    "tv.danmaku.biliplayerv2.PlayerContainer", classLoader);
            Class<?> helperClass = XposedHelpers.findClass(
                    "tv.danmaku.biliplayerv2.utils.MediaItemBuilderExtKt", classLoader);
            Object paramsBuilder = XposedHelpers.callStaticMethod(helperClass,
                    "getMediaItemParamsBuilder", playerContainerClass.cast(container), resource);
            Object mediaItemParams = XposedHelpers.callMethod(paramsBuilder, "build");
            XposedHelpers.callMethod(session.core, "setMediaResource", resource, true, mediaItemParams);
            XposedHelpers.callMethod(session.playStateFlow, "setValue", Boolean.TRUE);
            initializeEmptyNativeDanmakuLayer(session, danmakuRenderTest);
            long resumePositionMs = pendingRotationPositionMs;
            if (resumePositionMs >= 0L) {
                pendingRotationPositionMs = -1L;
                boolean resumePlaying = pendingRotationWasPlaying;
                pendingRotationWasPlaying = false;
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    if (getSession(activity) != session) return;
                    try {
                        XposedHelpers.callMethod(session.core, "seekTo",
                                (int) Math.min(Integer.MAX_VALUE, resumePositionMs), false);
                        if (!resumePlaying) XposedHelpers.callMethod(session.core, "pause");
                        log("rotationPlaybackRestored positionMs=" + resumePositionMs
                                + " playing=" + resumePlaying);
                    } catch (Throwable error) {
                        log("rotationPlaybackRestoreFailed error="
                                + rootCause(error).getClass().getSimpleName());
                    }
                }, 1200L);
            }
            XposedHelpers.callMethod(session.controlService, "switchTo",
                    enumValue(XposedHelpers.findClass(
                            "tv.danmaku.biliplayerv2.ControlContainerType", classLoader), "HALF_SCREEN"));
            XposedHelpers.callMethod(session.controlService, "show");

            if (danmakuRenderTest) {
                new Handler(Looper.getMainLooper()).postDelayed(
                        () -> sendDanmakuFixtureWhenReady(activity, session, 8), 600L);
            }

            log("nativeResourceSubmitted container=" + container.getClass().getName()
                    + " core=" + session.core.getClass().getName()
                    + " mediaResource=" + resource.getClass().getName()
                    + " source=direct_url format=" + testFormat + " durationMs=" + testDurationMs
                    + " durationMetadata=" + (testDurationMs > 0 ? "provided" : "unknown")
                    + " autoplayRequested=true explicitPlayCall=false nativeControl=HALF_SCREEN");
            Toast.makeText(activity, "B 站官方播放器已加载授权测试 "
                    + (hls ? "HLS" : "MP4"), Toast.LENGTH_SHORT).show();
        } catch (Throwable error) {
            Throwable cause = rootCause(error);
            log("nativePlayerSetupFailed stage=containerOrResource error="
                    + cause.getClass().getName());
            TextView message = new TextView(activity);
            message.setTextColor(Color.WHITE);
            message.setTextSize(16);
            message.setPadding(40, 48, 40, 48);
            message.setBackgroundColor(Color.BLACK);
            message.setText("B 站原生播放器实验未能启动\n\n"
                    + cause.getClass().getSimpleName()
                    + "\n\n返回即可退出；详细阶段记录在 logcat 的 " + TAG);
            activity.setContentView(message);
            Toast.makeText(activity, "原生播放器启动失败：" + cause.getClass().getSimpleName(),
                    Toast.LENGTH_LONG).show();
        }
    }

    private static void inspectNativeDanmakuPath(Session session) {
        try {
            Object interactService = XposedHelpers.callMethod(
                    session.container, "getInteractLayerService");
            if (interactService == null) {
                log("nativeDanmakuPath unavailable=interactServiceNull");
                return;
            }
            Object params = XposedHelpers.callMethod(interactService, "getDanmakuParams");
            Object interactContainer = XposedHelpers.getObjectField(interactService, "g");
            Object remoteService = interactContainer == null
                    ? null : XposedHelpers.getObjectField(interactContainer, "P");
            Object chronosRunner = remoteService == null
                    ? null : XposedHelpers.getObjectField(remoteService, "k");
            Object runnerValid = chronosRunner == null
                    ? null : XposedHelpers.callMethod(chronosRunner, "isValid");
            Object nativeChronosView = chronosRunner == null ? null
                    : XposedHelpers.callMethod(chronosRunner,
                    "getInstance$chronoscommon_release");
            Object chronosParent = nativeChronosView == null ? null
                    : XposedHelpers.callMethod(nativeChronosView, "getParent");
            Object danmakuVisible = XposedHelpers.callMethod(interactService,
                    "isDanmakuVisible");
            String displaySettings;
            try {
                displaySettings = "alpha="
                        + XposedHelpers.callMethod(params, "getDanmakuAlphaFactor")
                        + " density=" + XposedHelpers.callMethod(params, "getDanmakuDensity")
                        + " blocked=top:" + XposedHelpers.callMethod(params, "isDanmakuBlockTop")
                        + ",scroll:" + XposedHelpers.callMethod(params, "isDanmakuBlockScroll")
                        + ",bottom:" + XposedHelpers.callMethod(params, "isDanmakuBlockBottom")
                        + " closed=" + XposedHelpers.callMethod(params, "isDanmakuClosed");
            } catch (Throwable unavailable) {
                displaySettings = "unavailable=" + rootCause(unavailable).getClass().getSimpleName();
            }
            log("nativeDanmakuPath service=" + interactService.getClass().getName()
                    + " params=" + (params == null ? "null" : params.getClass().getName())
                    + " interactContainer=" + (interactContainer == null
                    ? "null" : interactContainer.getClass().getName())
                    + " rendererBridge=" + (remoteService == null
                    ? "null" : remoteService.getClass().getName())
                    + " chronosRunner=" + (chronosRunner == null
                    ? "null" : chronosRunner.getClass().getName())
                    + " valid=" + runnerValid
                    + " danmakuVisible=" + danmakuVisible
                    + " settings=" + displaySettings
                    + " viewParent=" + (chronosParent == null
                    ? "null" : chronosParent.getClass().getName())
                    + " viewSize=" + (nativeChronosView == null ? "0x0"
                    : XposedHelpers.callMethod(nativeChronosView, "getWidth") + "x"
                    + XposedHelpers.callMethod(nativeChronosView, "getHeight"))
                    + " viewShown=" + (nativeChronosView != null
                    && Boolean.TRUE.equals(XposedHelpers.callMethod(nativeChronosView,
                    "isShown"))));
        } catch (Throwable error) {
            log("nativeDanmakuPath inspectionFailed error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static void initializeEmptyNativeDanmakuLayer(Session session, boolean showDanmaku) {
        try {
            Object interactService = XposedHelpers.callMethod(
                    session.container, "getInteractLayerService");
            Class<?> viewReplyClass = XposedHelpers.findClass(
                    "com.bapis.bilibili.community.service.dm.v1.DmViewReply",
                    session.classLoader);
            Object emptyViewReply = XposedHelpers.callStaticMethod(
                    viewReplyClass, "getDefaultInstance");
            XposedHelpers.callMethod(interactService, "setDmViewReply", emptyViewReply);
            XposedHelpers.callMethod(interactService, "showDanmaku", showDanmaku);
            Object interactContainer = XposedHelpers.getObjectField(interactService, "g");
            XposedHelpers.callMethod(interactContainer, "l");
            log("nativeDanmakuEmptyViewConfigured service="
                    + interactService.getClass().getName()
                    + " rendererContainer=" + interactContainer.getClass().getName()
                    + " entries=0 source=emptyProto shown=" + showDanmaku);
            inspectNativeDanmakuPath(session);
            new Handler(Looper.getMainLooper()).postDelayed(
                    () -> inspectNativeDanmakuPath(session), 1500L);
        } catch (Throwable error) {
            log("nativeDanmakuEmptyViewUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static void sendDanmakuFixtureWhenReady(Activity activity, Session session,
                                                    int attemptsRemaining) {
        if (attemptsRemaining == 8) log("fixtureCheckStarted");
        if (getSession(activity) != session) {
            log("fixtureCheckAborted reason=sessionChanged");
            return;
        }
        try {
            Object state = XposedHelpers.callMethod(session.core, "getState");
            if ("4".equals(String.valueOf(state))
                    && NativeCatalogDanmakuBridge.sendFixtureDanmaku(
                    session.container, session.core)) return;
            if (attemptsRemaining == 8)
                log("fixturePlayerWaiting state=" + String.valueOf(state));
        } catch (Throwable error) {
            if (attemptsRemaining <= 0) {
                log("fixtureSendFailed error="
                        + rootCause(error).getClass().getSimpleName());
                return;
            }
        }
        if (attemptsRemaining <= 0) {
            log("fixtureSendFailed error=PlayerOrChronosNotReady");
            return;
        }
        new Handler(Looper.getMainLooper()).postDelayed(
                () -> sendDanmakuFixtureWhenReady(activity, session, attemptsRemaining - 1),
                500L);
    }

    private static HashMap<Object, Object> buildNativeControlConfigs(
            Activity activity, ClassLoader classLoader) {
        int layoutId = activity.getResources().getIdentifier(
                "gemini_controller_half_screen", "layout", BILI_PACKAGE);
        if (layoutId == 0) throw new IllegalStateException("official half-screen layout not found");
        View root = activity.getLayoutInflater().inflate(layoutId, null, false);
        if (!(root instanceof ViewGroup)) throw new IllegalStateException("official controls are not a ViewGroup");

        int backgroundId = activity.getResources().getIdentifier(
                "gemini_halfscreen_bottom_bg", "id", BILI_PACKAGE);
        int playId = activity.getResources().getIdentifier(
                "gemini_halfscreen_play", "id", BILI_PACKAGE);
        int seekId = activity.getResources().getIdentifier(
                "gemini_halfscreen_seekbar", "id", BILI_PACKAGE);
        int progressId = activity.getResources().getIdentifier(
                "gemini_halfscreen_progress_text", "id", BILI_PACKAGE);
        int expandId = activity.getResources().getIdentifier(
                "gemini_halfscreen_expand", "id", BILI_PACKAGE);
        View playWidget = root.findViewById(playId);
        View seekWidget = root.findViewById(seekId);
        View progressWidget = root.findViewById(progressId);
        View fullscreenWidget = root.findViewById(expandId);
        if (backgroundId == 0 || playId == 0 || seekId == 0 || progressId == 0 || expandId == 0
                || playWidget == null || seekWidget == null || progressWidget == null
                || fullscreenWidget == null) {
            throw new IllegalStateException("official half-screen controls are missing from layout");
        }

        ViewGroup group = (ViewGroup) root;
        int[] placeholderIds = {
                activity.getResources().getIdentifier("bbplayer_halfscreen_story", "id", BILI_PACKAGE),
                activity.getResources().getIdentifier("gemini_halfscreen_heat_peak", "id", BILI_PACKAGE),
                activity.getResources().getIdentifier("gemini_halfscreen_watch_point", "id", BILI_PACKAGE)
        };
        int rightBottomGroupId = activity.getResources().getIdentifier(
                "right_bottom_widget_group", "id", BILI_PACKAGE);
        for (int placeholderId : placeholderIds) {
            View placeholderAnchor = root.findViewById(placeholderId);
            if (placeholderId != 0 && placeholderAnchor != null) {
                replaceWithPlaceholder(group, placeholderAnchor);
            }
        }
        for (int index = group.getChildCount() - 1; index >= 0; index--) {
            View child = group.getChildAt(index);
            if (child.getId() != backgroundId && child.getId() != playId
                    && child.getId() != seekId && child.getId() != progressId
                    && child.getId() != expandId && child.getId() != rightBottomGroupId
                    && !contains(placeholderIds, child.getId())) {
                group.removeViewAt(index);
            }
        }

        Class<?> configClass = XposedHelpers.findClass(
                "tv.danmaku.biliplayerv2.ControlContainerConfig", classLoader);
        Class<?> typeClass = XposedHelpers.findClass(
                "tv.danmaku.biliplayerv2.ControlContainerType", classLoader);
        HashMap<Object, Object> configs = new HashMap<>();
        configs.put(enumValue(typeClass, "HALF_SCREEN"), newControlConfig(configClass, root));

        int landscapeId = activity.getResources().getIdentifier(
                "gemini_controller_landscape_fullscreen", "layout", BILI_PACKAGE);
        if (landscapeId == 0) throw new IllegalStateException("official landscape control layout not found");
        View landscapeRoot = activity.getLayoutInflater().inflate(landscapeId, null, false);
        if (!(landscapeRoot instanceof ViewGroup)) {
            throw new IllegalStateException("official landscape controls are not a ViewGroup");
        }
        int landscapeBackId = activity.getResources().getIdentifier(
                "bbplayer_fullscreen_back", "id", BILI_PACKAGE);
        View landscapeBackWidget = landscapeRoot.findViewById(landscapeBackId);
        if (landscapeBackId == 0 || landscapeBackWidget == null) {
            throw new IllegalStateException("official landscape back widget is missing");
        }
        Object backLayoutParams = landscapeBackWidget.getLayoutParams();
        XposedHelpers.setIntField(backLayoutParams, "topToTop", 0);
        XposedHelpers.setIntField(backLayoutParams, "topToBottom", -1);
        landscapeBackWidget.setLayoutParams((ViewGroup.LayoutParams) backLayoutParams);
        int[] landscapeKeepIds = {
                landscapeBackId,
                activity.getResources().getIdentifier("bbplayer_fullscreen_play", "id", BILI_PACKAGE),
                activity.getResources().getIdentifier("bbplayer_fullscreen_seekbar", "id", BILI_PACKAGE),
                activity.getResources().getIdentifier("bottom_guideline", "id", BILI_PACKAGE),
                activity.getResources().getIdentifier("time_top_guideline", "id", BILI_PACKAGE),
                activity.getResources().getIdentifier("seekbar_top_barrier", "id", BILI_PACKAGE)
        };
        for (int requiredId : landscapeKeepIds) {
            if (requiredId == 0 || landscapeRoot.findViewById(requiredId) == null) {
                throw new IllegalStateException("official landscape control anchor is missing");
            }
        }
        ViewGroup landscapeGroup = (ViewGroup) landscapeRoot;
        for (int index = landscapeGroup.getChildCount() - 1; index >= 0; index--) {
            View child = landscapeGroup.getChildAt(index);
            if (!contains(landscapeKeepIds, child.getId())) landscapeGroup.removeViewAt(index);
        }
        configs.put(enumValue(typeClass, "LANDSCAPE_FULLSCREEN"),
                newControlConfig(configClass, landscapeRoot));
        log("officialControlLayoutPrepared layout=gemini_controller_half_screen widgets="
                + "PlayerPlayPauseWidget,PlayerSeekWidget3,PlayerProgressTextWidget,GeminiPlayerFullscreenWidget"
                + " landscape=PlayerBackWidget,PlayerPlayPauseWidget,PlayerSeekWidget3,PlayerInsetControllerWidget");
        return configs;
    }

    private static Object newControlConfig(Class<?> configClass, View root) {
        Object config = XposedHelpers.newInstance(configClass);
        XposedHelpers.callMethod(config, "setInstance", root);
        XposedHelpers.callMethod(config, "setEnable", true);
        return config;
    }

    private static boolean contains(int[] values, int value) {
        for (int candidate : values) if (candidate == value) return true;
        return false;
    }

    private static void replaceWithPlaceholder(ViewGroup parent, View original) {
        int index = parent.indexOfChild(original);
        if (index < 0) throw new IllegalStateException("official control anchor is not a direct child");
        View placeholder = new View(original.getContext());
        placeholder.setId(original.getId());
        placeholder.setLayoutParams(original.getLayoutParams());
        placeholder.setVisibility(View.GONE);
        placeholder.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        parent.removeViewAt(index);
        parent.addView(placeholder, index);
    }

    private static Object bindPlayerService(Session session, String className) {
        Class<?> serviceClass = XposedHelpers.findClass(className, session.classLoader);
        Class<?> descriptorClass = XposedHelpers.findClass(
                "tv.danmaku.biliplayerv2.service.PlayerServiceManager$ServiceDescriptor",
                session.classLoader);
        Class<?> clientClass = XposedHelpers.findClass(
                "tv.danmaku.biliplayerv2.service.PlayerServiceManager$Client",
                session.classLoader);
        Object descriptor = XposedHelpers.callStaticMethod(descriptorClass, "obtain", serviceClass);
        Object client = XposedHelpers.newInstance(clientClass);
        XposedHelpers.callMethod(session.manager, "bindService", descriptor, client);
        Object service = XposedHelpers.callMethod(client, "getService");
        if (service == null) throw new IllegalStateException("player service unavailable: " + className);
        log("officialPlayerServiceBound type=" + service.getClass().getName());
        return service;
    }

    private static void installNativeOrientationBridge(Session session) {
        Class<?> delegateClass = XposedHelpers.findClass(
                "tv.danmaku.biliplayerv2.service.ScreenOrientationDelegate", session.classLoader);
        Object delegate = Proxy.newProxyInstance(session.classLoader, new Class<?>[]{delegateClass},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) return objectMethod(proxy, method, args);
                    if ("switchOrientation".equals(method.getName())) {
                        log("nativeOrientationDelegateSwitch code="
                                + (args == null || args.length == 0 ? "missing" : args[0]));
                        return null;
                    }
                    if ("enterFullScreen".equals(method.getName())) {
                        boolean enterLandscape = !session.landscape;
                        log("nativeFullscreenDelegateCalled enter=" + enterLandscape);
                        requestNativeOrientationTransition(session, enterLandscape);
                        return null;
                    }
                    return defaultValue(method.getReturnType());
                });
        XposedHelpers.callMethod(session.controlService, "setScreenOrientationDelegate", delegate);
        log("nativeScreenOrientationDelegateInstalled service="
                + session.controlService.getClass().getName());
    }

    private static void requestNativeOrientationTransition(Session session, boolean enterLandscape) {
        session.landscape = enterLandscape;
        try {
            pendingRotationPositionMs = Math.max(0,
                    ((Number) XposedHelpers.callMethod(session.core, "getCurrentPosition")).intValue());
            Object state = XposedHelpers.callMethod(session.core, "getState");
            pendingRotationWasPlaying = "4".equals(String.valueOf(state));
        } catch (Throwable error) {
            pendingRotationPositionMs = -1L;
            pendingRotationWasPlaying = true;
            log("rotationPlaybackSnapshotUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
        Handler handler = new Handler(Looper.getMainLooper());
        handler.post(() -> {
            try {
                session.activity.setRequestedOrientation(enterLandscape
                        ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
                handler.postDelayed(() -> {
                    try {
                        Session currentSession = ACTIVE_SESSION;
                        if (currentSession == null) currentSession = session;
                        currentSession.landscape = enterLandscape;
                        String target = enterLandscape
                                ? "LANDSCAPE_FULLSCREEN" : "HALF_SCREEN";
                        Object applied = XposedHelpers.callMethod(currentSession.controlService, "switchTo",
                                enumValue(XposedHelpers.findClass(
                                        "tv.danmaku.biliplayerv2.ControlContainerType",
                                        currentSession.classLoader), target));
                        XposedHelpers.callMethod(currentSession.controlService, "show");
                        log("nativeFullscreenTransitionApplied type=" + target
                                + " accepted=" + applied
                                + " requestedOrientation="
                                + currentSession.activity.getRequestedOrientation()
                                + " activeContainer="
                                + currentSession.container.getClass().getName());
                    } catch (Throwable error) {
                        log("nativeFullscreenTransitionFailed error="
                                + rootCause(error).getClass().getSimpleName());
                    }
                }, 500L);
            } catch (Throwable error) {
                log("nativeFullscreenOrientationFailed error="
                        + rootCause(error).getClass().getSimpleName());
            }
        });
    }

    private static void installFullscreenWidgetEvidenceHook(ClassLoader classLoader) {
        if (!FULLSCREEN_WIDGET_HOOK_INSTALLED.compareAndSet(false, true)) return;
        try {
            Class<?> widgetClass = XposedHelpers.findClass(
                    "com.bilibili.app.gemini.player.widget.story.GeminiPlayerFullscreenWidget",
                    classLoader);
            XposedHelpers.findAndHookMethod(widgetClass, "o", widgetClass, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object widget = param.args[0];
                    Session session = null;
                    synchronized (SESSIONS) {
                        for (Session candidate : SESSIONS.values()) {
                            if (candidate.activity == widgetContextActivity(widget)) {
                                session = candidate;
                                break;
                            }
                        }
                    }
                    if (session != null) {
                        log("nativeFullscreenWidgetClick widget=" + widget.getClass().getName());
                    }
                }
            });
            log("nativeFullscreenWidgetHookInstalled");
        } catch (Throwable error) {
            log("nativeFullscreenWidgetHookUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static void installFullscreenBackWidgetHook(ClassLoader classLoader) {
        if (!FULLSCREEN_BACK_WIDGET_HOOK_INSTALLED.compareAndSet(false, true)) return;
        try {
            Class<?> widgetClass = XposedHelpers.findClass(
                    "com.bilibili.playerbizcommonv2.widget.base.PlayerBackWidget", classLoader);
            XposedHelpers.findAndHookMethod(widgetClass, "onClick", View.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Activity activity = widgetContextActivity(param.thisObject);
                    Session session = activity == null ? null : getSession(activity);
                    if (session == null || !session.landscape) return;
                    param.setResult(null);
                    log("nativeFullscreenBackWidgetClick widget="
                            + param.thisObject.getClass().getName());
                    requestNativeOrientationTransition(session, false);
                }
            });
            log("nativeFullscreenBackWidgetHookInstalled");
        } catch (Throwable error) {
            log("nativeFullscreenBackWidgetHookUnavailable error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static Activity widgetContextActivity(Object widget) {
        try {
            Context context = ((View) widget).getContext();
            while (context instanceof android.content.ContextWrapper) {
                if (context instanceof Activity) return (Activity) context;
                context = ((android.content.ContextWrapper) context).getBaseContext();
            }
            return context instanceof Activity ? (Activity) context : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object enumValue(Class<?> enumClass, String name) {
        Object[] values = enumClass.getEnumConstants();
        if (values == null) throw new IllegalStateException("expected enum " + enumClass.getName());
        for (Object value : values) {
            if (name.equals(((Enum<?>) value).name())) return value;
        }
        throw new IllegalStateException("enum value unavailable: " + enumClass.getName() + "." + name);
    }

    private static Object createDelegateStore(ClassLoader classLoader) {
        Object store = XposedHelpers.newInstance(XposedHelpers.findClass("Dr0.a", classLoader));
        Class<?> uiStyleClass = XposedHelpers.findClass(
                "com.bilibili.playerbizcommonv2.utils.o", classLoader);
        Object uiStyle = Proxy.newProxyInstance(classLoader, new Class<?>[]{uiStyleClass},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) return objectMethod(proxy, method, args);
                    Class<?> resultType = method.getReturnType();
                    if (resultType == boolean.class || resultType == Boolean.class) return Boolean.FALSE;
                    if (resultType == int.class || resultType == Integer.class) return 0;
                    return defaultValue(resultType);
                });
        Class<?> keyClass = XposedHelpers.findClass(
                "com.bilibili.playerbizcommonv2.utils.o$a", classLoader);
        Object key = XposedHelpers.getStaticObjectField(keyClass, "a");
        XposedHelpers.callMethod(store, "put", key, uiStyle);
        return store;
    }

    private static Object createMutableStateFlow(ClassLoader classLoader, Object initialValue) {
        Class<?> stateFlowKt = XposedHelpers.findClass("kotlinx.coroutines.flow.StateFlowKt", classLoader);
        return XposedHelpers.callStaticMethod(stateFlowKt, "MutableStateFlow", initialValue);
    }

    private static Object resolveStatisticsService(Session session) {
        try {
            Class<?> implementation = XposedHelpers.findClass(
                    "tv.danmaku.biliplayerv2.service.report.statistics.StatisticsService",
                    session.classLoader);
            Object service = XposedHelpers.callMethod(session.container, "b", implementation);
            if (service != null) return service;
        } catch (Throwable error) {
            log("nativeStatisticsServiceUnavailable error=" + rootCause(error).getClass().getSimpleName());
        }
        Class<?> statisticsInterface = XposedHelpers.findClass(
                "tv.danmaku.biliplayerv2.service.report.statistics.a", session.classLoader);
        return Proxy.newProxyInstance(session.classLoader, new Class<?>[]{statisticsInterface},
                (proxy, method, args) -> method.getDeclaringClass() == Object.class
                        ? objectMethod(proxy, method, args) : defaultValue(method.getReturnType()));
    }

    private static Object createSuppressiblePlayer(Session session) {
        Class<?> suppressibleClass = XposedHelpers.findClass("Sh1.d", session.classLoader);
        return Proxy.newProxyInstance(session.classLoader, new Class<?>[]{suppressibleClass},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) return objectMethod(proxy, method, args);
                    switch (method.getName()) {
                        case "Y":
                            return session.playStateFlow;
                        case "pause":
                            XposedHelpers.callMethod(session.core, "pause");
                            XposedHelpers.callMethod(session.playStateFlow, "setValue", Boolean.FALSE);
                            return null;
                        case "resume":
                            XposedHelpers.callMethod(session.core, "resume");
                            XposedHelpers.callMethod(session.playStateFlow, "setValue", Boolean.TRUE);
                            return null;
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
    }

    private static void installNativeWidgetInjector(Session session) {
        Class<?> injectorInterface = XposedHelpers.findClass("Sh1.a", session.classLoader);
        Object injector = Proxy.newProxyInstance(session.classLoader,
                new Class<?>[]{injectorInterface},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) return objectMethod(proxy, method, args);
                    if (!"a".equals(method.getName()) || args == null || args.length != 1) {
                        return defaultValue(method.getReturnType());
                    }
                    Object widget = args[0];
                    String className = widget.getClass().getName();
                    if ("com.bilibili.playerbizcommonv2.widget.base.PlayerPlayPauseWidget".equals(className)) {
                        XposedHelpers.setObjectField(widget, "e", session.suppressiblePlayer);
                        XposedHelpers.setObjectField(widget, "f", session.reporter);
                        XposedHelpers.setObjectField(widget, "g", session.controlService);
                        XposedHelpers.setObjectField(widget, "h", session.statistics);
                        XposedHelpers.setObjectField(widget, "i", session.delegateStore);
                    } else if ("com.bilibili.playerbizcommonv2.widget.seek.v3.PlayerSeekWidget3".equals(className)) {
                        XposedHelpers.setObjectField(widget, "D", session.core);
                        XposedHelpers.setObjectField(widget, "E", session.controlService);
                        XposedHelpers.setObjectField(widget, "F", session.seekService);
                        XposedHelpers.setObjectField(widget, "G", session.gestureService);
                        XposedHelpers.setObjectField(widget, "H", session.functionWidgetService);
                        XposedHelpers.setObjectField(widget, "I", session.reporter);
                        XposedHelpers.setObjectField(widget, "J", session.delegateStore);
                    } else if ("com.bilibili.playerbizcommonv2.widget.base.PlayerProgressTextWidget".equals(className)) {
                        XposedHelpers.setObjectField(widget, "c", session.core);
                        XposedHelpers.setObjectField(widget, "d", session.controlService);
                        XposedHelpers.setObjectField(widget, "e", session.seekService);
                        XposedHelpers.setObjectField(widget, "f", session.toastService);
                        XposedHelpers.setObjectField(widget, "g", session.reporter);
                        XposedHelpers.setObjectField(widget, "h", session.delegateStore);
                    } else if ("com.bilibili.app.gemini.player.widget.story.GeminiPlayerFullscreenWidget".equals(className)) {
                        XposedHelpers.setObjectField(widget, "f", session.playDirector);
                        XposedHelpers.setObjectField(widget, "g", session.reporter);
                        XposedHelpers.setObjectField(widget, "h", session.controlService);
                        XposedHelpers.setObjectField(widget, "i", session.delegateStore);
                        XposedHelpers.setObjectField(widget, "j", session.playerSettingService);
                        XposedHelpers.setObjectField(widget, "k", session.core);
                    } else if ("com.bilibili.playerbizcommonv2.widget.base.PlayerInsetControllerWidget".equals(className)) {
                        XposedHelpers.setObjectField(widget, "i", session.activityStateService);
                    } else if ("com.bilibili.playerbizcommonv2.widget.base.PlayerBackWidget".equals(className)) {
                        XposedHelpers.setObjectField(widget, "e", session.reporter);
                    } else {
                        log("officialWidgetInjectionUnsupported type=" + className);
                        throw new IllegalStateException("unsupported official widget " + className);
                    }
                    log("officialWidgetInjected type=" + className
                            + " dependencies=" + ("com.bilibili.playerbizcommonv2.widget.seek.v3.PlayerSeekWidget3".equals(className) ? 7
                            : "com.bilibili.playerbizcommonv2.widget.base.PlayerProgressTextWidget".equals(className) ? 6
                            : "com.bilibili.app.gemini.player.widget.story.GeminiPlayerFullscreenWidget".equals(className) ? 6
                            : "com.bilibili.playerbizcommonv2.widget.base.PlayerInsetControllerWidget".equals(className) ? 1
                            : "com.bilibili.playerbizcommonv2.widget.base.PlayerBackWidget".equals(className) ? 1 : 5));
                    return null;
                });
        XposedHelpers.callMethod(session.manager, "setMembersInjector", injector);
        log("officialWidgetInjectorInstalled manager=" + session.manager.getClass().getName());
    }

    private static Object objectMethod(Object proxy, Method method, Object[] args) {
        switch (method.getName()) {
            case "toString": return "BiliCacheFixNativeWidgetBridge";
            case "hashCode": return System.identityHashCode(proxy);
            case "equals": return args != null && args.length == 1 && proxy == args[0];
            default: return null;
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) return null;
        if (type == boolean.class) return Boolean.FALSE;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }

    static Object buildAuthorizedDirectResource(ClassLoader classLoader, String url,
            String format, long durationMs, long bytes, String description) {
        return buildMediaResource(classLoader, url, format, durationMs, bytes, description);
    }

    static Object buildAuthorizedDirectResource(ClassLoader classLoader, String url,
            String format, long durationMs, long bytes, String description, String videoCodec) {
        Object resource = buildMediaResource(classLoader, url, format, durationMs, bytes,
                description);
        int codecId = "h264".equals(videoCodec) ? 7 : "h265".equals(videoCodec) ? 12
                : "av1".equals(videoCodec) ? 13 : 0;
        if (codecId == 0) return resource;
        Object playIndex = XposedHelpers.callMethod(resource, "getPlayIndex");
        XposedHelpers.setIntField(playIndex, "videoType", codecId);
        XposedHelpers.callMethod(resource, "setMVideoCodeId", codecId);
        return resource;
    }

    /** Build an official MediaResource whose direct PlayIndexes are exact proxy variants. */
    static Object buildAuthorizedDirectResource(ClassLoader classLoader,
            List<AuthorizedDirectOption> options) {
        if (options == null || options.isEmpty())
            throw new IllegalArgumentException("authorized media options required");
        Class<?> playIndexClass = XposedHelpers.findClass(
                "com.bilibili.lib.media.resource.PlayIndex", classLoader);
        Class<?> segmentClass = XposedHelpers.findClass(
                "com.bilibili.lib.media.resource.Segment", classLoader);
        ArrayList<Object> indexes = new ArrayList<>();
        for (AuthorizedDirectOption option : options) {
            if (option == null || option.url == null || option.url.isEmpty()
                    || !("mp4".equals(option.format) || "m3u8".equals(option.format))
                    || option.durationMs <= 0 || option.quality <= 0
                    || option.description == null || option.description.isEmpty())
                throw new IllegalArgumentException("invalid authorized media option");
            Object playIndex = XposedHelpers.newInstance(playIndexClass, "direct_url", "any");
            XposedHelpers.setObjectField(playIndex, "mFormat", option.format);
            XposedHelpers.setObjectField(playIndex, "mDescription", option.description);
            XposedHelpers.setObjectField(playIndex, "mPithyDescription", option.description);
            XposedHelpers.setIntField(playIndex, "mQuality", option.quality);
            Object segment = XposedHelpers.newInstance(segmentClass, option.url,
                    option.durationMs, option.bytes);
            @SuppressWarnings("unchecked")
            ArrayList<Object> segments = (ArrayList<Object>) XposedHelpers.getObjectField(
                    playIndex, "mSegmentList");
            segments.add(segment);
            int codecId = codecId(option.videoCodec);
            if (codecId != 0) XposedHelpers.setIntField(playIndex, "videoType", codecId);
            indexes.add(playIndex);
        }

        Object resource = XposedHelpers.newInstance(
                XposedHelpers.findClass("com.bilibili.lib.media.resource.MediaResource",
                        classLoader), indexes.get(0));
        @SuppressWarnings("unchecked")
        ArrayList<Object> vodIndexes = (ArrayList<Object>) XposedHelpers.getObjectField(
                XposedHelpers.getObjectField(resource, "mVodIndex"), "mVodList");
        if (vodIndexes == null || vodIndexes.isEmpty())
            throw new IllegalStateException("official VodIndex did not retain its first option");
        for (int i = 1; i < indexes.size(); i++) vodIndexes.add(indexes.get(i));
        AuthorizedDirectOption first = options.get(0);
        XposedHelpers.callMethod(resource, "setMFormat", first.format);
        int codecId = codecId(first.videoCodec);
        if (codecId != 0) XposedHelpers.callMethod(resource, "setMVideoCodeId", codecId);
        return resource;
    }

    static final class AuthorizedDirectOption {
        final String url;
        final String format;
        final long durationMs;
        final long bytes;
        final String description;
        final String videoCodec;
        final int quality;

        AuthorizedDirectOption(String url, String format, long durationMs, long bytes,
                String description, String videoCodec, int quality) {
            this.url = url;
            this.format = format;
            this.durationMs = durationMs;
            this.bytes = bytes;
            this.description = description;
            this.videoCodec = videoCodec;
            this.quality = quality;
        }
    }

    private static int codecId(String videoCodec) {
        return "h264".equals(videoCodec) ? 7 : "h265".equals(videoCodec) ? 12
                : "av1".equals(videoCodec) ? 13 : 0;
    }

    private static Object buildMediaResource(ClassLoader classLoader, String url,
            String format, long durationMs) {
        return buildMediaResource(classLoader, url, format, durationMs,
                VIDEO_URL.equals(url) ? VIDEO_BYTES : 0L);
    }

    private static Object buildMediaResource(ClassLoader classLoader, String url,
            String format, long durationMs, long bytes) {
        return buildMediaResource(classLoader, url, format, durationMs, bytes,
                "Third-party source stream");
    }

    private static Object buildMediaResource(ClassLoader classLoader, String url,
            String format, long durationMs, long bytes, String description) {
        Object playIndex = XposedHelpers.newInstance(
                XposedHelpers.findClass("com.bilibili.lib.media.resource.PlayIndex", classLoader),
                "direct_url", "any");
        XposedHelpers.setObjectField(playIndex, "mFormat", format);
        XposedHelpers.setObjectField(playIndex, "mDescription", description);
        Object segment = XposedHelpers.newInstance(
                XposedHelpers.findClass("com.bilibili.lib.media.resource.Segment", classLoader),
                url, durationMs, bytes);
        @SuppressWarnings("unchecked")
        ArrayList<Object> segments = (ArrayList<Object>) XposedHelpers.getObjectField(playIndex, "mSegmentList");
        segments.add(segment);
        Object resource = XposedHelpers.newInstance(
                XposedHelpers.findClass("com.bilibili.lib.media.resource.MediaResource", classLoader),
                playIndex);
        XposedHelpers.callMethod(resource, "setMFormat", format);
        return resource;
    }

    private static boolean isActiveTestResource(Object resource) {
        if (resource == null) return false;
        try {
            Object vodIndex = XposedHelpers.getObjectField(resource, "mVodIndex");
            @SuppressWarnings("unchecked")
            ArrayList<Object> indexes = (ArrayList<Object>) XposedHelpers.getObjectField(vodIndex, "mVodList");
            if (indexes.isEmpty()) return false;
            Object playIndex = indexes.get(0);
            if (!"direct_url".equals(XposedHelpers.getObjectField(playIndex, "mFrom"))) return false;
            @SuppressWarnings("unchecked")
            ArrayList<Object> segments = (ArrayList<Object>) XposedHelpers.getObjectField(playIndex, "mSegmentList");
            if (segments.isEmpty()) return false;
            String url = (String) XposedHelpers.getObjectField(segments.get(0), "mUrl");
            return VIDEO_URL.equals(url) || HLS_URL.equals(url);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isActiveHlsTestResource(Object resource) {
        if (resource == null) return false;
        try {
            Object vodIndex = XposedHelpers.getObjectField(resource, "mVodIndex");
            @SuppressWarnings("unchecked")
            ArrayList<Object> indexes = (ArrayList<Object>) XposedHelpers.getObjectField(vodIndex, "mVodList");
            if (indexes.isEmpty()) return false;
            Object playIndex = indexes.get(0);
            if (!"direct_url".equals(XposedHelpers.getObjectField(playIndex, "mFrom"))) return false;
            @SuppressWarnings("unchecked")
            ArrayList<Object> segments = (ArrayList<Object>) XposedHelpers.getObjectField(playIndex, "mSegmentList");
            return !segments.isEmpty()
                    && HLS_URL.equals(XposedHelpers.getObjectField(segments.get(0), "mUrl"));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * True only while the private, action-gated local Chronos fixture owns this exact
     * PlayerContainer. Used to answer the official DFM's missing GetWorkInfo RPC in the
     * test harness; ordinary Bilibili and catalog routes remain untouched.
     */
    static boolean isActiveDanmakuRenderFixture(Object container) {
        Session session = ACTIVE_SESSION;
        if (session == null || session.container != container) return false;
        try {
            Intent intent = session.activity.getIntent();
            return intent != null && ACTION_DANMAKU_RENDER_TEST.equals(intent.getAction())
                    && isActiveHlsTestResource(session.resource);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void startStateMonitor(Activity activity, Session session) {
        if (!session.monitorStarted.compareAndSet(false, true)) return;
        Handler handler = new Handler(Looper.getMainLooper());
        Runnable monitor = new Runnable() {
            private int count;

            @Override
            public void run() {
                if (getSession(activity) != session || count++ >= 20) return;
                try {
                    Object state = XposedHelpers.callMethod(session.core, "getState");
                    Object position = XposedHelpers.callMethod(session.core, "getCurrentPosition");
                    Object duration = XposedHelpers.callMethod(session.core, "getDuration");
                    Object buffer = XposedHelpers.callMethod(session.core, "getBufferedPercentage");
                    Object item = XposedHelpers.callMethod(session.core, "getCurrentMediaItem");
                    log("nativePlayerState state=" + state + " positionMs=" + position
                            + " durationMs=" + duration + " bufferedPercent=" + buffer
                            + " item=" + (item == null ? "null" : item.getClass().getName()));
                    if ("4".equals(String.valueOf(state))
                            && session.controlsForcedVisible.compareAndSet(false, true)) {
                        XposedHelpers.callMethod(session.controlService, "show");
                        log("officialControlsShown afterRender=true visible="
                                + XposedHelpers.callMethod(session.controlService, "isShowing")
                                + " enabled="
                                + XposedHelpers.callMethod(session.controlService, "isControllerEnable")
                                + " type=" + XposedHelpers.callMethod(session.controlService, "getState"));
                    }
                    if ("6".equals(String.valueOf(state))) return;
                } catch (Throwable error) {
                    if (count == 1) log("nativePlayerStateUnavailable error="
                            + rootCause(error).getClass().getSimpleName());
                }
                handler.postDelayed(this, 1000L);
            }
        };
        handler.post(monitor);
    }

    private static void withSession(Activity activity, String lifecycleMethod) {
        Session session = getSession(activity);
        if (session == null) return;
        callLifecycle(session.container, lifecycleMethod);
    }

    private static void callLifecycle(Object container, String method) {
        try {
            XposedHelpers.callMethod(container, method);
        } catch (Throwable error) {
            log("containerLifecycleFailed method=" + method + " error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    private static Session getSession(Activity activity) {
        synchronized (SESSIONS) {
            return SESSIONS.get(activity);
        }
    }

    private static Session removeSession(Activity activity) {
        synchronized (SESSIONS) {
            return SESSIONS.remove(activity);
        }
    }

    private static void destroy(Session session) {
        callLifecycle(session.container, "onPause");
        callLifecycle(session.container, "onStop");
        callLifecycle(session.container, "onDestroyView");
        callLifecycle(session.container, "onDestroy");
    }

    private static Throwable rootCause(Throwable error) {
        Throwable current = error;
        for (int depth = 0; depth < 8 && current.getCause() != null; depth++) {
            String name = current.getClass().getName();
            if (!(current instanceof InvocationTargetException)
                    && !name.endsWith("XposedHelpers$InvocationTargetError")) break;
            current = current.getCause();
        }
        return current;
    }

    private static void log(String message) {
        XposedBridge.log(TAG + " " + message);
        android.util.Log.i(TAG, message);
    }

    private static final class Session {
        final Activity activity;
        final Object container;
        final ClassLoader classLoader;
        final AtomicBoolean monitorStarted = new AtomicBoolean();
        final AtomicBoolean controlsForcedVisible = new AtomicBoolean();
        final AtomicBoolean directHlsSourceSubstituted = new AtomicBoolean();
        Object resource;
        Object core;
        Object reporter;
        Object controlService;
        Object statistics;
        Object manager;
        Object seekService;
        Object gestureService;
        Object functionWidgetService;
        Object toastService;
        Object playDirector;
        Object playerSettingService;
        Object activityStateService;
        Object delegateStore;
        Object playStateFlow;
        Object suppressiblePlayer;
        volatile boolean landscape;

        Session(Activity activity, Object container, ClassLoader classLoader) {
            this.activity = activity;
            this.container = container;
            this.classLoader = classLoader;
            this.landscape = activity.getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE;
        }
    }
}
