package io.github.luckylca.bilienhance;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogModels;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;
import io.github.luckylca.bilienhance.data.catalog.AnimekoMediaSourceCatalog;
import io.github.luckylca.bilienhance.data.comments.AniListAvatarProxy;
import io.github.luckylca.bilienhance.data.media.CatalogCoverProxy;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/** Local metadata bridge into the official 8.98.0 Theseus OGV detail component. */
final class NativeCatalogDetail {
    private static final String DETAIL_TITLE_VIEW_TAG = "bcf-detail-title";
    private static final String DETAIL_META_VIEW_TAG = "bcf-detail-meta";
    private static final String DETAIL_SCORE_VIEW_TAG = "bcf-detail-score";
    /** Score text per route, so the header refresh loop never re-queries the provider. */
    private static final java.util.Map<String, String> ROUTE_SCORES =
            java.util.Collections.synchronizedMap(new java.util.HashMap<>());
    private static final java.util.Set<String> ROUTE_SCORE_FETCHING =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    /** Episode count per route, so the header can state it without re-reading the reply. */
    private static final java.util.Map<String, Integer> ROUTE_EPISODE_COUNTS =
            java.util.Collections.synchronizedMap(new java.util.HashMap<>());
    private static final java.util.concurrent.atomic.AtomicBoolean OGV_SETTERS_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static final String TAG = "BiliCacheFix/NativeCatalogDetail";
    private static final String TARGET_PACKAGE = "tv.danmaku.bili";
    static final String ACTION_PLAYER_BRIDGE_TEST =
            "io.github.luckylca.bilienhance.action.NATIVE_CATALOG_PLAYER_BRIDGE_TEST";
    static final String ACTION_PLAYER_BRIDGE_HLS_TEST =
            "io.github.luckylca.bilienhance.action.NATIVE_CATALOG_PLAYER_BRIDGE_HLS_TEST";
    static final String ACTION_NATIVE_CATALOG_DETAIL_TEST =
            "io.github.luckylca.bilienhance.action.NATIVE_CATALOG_DETAIL_TEST";
    private static final String ROUTING_HOST = "tv.danmaku.bili.ui.intent.IntentHandlerActivity";
    private static final String ACTIVITY =
            "com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity";
    private static final String VIEW_MOSS = "com.bapis.bilibili.app.viewunite.v1.ViewMoss";
    private static final String VIEW_REPLY = "com.bapis.bilibili.app.viewunite.v1.ViewReply";
    private static final String VIEW_REQ = "com.bapis.bilibili.app.viewunite.v1.ViewReq";
    private static final String OGV_EPISODE =
            "com.bilibili.ship.theseus.ogv.intro.section.bean.OgvEpisode";
    private static final String EPISODE_REPOSITORY =
            "com.bilibili.ship.theseus.ogv.ep.OgvCurrentEpisodeRepository";
    private static final String BVID_PREFIX = "BCF1";
    private static final String LOCAL_DETAIL_EXTRA =
            "io.github.luckylca.bilienhance.extra.LOCAL_DETAIL";
    private static final String PLAYBACK_SCOPE_EXTRA =
            "io.github.luckylca.bilienhance.extra.PLAYBACK_SCOPE";
    private static final int DETAIL_SOURCE_BUTTON_TAG = 0x7bcf0e03;
    private static final int DETAIL_COVER_VIEW_TAG = 0x7bcf0e05;
    private static final int DETAIL_LOADED_COVER_TAG = 0x7bcf0e06;
    private static final long ROUTE_TTL_MS = 15L * 60L * 1000L;
    private static final int MAX_ROUTES = 48;
    private static final int MAX_EPISODES = 100;
    private static final int MAX_SYNTHETIC_EPISODES = 512;
    private static final long SYNTHETIC_EPISODE_BASE = 9_100_000_000_000_000_000L;
    private static final long SYNTHETIC_EPISODE_NAMESPACE_SIZE =
            MAX_SYNTHETIC_EPISODES * 1000L;
    /** Prevent IDs from a previous Bilibili process/test from reusing its saved playback offset. */
    private static final long SYNTHETIC_EPISODE_PROCESS_OFFSET =
            (java.util.UUID.randomUUID().getLeastSignificantBits() & 0xffffffffL)
                    * SYNTHETIC_EPISODE_NAMESPACE_SIZE;
    private static final String TEST_MEDIA_URL =
            "https://test-videos.co.uk/vids/bigbuckbunny/mp4/h264/720/Big_Buck_Bunny_720_10s_1MB.mp4";
    private static final long TEST_MEDIA_DURATION_MS = 10_000L;
    private static final long TEST_MEDIA_BYTES = 969_201L;
    private static final long TEST_HLS_DURATION_MS = 30_000L;

    private static final Object ROUTE_LOCK = new Object();
    private static final Map<String, DetailRoute> ROUTES = new ConcurrentHashMap<>();
    private static final Deque<String> ROUTE_ORDER = new ArrayDeque<>();
    private static final Map<String, CancellationSignal> ACTIVE_REQUESTS =
            new ConcurrentHashMap<>();
    private static final Map<String, WeakReference<Activity>> FOREGROUND_LOCAL_ACTIVITIES =
            new ConcurrentHashMap<>();
    private static final Map<Long, Boolean> SYNTHETIC_EPISODES = new ConcurrentHashMap<>();
    private static final Deque<Long> SYNTHETIC_EPISODE_ORDER = new ArrayDeque<>();
    // Synopsis text per route, shown as an overlay header because the 8.98.0 unite OGV
    // intro schema has no description carrier the Theseus renderer displays.
    private static final Map<String, String> ROUTE_SUMMARIES = new ConcurrentHashMap<>();
    private static final Map<String, String> ROUTE_COVERS = new ConcurrentHashMap<>();
    /** Neutral poster placeholder; keeps the header height stable when artwork cannot load. */
    private static final int COVER_PLACEHOLDER_COLOR = 0xffedf0f2;
    private static final Map<View, WeakReference<LinearLayout>> DETAIL_HEADERS =
            Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final Map<View, EpisodeHighlightOriginal> EPISODE_HIGHLIGHT_ORIGINALS =
            Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final java.util.Set<String> SOURCE_SEARCH_PENDING =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final ExecutorService SOURCE_SEARCH_EXECUTOR =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "BiliCacheFix-SourceSearch");
                thread.setDaemon(true);
                return thread;
            });
    private static final ExecutorService COVER_LOADER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "BiliCacheFix-CatalogCover");
        thread.setDaemon(true);
        return thread;
    });
    private static final java.util.Set<String> SUMMARY_OVERLAY_PENDING =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final int SUMMARY_OVERLAY_ATTEMPTS = 60;
    private static final long SUMMARY_OVERLAY_INTERVAL_MS = 700L;
    private static final Object EPISODE_LOCK = new Object();
    private static final java.util.Set<Activity> PLAYER_BRIDGE_HOSTS =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    private static final AtomicLong NEXT_EPISODE_ID = new AtomicLong(1L);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile boolean installed;
    private static volatile boolean commentsInstalled;
    private static volatile Context applicationContext;

    private NativeCatalogDetail() {}

    /** Install every data and playback guard before the search category becomes visible. */
    static boolean install(ClassLoader classLoader) {
        if (installed) return true;
        try {
            NativeCatalogPlaybackBridge.install(classLoader);
            commentsInstalled = NativeCatalogComments.install(classLoader);
            installTabPagerProbe(classLoader);
            Class<?> mossClass = XposedHelpers.findClass(VIEW_MOSS, classLoader);
            Method executeView = findViewMethod(mossClass);
            XposedBridge.hookMethod(executeView, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    String bvid = requestBvid(param.args == null || param.args.length == 0
                            ? null : param.args[0]);
                    if (bvid == null || !bvid.startsWith(BVID_PREFIX)) return;

                    // Once our marker is present, never allow the original RPC to see it,
                    // including malformed or expired local route tokens.
                    param.setResult(null);
                    String token = tokenFromBvid(bvid);
                    if (token == null) {
                        log("localViewRequestRejected reason=invalidMarker");
                        return;
                    }
                    try {
                        DetailRoute route = routeFor(token);
                        Context context = applicationContext;
                        if (route == null || context == null) {
                            log("localViewRequestRejected reason=routeUnavailable");
                            return;
                        }
                        CancellationSignal signal = new CancellationSignal();
                        CancellationSignal old = ACTIVE_REQUESTS.put(token, signal);
                        if (old != null) old.cancel();
                        try {
                            Object reply = loadNativeReply(classLoader, route, token, signal);
                            param.setResult(reply);
                            log("localPgcReplyReady episodes=" + route.lastEpisodeCount
                                    + " source=" + route.identity.provider);
                            logReplyTabs(reply);
                        } finally {
                            ACTIVE_REQUESTS.remove(token, signal);
                        }
                    } catch (Throwable t) {
                        log("localPgcReplyFailed error=" + t.getClass().getSimpleName());
                    }
                }
            });

            Class<?> repository = XposedHelpers.findClass(EPISODE_REPOSITORY, classLoader);
            Class<?> episode = XposedHelpers.findClass(OGV_EPISODE, classLoader);
            Method switchEpisode = findRepositoryMethod(repository, "h", 7, episode, 1, true);
            Method switchById = findEpisodeByIdMethod(repository);
            Method startEpisode = findRepositoryMethod(repository, "j", 3, episode, 0, false);
            Method startPlayable = findRepositoryMethod(repository, "k", 5, episode, 1, true);
            hookEpisodeGuard(switchEpisode, 1, false, true, true, true, "switchEpisode");
            hookEpisodeGuard(switchById, 0, true, true, true, false, "switchById");
            hookEpisodeGuard(startEpisode, 0, false, false, false, false, "startEpisode");
            hookEpisodeGuard(startPlayable, 1, false, false, false, false, "startPlayable");

            Class<?> activity = XposedHelpers.findClass(ACTIVITY, classLoader);
            XposedHelpers.findAndHookMethod(activity, "onCreate", android.os.Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!commentsInstalled) return;
                            Activity activity = (Activity) param.thisObject;
                            String token = localRouteToken(activity);
                            if (token != null && routeFor(token) != null)
                                NativeCatalogComments.setForeground(token, true);
                        }
                    });
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!isNativeDetailActivity(param.thisObject)) return;
                    String token = localRouteToken((Activity) param.thisObject);
                    if (token != null && routeFor(token) != null) {
                        FOREGROUND_LOCAL_ACTIVITIES.put(token,
                                new WeakReference<>((Activity) param.thisObject));
                        NativeCatalogPlaybackBridge.setLocalRouteForeground(token, true);
                        NativeCatalogComments.setForeground(token, true);
                        scheduleSummaryOverlay((Activity) param.thisObject, token);
                        refreshDetailSourcePicker((Activity) param.thisObject, token);
                    }
                }
            });
            XposedHelpers.findAndHookMethod(Activity.class, "onPause", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!isNativeDetailActivity(param.thisObject)) return;
                    String token = localRouteToken((Activity) param.thisObject);
                    if (token != null) {
                        FOREGROUND_LOCAL_ACTIVITIES.remove(token);
                        NativeCatalogPlaybackBridge.setLocalRouteForeground(token, false);
                        NativeCatalogComments.setForeground(token, false);
                    }
                }
            });
            XposedHelpers.findAndHookMethod(activity, "onDestroy", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Activity activity = (Activity) param.thisObject;
                        if (activity.isChangingConfigurations()) {
                            log("localRouteRetainedForConfigurationChange=true");
                            return;
                        }
                        Intent intent = activity.getIntent();
                        String token = tokenFromBvid(intent == null
                                ? null : intent.getStringExtra("bvid"));
                        if (token == null) return;
                        FOREGROUND_LOCAL_ACTIVITIES.remove(token);
                        CancellationSignal signal = ACTIVE_REQUESTS.remove(token);
                        if (signal != null) signal.cancel();
                        NativeCatalogComments.removeRoute(token);
                        removeRoute(token);
                    } catch (Throwable ignored) {
                        // Destruction cleanup must not interfere with Bilibili's activity.
                    }
                }
            });

            installNativeCatalogExperimentEntry(classLoader);
            installSummaryOverlayRecyclerHook(classLoader);

            installed = true;
            XposedBridge.log(TAG + ": installed localViewReply=true episodeGuards=4");
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": installFailed categoryMustStayHidden=true error="
                    + t.getClass().getSimpleName());
            return false;
        }
    }

    private static void installNativeCatalogExperimentEntry(ClassLoader loader) {
        try {
            XposedHelpers.findAndHookMethod(ROUTING_HOST, loader, "onCreate",
                    android.os.Bundle.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Activity activity = (Activity) param.thisObject;
                            Intent intent = activity.getIntent();
                            if (intent == null || (!ACTION_PLAYER_BRIDGE_TEST.equals(intent.getAction())
                                    && !ACTION_PLAYER_BRIDGE_HLS_TEST.equals(intent.getAction())
                                    && !ACTION_NATIVE_CATALOG_DETAIL_TEST.equals(
                                            intent.getAction())))
                                return;
                            synchronized (PLAYER_BRIDGE_HOSTS) {
                                PLAYER_BRIDGE_HOSTS.add(activity);
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Activity activity = (Activity) param.thisObject;
                            Intent intent = activity.getIntent();
                            boolean accepted;
                            synchronized (PLAYER_BRIDGE_HOSTS) {
                                accepted = PLAYER_BRIDGE_HOSTS.contains(activity);
                            }
                            if (!accepted) return;
                            boolean opened;
                            if (ACTION_NATIVE_CATALOG_DETAIL_TEST.equals(intent.getAction())) {
                                String identity = intent.getStringExtra("identity");
                                opened = intent.hasExtra("source_query")
                                        ? openFromRoute(activity, identity,
                                                intent.getStringExtra("source_query"),
                                                intent.getStringExtra("source_name"),
                                                intent.getStringExtra("source_title"))
                                        : intent.hasExtra("media_index")
                                        ? openFromRoute(activity, identity,
                                                intent.getIntExtra("media_index", 0))
                                        : openFromRoute(activity, identity);
                                log(opened ? "nativeCatalogDetailTestRouteOpened"
                                        : "nativeCatalogDetailTestRouteRejected");
                            } else {
                                boolean hls = ACTION_PLAYER_BRIDGE_HLS_TEST.equals(
                                        intent.getAction());
                                opened = openLicensedPlayerBridgeTest(activity, hls);
                            }
                            if (!opened) {
                                synchronized (PLAYER_BRIDGE_HOSTS) {
                                    PLAYER_BRIDGE_HOSTS.remove(activity);
                                }
                                return;
                            }
                            synchronized (PLAYER_BRIDGE_HOSTS) {
                                PLAYER_BRIDGE_HOSTS.remove(activity);
                            }
                            activity.finish();
                        }
                    });
            XposedHelpers.findAndHookMethod(ROUTING_HOST, loader, "finish", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    synchronized (PLAYER_BRIDGE_HOSTS) {
                        if (PLAYER_BRIDGE_HOSTS.contains((Activity) param.thisObject))
                            param.setResult(null);
                    }
                }
            });
        } catch (Throwable error) {
            log("licensedPlayerTestEntryUnavailable error="
                    + error.getClass().getSimpleName());
        }
    }

    static boolean openFromRoute(Context context, String encodedIdentity) {
        return openFromRoute(context, encodedIdentity, "", "", "", null);
    }

    static boolean openFromRoute(Context context, String encodedIdentity, int mediaIndex) {
        return openFromRoute(context, encodedIdentity, "", "", "",
                Integer.valueOf(mediaIndex));
    }

    static boolean openFromRoute(Context context, String encodedIdentity, String searchQuery,
            String sourceName, String sourceTitle) {
        return openFromRoute(context, encodedIdentity, searchQuery, sourceName, sourceTitle, null);
    }

    static boolean openSourceFromRoute(Context context, String encodedIdentity,
            String searchQuery, String sourceName, String sourceTitle,
            CatalogIdentity originCatalogSubject) {
        return openFromRouteInternal(context, encodedIdentity, searchQuery, sourceName,
                sourceTitle, originCatalogSubject, null);
    }

    private static boolean openFromRoute(Context context, String encodedIdentity,
            String searchQuery, String sourceName, String sourceTitle, Integer testMediaIndex) {
        return openFromRouteInternal(context, encodedIdentity, searchQuery, sourceName,
                sourceTitle, null, testMediaIndex);
    }

    private static boolean openFromRouteInternal(Context context, String encodedIdentity,
            String searchQuery, String sourceName, String sourceTitle,
            CatalogIdentity originCatalogSubject, Integer testMediaIndex) {
        if (!installed || context == null) return false;
        CatalogIdentity identity = parseSubjectIdentity(encodedIdentity);
        if (identity == null || (testMediaIndex != null
                && (testMediaIndex < CatalogProviderClient.MEDIA_INDEX_FIRST_WEB_SELECTOR
                || testMediaIndex > 3))) return false;
        if (AnimekoMediaSourceCatalog.isSourceProvider(identity.provider)
                && (searchQuery == null || searchQuery.trim().isEmpty())) return false;

        String token = randomToken();
        String query = clean(searchQuery, 120);
        String displayName = clean(sourceName, 80);
        String title = clean(sourceTitle, 160);
        CatalogIdentity origin = originCatalogSubject != null
                && "animeko".equals(originCatalogSubject.provider)
                && "subject".equals(originCatalogSubject.kind)
                ? originCatalogSubject : null;
        DetailRoute route = new DetailRoute(identity, null, query, displayName, title, origin);
        rememberRoute(token, route);
        if (testMediaIndex != null)
            NativeCatalogPlaybackBridge.setTestMediaIndex(token, testMediaIndex);
        if (commentsInstalled) NativeCatalogComments.registerRoute(token, identity, query);
        Context app = context.getApplicationContext();
        applicationContext = app == null ? context : app;
        NativeCatalogPlaybackBridge.setApplicationContext(context);

        return launchNativeDetail(context, token);
    }

    /** Open a complete owned cache through the existing official detail/player route. */
    static boolean openOffline(Context context, CatalogModels.Subject subject, CatalogModels.Episode episode,
            String mediaUrl, long durationMs, long bytes) {
        if (!installed || context == null || durationMs <= 0) return false;
        String token = randomToken();
        TestMediaFixture local = new TestMediaFixture(subject, episode, mediaUrl, durationMs, bytes);
        NativeCatalogPlaybackBridge.registerAuthorizedRoute(token, subject.identity, episode.identity,
                episode.title, mediaUrl, durationMs, bytes, true);
        DetailRoute route = new DetailRoute(subject.identity, local, "", "", "", null);
        route.offline = true;
        rememberRoute(token, route);
        NativeCatalogPlaybackBridge.markOfflineRoute(token);
        if (commentsInstalled) NativeCatalogComments.registerRoute(token, subject.identity, "");
        applicationContext = context.getApplicationContext();
        NativeCatalogPlaybackBridge.setApplicationContext(context);
        return launchNativeDetail(context, token);
    }

    /** Separate, accurately labeled licensed media fixture for native-player bridge validation. */
    static boolean openLicensedPlayerBridgeTest(Context context, boolean hls) {
        if (!installed || context == null) return false;
        CatalogIdentity subjectIdentity = CatalogIdentity.fromSource(
                "testmedia", "subject", "big-buck-bunny-cc-by");
        CatalogIdentity episodeIdentity = CatalogIdentity.fromSource(
                "testmedia", "episode",
                hls ? "big-buck-bunny-30s-hls" : "big-buck-bunny-10s-mp4");
        CatalogModels.Subject subject = new CatalogModels.Subject(subjectIdentity,
                "Big Buck Bunny（CC BY 3.0 授权测试片）", "Big Buck Bunny",
                "Creative Commons Attribution 3.0 licensed test video.", "", "",
                "test-videos.co.uk", 6, 1, 1);
        String mediaUrl = TEST_MEDIA_URL;
        boolean localProxy = false;
        if (hls) {
            try {
                mediaUrl = CatalogProviderClient.createLicensedTestHlsProxyRoute(
                        context, subjectIdentity, episodeIdentity);
                localProxy = true;
            } catch (java.io.IOException error) {
                log("licensedPlayerFixtureProxyFailed error="
                        + error.getClass().getSimpleName());
                return false;
            }
        }
        long durationMs = hls ? TEST_HLS_DURATION_MS : TEST_MEDIA_DURATION_MS;
        long bytes = hls ? 0L : TEST_MEDIA_BYTES;
        String episodeTitle = hls ? "Big Buck Bunny · 30 秒 HLS" : "Big Buck Bunny · 10 秒 MP4";
        CatalogModels.Episode episode = new CatalogModels.Episode(episodeIdentity,
                subjectIdentity, 0, 1.0, episodeTitle,
                hls ? "Big Buck Bunny · 30 second HLS" : "Big Buck Bunny · 10 second MP4",
                hls ? "00:00:30" : "00:00:10", "", "", 1);
        TestMediaFixture fixture = new TestMediaFixture(subject, episode, mediaUrl,
                durationMs, bytes);
        String token = randomToken();
        NativeCatalogPlaybackBridge.registerAuthorizedRoute(token, subjectIdentity,
                episodeIdentity, episode.title, mediaUrl, durationMs, bytes, localProxy);
        rememberRoute(token, new DetailRoute(subjectIdentity, fixture, "", "", "", null));
        // The site entry registers a comment route and this one did not, which is why the fixture's
        // 评论 tab could never leave the native empty state: no route meant soleForegroundRoute()
        // returned null and the review hook skipped before fetching anything.
        if (commentsInstalled) {
            NativeCatalogComments.registerRoute(token, subjectIdentity, "");
        }
        Context app = context.getApplicationContext();
        applicationContext = app == null ? context : app;
        NativeCatalogPlaybackBridge.setApplicationContext(context);
        return launchNativeDetail(context, token);
    }

    private static boolean launchNativeDetail(Context context, String token) {
        Intent intent = new Intent();
        intent.setComponent(new ComponentName(TARGET_PACKAGE, ACTIVITY));
        intent.putExtra("biz_type", "2");
        intent.putExtra("aid", 0L);
        intent.putExtra("cid", 0L);
        intent.putExtra("bvid", BVID_PREFIX + token);
        intent.putExtra("from", "search");
        intent.putExtra(LOCAL_DETAIL_EXTRA, true);
        if (!(context instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(intent);
            XposedBridge.log(TAG + ": nativeDetailLaunchRequested route=localCatalog");
            return true;
        } catch (Throwable t) {
            removeRoute(token);
            XposedBridge.log(TAG + ": nativeDetailLaunchFailed error="
                    + t.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Observes how many tab pages the native pager is actually handed.
     *
     * <p>Reading the reply back proves the reply carries two TabModules; it does not prove the pager receives two tab
     * pages. Those are different failures with different fixes, and only this seam tells them apart. The count and the
     * tag names are content-free.
     */
    private static void installTabPagerProbe(ClassLoader loader) {
        try {
            Class<?> service = XposedHelpers.findClass(
                    "com.bilibili.ship.theseus.united.page.tab.TheseusTabPagerService", loader);
            XposedBridge.hookAllConstructors(service, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        StringBuilder tags = new StringBuilder();
                        int pages = 0;
                        // The pager receives its tab pages inside a holder whose field `a` is the List. Two earlier
                        // mistakes made this probe report zero pages while the list held two: searching for a bare List
                        // argument (every argument here is a wrapper), and matching on a class named TabPage (the
                        // implementations are obfuscated, so nothing matches).
                        for (Object argument : param.args) {
                            List<?> list = asTabPageList(argument);
                            if (list == null) continue;
                            pages = list.size();
                            for (Object page : list) {
                                try {
                                    Object title = XposedHelpers.callMethod(page, "a");
                                    log("nativeTabPageShape type="
                                            + page.getClass().getName() + " titleLike="
                                            + (title == null ? "null"
                                            : title.getClass().getSimpleName()));
                                } catch (Throwable ignored) {
                                    log("nativeTabPageShape type=" + page.getClass().getName()
                                            + " titleLike=unreadable");
                                }
                                if (tags.length() > 0) tags.append(',');
                                Object tag = null;
                                try {
                                    tag = XposedHelpers.callMethod(page, "b");
                                } catch (Throwable ignored) {
                                    // Fall through to the raw type name.
                                }
                                tags.append(tag == null
                                        ? page.getClass().getSimpleName() : tag.toString());
                            }
                            break;
                        }
                        StringBuilder shapes = new StringBuilder();
                        for (Object argument : param.args) {
                            if (argument == null) { shapes.append("null,"); continue; }
                            Class<?> type = argument.getClass();
                            shapes.append(type.getSimpleName());
                            if (argument instanceof List) {
                                shapes.append('<').append(((List<?>) argument).size()).append('>');
                            } else {
                                try {
                                    java.lang.reflect.Field field =
                                            type.getField("a");
                                    Object value = field.get(argument);
                                    shapes.append(".a='").append(value instanceof List
                                            ? "List<" + ((List<?>) value).size() + ">"
                                            : String.valueOf(value)).append('\'');
                                } catch (Throwable ignored) {
                                    // Not the holder shape; the type name is enough.
                                }
                            }
                            shapes.append(',');
                        }
                        log("nativeTabArgs [" + shapes + "]");
                        log("nativeTabPages pages=" + pages + " tags=[" + tags + "]");
                    } catch (Throwable error) {
                        log("nativeTabPagesProbeFailed error=" + error.getClass().getSimpleName());
                    }
                }
            });
            log("nativeTabPagerProbeInstalled");
            try {
                XposedBridge.hookAllConstructors(XposedHelpers.findClass(
                        "com.bilibili.ship.theseus.united.page.tab.CommentTab", loader),
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                StringBuilder parts = new StringBuilder();
                                for (Object argument : param.args) {
                                    parts.append(argument == null ? "null" : argument.getClass()
                                            .getSimpleName());
                                    if (argument instanceof CharSequence)
                                        parts.append("='").append(argument).append('\'');
                                    parts.append(',');
                                }
                                log("nativeCommentTabBuilt args=[" + parts + "]");
                            }
                        });
                log("nativeCommentTabProbeInstalled");
                XposedBridge.hookAllMethods(XposedHelpers.findClass(
                        "com.bilibili.ship.theseus.united.page.tab.c", loader), "c",
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                log("nativeCommentTabItemView created="
                                        + (param.getResult() == null ? "null"
                                        : param.getResult().getClass().getSimpleName()));
                            }
                        });
                log("nativeCommentTabItemViewProbeInstalled");
                try {
                    XposedBridge.hookAllConstructors(XposedHelpers.findClass(
                            "com.bilibili.ship.theseus.united.page.comment"
                                    + ".TheseusCommentFragment", loader),
                            new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) {
                                    log("nativeTheseusCommentFragmentCreated");
                                }
                            });
                    log("nativeTheseusCommentFragmentProbeInstalled");
                    try {
                        XposedBridge.hookAllConstructors(XposedHelpers.findClass(
                                "com.bilibili.ship.theseus.united.page.comment"
                                        + ".TheseusCommentService", loader),
                                new XC_MethodHook() {
                                    @Override
                                    protected void afterHookedMethod(MethodHookParam param) {
                                        log("nativeCommentServiceCreated args="
                                                + param.args.length);
                                        try {
                                            Object holder = XposedHelpers.getObjectField(
                                                    param.thisObject, "v");
                                            Object flow = XposedHelpers.getObjectField(
                                                    holder, "f");
                                            Object value = XposedHelpers.callMethod(flow, "getValue");
                                            log("nativeCommentFlowState holder="
                                                    + holder.getClass().getSimpleName()
                                                    + " value=" + (value == null ? "null"
                                                    : value.toString()
                                                    + " forHost="
                                                    + XposedHelpers.getObjectField(value, "a")));
                                        } catch (Throwable unreadable) {
                                            log("nativeCommentFlowStateFailed error="
                                                    + unreadable.getClass().getSimpleName());
                                        }
                                    }
                                });
                        log("nativeCommentServiceProbeInstalled");
                        try {
                            XposedBridge.hookAllConstructors(XposedHelpers.findClass(
                                    "com.bilibili.app.comment3.ui.CommentV3FragmentImpl",
                                    loader), new XC_MethodHook() {
                                        @Override
                                        protected void afterHookedMethod(
                                                MethodHookParam param) {
                                            log("nativeCommentV3FragmentCreated");
                                        }
                                    });
                            log("nativeCommentV3FragmentProbeInstalled");
                            Class<?> subjectId = XposedHelpers.findClass(
                                    "com.bilibili.app.comment3.data.model.SubjectId", loader);
                            XposedBridge.hookAllConstructors(subjectId,
                                    new XC_MethodHook() {
                                        @Override
                                        protected void afterHookedMethod(
                                                MethodHookParam param) {
                                            StringBuilder parts =
                                                    new StringBuilder();
                                            for (Object argument : param.args) {
                                                parts.append(argument == null ? "null"
                                                        : argument.toString()).append(',');
                                            }
                                            log("nativeSubjectIdBuilt args=[" + parts + "]");
                                        }
                                    });
                            log("nativeSubjectIdProbeInstalled");
                            try {
                                Class<?> svc = XposedHelpers.findClass(
                                        "com.bilibili.ship.theseus.united.page"
                                                + ".comment.TheseusCommentService", loader);
                                for (java.lang.reflect.Method method
                                        : svc.getDeclaredMethods()) {
                                    if (!java.lang.reflect.Modifier.isStatic(
                                            method.getModifiers())) continue;
                                    Class<?>[] types = method.getParameterTypes();
                                    if (types.length != 3) continue;
                                    if (!types[0].equals(svc) && !types[1].equals(svc)) continue;
                                    final String methodName = method.getName();
                                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                                        @Override
                                        protected void beforeHookedMethod(
                                                MethodHookParam param) {
                                            StringBuilder raw = new StringBuilder();
                                            for (int index = 0; index < param.args.length; index++) {
                                                Object argument = param.args[index];
                                                raw.append(index).append(':')
                                                        .append(argument == null ? "null"
                                                        : argument.getClass().getSimpleName())
                                                        .append(' ');
                                            }
                                            log("nativeCommentBranchRaw method=" + methodName
                                                    + " [" + raw + "]");
                                            Object params = param.args[1];
                                            StringBuilder parts = new StringBuilder();
                                            parts.append("params=")
                                                    .append(params == null ? "null"
                                                    : params.getClass().getSimpleName());
                                            if (params != null) {
                                                try {
                                                    Object h = XposedHelpers.getObjectField(
                                                            params, "h");
                                                    if (h == null) {
                                                        parts.append(" h=null");
                                                    } else {
                                                        parts.append(" h=")
                                                                .append(h.getClass()
                                                                .getSimpleName())
                                                                .append(" epId=")
                                                                .append(XposedHelpers.getLongField(
                                                                h, "a"));
                                                    }
                                                } catch (Throwable ignored) {
                                                    parts.append(" h=unreadable");
                                                }
                                            }
                                            log("nativeCommentBranch method=" + methodName
                                                    + " " + parts);
                                            if (params == null) {
                                                StringBuilder trace = new StringBuilder();
                                                StackTraceElement[] frames = new Throwable()
                                                        .getStackTrace();
                                                for (int index = 0; index < frames.length
                                                        && index < 8; index++) {
                                                    String frame = frames[index]
                                                            .getClassName();
                                                    int dot = frame.lastIndexOf('.');
                                                    trace.append(dot > 0
                                                            ? frame.substring(dot + 1) : frame)
                                                            .append('.')
                                                            .append(frames[index]
                                                            .getMethodName())
                                                            .append('<');
                                                }
                                                log("nativeCommentNullCaller " + trace);
                                            }
                                        }
                                    });
                                    log("nativeCommentBranchProbeInstalled method="
                                            + methodName + " arity=" + types.length);
                                }
                                // The params also reach the comment path through a reduce accumulator on
                                // the state flow; hooking only the static helper observes the null that the
                                // flow supplies, not the object the native side actually builds.
                                try {
                                    Class<?> anon = XposedHelpers.findClass(
                                            "com.bilibili.ship.theseus.united.page.comment"
                                                    + ".TheseusCommentService$1$1", loader);
                                    for (java.lang.reflect.Method method
                                            : anon.getDeclaredMethods()) {
                                        if (!"invoke".equals(method.getName())) continue;
                                        if (method.getParameterTypes().length != 2) continue;
                                        XposedBridge.hookMethod(method, new XC_MethodHook() {
                                            @Override
                                            protected void beforeHookedMethod(
                                                    MethodHookParam param) {
                                                Object params = param.args[0];
                                                StringBuilder detail =
                                                        new StringBuilder();
                                                detail.append("params=")
                                                        .append(params == null ? "null"
                                                        : params.getClass().getSimpleName());
                                                if (params != null) {
                                                    try {
                                                        detail.append(" a=")
                                                                .append(XposedHelpers
                                                                .getLongField(params, "a"));
                                                        Object h = XposedHelpers
                                                                .getObjectField(params, "h");
                                                        detail.append(" h=")
                                                                .append(h == null ? "null"
                                                                : "epId="
                                                                + XposedHelpers.getLongField(h, "a"));
                                                    } catch (Throwable ignored) {
                                                        detail.append(" unreadable");
                                                    }
                                                }
                                                log("nativeCommentReduceParams " + detail);
                                            }
                                        });
                                        log("nativeCommentReduceProbeInstalled");
                                    }
                                } catch (Throwable missing) {
                                    log("nativeCommentReduceProbeUnavailable error="
                                            + missing.getClass().getSimpleName());
                                }
                            } catch (Throwable missing) {
                                log("nativeCommentBranchProbeUnavailable error="
                                        + missing.getClass().getSimpleName());
                            }
                        } catch (Throwable missing) {
                            log("nativeCommentV3FragmentProbeUnavailable error="
                                    + missing.getClass().getSimpleName());
                        }
                    } catch (Throwable missing) {
                        log("nativeCommentServiceProbeUnavailable error="
                                + missing.getClass().getSimpleName());
                    }
                } catch (Throwable missing) {
                    log("nativeTheseusCommentFragmentProbeUnavailable error="
                            + missing.getClass().getSimpleName());
                }
            } catch (Throwable missing) {
                log("nativeCommentTabProbeUnavailable error="
                        + missing.getClass().getSimpleName());
            }
            for (String name : new String[]{
                    "com.bilibili.ship.theseus.united.page.tab.IntroductionTabPageProvider",
                    "com.bilibili.ship.theseus.united.page.tab.CommentTabPageProvider"}) {
                final String simple = name.substring(name.lastIndexOf('.') + 1);
                try {
                    XposedBridge.hookAllConstructors(XposedHelpers.findClass(name, loader),
                            new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) {
                                    log("nativeTabPageProviderBuilt provider=" + simple);
                                }
                            });
                    log("nativeTabPageProviderProbeInstalled provider=" + simple);
                } catch (Throwable missing) {
                    log("nativeTabPageProviderProbeUnavailable provider=" + simple
                            + " error=" + missing.getClass().getSimpleName());
                }
            }
        } catch (Throwable error) {
            log("nativeTabPagerProbeUnavailable error=" + error.getClass().getSimpleName());
        }
    }

    /**
     * Finds the tab page list inside one constructor argument.
     *
     * <p>Accepts the argument being the list, or any holder whose `a` field is the list.
     */
    private static List<?> asTabPageList(Object argument) {
        if (argument instanceof List && !((List<?>) argument).isEmpty()) return (List<?>) argument;
        if (argument == null || argument instanceof String || argument instanceof Number) return null;
        try {
            java.lang.reflect.Field field = argument.getClass().getField("a");
            Object value = field.get(argument);
            if (value instanceof List && !((List<?>) value).isEmpty()) return (List<?>) value;
        } catch (Throwable ignored) {
            // Not the holder shape.
        }
        return null;
    }

    private static boolean implementsTabPage(Object candidate) {
        for (Class<?> type : candidate.getClass().getInterfaces()) {
            if ("TabPage".equals(type.getSimpleName())) return true;
        }
        for (Class<?> type = candidate.getClass().getSuperclass(); type != null;
                type = type.getSuperclass()) {
            for (Class<?> implemented : type.getInterfaces()) {
                if ("TabPage".equals(implemented.getSimpleName())) return true;
            }
        }
        return false;
    }

    /**
     * Reads the assembled reply back through its own getters.
     *
     * <p>The page rendering no tab items is consistent with two very different states - a reply that carries no tabs,
     * and a reply that carries them while the renderer ignores them - and the builder succeeding proves neither. Only
     * the getters tell them apart.
     */
    private static void logReplyTabs(Object reply) {
        try {
            Object tab = XposedHelpers.callMethod(reply, "getTab");
            if (tab == null) {
                log("localReplyTabs state=noTabObject");
                return;
            }
            int count = (Integer) XposedHelpers.callMethod(tab, "getTabModuleCount");
            StringBuilder modules = new StringBuilder();
            for (int index = 0; index < count; index++) {
                try {
                    Object module = XposedHelpers.callMethod(tab, "getTabModule", index);
                    Object type = XposedHelpers.callMethod(module, "getTabType");
                    Object value = XposedHelpers.callMethod(module, "getTabTypeValue");
                    modules.append(index).append(":type=").append(type)
                            .append('/').append(value);
                    if (Boolean.TRUE.equals(XposedHelpers.callMethod(module, "hasIntroduction")))
                        modules.append("+intro");
                    if (Boolean.TRUE.equals(XposedHelpers.callMethod(module, "hasReply")))
                        modules.append("+reply");
                    modules.append(' ');
                } catch (Throwable perModule) {
                    modules.append(index).append(":unreadable ")
                            .append(perModule.getClass().getSimpleName()).append(' ');
                }
            }
            log("localReplyTabs count=" + count + " modules=[" + modules.toString().trim() + "]");
        } catch (Throwable unavailable) {
            log("localReplyTabsFailed error=" + unavailable.getClass().getSimpleName());
        }
    }

    private static Method findViewMethod(Class<?> mossClass) throws Exception {
        for (Method method : mossClass.getMethods()) {
            if (!"executeView".equals(method.getName()) || method.getParameterTypes().length != 1
                    || !VIEW_REPLY.equals(method.getReturnType().getName())) continue;
            Class<?> request = method.getParameterTypes()[0];
            if (!VIEW_REQ.equals(request.getName())) continue;
            Method getBvid = request.getMethod("getBvid");
            if (getBvid.getReturnType() != String.class) continue;
            return method;
        }
        throw new NoSuchMethodException("ViewMoss.executeView(ViewReq):ViewReply");
    }

    private static Method findRepositoryMethod(Class<?> repository, String name,
                                               int parameterCount, Class<?> episode,
                                               int episodeIndex, boolean staticMethod)
            throws Exception {
        for (Method method : repository.getDeclaredMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if (!name.equals(method.getName()) || parameters.length != parameterCount
                    || Modifier.isStatic(method.getModifiers()) != staticMethod
                    || !episode.equals(parameters[episodeIndex])) continue;
            return method;
        }
        throw new NoSuchMethodException(repository.getName() + "." + name);
    }

    private static Method findEpisodeByIdMethod(Class<?> repository) throws Exception {
        for (Method method : repository.getDeclaredMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if ("i".equals(method.getName()) && parameters.length == 3
                    && !Modifier.isStatic(method.getModifiers())
                    && parameters[0] == long.class && method.getReturnType() == boolean.class)
                return method;
        }
        throw new NoSuchMethodException(repository.getName() + ".i(long,ContinuingType,int)");
    }

    private static void hookEpisodeGuard(Method method, int episodeArgIndex,
                                         boolean rawId, boolean booleanResult,
                                         boolean updatesSelection, boolean replaySameEpisode,
                                         String hookName) {
        XposedBridge.hookMethod(method, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                long id;
                if (rawId) {
                    Object value = param.args[episodeArgIndex];
                    id = value instanceof Number ? ((Number) value).longValue() : 0L;
                } else {
                    Object episode = param.args[episodeArgIndex];
                    try {
                        id = XposedHelpers.getLongField(episode, "a");
                    } catch (Throwable ignored) {
                        return;
                    }
                }
                if (!isSyntheticEpisode(id)) return;
                String routeToken = NativeCatalogPlaybackBridge.tokenForEpisode(id);
                if (routeToken != null && NativeCatalogPlaybackBridge.canPlay(id, routeToken)) {
                    if (updatesSelection) {
                        NativeCatalogPlaybackBridge.selectEpisode(id, routeToken);
                    } else if (!NativeCatalogPlaybackBridge.isSelectedEpisode(id, routeToken)) {
                        if (booleanResult) param.setResult(Boolean.FALSE);
                        else param.setResult(null);
                        XposedBridge.log(TAG + ": syntheticEpisodePlaybackBlocked reason=staleSelection hook="
                                + hookName);
                        return;
                    }
                    NativeCatalogPlaybackBridge.PlaybackScope scope =
                            NativeCatalogPlaybackBridge.enterSelectedEpisode(id, routeToken);
                    if (scope == null) {
                        if (booleanResult) param.setResult(Boolean.FALSE);
                        else param.setResult(null);
                        XposedBridge.log(TAG + ": syntheticEpisodePlaybackBlocked reason=selectionUnavailable hook="
                                + hookName);
                        return;
                    }
                    param.setObjectExtra(PLAYBACK_SCOPE_EXTRA, scope);
                    param.setObjectExtra("bcf.syntheticEpisodeId", id);
                    param.setObjectExtra("bcf.syntheticRouteToken", routeToken);
                    XposedBridge.log(TAG + ": syntheticCatalogEpisodeSelected hook=" + hookName);
                    return;
                }
                if (booleanResult) param.setResult(Boolean.FALSE);
                else param.setResult(null);
                showPlaybackUnavailable();
                XposedBridge.log(TAG + ": syntheticEpisodePlaybackBlocked");
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Object scope = param.getObjectExtra(PLAYBACK_SCOPE_EXTRA);
                if (scope instanceof NativeCatalogPlaybackBridge.PlaybackScope) {
                    NativeCatalogPlaybackBridge.leaveSelectedEpisode(
                            (NativeCatalogPlaybackBridge.PlaybackScope) scope);
                }
                if (!replaySameEpisode || !(param.getResult() instanceof Boolean)
                        || ((Boolean) param.getResult())) return;
                Object idValue = param.getObjectExtra("bcf.syntheticEpisodeId");
                Object routeValue = param.getObjectExtra("bcf.syntheticRouteToken");
                if (!(idValue instanceof Long) || !(routeValue instanceof String)) return;
                if (!NativeCatalogPlaybackBridge.isSelectedEpisode((Long) idValue,
                        (String) routeValue)) return;
                try {
                    Object repository = Modifier.isStatic(method.getModifiers())
                            ? param.args[0] : param.thisObject;
                    Object episode = param.args[episodeArgIndex];
                    Object episodeCallback = param.args.length > 2 ? param.args[2] : null;
                    Object playerCallback = param.args.length > 4 ? param.args[4] : null;
                    XposedHelpers.callMethod(repository, "j", episode,
                            episodeCallback, playerCallback);
                    param.setResult(Boolean.TRUE);
                    XposedBridge.log(TAG + ": syntheticEpisodeReselectedPlaybackStarted hook="
                            + hookName);
                } catch (Throwable error) {
                    XposedBridge.log(TAG + ": syntheticEpisodeReselectedPlaybackFailed hook="
                            + hookName + " error=" + error.getClass().getSimpleName());
                }
            }
        });
    }

    private static Object loadNativeReply(ClassLoader classLoader, DetailRoute route,
                                          String routeToken, CancellationSignal signal)
            throws Exception {
        Context context = applicationContext;
        if (context == null) throw new IllegalStateException("application context unavailable");
        CatalogModels.Subject subject;
        List<CatalogModels.Episode> episodes = new ArrayList<>();
        if (route.testMedia != null) {
            subject = route.testMedia.subject;
            episodes.add(route.testMedia.episode);
        } else {
            if ("animeko".equals(route.identity.provider)
                    || AnimekoMediaSourceCatalog.isSourceProvider(route.identity.provider))
                CatalogProxyLeaseRegistry.acquireImage(context,
                        "detail-cover:" + routeToken);
            // The Animeko upstream intermittently hangs or drops first connections (observed
            // as SocketTimeoutException/UnknownHostException on an otherwise working link).
            // One bounded in-hook retry turns the official "加载失败" dead end into a slow
            // first load instead; cancellation still aborts immediately.
            try {
                subject = CatalogProviderClient.detail(context, route.identity,
                        route.searchQuery, signal);
                CatalogModels.Page<CatalogModels.Episode> page = CatalogProviderClient.episodes(
                        context, route.identity, 0, route.searchQuery, signal);
                for (CatalogModels.Episode episode : page.items) {
                    if (!route.identity.equals(episode.subjectIdentity)) continue;
                    if (episodes.size() >= MAX_EPISODES) break;
                    episodes.add(episode);
                }
            } catch (java.io.IOException firstFailure) {
                if (signal != null && signal.isCanceled()) throw firstFailure;
                log("localPgcReplyRetrying error="
                        + firstFailure.getClass().getSimpleName());
                try {
                    Thread.sleep(1_500L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw firstFailure;
                }
                if (signal != null && signal.isCanceled()) throw firstFailure;
                subject = CatalogProviderClient.detail(context, route.identity,
                        route.searchQuery, signal);
                CatalogModels.Page<CatalogModels.Episode> page = CatalogProviderClient.episodes(
                        context, route.identity, 0, route.searchQuery, signal);
                for (CatalogModels.Episode episode : page.items) {
                    if (!route.identity.equals(episode.subjectIdentity)) continue;
                    if (episodes.size() >= MAX_EPISODES) break;
                    episodes.add(episode);
                }
                log("localPgcReplyRetrySucceeded");
            }
        }
        if (!route.identity.equals(subject.identity))
            throw new IllegalStateException("catalog subject identity mismatch");
        route.catalogTitle = clean(subject.title, 160);
        route.catalogOriginalTitle = clean(subject.originalTitle, 160);
        rememberCover(routeToken, subject.coverUrl);
        CatalogModels.Episode defaultEpisode = findDefaultEpisode(
                subject.identity, episodes);
        if (!route.initialEpisodeLoaded && "animeko".equals(route.identity.provider)
                && route.testMedia == null) {
            try {
                route.initialEpisode = CatalogProviderClient.lastCatalogEpisode(context, route.identity);
                route.initialEpisodeLoaded = true;
            } catch (java.io.IOException unavailable) {
                log("automaticResumeLookupUnavailable");
            }
        }
        for (CatalogModels.Episode row : episodes) {
            if (route.identity.equals(row.subjectIdentity)
                    && row.identity.remoteKey.equals(route.initialEpisode)) {
                defaultEpisode = row;
                break;
            }
        }
        if (defaultEpisode != null) {
            int defaultIndex = episodes.indexOf(defaultEpisode);
            if (defaultIndex > 0) {
                episodes.remove(defaultIndex);
                episodes.add(0, defaultEpisode);
            }
        }
        route.lastEpisodeCount = episodes.size();
        route.cacheSubject = subject;
        route.cacheEpisodes = new ArrayList<>(episodes);
        ROUTE_EPISODE_COUNTS.put(routeToken, episodes.size());
        return buildReply(classLoader, subject, episodes, routeToken, route,
                route.testMedia, defaultEpisode);
    }

    private static CatalogModels.Episode findDefaultEpisode(
            CatalogIdentity subjectIdentity, List<CatalogModels.Episode> episodes) {
        if (subjectIdentity == null || episodes == null || episodes.isEmpty()) return null;
        ArrayList<CatalogModels.Episode> owned = new ArrayList<>(episodes.size());
        for (CatalogModels.Episode episode : episodes) {
            if (episode != null && subjectIdentity.equals(episode.subjectIdentity))
                owned.add(episode);
        }
        int[] types = new int[owned.size()];
        double[] sorts = new double[owned.size()];
        for (int index = 0; index < owned.size(); index++) {
            types[index] = owned.get(index).type;
            sorts[index] = owned.get(index).sort;
            NativeCatalogPlaybackBridge.rememberEpisodeSort(owned.get(index).identity,
                    owned.get(index).sort);
        }
        int chosen = io.github.luckylca.bilienhance.data.catalog.DefaultEpisodePolicy
                .indexOf(types, sorts);
        return chosen < 0 ? null : owned.get(chosen);
    }

    private static Object buildReply(ClassLoader loader, CatalogModels.Subject subject,
                                     List<CatalogModels.Episode> episodes, String routeToken,
                                     DetailRoute route,
                                     TestMediaFixture testMedia,
                                     CatalogModels.Episode defaultEpisode) throws Exception {
        Object sectionBuilder = newBuilder(loader,
                "com.bapis.bilibili.app.viewunite.common.SectionData");
        call(sectionBuilder, "setTitle", "剧集");
        rememberSummary(routeToken, subject.summary);
        for (int index = 0; index < episodes.size(); index++) {
            CatalogModels.Episode episode = episodes.get(index);
            Object episodeBuilder = newBuilder(loader,
                    "com.bapis.bilibili.app.viewunite.common.ViewEpisode");
            // ViewMoss may be asked to rebuild the same detail reply while the native
            // OGV repository is resolving playback. Keep the official episode key stable
            // for this route and provider identity so a refresh cannot look like a
            // user-selected episode change and cancel an otherwise valid source request.
            long syntheticId = route.syntheticEpisodeId(episode.identity);
            rememberSyntheticEpisode(syntheticId);
            call(episodeBuilder, "setEpId", syntheticId);
            String title = clean(episode.title.isEmpty() ? episode.originalTitle : episode.title,
                    120);
            if (title.isEmpty()) title = "第" + (index + 1) + "集";
            call(episodeBuilder, "setTitle", title);
            call(sectionBuilder, "addEpisodes", build(episodeBuilder));
            boolean fixtureEpisode = testMedia != null
                    && testMedia.episode.identity.equals(episode.identity)
                    && testMedia.subject.identity.equals(episode.subjectIdentity);
            NativeCatalogPlaybackBridge.registerEpisode(syntheticId, routeToken,
                    subject.identity, episode.identity, title,
                    fixtureEpisode ? testMedia.mediaUrl : null,
                    fixtureEpisode ? testMedia.durationMs : 0L,
                    fixtureEpisode ? testMedia.bytes : 0L,
                    fixtureEpisode && index == 0);
            if (episode == defaultEpisode) {
                if (NativeCatalogPlaybackBridge.selectDefaultEpisodeIfUnselected(
                        syntheticId, routeToken))
                    XposedBridge.log(TAG + ": catalogDefaultEpisodeSelected");
            }
        }

        Object moduleBuilder = newBuilder(loader,
                "com.bapis.bilibili.app.viewunite.common.Module");
        call(moduleBuilder, "setTypeValue", 13); // ModuleType.POSITIVE in client 8.98.0.
        call(moduleBuilder, "setSectionData", build(sectionBuilder));

        Object introductionBuilder = newBuilder(loader,
                "com.bapis.bilibili.app.viewunite.v1.IntroductionTab");
        // The tab strip holds roughly two items at native label sizes, and a full work title in the first
        // slot pushes the comment tab out of view entirely - measured on device as one tab_title spanning
        // x39-748 with the second item created but never measured. The native page labels this tab "简介",
        // and the provenance it used to carry is already on the injected header and the source button.
        call(introductionBuilder, "setTitle", "简介");
        call(introductionBuilder, "addModules", build(moduleBuilder));

        Object tabModuleBuilder = newBuilder(loader,
                "com.bapis.bilibili.app.viewunite.v1.TabModule");
        call(tabModuleBuilder, "setTabTypeValue", 1); // TAB_INTRODUCTION in client 8.98.0.
        call(tabModuleBuilder, "setIntroduction", build(introductionBuilder));

        Object tabBuilder = newBuilder(loader,
                "com.bapis.bilibili.app.viewunite.v1.Tab");
        call(tabBuilder, "addTabModule", build(tabModuleBuilder));

        // Reply tabs are a distinct ViewReply module in the installed 8.98.0 schema. The
        // CommentV3 service hook binds this tab to a namespaced, read-only third-party subject;
        // its list data comes from the module-side review adapter, never the Bilibili OID.
        Object replyTabBuilder = newBuilder(loader,
                "com.bapis.bilibili.app.viewunite.v1.ReplyTab");
        call(replyTabBuilder, "setTitle", "评论");
        Object replyTabModuleBuilder = newBuilder(loader,
                "com.bapis.bilibili.app.viewunite.v1.TabModule");
        call(replyTabModuleBuilder, "setTabTypeValue", 2); // TAB_REPLY in client 8.98.0.
        call(replyTabModuleBuilder, "setReply", build(replyTabBuilder));
        call(tabBuilder, "addTabModule", build(replyTabModuleBuilder));

        Object ogvDataBuilder = newBuilder(loader,
                "com.bapis.bilibili.app.viewunite.pgcanymodel.OgvData");
        call(ogvDataBuilder, "setTitle", "第三方 · " + clean(subject.title, 140));
        call(ogvDataBuilder, "setTotalEp", episodes.size());
        // Feed the official OGV header the proxied artwork so Bilibili's own image component
        // renders the cover in its native position. The URL is a loopback route owned by the
        // isolated :catalog process, so no source host or credential reaches Bilibili.
        String nativeCover = CatalogCoverProxy.displayUrl(ROUTE_COVERS.get(routeToken));
        if (nativeCover == null || !CatalogCoverProxy.isCoverLoopbackUrl(nativeCover)) {
            nativeCover = "";
        }
        if (!nativeCover.isEmpty()) {
            call(ogvDataBuilder, "setCover", nativeCover);
            call(ogvDataBuilder, "setSquareCover", nativeCover);
            call(ogvDataBuilder, "setHorizontalCover169", nativeCover);
            call(ogvDataBuilder, "setHorizontalCover1610", nativeCover);
        }
        // The header information bar native pages show comes from Publish, and none of it was being filled. Only
        // facts the source actually gave us go in: no invented play counts, no borrowed follow numbers.
        try {
            Object publishBuilder = newBuilder(loader,
                    "com.bapis.bilibili.app.viewunite.pgcanymodel.Publish");
            String airDate = clean(subject.airDate, 32);
            boolean any = false;
            if (!airDate.isEmpty()) {
                any |= setTolerantly(publishBuilder, "setPubTimeShow", airDate);
                any |= setTolerantly(publishBuilder, "setReleaseDateShow", airDate);
            }
            if (!episodes.isEmpty()) {
                any |= setTolerantly(publishBuilder, "setUpdateInfoDesc",
                        "更新至 " + episodes.size() + " 集");
                any |= setTolerantly(publishBuilder, "setIsStarted", true);
            }
            String episodeLength = episodes.isEmpty() ? "" : clean(episodes.get(0).duration, 16);
            if (!episodeLength.isEmpty())
                any |= setTolerantly(publishBuilder, "setTimeLengthShow", episodeLength);
            if (any) setTolerantly(ogvDataBuilder, "setPublish", build(publishBuilder));
            setTolerantly(ogvDataBuilder, "setShowSeasonType", true);
            log("localOgvHeaderApplied publish=" + any + " airDate=" + !airDate.isEmpty()
                    + " episodes=" + episodes.size());
        } catch (Throwable unsupported) {
            log("localOgvHeaderSkipped type=" + unsupported.getClass().getSimpleName());
        }
        log("localOgvCoverApplied present=" + !nativeCover.isEmpty());
        if (OGV_SETTERS_LOGGED.compareAndSet(false, true)) {
            for (String model : new String[]{
                    "com.bapis.bilibili.app.viewunite.pgcanymodel.NewEp",
                    "com.bapis.bilibili.app.viewunite.pgcanymodel.Publish",
                    "com.bapis.bilibili.app.viewunite.pgcanymodel.UserStatus",
                    "com.bapis.bilibili.app.viewunite.pgcanymodel.Stat"}) {
                try {
                    Class<?> type = newBuilder(loader, model).getClass();
                    StringBuilder dump = new StringBuilder();
                    for (java.lang.reflect.Method method : type.getMethods()) {
                        String name = method.getName();
                        if (!name.startsWith("set") || method.getParameterCount() != 1) continue;
                        if (dump.length() > 0) dump.append(',');
                        if (dump.length() < 500) dump.append(name);
                    }
                    log("localOgvModelSetters model=" + model.substring(model.lastIndexOf('.') + 1)
                            + " " + dump);
                } catch (Throwable missing) {
                    log("localOgvModelSetters model=" + model.substring(model.lastIndexOf('.') + 1)
                            + " unavailable=" + missing.getClass().getSimpleName());
                }
            }
            // Which fields the official OGV model exposes decides how much of the native layout we can fill
            // instead of replacing. Names only, no values.
            try {
                StringBuilder names = new StringBuilder();
                for (java.lang.reflect.Method method : ogvDataBuilder.getClass().getMethods()) {
                    String name = method.getName();
                    if (!name.startsWith("set") || method.getParameterCount() != 1) continue;
                    if (names.length() > 0) names.append(',');
                    if (names.length() < 900) names.append(name);
                }
                log("localOgvDataSetters " + names);
            } catch (Throwable ignored) {
            }
        }
        // All Bilibili media identifiers stay unset: a source ID is never reused as Bili aid/cid.
        Object ogvData = build(ogvDataBuilder);

        Object pgcBuilder = newBuilder(loader,
                "com.bapis.bilibili.app.viewunite.pgcanymodel.ViewPgcAny");
        call(pgcBuilder, "setOgvData", ogvData);
        Object pgc = build(pgcBuilder);
        Object supplement = buildPgcAny(loader, pgc);

        Object baseBuilder = newBuilder(loader,
                "com.bapis.bilibili.app.viewunite.v1.ViewBase");
        call(baseBuilder, "setBizTypeValue", 2); // BizType.BIZ_TYPE_PGC.

        Object replyBuilder = newBuilder(loader, VIEW_REPLY);
        call(replyBuilder, "setEcodeValue", 0);
        call(replyBuilder, "setViewBase", build(baseBuilder));
        call(replyBuilder, "setSupplement", supplement);
        call(replyBuilder, "setTab", build(tabBuilder));
        Object arcBuilder = newBuilder(loader,
                "com.bapis.bilibili.app.viewunite.v1.Arc");
        call(arcBuilder, "setTitle", "第三方 · " + clean(subject.title, 140));
        // The generic Theseus header reads Arc.title. Its aid/cid/bvid/cover remain unset.
        call(replyBuilder, "setArc", build(arcBuilder));
        return build(replyBuilder);
    }

    /**
     * The 8.98.0 unite OGV schema has no synopsis field the Theseus intro tab renders
     * (verified on device: UGC_INTRODUCTION modules and SectionData.moreBottomDesc are
     * ignored). Keep the summary out of band and paint it as a small header view above
     * the intro tab's section recycler once the native page attaches it.
     */
    /** Fallback tree walk when findViewById disagrees with the hierarchy dump. */
    private static View findViewByEntryName(View root, Context context, String entryName) {
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(root);
        int visited = 0;
        while (!queue.isEmpty() && visited < 4000) {
            View view = queue.poll();
            visited++;
            if (view == null) continue;
            int id = view.getId();
            if (id != View.NO_ID) {
                try {
                    if (entryName.equals(context.getResources().getResourceEntryName(id)))
                        return view;
                } catch (Throwable ignored) { }
            }
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int index = 0; index < group.getChildCount(); index++)
                    queue.add(group.getChildAt(index));
            }
        }
        return null;
    }

    /**
     * The Theseus intro tab builds its section list in a RecyclerView whose parent is the
     * fl_intro_container frame. Attaching the summary header from the recycler's attach
     * callback avoids racing the detail reply load (the onResume polling fallback stays).
     */
    /** Call a setter, reporting rather than failing when this client build does not carry it. */
    private static boolean setTolerantly(Object target, String name, Object... args) {
        try {
            XposedHelpers.callMethod(target, name, args);
            return true;
        } catch (Throwable unavailable) {
            log("localOgvSetterSkipped name=" + name + " type="
                    + unavailable.getClass().getSimpleName());
            return false;
        }
    }

    private static void installSummaryOverlayRecyclerHook(ClassLoader classLoader) {
        try {
            XposedHelpers.findAndHookMethod("androidx.recyclerview.widget.RecyclerView",
                    classLoader, "onAttachedToWindow", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                View view = (View) param.thisObject;
                                Activity activity = activityFromView(view);
                                if (activity == null || !isNativeDetailActivity(activity)) return;
                                String token = localRouteToken(activity);
                                if (token == null || routeFor(token) == null) return;
                                refreshDetailSourcePicker(activity, token);
                            } catch (Throwable error) {
                                log("localSummaryOverlaySkipped error="
                                        + error.getClass().getSimpleName());
                            }
                        }
                    });
            XposedHelpers.findAndHookMethod("androidx.recyclerview.widget.RecyclerView",
                    classLoader, "onScrolled", int.class, int.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                View recycler = (View) param.thisObject;
                                if (!isEpisodeRecycler(recycler)) return;
                                Activity activity = activityFromView(recycler);
                                if (activity == null || !isNativeDetailActivity(activity)) return;
                                String token = localRouteToken(activity);
                                if (token != null && routeFor(token) != null)
                                    refreshEpisodeSelectionHighlight(activity, token);
                            } catch (Throwable error) {
                                log("episodeHighlightScrollSkipped error="
                                        + error.getClass().getSimpleName());
                            }
                        }
                    });
            log("localSummaryOverlayRecyclerHookInstalled=true");
        } catch (Throwable error) {
            log("localSummaryOverlayRecyclerHookInstalled=false error="
                    + error.getClass().getSimpleName());
        }
    }

    /** Compact "Class#entryName" outline of the window, for overlay anchor diagnostics. */
    private static String describeTree(Context context, View root) {
        StringBuilder out = new StringBuilder(512);
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(root);
        int visited = 0;
        while (!queue.isEmpty() && visited < 300 && out.length() < 480) {
            View view = queue.poll();
            visited++;
            if (view == null) continue;
            String entry = entryName(context, view.getId());
            if (entry != null || visited == 1) {
                if (out.length() > 0) out.append(' ');
                out.append(view.getClass().getSimpleName());
                if (entry != null) out.append('#').append(entry);
            }
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int index = 0; index < group.getChildCount(); index++)
                    queue.add(group.getChildAt(index));
            }
        }
        out.append(" visited=").append(visited);
        return out.toString();
    }

    private static String entryName(Context context, int id) {
        if (id == View.NO_ID) return null;
        try {
            return context.getResources().getResourceEntryName(id);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Activity activityFromView(View view) {
        Context current = view == null ? null : view.getContext();
        for (int depth = 0; depth < 12 && current != null; depth++) {
            if (current instanceof Activity) return (Activity) current;
            if (!(current instanceof android.content.ContextWrapper)) return null;
            Context next = ((android.content.ContextWrapper) current).getBaseContext();
            if (next == current) return null;
            current = next;
        }
        return null;
    }

    /** Compact native-style summary; all extended information lives behind the details entry. */
    private static boolean attachDetailHeader(Activity activity, String routeToken,
            ViewGroup container, View recycler, String summary) {
        DetailRoute route = routeFor(routeToken);
        if (activity == null || route == null || route.identity == null || container == null || recycler == null) return false;
        LinearLayout header = detailHeaderFor(container);
        if (header == null) {
            header = new BangumiDetailHeader(activity, DETAIL_COVER_VIEW_TAG);
            float density = activity.getResources().getDisplayMetrics().density;
            header.setElevation(8f * density);
            container.setElevation(12f * density);
            container.addView(header, 0, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP | Gravity.START));
            synchronized (DETAIL_HEADERS) { DETAIL_HEADERS.put(container, new WeakReference<>(header)); }
            recycler.setBackgroundColor(Color.TRANSPARENT);
            if (recycler instanceof ViewGroup) ((ViewGroup) recycler).setClipToPadding(false);
            header.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
                if (b > t) recycler.setPadding(recycler.getPaddingLeft(), b - t, recycler.getPaddingRight(), recycler.getPaddingBottom());
            });
        }
        BangumiDetailHeader nativeHeader = (BangumiDetailHeader) header;
        NativeCatalogLibraryBridge.bind(nativeHeader, route.identity,
                route.catalogTitle.isEmpty() ? route.sourceTitle : route.catalogTitle,
                route.searchQuery, route.sourceName, route.sourceTitle, route.originCatalogSubject);
        nativeHeader.setSourceAction(() -> {
            if (route.offline) android.widget.Toast.makeText(activity, "当前播放本机缓存", android.widget.Toast.LENGTH_SHORT).show();
            else showDetailSourceOptions(activity, routeToken);
        });
        nativeHeader.setCacheAction(() -> {
            if (route.cacheSubject != null) NativeCatalogDownloadBridge.showPicker(activity,
                    route.cacheSubject, route.cacheEpisodes, route.searchQuery);
        });
        TextView source = header.findViewWithTag(DETAIL_SOURCE_BUTTON_TAG);
        source.setOnClickListener(v -> ((View) v.getParent()).performClick());
        refreshDetailSourceButton(source, routeToken, route);
        TextView title = header.findViewWithTag(DETAIL_TITLE_VIEW_TAG);
        title.setText(clean(route.catalogTitle.isEmpty() ? route.sourceTitle : route.catalogTitle, 120));
        TextView meta = header.findViewWithTag(DETAIL_META_VIEW_TAG);
        Integer count = ROUTE_EPISODE_COUNTS.get(routeToken);
        meta.setText(count == null || count <= 0 ? "" : "共 " + count + " 集");
        ImageView cover = header.findViewWithTag(DETAIL_COVER_VIEW_TAG);
        loadDetailCover(cover, ROUTE_COVERS.get(routeToken));
        TextView score = header.findViewWithTag(DETAIL_SCORE_VIEW_TAG);
        nativeHeader.setDetailsAction(() -> {
            android.os.Bundle initial = route.profile;
            if (!"animeko".equals(route.identity.provider) || route.testMedia != null) {
                initial = new android.os.Bundle();
                initial.putString("summary", clean(summary, 12000));
                initial.putString("poster", ROUTE_COVERS.get(routeToken));
                initial.putString("platform", clean(route.sourceName, 80));
                initial.putInt("main_episodes", count == null ? 0 : count);
            }
            NativeAnimekoProfile.open(activity, route.identity, title.getText().toString(), initial, nativeHeader.sheetTopOnScreen());
        });
        if ("animeko".equals(route.identity.provider) && route.testMedia == null) {
            if (route.profile != null) applyAnimekoOverview(route.profile, score, cover, meta);
            else if (!route.profileRequested) {
                route.profileRequested = true;
                NativeAnimekoProfile.loadOverview(activity, route.identity, overview -> {
                    if (overview == null || routeFor(routeToken) != route || activity.isDestroyed()) return;
                    route.profile = overview;
                    applyAnimekoOverview(overview, score, cover, meta);
                });
            }
        } else {
            String cached = ROUTE_SCORES.get(routeToken);
            if (cached != null && !cached.isEmpty()) { score.setText(cached); score.setVisibility(View.VISIBLE); }
            else requestDetailScore(activity, routeToken, route, score);
        }
        LinearLayout finalHeader = header;
        header.post(() -> recycler.setPadding(recycler.getPaddingLeft(), finalHeader.getHeight(),
                recycler.getPaddingRight(), recycler.getPaddingBottom()));
        return true;
    }

    private static void applyAnimekoOverview(android.os.Bundle profile, TextView score,
            ImageView cover, TextView meta) {
        String rating = profile.getString("score", "");
        if (score != null && !rating.isEmpty()) {
            score.setText("Bangumi " + rating + "分");
            score.setVisibility(View.VISIBLE);
        }
        if (meta != null) {
            String platform = profile.getString("platform", "");
            String date = profile.getString("air_date", "");
            String metadata = String.join(" · ", java.util.Arrays.asList(platform, date).stream()
                    .filter(value -> !value.isEmpty()).collect(java.util.stream.Collectors.toList()));
            int count = profile.getInt("main_episodes", 0);
            if (count > 0) metadata += (metadata.isEmpty() ? "" : " · ") + "正片 " + count + " 集";
            if (!metadata.isEmpty()) {
                meta.setText(metadata);
                meta.setVisibility(View.VISIBLE);
            }
        }
        String backdrop = profile.getString("backdrop", profile.getString("poster", ""));
        if (!backdrop.isEmpty()) loadDetailCover(cover, backdrop);
    }

    /**
     * The site that serves an episode does not score it. The figure comes from AniList through the provider, is
     * labelled with that name, and an entry nobody has scored leaves the line hidden instead of showing 0.0.
     */
    private static void requestDetailScore(Activity activity, String routeToken,
            DetailRoute route, TextView scoreView) {
        if (routeToken == null || route == null || scoreView == null) return;
        if (!ROUTE_SCORE_FETCHING.add(routeToken)) return;
        String title = clean(route.catalogTitle.isEmpty() ? route.sourceTitle : route.catalogTitle, 80);
        String originalTitle = clean(route.catalogOriginalTitle, 80);
        Context context = activity.getApplicationContext();
        Thread worker = new Thread(() -> {
            String text = "";
            try {
                io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient.Score score =
                        io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient
                                .fetchAniListScore(context, title, originalTitle, 0);
                if (score != null)
                    text = io.github.luckylca.bilienhance.data.catalog.ScoreTextPolicy.labelled(
                            score.averageScore, score.providerLabel);
            } catch (Throwable unavailable) {
                log("localDetailScoreUnavailable error="
                        + unavailable.getClass().getSimpleName());
            } finally {
                String applied = text;
                ROUTE_SCORES.put(routeToken, applied);
                ROUTE_SCORE_FETCHING.remove(routeToken);
                MAIN.post(() -> {
                    if (applied.isEmpty()) return;
                    scoreView.setText(applied);
                    scoreView.setVisibility(View.VISIBLE);
                    log("localDetailScoreApplied text=" + applied);
                });
            }
        }, "bcf-detail-score");
        worker.setDaemon(true);
        worker.start();
    }

    private static LinearLayout detailHeaderFor(ViewGroup container) {
        if (container == null) return null;
        synchronized (DETAIL_HEADERS) {
            WeakReference<LinearLayout> reference = DETAIL_HEADERS.get(container);
            LinearLayout header = reference == null ? null : reference.get();
            return header != null && header.getParent() == container ? header : null;
        }
    }

    private static final Map<String, Integer> SUMMARY_TRACE_COUNT = new ConcurrentHashMap<>();

    /** Rate-limit waiting logs to a handful per route so diagnostics stay readable. */
    private static boolean attemptTraceDue(String routeToken) {
        Integer count = SUMMARY_TRACE_COUNT.get(routeToken);
        if (count != null && count >= 3) return false;
        SUMMARY_TRACE_COUNT.put(routeToken, count == null ? 1 : count + 1);
        return true;
    }

    private static void rememberSummary(String routeToken, String summary) {
        if (routeToken == null) return;
        // An empty value still marks the reply as loaded, so the overlay loop can stop
        // retrying for subjects that genuinely have no synopsis.
        ROUTE_SUMMARIES.put(routeToken, clean(summary, 12000));
    }

    private static void rememberCover(String routeToken, String coverUrl) {
        if (routeToken == null) return;
        String value = coverUrl == null ? "" : coverUrl.trim();
        if (value.isEmpty()) ROUTE_COVERS.remove(routeToken);
        else ROUTE_COVERS.put(routeToken, value);
    }

    /**
     * Load the detail cover through the loopback proxy and report an explicit per-image state.
     *
     * <p>States mirror the unified cover pipeline: NO_URL, ROUTE_FAILED, HTTP_FAILED,
     * UNSUPPORTED_FORMAT, DECODE_FAILED, BOUND, DISPLAYED. A failure keeps a neutral placeholder
     * instead of collapsing the view, so the layout never jumps between visits.
     */
    static void loadDetailCover(ImageView target, String coverUrl) {
        if (target == null) return;
        String state;
        if (coverUrl == null || coverUrl.isEmpty()) {
            state = "NO_URL";
        } else if (!CatalogCoverProxy.isCoverLoopbackUrl(coverUrl)) {
            state = "ROUTE_FAILED";
        } else if (coverUrl.equals(target.getTag(DETAIL_LOADED_COVER_TAG))) {
            return; // Already loaded or in flight for this exact URL.
        } else {
            state = "BOUND";
        }
        target.setVisibility(View.VISIBLE);
        target.setBackgroundColor(COVER_PLACEHOLDER_COLOR);
        if (!"BOUND".equals(state)) {
            target.setImageDrawable(null);
            target.setTag(DETAIL_LOADED_COVER_TAG, coverUrl);
            log("detailCoverState state=" + state + " token=" + coverToken(coverUrl));
            return;
        }
        target.setTag(DETAIL_LOADED_COVER_TAG, coverUrl);
        target.setImageDrawable(null);
        COVER_LOADER.execute(() -> {
            Bitmap bitmap = null;
            String failure = "";
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(coverUrl).openConnection();
                connection.setConnectTimeout(4_000);
                connection.setReadTimeout(8_000);
                connection.setInstanceFollowRedirects(false);
                int status = connection.getResponseCode();
                if (status != HttpURLConnection.HTTP_OK) {
                    failure = "HTTP_FAILED status=" + status;
                } else {
                    try (InputStream input = connection.getInputStream()) {
                        bitmap = BitmapFactory.decodeStream(input);
                    }
                    if (bitmap == null) failure = "DECODE_FAILED";
                }
            } catch (Throwable error) {
                failure = "HTTP_FAILED error=" + error.getClass().getSimpleName();
            } finally {
                if (connection != null) connection.disconnect();
            }
            Bitmap loaded = bitmap;
            String outcome = failure;
            MAIN.post(() -> {
                if (!coverUrl.equals(target.getTag(DETAIL_LOADED_COVER_TAG))) return;
                if (loaded != null) {
                    target.setImageBitmap(loaded);
                    log("detailCoverState state=DISPLAYED token=" + coverToken(coverUrl));
                } else {
                    target.setImageDrawable(null);
                    log("detailCoverState state=" + outcome + " token=" + coverToken(coverUrl));
                }
            });
        });
    }

    private static String coverToken(String coverUrl) {
        if (coverUrl == null || coverUrl.length() < 40) return "-";
        int slash = coverUrl.indexOf('/', "http://127.0.0.1:".length());
        if (slash < 0 || slash + 9 > coverUrl.length()) return "-";
        return coverUrl.substring(slash + 1, Math.min(slash + 9, coverUrl.length()));
    }

    /** Retry on the main thread until the intro container exists, then inject once. */
    private static void scheduleSummaryOverlay(Activity activity, String routeToken) {
        if (activity == null || routeToken == null
                || !SUMMARY_OVERLAY_PENDING.add(routeToken)) return;
        log("localSummaryOverlayScheduled activity="
                + activity.getClass().getSimpleName());
        MAIN.postDelayed(new Runnable() {
            private int attempts;
            @Override
            public void run() {
                if (activity.isFinishing() || activity.isDestroyed()
                        || routeFor(routeToken) == null) {
                    SUMMARY_OVERLAY_PENDING.remove(routeToken);
                    return;
                }
                attempts++;
                boolean done;
                try {
                    done = injectSummaryOverlay(activity, routeToken);
                } catch (Throwable error) {
                    log("localSummaryOverlaySkipped error=" + error.getClass().getSimpleName());
                    done = true;
                }
                if (done || attempts >= SUMMARY_OVERLAY_ATTEMPTS) {
                    if (!done) log("localSummaryOverlayExhausted attempts=" + attempts);
                    SUMMARY_OVERLAY_PENDING.remove(routeToken);
                    return;
                }
                MAIN.postDelayed(this, SUMMARY_OVERLAY_INTERVAL_MS);
            }
        }, SUMMARY_OVERLAY_INTERVAL_MS);
    }

    /** Returns true when nothing remains to do (injected, or the reply has no summary). */
    private static boolean injectSummaryOverlay(Activity activity, String routeToken) {
        String summary = ROUTE_SUMMARIES.get(routeToken);
        if (summary == null) return false; // Detail reply has not been built yet.
        int containerId = activity.getResources().getIdentifier(
                "fl_intro_container", "id", activity.getPackageName());
        if (containerId == 0) {
            log("localSummaryOverlayRejected reason=containerIdMissing");
            return true;
        }
        View root = activity.getWindow() == null ? null : activity.getWindow().getDecorView();
        if (root == null) return false;
        View target = root.findViewById(containerId);
        if (target == null) target = findViewByEntryName(root, activity, "fl_intro_container");
        if (target == null && attemptTraceDue(routeToken + ":tree"))
            log("localSummaryOverlayTree " + describeTree(activity, root));
        if (!(target instanceof ViewGroup)) {
            if (attemptTraceDue(routeToken)) log("localSummaryOverlayWaiting step=container"
                    + (target == null ? "Null idHex=" + Integer.toHexString(containerId)
                    : " class=" + target.getClass().getSimpleName()));
            return false; // Intro tab not attached yet.
        }
        ViewGroup container = (ViewGroup) target;
        View recycler = findSiblingRecyclerView(container);
        if (recycler == null) {
            if (attemptTraceDue(routeToken))
                log("localSummaryOverlayWaiting step=recycler children="
                        + container.getChildCount());
            return false;
        }
        if (!attachDetailHeader(activity, routeToken, container, recycler, summary))
            return false;
        log("localDetailHeaderAttached source=polling");
        return true;
    }

    static void refreshDetailSourcePicker(String routeToken) {
        if (routeToken == null) return;
        MAIN.post(() -> {
            Activity activity = foregroundLocalActivity(routeToken);
            if (activity != null) refreshDetailSourcePicker(activity, routeToken);
        });
    }

    private static void refreshDetailSourcePicker(Activity activity, String routeToken) {
        DetailRoute route = routeFor(routeToken);
        if (activity == null || route == null || route.identity == null
                || (!"animeko".equals(route.identity.provider)
                && !AnimekoMediaSourceCatalog.isSourceProvider(route.identity.provider))
                || activity.getWindow() == null) return;
        View decor = activity.getWindow().getDecorView();
        scheduleEpisodeSelectionHighlight(activity, routeToken);
        View target = null;
        int containerId = activity.getResources().getIdentifier(
                "fl_intro_container", "id", activity.getPackageName());
        if (containerId != 0) target = decor.findViewById(containerId);
        if (target == null) target = findViewByEntryName(decor, activity, "fl_intro_container");
        if (!(target instanceof ViewGroup)) return;
        ViewGroup container = (ViewGroup) target;
        View recycler = findSiblingRecyclerView(container);
        if (recycler == null) return;
        String summary = ROUTE_SUMMARIES.get(routeToken);
        if (!attachDetailHeader(activity, routeToken, container, recycler, summary)) return;
        LinearLayout header = detailHeaderFor(container);
        if (header == null) return;
        TextView button = header.findViewWithTag(DETAIL_SOURCE_BUTTON_TAG);
        if (button == null) return;
        refreshDetailSourceButton(button, routeToken, route);
    }

    /** Make the selected episode visible in the native episode row, not just playback state. */
    static void refreshEpisodeSelectionHighlight(String routeToken) {
        if (routeToken == null) return;
        MAIN.post(() -> {
            Activity activity = foregroundLocalActivity(routeToken);
            if (activity != null) scheduleEpisodeSelectionHighlight(activity, routeToken);
        });
    }

    private static void scheduleEpisodeSelectionHighlight(Activity activity, String routeToken) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()
                || activity.getWindow() == null) return;
        String selectedTitle = NativeCatalogPlaybackBridge.selectedEpisodeTitle(routeToken);
        if (selectedTitle.isEmpty()) return;
        refreshEpisodeSelectionHighlight(activity, routeToken);
        // The native recycler can rebind its episode cards just after the repository accepts a
        // tap. Reapply after that bind so the current card stays visibly selected.
        for (long delayMs : new long[]{100L, 350L, 900L, 1800L, 3000L}) {
            MAIN.postDelayed(() -> {
                if (activity.isFinishing() || activity.isDestroyed()
                        || !selectedTitle.equals(
                                NativeCatalogPlaybackBridge.selectedEpisodeTitle(routeToken))) return;
                refreshEpisodeSelectionHighlight(activity, routeToken);
            }, delayMs);
        }
    }

    private static void refreshEpisodeSelectionHighlight(Activity activity, String routeToken) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()
                || activity.getWindow() == null) return;
        String selectedTitle = NativeCatalogPlaybackBridge.selectedEpisodeTitle(routeToken);
        View recycler = findEpisodeRecyclerView(activity.getWindow().getDecorView());
        if (recycler == null) return;
        restoreEpisodeHighlightOriginals();
        if (selectedTitle.isEmpty() || !(recycler instanceof ViewGroup)) return;

        ViewGroup list = (ViewGroup) recycler;
        float density = activity.getResources().getDisplayMetrics().density;
        for (int index = 0; index < list.getChildCount(); index++) {
            View row = list.getChildAt(index);
            TextView title = findEpisodeTitleView(row, selectedTitle);
            if (title == null) continue;
            View background = findViewByEntryName(row, activity, "background");
            if (background == null) background = row;
            EPISODE_HIGHLIGHT_ORIGINALS.put(row,
                    new EpisodeHighlightOriginal(row, background, title));
            row.setSelected(true);
            title.setSelected(true);
            title.setTextColor(0xffe83e73);
            title.setTypeface(title.getTypeface(), Typeface.BOLD);
            GradientDrawable selectedBackground = new GradientDrawable();
            selectedBackground.setColor(0xfffff0f5);
            selectedBackground.setCornerRadius(8f * density);
            selectedBackground.setStroke(Math.max(1, (int) (2f * density)), 0xfffb7299);
            background.setBackground(selectedBackground);
            return;
        }
    }

    private static void restoreEpisodeHighlightOriginals() {
        synchronized (EPISODE_HIGHLIGHT_ORIGINALS) {
            for (EpisodeHighlightOriginal original : EPISODE_HIGHLIGHT_ORIGINALS.values()) {
                if (original == null) continue;
                View row = original.row.get();
                TextView title = original.title.get();
                View background = original.background.get();
                if (row != null) row.setSelected(original.rowSelected);
                if (title != null) {
                    title.setSelected(original.titleSelected);
                    title.setTextColor(original.textColor);
                    title.setTypeface(original.typeface);
                }
                if (background != null) {
                    if (original.backgroundDrawable != null)
                        background.setBackground(original.backgroundDrawable);
                    else background.setBackgroundColor(0xfff1f2f3);
                }
            }
            EPISODE_HIGHLIGHT_ORIGINALS.clear();
        }
    }

    private static View findEpisodeRecyclerView(View root) {
        if (root == null) return null;
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(root);
        int visited = 0;
        while (!queue.isEmpty() && visited++ < 4000) {
            View view = queue.poll();
            if (view == null) continue;
            if (isEpisodeRecycler(view)) return view;
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int index = 0; index < group.getChildCount(); index++)
                    queue.add(group.getChildAt(index));
            }
        }
        return null;
    }

    private static boolean isEpisodeRecycler(View view) {
        if (view == null || !view.getClass().getName().contains("RecyclerView")) return false;
        CharSequence description = view.getContentDescription();
        return description != null
                && "episode_selector_episode_switch".contentEquals(description);
    }

    private static TextView findEpisodeTitleView(View row, String selectedTitle) {
        if (row == null || selectedTitle == null || selectedTitle.isEmpty()) return null;
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(row);
        int visited = 0;
        while (!queue.isEmpty() && visited++ < 128) {
            View view = queue.poll();
            if (view instanceof TextView) {
                CharSequence text = ((TextView) view).getText();
                String value = text == null ? "" : text.toString().trim();
                if (value.equals(selectedTitle) || value.endsWith(selectedTitle))
                    return (TextView) view;
            }
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int index = 0; index < group.getChildCount(); index++)
                    queue.add(group.getChildAt(index));
            }
        }
        return null;
    }

    private static final class EpisodeHighlightOriginal {
        final WeakReference<View> row;
        final boolean rowSelected;
        final WeakReference<View> background;
        final Drawable backgroundDrawable;
        final WeakReference<TextView> title;
        final boolean titleSelected;
        final int textColor;
        final Typeface typeface;

        EpisodeHighlightOriginal(View row, View background, TextView title) {
            this.row = new WeakReference<>(row);
            this.rowSelected = row.isSelected();
            this.background = new WeakReference<>(background);
            this.backgroundDrawable = background.getBackground();
            this.title = new WeakReference<>(title);
            this.titleSelected = title.isSelected();
            this.textColor = title.getCurrentTextColor();
            this.typeface = title.getTypeface();
        }
    }

    private static void refreshDetailSourceButton(TextView button, String routeToken,
            DetailRoute route) {
        if (button == null || route == null || route.identity == null) return;
        if (route.offline) {
            button.setText("数据源"); button.setContentDescription("数据源：本机缓存");
            button.setEnabled(true); button.setVisibility(View.VISIBLE); return;
        }
        if (button.getParent() instanceof View && BangumiDetailHeader.SOURCE_ACTION.equals(((View) button.getParent()).getTag())) {
            NativeCatalogPlaybackBridge.DetailSourceState state = NativeCatalogPlaybackBridge.detailSourceState(routeToken);
            button.setText("数据源");
            button.setContentDescription("数据源：" + (state == null ? "查看搜索与解析进度" : state.label));
            button.setEnabled(true); button.setVisibility(View.VISIBLE); return;
        }

        if (AnimekoMediaSourceCatalog.isSourceProvider(route.identity.provider)) {
            String sourceName = route.sourceName.isEmpty()
                    ? sourceLabel(route.identity.provider) : route.sourceName;
            button.setText("数据源：" + sourceName + "   ▾ 查看与切换");
            button.setContentDescription("选择播放源");
            button.setEnabled(true);
            button.setAlpha(1f);
            button.setVisibility(View.VISIBLE);
            return;
        }
        if ("animeko".equals(route.identity.provider)) {
            String btSource = NativeCatalogPlaybackBridge.btSourceLabel(routeToken);
            NativeCatalogPlaybackBridge.DetailSourceState available =
                    NativeCatalogPlaybackBridge.detailSourceState(routeToken);
            String label = available == null || available.resolving
                    ? "数据源：正在搜索与解析…" : available.label.replace("播放源：", "数据源：");
            if (!btSource.isEmpty()) label = "数据源：" + btSource;
            button.setText(label + (label.endsWith("▾") ? "" : " ▾"));
            button.setContentDescription("数据源：查看搜索与解析进度");
            button.setEnabled(true);
            button.setAlpha(1f);
            button.setVisibility(View.VISIBLE);
            return;
        }
        NativeCatalogPlaybackBridge.DetailSourceState state =
                NativeCatalogPlaybackBridge.detailSourceState(routeToken);
        if (state == null) {
            button.setText("播放源：正在加载…");
            button.setEnabled(false);
            button.setAlpha(0.72f);
            return;
        }
        button.setText(state.label);
        button.setContentDescription(state.resolving
                ? "正在解析全剧集使用的播放源"
                : "选择全剧集使用的播放源");
        button.setEnabled(!state.resolving);
        button.setAlpha(state.resolving ? 0.72f : 1f);
        button.setVisibility(View.VISIBLE);
    }

    private static View findRecyclerView(ViewGroup container) {
        if (container == null) return null;
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(container);
        int visited = 0;
        while (!queue.isEmpty() && visited++ < 4000) {
            View view = queue.poll();
            if (view != container && view.getClass().getName().contains("RecyclerView"))
                return view;
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int index = 0; index < group.getChildCount(); index++)
                    queue.add(group.getChildAt(index));
            }
        }
        return null;
    }

    /** In 8.98.0, fl_intro_container is an overlay sibling of the episode RecyclerView. */
    private static View findSiblingRecyclerView(ViewGroup overlayContainer) {
        if (overlayContainer == null || !(overlayContainer.getParent() instanceof ViewGroup))
            return null;
        ViewGroup parent = (ViewGroup) overlayContainer.getParent();
        for (int index = 0; index < parent.getChildCount(); index++) {
            View sibling = parent.getChildAt(index);
            if (sibling == overlayContainer) continue;
            if (sibling.getClass().getName().contains("RecyclerView")) return sibling;
        }
        for (int index = 0; index < parent.getChildCount(); index++) {
            View sibling = parent.getChildAt(index);
            if (sibling == overlayContainer || !(sibling instanceof ViewGroup)) continue;
            View recycler = findRecyclerView((ViewGroup) sibling);
            if (recycler != null) return recycler;
        }
        return null;
    }

    private static void showDetailSourceOptions(Activity activity, String routeToken) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        DetailRoute route = routeFor(routeToken);
        if (route != null && "animeko".equals(route.identity.provider)) {
            NativeCatalogSourcePicker.show(activity, routeToken);
            return;
        }
        if (route != null && AnimekoMediaSourceCatalog.isSourceProvider(route.identity.provider)) {
            searchSourceCatalogChoices(activity, routeToken, route);
            return;
        }
        NativeCatalogPlaybackBridge.DetailSourceState state =
                NativeCatalogPlaybackBridge.detailSourceState(routeToken);
        if (state == null) return;
        ArrayList<String> labels = new ArrayList<>();
        for (NativeCatalogPlaybackBridge.DetailSourceChoice choice : state.choices) {
            labels.add((choice.selected ? "✓ " : "") + choice.label);
        }
        int discoverIndex = -1;
        if (state.canDiscover) {
            discoverIndex = labels.size();
            labels.add("搜索更多 Animeko 内置源");
        }
        if (labels.isEmpty()) {
            Toast.makeText(activity, "当前剧集还没有可切换的线路", Toast.LENGTH_SHORT).show();
            return;
        }
        List<NativeCatalogPlaybackBridge.DetailSourceChoice> choices = state.choices;
        final int discoverChoiceIndex = discoverIndex;
        new AlertDialog.Builder(activity)
                .setTitle("选择播放源")
                .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                    if (which < 0) return;
                    if (which == discoverChoiceIndex) {
                        boolean started = NativeCatalogPlaybackBridge
                                .discoverDetailSources(routeToken);
                        Toast.makeText(activity, started ? "正在搜索更多内置源"
                                        : "当前剧集暂时没有可搜索的内置源",
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (which < choices.size()) {
                        NativeCatalogPlaybackBridge.DetailSourceChoice choice = choices.get(which);
                        if (NativeCatalogPlaybackBridge.selectDetailSource(routeToken, choice)) {
                            Toast.makeText(activity, "已切换播放源；后续切集沿用此源",
                                    Toast.LENGTH_SHORT).show();
                        } else {
                            Toast.makeText(activity, "剧集已变化，请重新选择播放源",
                                    Toast.LENGTH_SHORT).show();
                        }
                        refreshDetailSourcePicker(activity, routeToken);
                    }
                })
                .show();
    }

    private static void searchSourceCatalogChoices(Activity activity, String routeToken,
                                                    DetailRoute route) {
        if (!SOURCE_SEARCH_PENDING.add(routeToken)) {
            Toast.makeText(activity, "正在搜索可用播放源…", Toast.LENGTH_SHORT).show();
            return;
        }
        ArrayList<String> searchQueries = new ArrayList<>();
        if (!route.sourceTitle.isEmpty()) {
            addSourceSearchQuery(searchQueries, route.sourceTitle);
        } else {
            addSourceSearchQuery(searchQueries, route.catalogTitle);
            addSourceSearchQuery(searchQueries, route.catalogOriginalTitle);
        }
        addSourceSearchQuery(searchQueries, route.searchQuery);
        Context context = activity.getApplicationContext();
        Toast.makeText(activity, "正在搜索可用播放源…", Toast.LENGTH_SHORT).show();
        try {
            SOURCE_SEARCH_EXECUTOR.execute(() -> {
                ArrayList<SourceRouteChoice> choices = new ArrayList<>();
                String usedQuery = searchQueries.isEmpty() ? "" : searchQueries.get(0);
                String failure = "";
                for (String query : searchQueries) {
                    try {
                        CatalogModels.Page<CatalogModels.Subject> page =
                                CatalogProviderClient.search(context, "animeko-sources",
                                        query, 0, null);
                        int previousSize = choices.size();
                        appendSourceChoices(choices, page.items, query);
                        if (choices.size() > previousSize && usedQuery.isEmpty())
                            usedQuery = query;
                        // Search the catalog title first. Try aliases only if that query yielded
                        // no source, so the normal path stays within one bounded source search.
                        if (!choices.isEmpty()) break;
                    } catch (Throwable error) {
                        failure = error.getClass().getSimpleName();
                    }
                }
                ArrayList<String> exactTitleKeys = new ArrayList<>();
                addSourceSearchQuery(exactTitleKeys, route.sourceTitle);
                addSourceSearchQuery(exactTitleKeys, route.catalogTitle);
                addSourceSearchQuery(exactTitleKeys, route.catalogOriginalTitle);
                if (!exactTitleKeys.isEmpty() && !choices.isEmpty()) {
                    ArrayList<SourceRouteChoice> exactChoices = new ArrayList<>();
                    for (SourceRouteChoice choice : choices) {
                        String normalizedChoice = normalizeSourceTitle(choice.title);
                        for (String exactTitle : exactTitleKeys) {
                            if (normalizeSourceTitle(exactTitle).equals(normalizedChoice)) {
                                exactChoices.add(choice);
                                break;
                            }
                        }
                    }
                    if (!exactChoices.isEmpty()) choices = exactChoices;
                }
                SourceRouteChoice current = currentSourceChoice(route);
                if (current != null) {
                    boolean present = false;
                    for (SourceRouteChoice choice : choices)
                        present |= current.identity.equals(choice.identity);
                    if (!present) choices.add(0, current);
                }
                final String queryUsed = usedQuery;
                final String searchFailure = failure;
                final ArrayList<SourceRouteChoice> foundChoices = choices;
                MAIN.post(() -> {
                    SOURCE_SEARCH_PENDING.remove(routeToken);
                    if (activity.isFinishing() || activity.isDestroyed()
                            || routeFor(routeToken) == null) return;
                    if (foundChoices.isEmpty()) {
                        log("detailSourceSearchFailed error="
                                + (searchFailure.isEmpty() ? "noResults" : searchFailure));
                        Toast.makeText(activity, "没有找到可用播放源，请稍后重试",
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    showSourceSearchResults(activity, routeToken, route, foundChoices,
                            queryUsed, !searchFailure.isEmpty());
                });
            });
        } catch (RuntimeException rejected) {
            SOURCE_SEARCH_PENDING.remove(routeToken);
            Toast.makeText(activity, "播放源搜索繁忙，请稍后重试", Toast.LENGTH_SHORT).show();
        }
    }

    private static void appendSourceChoices(List<SourceRouteChoice> output,
            List<CatalogModels.Subject> subjects, String query) {
        if (subjects == null) return;
        for (CatalogModels.Subject subject : subjects) {
            if (subject == null || !AnimekoMediaSourceCatalog.isSourceProvider(
                    subject.identity.provider)) continue;
            String title = clean(subject.title, 160);
            String sourceName = clean(subject.platform, 80);
            if (title.isEmpty() || sourceName.isEmpty()) continue;
            boolean duplicate = false;
            for (SourceRouteChoice existing : output)
                duplicate |= existing.identity.equals(subject.identity);
            if (!duplicate)
                output.add(new SourceRouteChoice(subject.identity, title, sourceName, query));
            if (output.size() >= 100) return;
        }
    }

    private static void addSourceSearchQuery(List<String> output, String value) {
        String query = clean(value, 120);
        if (query.isEmpty()) return;
        String normalized = normalizeSourceTitle(query);
        for (String existing : output)
            if (normalized.equals(normalizeSourceTitle(existing))) return;
        output.add(query);
    }

    private static SourceRouteChoice currentSourceChoice(DetailRoute route) {
        if (route == null || !AnimekoMediaSourceCatalog.isSourceProvider(
                route.identity.provider)) return null;
        String title = clean(route.sourceTitle, 160);
        String sourceName = clean(route.sourceName, 80);
        if (title.isEmpty() || sourceName.isEmpty()) return null;
        return new SourceRouteChoice(route.identity, title, sourceName, route.searchQuery);
    }

    private static void showSourceSearchResults(Activity activity, String routeToken,
            DetailRoute route, List<SourceRouteChoice> choices, String query, boolean partial) {
        String[] labels = new String[choices.size()];
        for (int index = 0; index < choices.size(); index++) {
            SourceRouteChoice choice = choices.get(index);
            labels[index] = (route.identity.equals(choice.identity) ? "✓ " : "")
                    + choice.sourceName + " · " + choice.title;
        }
        new AlertDialog.Builder(activity)
                .setTitle(partial ? "选择播放源（部分结果）" : "选择播放源")
                .setItems(labels, (dialog, which) -> {
                    if (which < 0 || which >= choices.size()) return;
                    SourceRouteChoice choice = choices.get(which);
                    if (route.identity.equals(choice.identity)) return;
                    CatalogIdentity origin = "animeko".equals(route.identity.provider)
                            ? route.identity : route.originCatalogSubject;
                    boolean opened = openSourceFromRoute(activity, choice.identity.key,
                            choice.searchQuery.isEmpty() ? query : choice.searchQuery,
                            choice.sourceName, choice.title, origin);
                    if (opened) activity.finish();
                    else Toast.makeText(activity, "切换播放源失败，请重试",
                            Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private static String normalizeSourceTitle(String value) {
        String normalized = java.text.Normalizer.normalize(value == null ? "" : value,
                java.text.Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT);
        return normalized.replaceAll("[\\s\\p{Punct}·・，。！？：；、（）【】《》]+", "");
    }

    private static Object buildPgcAny(ClassLoader loader, Object pgc) throws Exception {
        Class<?> anyClass = XposedHelpers.findClass("com.google.protobuf.Any", loader);
        Class<?> byteStringClass = XposedHelpers.findClass("com.google.protobuf.ByteString", loader);
        byte[] bytes = (byte[]) XposedHelpers.callMethod(pgc, "toByteArray");
        Object byteString = XposedHelpers.callStaticMethod(byteStringClass,
                "copyFrom", bytes);
        Object anyBuilder = XposedHelpers.callStaticMethod(anyClass, "newBuilder");
        call(anyBuilder, "setTypeUrl",
                "type.googleapis.com/bilibili.app.viewunite.pgcanymodel.ViewPgcAny");
        call(anyBuilder, "setValue", byteString);
        return build(anyBuilder);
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

    private static String localRouteToken(Activity activity) {
        try {
            if (!isNativeDetailActivity(activity)) return null;
            Intent intent = activity == null ? null : activity.getIntent();
            return tokenFromBvid(intent == null ? null : intent.getStringExtra("bvid"));
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean isLocalThirdPartyActivity(Activity activity) {
        String token = localRouteToken(activity);
        return token != null && routeFor(token) != null;
    }

    static Activity foregroundLocalActivity(String routeToken) {
        if (routeToken == null) return null;
        WeakReference<Activity> reference = FOREGROUND_LOCAL_ACTIVITIES.get(routeToken);
        Activity activity = reference == null ? null : reference.get();
        return activity == null || activity.isFinishing() || activity.isDestroyed()
                ? null : activity;
    }

    static boolean isForegroundRoute(Activity activity, String routeToken) {
        return activity != null && activity == foregroundLocalActivity(routeToken)
                && routeToken.equals(localRouteToken(activity));
    }

    private static boolean isNativeDetailActivity(Object activity) {
        return activity != null && ACTIVITY.equals(activity.getClass().getName());
    }

    private static CatalogIdentity parseSubjectIdentity(String key) {
        if (key == null || key.length() > 320) return null;
        int providerEnd = key.indexOf(':');
        int kindEnd = providerEnd < 0 ? -1 : key.indexOf(':', providerEnd + 1);
        if (providerEnd < 1 || kindEnd < 0) return null;
        String provider = key.substring(0, providerEnd);
        if (!"bangumi".equals(provider) && !"animeko".equals(provider)
                && !AnimekoMediaSourceCatalog.isSourceProvider(provider)) return null;
        String kind = key.substring(providerEnd + 1, kindEnd);
        if (!"subject".equals(kind)) return null;
        try {
            return CatalogIdentity.fromSource(provider, kind, key.substring(kindEnd + 1));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static void rememberRoute(String token, DetailRoute route) {
        synchronized (ROUTE_LOCK) {
            long now = System.currentTimeMillis();
            Iterator<Map.Entry<String, DetailRoute>> iterator = ROUTES.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<String, DetailRoute> entry = iterator.next();
                if (now - entry.getValue().lastAccessAt > ROUTE_TTL_MS
                        && !hasForegroundActivity(entry.getKey())) {
                    iterator.remove();
                    ROUTE_ORDER.remove(entry.getKey());
                    NativeCatalogPlaybackBridge.clearRoute(entry.getKey());
                    NativeCatalogComments.removeRoute(entry.getKey());
                }
            }
            while (ROUTES.size() >= MAX_ROUTES) {
                String oldest = ROUTE_ORDER.pollFirst();
                if (oldest == null) break;
                ROUTES.remove(oldest);
                NativeCatalogPlaybackBridge.clearRoute(oldest);
                NativeCatalogComments.removeRoute(oldest);
            }
            ROUTES.put(token, route);
            ROUTE_ORDER.addLast(token);
        }
    }

    private static DetailRoute routeFor(String token) {
        DetailRoute route = ROUTES.get(token);
        if (route == null) return null;
        long now = System.currentTimeMillis();
        if (now - route.lastAccessAt > ROUTE_TTL_MS && !hasForegroundActivity(token)) {
            removeRoute(token);
            return null;
        }
        route.lastAccessAt = now;
        return route;
    }

    private static boolean hasForegroundActivity(String token) {
        WeakReference<Activity> reference = FOREGROUND_LOCAL_ACTIVITIES.get(token);
        Activity activity = reference == null ? null : reference.get();
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    static CatalogProviderClient.ResolvedPlayback resolvePlaybackForRoute(Context context,
            String routeToken, CatalogIdentity subject, CatalogIdentity episode,
            int requestedSourceIndex, CancellationSignal signal) throws java.io.IOException {
        DetailRoute route = routeFor(routeToken);
        if (route == null || subject == null || episode == null
                || !route.identity.equals(subject))
            throw new java.io.IOException("local catalog playback route unavailable");
        if (AnimekoMediaSourceCatalog.isSourceProvider(subject.provider))
            return CatalogProviderClient.resolveAnimekoSourceNativePlayback(context,
                    subject, episode, route.searchQuery, route.originCatalogSubject, signal);
        return CatalogProviderClient.resolveAnimekoNativePlayback(context,
                subject, episode, requestedSourceIndex, routeToken, signal);
    }

    private static void removeRoute(String token) {
        synchronized (ROUTE_LOCK) {
            ROUTES.remove(token);
            ROUTE_ORDER.remove(token);
        }
        ROUTE_SUMMARIES.remove(token);
        CatalogCoverProxy.release(ROUTE_COVERS.remove(token));
        CatalogProxyLeaseRegistry.releaseImage("detail-cover:" + token);
        SUMMARY_OVERLAY_PENDING.remove(token);
        SUMMARY_TRACE_COUNT.remove(token);
        SOURCE_SEARCH_PENDING.remove(token);
        NativeCatalogComments.removeRoute(token);
        NativeCatalogPlaybackBridge.clearRoute(token);
    }

    static Context applicationContext() {
        return applicationContext;
    }

    private static String randomToken() {
        return java.util.UUID.randomUUID().toString().replace("-", "");
    }

    private static String tokenFromBvid(String bvid) {
        if (bvid == null || !bvid.startsWith(BVID_PREFIX) || bvid.length() != 36) return null;
        String token = bvid.substring(BVID_PREFIX.length());
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return null;
        }
        return token;
    }

    private static long nextSyntheticEpisodeId() {
        long sequence = NEXT_EPISODE_ID.getAndIncrement();
        if (sequence < 1 || sequence >= SYNTHETIC_EPISODE_NAMESPACE_SIZE)
            throw new IllegalStateException("synthetic episode namespace exhausted");
        return SYNTHETIC_EPISODE_BASE + SYNTHETIC_EPISODE_PROCESS_OFFSET + sequence;
    }

    private static void rememberSyntheticEpisode(long id) {
        synchronized (EPISODE_LOCK) {
            if (SYNTHETIC_EPISODES.put(id, Boolean.TRUE) == null)
                SYNTHETIC_EPISODE_ORDER.addLast(id);
            while (SYNTHETIC_EPISODE_ORDER.size() > MAX_SYNTHETIC_EPISODES) {
                Long oldest = SYNTHETIC_EPISODE_ORDER.pollFirst();
                if (oldest != null) SYNTHETIC_EPISODES.remove(oldest);
            }
        }
    }

    private static boolean isSyntheticEpisode(long id) {
        return SYNTHETIC_EPISODES.containsKey(id);
    }

    private static String clean(String value, int maxLength) {
        if (value == null) return "";
        StringBuilder clean = new StringBuilder(Math.min(value.length(), maxLength));
        for (int i = 0; i < value.length() && clean.length() < maxLength; i++) {
            char c = value.charAt(i);
            if (!Character.isISOControl(c)) clean.append(c);
        }
        return clean.toString().trim();
    }

    private static String sourceLabel(String provider) {
        if ("animeko".equals(provider)) return "Animeko";
        if ("bangumi".equals(provider)) return "Bangumi";
        if ("testmedia".equals(provider)) return "授权测试源";
        if (AnimekoMediaSourceCatalog.isSourceProvider(provider))
            return "Animeko 内置源";
        return "第三方目录";
    }

    private static void showPlaybackUnavailable() {
        Context context = applicationContext;
        if (context == null) return;
        MAIN.post(() -> Toast.makeText(context,
                "此目录暂未配置授权播放源", Toast.LENGTH_SHORT).show());
    }

    private static void log(String message) {
        XposedBridge.log(TAG + ": " + message);
    }

    private static final class DetailRoute {
        boolean offline;
        volatile CatalogModels.Subject cacheSubject;
        volatile List<CatalogModels.Episode> cacheEpisodes = java.util.Collections.emptyList();
        boolean initialEpisodeLoaded;
        String initialEpisode = "";
        final CatalogIdentity identity;
        final TestMediaFixture testMedia;
        final String searchQuery;
        final String sourceName;
        final String sourceTitle;
        final CatalogIdentity originCatalogSubject;
        volatile String catalogTitle = "";
        volatile String catalogOriginalTitle = "";
        android.os.Bundle profile;
        boolean profileRequested;
        volatile long lastAccessAt = System.currentTimeMillis();
        final Map<CatalogIdentity, Long> syntheticEpisodeIds = new ConcurrentHashMap<>();
        final Object episodeIdLock = new Object();
        volatile int lastEpisodeCount;

        DetailRoute(CatalogIdentity identity, TestMediaFixture testMedia) {
            this(identity, testMedia, "", "", "", null);
        }

        DetailRoute(CatalogIdentity identity, TestMediaFixture testMedia, String searchQuery,
                String sourceName, String sourceTitle,
                CatalogIdentity originCatalogSubject) {
            this.identity = identity;
            this.testMedia = testMedia;
            this.searchQuery = searchQuery == null ? "" : searchQuery;
            this.sourceName = sourceName == null ? "" : sourceName;
            this.sourceTitle = sourceTitle == null ? "" : sourceTitle;
            this.originCatalogSubject = originCatalogSubject;
        }

        long syntheticEpisodeId(CatalogIdentity episodeIdentity) {
            if (episodeIdentity == null) throw new IllegalArgumentException("episode identity");
            Long existing = syntheticEpisodeIds.get(episodeIdentity);
            if (existing != null) return existing;
            synchronized (episodeIdLock) {
                existing = syntheticEpisodeIds.get(episodeIdentity);
                if (existing == null) {
                    existing = nextSyntheticEpisodeId();
                    syntheticEpisodeIds.put(episodeIdentity, existing);
                }
                return existing;
            }
        }
    }

    private static final class SourceRouteChoice {
        final CatalogIdentity identity;
        final String title;
        final String sourceName;
        final String searchQuery;

        SourceRouteChoice(CatalogIdentity identity, String title, String sourceName,
                String searchQuery) {
            this.identity = identity;
            this.title = title;
            this.sourceName = sourceName;
            this.searchQuery = searchQuery == null ? "" : searchQuery;
        }
    }

    private static final class TestMediaFixture {
        final CatalogModels.Subject subject;
        final CatalogModels.Episode episode;
        final String mediaUrl;
        final long durationMs;
        final long bytes;

        TestMediaFixture(CatalogModels.Subject subject, CatalogModels.Episode episode,
                         String mediaUrl, long durationMs, long bytes) {
            this.subject = subject;
            this.episode = episode;
            this.mediaUrl = mediaUrl;
            this.durationMs = durationMs;
            this.bytes = bytes;
        }
    }
}
