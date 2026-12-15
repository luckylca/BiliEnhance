package io.github.luckylca.bilienhance;

import android.os.CancellationSignal;
import android.os.Looper;
import android.view.View;
import android.view.Gravity;
import android.widget.FrameLayout;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Read-only third-party review rows rendered by the official 8.98.0 CommentV3 list. */
final class NativeCatalogComments {
    private static final String TAG = "BiliCacheFix/NativeCatalogComments";
    private static final String REPLY_KTX =
            "com.bapis.bilibili.main.community.reply.v1.ReplyMossKtxKt";
    private static final String MAIN_LIST_LAMBDA =
            "com.bilibili.app.comment3.data.source.v1.MainListDataSourceV1$fetch$2";
    private static final String COMMENT_FRAGMENT =
            "com.bilibili.app.comment3.ui.CommentV3FragmentImpl";
    private static final String COMMENT_CONTAINER =
            "com.bilibili.app.comment3.ui.CommentContainerImpl";
    private static final String COMMENT_ACTION_REDUCER =
            "com.bilibili.app.comment3.reducer.c";
    private static final String REPLY_MOSS_KTX =
            "com.bapis.bilibili.main.community.reply.v2.ReplyMossKtxKt";
    private static final String COMMENT_SERVICE =
            "com.bilibili.ship.theseus.united.page.comment.TheseusCommentService";
    private static final String OGV_COMMENT_PROVIDER =
            "com.bilibili.ship.theseus.ogv.OgvCommentModule$provideCommentData$1";
    private static final String OGV_COMMENT_CONFIG_MAPPER =
            "com.bilibili.ship.theseus.ogv.OgvCommentModule$provideCommentData$1"
                    + "$commentConfigFlow$$inlined$map$1$2";
    private static final String OGV_EPISODE_REPOSITORY =
            "com.bilibili.ship.theseus.ogv.ep.OgvCurrentEpisodeRepository";
    private static final String INTERACTION_SOURCE =
            "com.bilibili.app.comment3.data.source.v1.InteractionDataSourceV1";
    private static final String SETTING_SOURCE =
            "com.bilibili.app.comment3.data.source.v1.SettingDataSourceV1";
    private static final String PUBLISH_LAMBDA =
            "com.bilibili.app.comment3.data.source.v1.PublisherDataSourceV1$post$2";
    private static final String LIGHT_PUBLISH_LAMBDA =
            "com.bilibili.app.comment3.data.source.v1.PublisherDataSourceV1$lightPost$2";
    // CommentV3 is read-only for third-party reviews: only main-list load/paging reducer events
    // are allowed. All other reducer actions and the composer are stopped for synthetic OIDs.
    private static final boolean ENABLE_NATIVE_REVIEW_ROUTE = true;
    private static final long OID_BASE = SyntheticCommentIdPolicy.OID_BASE;
    private static final long ROW_BASE = SyntheticCommentIdPolicy.ROW_BASE;
    private static final long ROUTE_TTL_MS = 15L * 60L * 1000L;
    private static final int MAX_ROUTE_COUNT = 48;
    private static final Object ROUTE_LOCK = new Object();
    private static final Map<String, CommentRoute> ROUTES = new ConcurrentHashMap<>();
    private static final Map<Long, CommentRoute> ROUTES_BY_OID = new ConcurrentHashMap<>();
    private static final Map<Long, Object> DISPATCHERS_BY_OID = new ConcurrentHashMap<>();
    private static final Set<String> FOREGROUND = ConcurrentHashMap.newKeySet();
    private static final AtomicLong NEXT_OID = new AtomicLong(1L);
    private static final AtomicLong NEXT_ROW = new AtomicLong(1L);
    private static final Object CACHE_LOCK = new Object();
    private static final Map<String, CachedPage> PAGE_CACHE = new HashMap<>();
    private static final Deque<String> PAGE_CACHE_ORDER = new ArrayDeque<>();
    private static final Map<String, CancellationSignal> IN_FLIGHT = new ConcurrentHashMap<>();
    private static final long PAGE_CACHE_TTL_MS = 90_000L;
    private static final int MAX_CACHED_PAGES = 32;
    private static final ThreadPoolExecutor REVIEW_EXECUTOR = new ThreadPoolExecutor(
            1, 2, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32),
            new ThreadFactory() {
                private final AtomicLong sequence = new AtomicLong();
                @Override public Thread newThread(Runnable task) {
                    Thread thread = new Thread(task,
                            "BiliCacheFix-Review-" + sequence.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }
            }, new ThreadPoolExecutor.AbortPolicy());
    private static volatile ClassLoader commentClassLoader;
    private static volatile boolean installed;
    private static volatile boolean localSubjectDescriptionInstalled;

    private NativeCatalogComments() {}

    static boolean install(ClassLoader loader) {
        if (!ENABLE_NATIVE_REVIEW_ROUTE) {
            log("notInstalled reason=routeInteractionAuditPending");
            return false;
        }
        if (installed) return true;
        try {
            commentClassLoader = loader;
            installOgvRouteHook(loader);
            installOgvContextDiagnostics(loader);
            installReplyRpcGuards(loader);
            installSubjectWriteGuards(loader, INTERACTION_SOURCE, "interaction", 8);
            installNumericInteractionGuards(loader);
            installSubjectWriteGuards(loader, SETTING_SOURCE, "subjectSetting", 1);
            installPublishGuards(loader);
            installCommentStatusGuard(loader);
            installLocalSubjectDescription(loader);
            installReadOnlyActionGate(loader);
            installComposerGate(loader);
            installCommentFragmentDiagnostics(loader);
            installNativeListAdapter(loader);
            installNativeRendererDiagnostics(loader);
            installed = true;
            log("installed nativeCommentV3=true readOnly=true routeEnabled="
                    + ENABLE_NATIVE_REVIEW_ROUTE);
            return true;
        } catch (Throwable error) {
            log("installFailed error=" + error.getClass().getSimpleName());
            return false;
        }
    }

    static void registerRoute(String token, CatalogIdentity identity) {
        registerRoute(token, identity, null);
    }

    static void registerRoute(String token, CatalogIdentity identity, String query) {
        // A site subject used to be refused here, which is why its 评论 tab showed Bilibili's own empty state:
        // no route existed, so no review fetch was ever attempted. Admission now covers the whole third-party
        // family under the same read-only terms.
        if (!ENABLE_NATIVE_REVIEW_ROUTE || !installed || token == null
                || !io.github.luckylca.bilienhance.data.catalog.CommentRouteAdmissionPolicy.accepts(identity)) {
            log("nativeCommentRouteRefused enabled=" + ENABLE_NATIVE_REVIEW_ROUTE
                    + " installed=" + installed + " token=" + (token != null)
                    + " admitted=" + (identity != null
                    && io.github.luckylca.bilienhance.data.catalog.CommentRouteAdmissionPolicy
                    .accepts(identity))
                    + (identity == null ? "" : " provider=" + identity.provider));
            return;
        }
        synchronized (ROUTE_LOCK) {
            long now = System.currentTimeMillis();
            Iterator<Map.Entry<String, CommentRoute>> iterator = ROUTES.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<String, CommentRoute> entry = iterator.next();
                if (now - entry.getValue().createdAt > ROUTE_TTL_MS) {
                    iterator.remove();
                    FOREGROUND.remove(entry.getKey());
                    ROUTES_BY_OID.remove(entry.getValue().syntheticOid);
                    retireRoute(entry.getValue());
                }
            }
            if (ROUTES.size() >= MAX_ROUTE_COUNT) {
                Iterator<Map.Entry<String, CommentRoute>> oldest = ROUTES.entrySet().iterator();
                if (oldest.hasNext()) {
                    Map.Entry<String, CommentRoute> entry = oldest.next();
                    oldest.remove();
                    FOREGROUND.remove(entry.getKey());
                    ROUTES_BY_OID.remove(entry.getValue().syntheticOid);
                    retireRoute(entry.getValue());
                }
            }
            CommentRoute route = new CommentRoute(token, identity, nextOid(), query);
            ROUTES.put(token, route);
            ROUTES_BY_OID.put(route.syntheticOid, route);
            log("nativeCommentRouteRegistered provider=" + identity.provider
                    + " routes=" + ROUTES.size());
        }
    }

    static void setForeground(String token, boolean visible) {
        if (token == null) return;
        CommentRoute route = ROUTES.get(token);
        log("nativeCommentForeground token=" + token.substring(0, Math.min(6, token.length()))
                + " visible=" + visible + " route=" + (route != null)
                + " routes=" + ROUTES.size() + " foreground=" + FOREGROUND.size());
        if (visible && route != null) {
            FOREGROUND.add(token);
            CatalogProxyLeaseRegistry.acquireCommentAvatar(token);
            Object dispatcher = DISPATCHERS_BY_OID.get(route.syntheticOid);
            if (dispatcher != null && route.pendingRefresh.compareAndSet(true, false))
                dispatchReadOnlyReload(route, dispatcher);
        } else {
            FOREGROUND.remove(token);
            CatalogProxyLeaseRegistry.releaseCommentAvatar(token);
        }
    }

    static void removeRoute(String token) {
        if (token == null) return;
        FOREGROUND.remove(token);
        CatalogProxyLeaseRegistry.releaseCommentAvatar(token);
        CommentRoute removed = ROUTES.remove(token);
        if (removed != null) {
            ROUTES_BY_OID.remove(removed.syntheticOid);
            retireRoute(removed);
        }
        synchronized (CACHE_LOCK) {
            PAGE_CACHE.keySet().removeIf(key -> key.startsWith(token + ":"));
            PAGE_CACHE_ORDER.removeIf(key -> key.startsWith(token + ":"));
        }
    }

    static boolean isSyntheticOid(long oid) {
        return SyntheticCommentIdPolicy.isSynthetic(oid, NEXT_OID.get(), NEXT_ROW.get());
    }

    private static void retireRoute(CommentRoute route) {
        DISPATCHERS_BY_OID.remove(route.syntheticOid);
        for (Map.Entry<String, CancellationSignal> entry : IN_FLIGHT.entrySet()) {
            if (entry.getKey().startsWith(route.token + ":")) {
                entry.getValue().cancel();
                IN_FLIGHT.remove(entry.getKey(), entry.getValue());
            }
        }
        route.pendingRefresh.set(false);
    }

    private static void installOgvRouteHook(ClassLoader loader) throws Exception {
        Class<?> service = XposedHelpers.findClass(COMMENT_SERVICE, loader);
        Method target = null;
        for (Method method : service.getDeclaredMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if ("b".equals(method.getName()) && Modifier.isStatic(method.getModifiers())
                    && parameters.length == 3
                    && parameters[1].getName().endsWith("TheseusCommentService$d$b")) {
                target = method;
                break;
            }
        }
        if (target == null) {
            StringBuilder seen = new StringBuilder();
            for (Method method : service.getDeclaredMethods()) {
                if (!"b".equals(method.getName())) continue;
                seen.append(method.getParameterTypes().length).append(':');
                for (Class<?> type : method.getParameterTypes()) {
                    seen.append(type.getName()).append(',');
                }
                seen.append(' ');
            }
            log("nativeCommentRouteHookMiss candidates=[" + seen + "]");
            throw new NoSuchMethodException("TheseusCommentService.createNewState");
        }
        log("nativeCommentRouteHookTarget params="
                + java.util.Arrays.toString(target.getParameterTypes()));
        final Class<?> configClass = target.getParameterTypes()[1];
        XposedBridge.hookMethod(target, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    CommentRoute route = soleForegroundRoute();
                    if (route == null) return;
                    if (param.args == null || param.args.length < 2) {
                        logCommentConfigProbe(route, "missing_args");
                        return;
                    }
                    if (param.args[1] == null) {
                        logCommentConfigProbe(route, "null_config");
                    } else {
                        Object current = param.args[1];
                        long oid = readLong(current, "a");
                        logCommentConfigProbe(route, "config_present");
                        if (oid == route.syntheticOid) return;
                    }
                    param.args[1] = buildSyntheticCommentConfig(loader,
                            configClass, route);
                    log("nativeCommentRouteBound source=" + route.identity.provider
                            + " ids=namespaced_read_only");
                } catch (Throwable error) {
                    // Do not open CommentV3 if the exact synthetic read-only subject cannot be
                    // installed. In particular, never let its default Bilibili subject escape.
                    param.args[1] = null;
                    log("nativeCommentRouteRejected error=" + error.getClass().getSimpleName());
                }
            }
        });
    }

    /** Read-only probes for the exact OGV episode-to-comment seam in the installed client. */
    private static void installOgvContextDiagnostics(ClassLoader loader) {
        int installedHooks = 0;
        try {
            Class<?> provider = XposedHelpers.findClass(OGV_COMMENT_PROVIDER, loader);
            for (Method method : provider.getDeclaredMethods()) {
                if (!"a".equals(method.getName()) || method.getParameterTypes().length != 0)
                    continue;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        CommentRoute route = soleForegroundRoute();
                        if (route != null && route.providerFlowProbeLogged.compareAndSet(false, true))
                            log("ogvCommentProviderFlowCreated source="
                                    + route.identity.provider);
                    }
                });
                installedHooks++;
            }
        } catch (Throwable error) {
            log("ogvCommentProviderProbeUnavailable error="
                    + error.getClass().getSimpleName());
        }
        try {
            Class<?> mapper = XposedHelpers.findClass(OGV_COMMENT_CONFIG_MAPPER, loader);
            Method emit = null;
            for (Method method : mapper.getDeclaredMethods()) {
                if ("emit".equals(method.getName()) && method.getParameterTypes().length == 2) {
                    emit = method;
                    break;
                }
            }
            if (emit == null) throw new NoSuchMethodException("OGV comment config mapper emit");
            XposedBridge.hookMethod(emit, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    CommentRoute route = soleForegroundRoute();
                    if (route == null || param.args == null || param.args.length == 0
                            || param.args[0] != null) return;
                    try {
                        param.args[0] = buildSyntheticOgvEpisode(loader, route);
                        if (route.commentEpisodeModelProbeLogged.compareAndSet(false, true))
                            log("ogvCommentEpisodeContextSupplied source="
                                    + route.identity.provider + " ids=namespaced");
                    } catch (Throwable error) {
                        log("ogvCommentEpisodeContextRejected error="
                                + error.getClass().getSimpleName());
                    }
                }
            });
            installedHooks++;
        } catch (Throwable error) {
            log("ogvCommentMapperProbeUnavailable error="
                    + error.getClass().getSimpleName());
        }
        try {
            Class<?> repository = XposedHelpers.findClass(OGV_EPISODE_REPOSITORY, loader);
            Method mapper = null;
            for (Method method : repository.getDeclaredMethods()) {
                if ("d".equals(method.getName()) && Modifier.isStatic(method.getModifiers())
                        && method.getParameterTypes().length == 1
                        && method.getReturnType().getName().equals(
                                "com.bilibili.ship.theseus.ogv.intro.section.bean.OgvEpisode")) {
                    mapper = method;
                    break;
                }
            }
            if (mapper == null) throw new NoSuchMethodException("episode state mapper");
            XposedBridge.hookMethod(mapper, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    CommentRoute route = soleForegroundRoute();
                    if (route == null) return;
                    long ordinal = route.episodeStateProbeCount.incrementAndGet();
                    if (ordinal <= 4) {
                        log("ogvEpisodeStateObserved source=" + route.identity.provider
                                + " ordinal=" + ordinal + " episodePresent="
                                + (param.getResult() != null));
                    }
                }
            });
            installedHooks++;
        } catch (Throwable error) {
            log("ogvEpisodeStateProbeUnavailable error="
                    + error.getClass().getSimpleName());
        }
        log("ogvContextDiagnosticsInstalled hooks=" + installedHooks);
    }

    private static Object buildSyntheticOgvEpisode(ClassLoader loader, CommentRoute route)
            throws Exception {
        Class<?> episodeClass = XposedHelpers.findClass(
                "com.bilibili.ship.theseus.ogv.intro.section.bean.OgvEpisode", loader);
        Constructor<?> target = null;
        for (Constructor<?> candidate : episodeClass.getDeclaredConstructors()) {
            Class<?>[] parameters = candidate.getParameterTypes();
            if (parameters.length == 33 && parameters[0] == long.class
                    && parameters[4].getName().endsWith(".PayStatus")
                    && parameters[18].getName().endsWith(".SectionType")
                    && parameters[32] == int.class) {
                target = candidate;
                break;
            }
        }
        if (target == null) throw new NoSuchMethodException("OGV episode model constructor");
        Class<?>[] parameters = target.getParameterTypes();
        Object[] args = new Object[parameters.length];
        for (int index = 0; index < parameters.length; index++) {
            Class<?> type = parameters[index];
            if (type == int.class) args[index] = 0;
            else if (type == long.class) args[index] = 0L;
            else if (type == boolean.class) args[index] = false;
            else if (type == String.class) args[index] = "";
        }
        args[0] = route.syntheticOid + 2L;
        args[4] = enumConstant(parameters[4], "STATUS_UNKNOWN");
        args[18] = enumConstant(parameters[18], "FEATURE");
        args[19] = Collections.emptyList();
        args[28] = Collections.emptyMap();
        args[32] = 0;
        target.setAccessible(true);
        return target.newInstance(args);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Object enumConstant(Class<?> enumClass, String name) {
        return Enum.valueOf((Class<? extends Enum>) enumClass.asSubclass(Enum.class), name);
    }

    private static void logCommentConfigProbe(CommentRoute route, String state) {
        if (route != null && route.commentConfigProbeLogged.compareAndSet(false, true))
            log("ogvCommentConfigObserved source=" + route.identity.provider + " state=" + state);
    }

    private static Object buildSyntheticCommentConfig(ClassLoader loader, Class<?> configClass,
                                                       CommentRoute route) throws Exception {
        long syntheticOid = route.syntheticOid;
        long syntheticSeasonId = syntheticOid + 1L;
        long syntheticEpisodeId = syntheticOid + 2L;
        Map<String, String> extras = new HashMap<>();
        extras.put("oid", String.valueOf(syntheticOid));
        extras.put("sid", String.valueOf(syntheticSeasonId));

        Class<?> configContainer = configClass.getEnclosingClass();
        Class<?> seasonParamsClass = null;
        for (Class<?> nested : configContainer.getDeclaredClasses()) {
            if (!nested.getName().endsWith("$c")) continue;
            for (Constructor<?> candidate : nested.getDeclaredConstructors()) {
                Class<?>[] parameters = candidate.getParameterTypes();
                if (parameters.length == 3 && parameters[0] == long.class
                        && parameters[2] == long.class) {
                    seasonParamsClass = nested;
                    break;
                }
            }
            if (seasonParamsClass != null) break;
        }
        if (seasonParamsClass == null)
            throw new NoSuchMethodException("OGV comment season params");
        Constructor<?> seasonConstructor = seasonParamsClass.getDeclaredConstructors()[0];
        seasonConstructor.setAccessible(true);
        Class<?> seasonTypeClass = seasonConstructor.getParameterTypes()[1];
        Constructor<?> seasonTypeConstructor = seasonTypeClass.getDeclaredConstructor(int.class);
        seasonTypeConstructor.setAccessible(true);
        Object seasonType = seasonTypeConstructor.newInstance(0);
        Object seasonParams = seasonConstructor.newInstance(syntheticSeasonId, seasonType,
                syntheticEpisodeId);

        Class<?> flowKt = XposedHelpers.findClass("kotlinx.coroutines.flow.FlowKt", loader);
        Method flowOf = flowKt.getDeclaredMethod("flowOf", Object[].class);
        Object emptyPayState = flowOf.invoke(null, (Object) new Object[] { Boolean.FALSE });

        Constructor<?> configConstructor = null;
        for (Constructor<?> candidate : configClass.getDeclaredConstructors()) {
            Class<?>[] parameters = candidate.getParameterTypes();
            if (parameters.length == 9 && parameters[0] == long.class
                    && Map.class.isAssignableFrom(parameters[1])
                    && parameters[3] == long.class && parameters[4] == boolean.class
                    && parameters[5] == boolean.class && parameters[8] == int.class) {
                configConstructor = candidate;
                break;
            }
        }
        if (configConstructor == null)
            throw new NoSuchMethodException("OGV comment config constructor");
        configConstructor.setAccessible(true);
        return configConstructor.newInstance(syntheticOid, extras, emptyPayState, 0L,
                false, false, seasonParams, null, 768);
    }

    private static void installReplyRpcGuards(ClassLoader loader) throws Exception {
        Class<?> api = XposedHelpers.findClass(REPLY_KTX, loader);
        int hooked = 0;
        for (Method method : api.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())) continue;
            if (!(method.getName().startsWith("suspend") || method.getName().startsWith("get")))
                continue;
            if ("suspendMainList".equals(method.getName())) {
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        long oid = requestOid(param.args);
                        if (!isSyntheticOid(oid)) return;
                        try {
                            Class<?> reply = XposedHelpers.findClass(
                                    "com.bapis.bilibili.main.community.reply.v1.MainListReply", loader);
                            param.setResult(XposedHelpers.callStaticMethod(reply, "getDefaultInstance"));
                        } catch (Throwable error) {
                            param.setThrowable(new IOException("synthetic comments are read-only"));
                        }
                    }
                });
                hooked++;
            } else {
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        long oid = requestOid(param.args);
                        if (isSyntheticOid(oid))
                            param.setThrowable(new IOException("synthetic comments are read-only"));
                    }
                });
                hooked++;
            }
        }
        if (hooked == 0) throw new NoSuchMethodException("ReplyMossKtxKt methods");
        log("replyMossGuardsInstalled methods=" + hooked);
    }

    private static void installCommentStatusGuard(ClassLoader loader) throws Exception {
        Class<?> fragment = XposedHelpers.findClass(COMMENT_FRAGMENT, loader);
        Method status = null;
        for (Method method : fragment.getDeclaredMethods()) {
            if ("jf".equals(method.getName()) && Modifier.isStatic(method.getModifiers())
                    && method.getParameterTypes().length == 3) {
                status = method;
                break;
            }
        }
        if (status == null) throw new NoSuchMethodException("CommentV3FragmentImpl status request");
        XposedBridge.hookMethod(status, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    Object candidate = param.args[0];
                    Object bundle = XposedHelpers.callMethod(candidate, "getArguments");
                    if (bundle == null) return;
                    long oid = Long.parseLong((String) XposedHelpers.callMethod(bundle,
                            "getString", "oid", "0"));
                    if (isSyntheticOid(oid)) param.setResult(null);
                } catch (Throwable ignored) {
                    // Unmarked official comments keep their original status request.
                }
            }
        });
    }

    /**
     * The CommentV3 reducer is the common dispatch point for row, like, reply, menu, profile,
     * report, and publisher interactions. Main-list load/reload/pagination uses Oj.u actions;
     * their asynchronous results use Oj.v actions. The only additional allowed actions are the
     * CommentV3 subject-description fetch and success result. That fetch is intercepted locally
     * before its source can call Bilibili's ReplyMoss service.
     */
    private static void installReadOnlyActionGate(ClassLoader loader) throws Exception {
        Class<?> reducer = XposedHelpers.findClass(COMMENT_ACTION_REDUCER, loader);
        Class<?> stateClass = XposedHelpers.findClass("Sj.o", loader);
        Class<?> actionClass = XposedHelpers.findClass("Oj.c", loader);
        Class<?> readAction = XposedHelpers.findClass("Oj.u", loader);
        Class<?> readResultAction = XposedHelpers.findClass("Oj.v", loader);
        Class<?> actionResult = XposedHelpers.findClass("Oj.d", loader);
        Method target = null;
        for (Method method : reducer.getDeclaredMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if ("a".equals(method.getName()) && parameters.length == 2
                    && parameters[0] == stateClass && parameters[1] == actionClass
                    && actionResult.isAssignableFrom(method.getReturnType())) {
                target = method;
                break;
            }
        }
        if (target == null) throw new NoSuchMethodException("CommentV3 action reducer");
        final Constructor<?> emptyResult = actionResult.getDeclaredConstructor(stateClass);
        emptyResult.setAccessible(true);
        XposedBridge.hookMethod(target, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (param.args == null || param.args.length != 2
                            || !isSyntheticCommentState(param.args[0])) return;
                    Object action = param.args[1];
                    if (action != null && readResultAction.isInstance(action)) {
                        CommentRoute route = routeForCommentState(param.args[0]);
                        if (route != null && route.resultActionProbeLogged.compareAndSet(false,
                                true)) {
                            String detail = " type=" + action.getClass().getName();
                            if ("Oj.v$a".equals(action.getClass().getName())) {
                                Object failure = field(action, "a");
                                detail += " error=" + (failure == null ? "none"
                                        : failure.getClass().getSimpleName());
                            }
                            log("nativeReviewResultActionObserved" + detail);
                        }
                        return;
                    }
                    if (action != null && readAction.isInstance(action)) {
                        CommentRoute route = routeForCommentState(param.args[0]);
                        if (route != null && route.readActionProbeLogged.compareAndSet(false, true))
                            log("nativeReviewReadActionObserved type="
                                    + action.getClass().getName());
                        return;
                    }
                    CommentRoute route = routeForCommentState(param.args[0]);
                    if (route != null && localSubjectDescriptionInstalled && action != null) {
                        String actionName = action.getClass().getName();
                        if ("Oj.E$a".equals(actionName)) {
                            if (route.descriptionFetchActionProbeLogged.compareAndSet(false, true))
                                log("nativeReviewLocalDescriptionFetchAllowed");
                            return;
                        }
                        if ("Oj.E$d".equals(actionName)) {
                            Object description = field(action, "a");
                            Object failure = field(action, "b");
                            if (description != null && failure == null) {
                                if (route.descriptionResultProbeLogged.compareAndSet(false, true))
                                log("nativeReviewLocalDescriptionReady");
                                return;
                            }
                            if (route.descriptionResultProbeLogged.compareAndSet(false, true))
                                log("nativeReviewLocalDescriptionResultRejected hasDescription="
                                        + (description != null) + " error="
                                        + (failure == null ? "none"
                                                : failure.getClass().getSimpleName()));
                        }
                    }
                    param.setResult(emptyResult.newInstance(param.args[0]));
                    if (route != null && route.blockedActionProbeLogged.compareAndSet(false, true)
                            && action != null)
                        log("readOnlyActionBlocked type=" + action.getClass().getName());
                } catch (Throwable error) {
                    // A synthetic action that cannot be classified must never reach a reducer.
                    try {
                        if (param.args != null && param.args.length > 0
                                && isSyntheticCommentState(param.args[0]))
                            param.setResult(emptyResult.newInstance(param.args[0]));
                    } catch (Throwable ignored) {
                        // Preserve ordinary Bilibili comments if this APK's state shape changes.
                    }
                    log("readOnlyActionGateFallback error="
                            + error.getClass().getSimpleName());
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    if (param.args == null || param.args.length != 2
                            || !isSyntheticCommentState(param.args[0])) return;
                    Object action = param.args[1];
                    if (action == null || !readResultAction.isInstance(action)) return;
                    CommentRoute route = routeForCommentState(param.args[0]);
                    if (route == null || !route.reducerStateProbeLogged.compareAndSet(false, true))
                        return;
                    Object loadAction = field(action, "b");
                    long tagId = ((Number) XposedHelpers.callMethod(loadAction, "c")).longValue();
                    Object resultState = field(param.getResult(), "a");
                    Object listStates = field(resultState, "i");
                    Object listState = ((Map<?, ?>) listStates).get(tagId);
                    if (listState == null) {
                        log("nativeReviewReducerState tagPresent=false");
                        return;
                    }
                    Object listModel = field(listState, "a");
                    int rowCount = listModel == null ? 0
                            : ((List<?>) field(listModel, "f")).size();
                    log("nativeReviewReducerState tagPresent=true rows=" + rowCount
                            + " loading=" + field(listState, "b"));
                } catch (Throwable error) {
                    log("nativeReviewReducerStateProbeFailed error="
                            + error.getClass().getSimpleName());
                }
            }
        });
        log("readOnlyActionGateInstalled readActions=Oj.u,Oj.v");
    }

    /** Supplies the CommentV3 subject description locally for synthetic review subjects. */
    private static void installLocalSubjectDescription(ClassLoader loader) throws Exception {
        Class<?> source = XposedHelpers.findClass(REPLY_MOSS_KTX, loader);
        Class<?> continuation = XposedHelpers.findClass("kotlin.coroutines.Continuation", loader);
        Class<?> request = XposedHelpers.findClass(
                "com.bapis.bilibili.main.community.reply.v2.SubjectDescriptionReq", loader);
        Method target = null;
        for (Method method : source.getDeclaredMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if (!"suspendSubjectDescription".equals(method.getName())
                    || parameters.length != 3 || !Modifier.isStatic(method.getModifiers())
                    || !"com.bapis.bilibili.main.community.reply.v2.ReplyMoss"
                            .equals(parameters[0].getName())
                    || parameters[1] != request
                    || !continuation.isAssignableFrom(parameters[2])) continue;
            target = method;
            break;
        }
        if (target == null) throw new NoSuchMethodException("ReplyMoss subject description RPC");
        Class<?> reply = XposedHelpers.findClass(
                "com.bapis.bilibili.main.community.reply.v2.SubjectDescriptionReply", loader);
        Method defaultInstance = reply.getDeclaredMethod("getDefaultInstance");
        defaultInstance.setAccessible(true);
        Object emptyReply = defaultInstance.invoke(null);
        XposedBridge.hookMethod(target, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    Object subjectId = XposedHelpers.callMethod(param.args[1], "getSubjectId");
                    Object oidValue = XposedHelpers.callMethod(subjectId, "getOid");
                    if (!(oidValue instanceof Number)) return;
                    long oid = ((Number) oidValue).longValue();
                    if (!isSyntheticOid(oid)) return;
                    CommentRoute route = ROUTES_BY_OID.get(oid);
                    if (route == null) {
                        param.setResult(emptyReply);
                        log("nativeReviewLocalDescriptionSkipped reason=routeMissing");
                        return;
                    }
                    if (!FOREGROUND.contains(route.token)) {
                        param.setResult(emptyReply);
                        log("nativeReviewLocalDescriptionSkipped reason=routeNotForeground");
                        return;
                    }
                    param.setResult(emptyReply);
                    if (route.localDescriptionReplyProbeLogged.compareAndSet(false, true))
                        log("nativeReviewLocalDescriptionReply");
                } catch (Throwable error) {
                    // Keep the native action fail-closed if its subject identity changes.
                    log("nativeReviewLocalDescriptionRejected error="
                            + error.getClass().getSimpleName());
                }
            }
        });
        localSubjectDescriptionInstalled = true;
        log("nativeReviewLocalDescriptionHookInstalled");
    }

    private static boolean isSyntheticCommentState(Object state) throws Exception {
        if (state == null) return false;
        Object subject = field(state, "a");
        return isSyntheticOid(readLong(subject, "a"));
    }

    /** The native OGV toolbar opens a write-capable light-publish composer directly. */
    private static void installComposerGate(ClassLoader loader) throws Exception {
        Class<?> container = XposedHelpers.findClass(COMMENT_CONTAINER, loader);
        Method openComposer = container.getDeclaredMethod("c");
        XposedBridge.hookMethod(openComposer, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Object subject = null;
                try { subject = XposedHelpers.callMethod(param.thisObject, "getSubjectId"); }
                catch (Throwable ignored) { /* Fall back only to a unique foreground test route. */ }
                long oid = 0L;
                if (subject != null) {
                    try { oid = readLong(subject, "a"); }
                    catch (Throwable ignored) { /* Treat an unreadable subject as unavailable. */ }
                }
                if (oid > 0 && !isSyntheticOid(oid)) return;
                if (oid <= 0 && soleForegroundRoute() == null) return;
                param.setResult(null);
                log(oid > 0 ? "nativeComposerBlocked exactSyntheticOid=true"
                        : "nativeComposerBlocked foregroundSyntheticRoute=true");
            }
        });
        Method getDispatcher = container.getDeclaredMethod("getDispatcher");
        XposedBridge.hookMethod(getDispatcher, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    Object dispatcher = param.getResult();
                    if (dispatcher == null) return;
                    Object subject = XposedHelpers.callMethod(param.thisObject, "getSubjectId");
                    long oid = readLong(subject, "a");
                    CommentRoute route = ROUTES_BY_OID.get(oid);
                    if (route == null || !FOREGROUND.contains(route.token)) return;
                    DISPATCHERS_BY_OID.put(oid, dispatcher);
                    ensureOfficialMainListView(route, param.thisObject, loader);
                    onDispatcherAvailable(route, dispatcher, loader);
                    if (route.pendingRefresh.compareAndSet(true, false))
                        dispatchReadOnlyReload(route, dispatcher);
                } catch (Throwable error) {
                    log("nativeReviewDispatcherCaptureFailed error="
                            + error.getClass().getSimpleName());
                }
            }
        });
        log("nativeComposerGateInstalled");
        log("nativeReviewDispatcherHookInstalled");
    }

    /** Blocks Retrofit-backed interactions whose model carries the synthetic CommentV3 OID. */
    private static void installSubjectWriteGuards(ClassLoader loader, String className,
            String operation, int minimumHooks) throws Exception {
        Class<?> source = XposedHelpers.findClass(className, loader);
        String subjectName = "com.bilibili.app.comment3.data.model.SubjectId";
        int hooked = 0;
        for (Method method : source.getDeclaredMethods()) {
            int subjectIndex = -1;
            Class<?>[] parameters = method.getParameterTypes();
            for (int i = 0; i < parameters.length; i++) {
                if (subjectName.equals(parameters[i].getName())) {
                    subjectIndex = i;
                    break;
                }
            }
            if (subjectIndex < 0) continue;
            final int oidArgument = subjectIndex;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || oidArgument >= param.args.length
                            || param.args[oidArgument] == null) return;
                    try {
                        long oid = readLong(param.args[oidArgument], "a");
                        if (!isSyntheticOid(oid)) return;
                        param.setThrowable(new IOException("synthetic comments are read-only"));
                        log("writeBlocked operation=" + operation);
                    } catch (Throwable error) {
                        // An unreadable subject must not be allowed to fall through to Bilibili.
                        param.setThrowable(new IOException("synthetic comment subject unavailable"));
                        log("writeBlocked operation=" + operation + " reason=subjectUnreadable");
                    }
                }
            });
            hooked++;
        }
        if (hooked < minimumHooks)
            throw new NoSuchMethodException(className + " subject write paths=" + hooked);
        log("writeGuardsInstalled operation=" + operation + " methods=" + hooked);
    }

    /** Push-setting methods carry the OID as their first primitive argument, not SubjectId. */
    private static void installNumericInteractionGuards(ClassLoader loader) throws Exception {
        Class<?> source = XposedHelpers.findClass(INTERACTION_SOURCE, loader);
        int hooked = 0;
        for (Method method : source.getDeclaredMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if (!("g".equals(method.getName()) || "m".equals(method.getName()))
                    || parameters.length != 4 || parameters[0] != long.class) continue;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length == 0
                            || !(param.args[0] instanceof Number)) return;
                    if (isSyntheticOid(((Number) param.args[0]).longValue())) {
                        param.setThrowable(new IOException("synthetic comments are read-only"));
                        log("writeBlocked operation=replyNotification");
                    }
                }
            });
            hooked++;
        }
        if (hooked != 2)
            throw new NoSuchMethodException("interaction notification paths=" + hooked);
        log("writeGuardsInstalled operation=replyNotification methods=" + hooked);
    }

    /** The OGV composer uses two direct Retrofit post paths outside ReplyMossKtxKt. */
    private static void installPublishGuards(ClassLoader loader) throws Exception {
        Class<?> post = XposedHelpers.findClass(PUBLISH_LAMBDA, loader);
        XposedHelpers.findAndHookMethod(post, "invokeSuspend", Object.class,
                publishGuard(false));
        Class<?> lightPost = XposedHelpers.findClass(LIGHT_PUBLISH_LAMBDA, loader);
        XposedHelpers.findAndHookMethod(lightPost, "invokeSuspend", Object.class,
                publishGuard(true));
        log("writeGuardsInstalled operation=publish methods=2");
    }

    private static XC_MethodHook publishGuard(boolean directOid) {
        return new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    long oid;
                    if (directOid) {
                        oid = XposedHelpers.getLongField(param.thisObject, "$oid");
                    } else {
                        Object state = XposedHelpers.getObjectField(param.thisObject, "$state");
                        Object subject = XposedHelpers.getObjectField(state, "a");
                        oid = readLong(subject, "a");
                    }
                    if (!isSyntheticOid(oid)) return;
                    param.setThrowable(new IOException("synthetic comments are read-only"));
                    log("writeBlocked operation=publish");
                } catch (Throwable error) {
                    // Both lambda classes have a required subject/OID field in this APK version.
                    // Fail closed if the signature changes rather than submitting a Bili comment.
                    param.setThrowable(new IOException("synthetic comment subject unavailable"));
                    log("writeBlocked operation=publish reason=subjectUnreadable");
                }
            }
        };
    }

    private static void installNativeListAdapter(ClassLoader loader) throws Exception {
        Class<?> lambda = XposedHelpers.findClass(MAIN_LIST_LAMBDA, loader);
        XposedHelpers.findAndHookMethod(lambda, "invokeSuspend", Object.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            long oid = readSubjectOid(param.thisObject);
                            if (!isSyntheticOid(oid)) return;
                            CommentRoute route = ROUTES_BY_OID.get(oid);
                            if (route == null || !FOREGROUND.contains(route.token)) return;
                            int pageNumber = readRequestedPage(param.thisObject);
                            if (route.mainListEntryProbeLogged.compareAndSet(false, true))
                                log("nativeReviewMainListEntered page=" + pageNumber);
                        } catch (Throwable error) {
                            log("nativeReviewMainListEntryProbeFailed error="
                                    + error.getClass().getSimpleName());
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            long oid = readSubjectOid(param.thisObject);
                            if (!isSyntheticOid(oid)) return;
                            CommentRoute route = ROUTES_BY_OID.get(oid);
                            if (route == null || !FOREGROUND.contains(route.token)) return;
                            if (param.getThrowable() != null) {
                                if (route.mainListErrorProbeLogged.compareAndSet(false, true))
                                    log("nativeReviewMainListFailed error="
                                            + param.getThrowable().getClass().getSimpleName());
                                return;
                            }
                            if (param.getResult() == null) return;
                            int pageNumber = readRequestedPage(param.thisObject);
                            CatalogProviderClient.PublicReviewPage page = fetchPage(route,
                                    pageNumber);
                            Object nativeList = page == null
                                    ? buildPendingNativeList(loader, param.getResult(), pageNumber)
                                    : buildNativeList(loader, param.getResult(), route, page);
                            param.setResult(nativeList);
                            if (page != null) {
                                int renderableRows = ((List<?>) field(nativeList, "f")).size();
                                log("nativeReviewPageReady page=" + pageNumber
                                        + " source=" + page.sourceProvider
                                        + " rows=" + page.reviews.size()
                                        + " renderableRows=" + renderableRows
                                        + " hasMore=" + page.hasMore);
                            } else {
                                log("nativeReviewPagePending page=" + pageNumber
                                        + " providerFetch=async");
                            }
                        } catch (Throwable error) {
                            // The reply RPC is already short-circuited. Leave its empty native
                            // result intact rather than fabricating a successful review.
                            log("nativeReviewPageUnavailable error="
                                    + rootCause(error).getClass().getSimpleName());
                        }
                    }
                });
    }

    private static void installCommentFragmentDiagnostics(ClassLoader loader) {
        try {
            Class<?> fragment = XposedHelpers.findClass(COMMENT_FRAGMENT, loader);
            Method onViewCreated = fragment.getDeclaredMethod("onViewCreated",
                    android.view.View.class, android.os.Bundle.class);
            XposedBridge.hookMethod(onViewCreated, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    captureFragmentDispatcher(param.thisObject, loader, true);
                }
            });
            for (Method method : fragment.getDeclaredMethods()) {
                if (!"onFragmentShow".equals(method.getName())
                        || method.getParameterTypes().length != 1) continue;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        captureFragmentDispatcher(param.thisObject, loader, false);
                    }
                });
            }
            log("nativeReviewFragmentProbeInstalled");
        } catch (Throwable error) {
            log("nativeReviewFragmentProbeUnavailable error="
                    + error.getClass().getSimpleName());
        }
    }

    /** Observes the installed CommentV3 RecyclerView path without changing its state or rows. */
    private static void installNativeRendererDiagnostics(ClassLoader loader) {
        try {
            Class<?> mainLayer = XposedHelpers.findClass(
                    "com.bilibili.app.comment3.ui.view.CommentMainLayer", loader);
            for (Constructor<?> constructor : mainLayer.getDeclaredConstructors()) {
                Class<?>[] args = constructor.getParameterTypes();
                if (args.length != 2) continue;
                XposedBridge.hookMethod(constructor, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        CommentRoute route = routeForRenderer(param.thisObject);
                        if (route == null) route = soleForegroundRoute();
                        if (route == null || !route.rendererMainLayerProbeLogged
                                .compareAndSet(false, true)) return;
                        log("nativeReviewRendererMainLayerCreated");
                    }
                });
                break;
            }
            Class<?> mainView = XposedHelpers.findClass(
                    "com.bilibili.app.comment3.ui.view.CommentMainView", loader);
            for (Constructor<?> constructor : mainView.getDeclaredConstructors()) {
                Class<?>[] args = constructor.getParameterTypes();
                if (args.length != 3 || args[0] != long.class) continue;
                XposedBridge.hookMethod(constructor, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        CommentRoute route = routeForRenderer(param.args[2]);
                        if (route == null) route = soleForegroundRoute();
                        if (route == null || !route.rendererMainViewProbeLogged
                                .compareAndSet(false, true)) return;
                        try {
                            Object recycler = field(param.thisObject, "e");
                            Object adapter = field(param.thisObject, "g");
                            Object count = XposedHelpers.callMethod(adapter, "getItemCount");
                            log("nativeReviewRendererMainViewCreated tab=" + param.args[0]
                                    + " itemCount=" + count + " recycler="
                                    + (recycler == null ? "none" : recycler.getClass().getName()));
                        } catch (Throwable error) {
                            log("nativeReviewRendererMainViewProbeFailed error="
                                    + error.getClass().getSimpleName());
                        }
                    }
                });
                break;
            }
            Class<?> commentView = XposedHelpers.findClass(
                    "com.bilibili.app.comment3.ui.view.o", loader);
            Method showMainList = null;
            for (Method method : commentView.getDeclaredMethods()) {
                Class<?>[] args = method.getParameterTypes();
                if ("Z5".equals(method.getName()) && args.length == 3
                        && args[0] == Boolean.class && args[1] == Long.class
                        && List.class.isAssignableFrom(args[2])) {
                    showMainList = method;
                    break;
                }
            }
            if (showMainList == null) throw new NoSuchMethodException("CommentView.showMainList");
            XposedBridge.hookMethod(showMainList, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    CommentRoute route = routeForSyntheticCommentView(param.thisObject);
                    if (route != null) disableReadOnlyComposerControls(param.thisObject, route);
                    if (route == null) route = routeForRenderer(param.thisObject);
                    if (route == null) route = soleForegroundRoute();
                    if (route == null || !route.rendererRootListActionProbeLogged
                            .compareAndSet(false, true)) return;
                    try {
                        List<?> layers = (List<?>) field(param.thisObject, "g");
                        Object top = layers.isEmpty() ? null : layers.get(0);
                        log("nativeReviewRendererRootListShown layers=" + layers.size()
                                + " topClass=" + (top == null ? "none"
                                        : top.getClass().getName()));
                    } catch (Throwable error) {
                        log("nativeReviewRendererRootListProbeFailed error="
                                + error.getClass().getSimpleName());
                    }
                }
            });
            for (Method method : mainLayer.getDeclaredMethods()) {
                if (!"t".equals(method.getName()) || method.getParameterTypes().length != 3
                        || method.getParameterTypes()[0] != long.class) continue;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        logRendererTab(param.thisObject,
                                ((Number) param.args[0]).longValue());
                    }
                });
            }

            Class<?> adapter = XposedHelpers.findClass(
                    "com.bilibili.app.comment3.ui.adapter.b", loader);
            Method update = null;
            for (Method method : adapter.getDeclaredMethods()) {
                Class<?>[] args = method.getParameterTypes();
                if ("Q".equals(method.getName()) && args.length == 5
                        && List.class.isAssignableFrom(args[0])
                        && args[1] == boolean.class && args[2] == boolean.class
                        && args[3] == String.class) {
                    update = method;
                    break;
                }
            }
            if (update == null) throw new NoSuchMethodException("CommentListAdapter.updateData");
            XposedBridge.hookMethod(update, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    CommentRoute route = routeForRenderer(param.thisObject);
                    if (route == null) route = soleForegroundRoute();
                    if (route == null) return;
                    List<?> rows = (List<?>) param.args[0];
                    if (rows == null) return;
                    Object first = rows.isEmpty() ? null : rows.get(0);
                    log("nativeReviewRendererUpdate rows=" + rows.size() + " firstClass="
                            + (first == null ? "none" : first.getClass().getName()));
                }
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    CommentRoute route = routeForRenderer(param.thisObject);
                    if (route == null) route = soleForegroundRoute();
                    if (route == null) return;
                    try {
                        Object count = XposedHelpers.callMethod(param.thisObject, "getItemCount");
                        log("nativeReviewRendererUpdateReturned itemCount=" + count
                                + " suspended=" + (param.getResult() == null));
                    } catch (Throwable error) {
                        log("nativeReviewRendererUpdateProbeFailed error="
                                + error.getClass().getSimpleName());
                    }
                }
            });

            for (Method method : adapter.getDeclaredMethods()) {
                Class<?>[] args = method.getParameterTypes();
                if (!"onBindViewHolder".equals(method.getName()) || args.length != 3
                        || args[1] != int.class || !List.class.isAssignableFrom(args[2])) continue;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            bindReviewAvatar(param.args[0]);
                        } catch (Exception failure) {
                            log("nativeReviewAvatarBindFailed error=" + failure.getClass().getSimpleName());
                        }
                    }
                });
            }
            log("nativeReviewRendererProbeInstalled");
        } catch (Throwable error) {
            log("nativeReviewRendererProbeUnavailable error="
                    + error.getClass().getSimpleName());
        }
    }

    private static void logRendererTab(Object layer, long tab) {
        CommentRoute route = routeForRenderer(layer);
        if (route == null) route = soleForegroundRoute();
        if (route == null || !route.rendererTabProbeLogged.compareAndSet(false, true)) return;
        try {
            Object views = field(layer, "f");
            Object view = views instanceof Map ? ((Map<?, ?>) views).get(tab) : null;
            Object adapter = view == null ? null : field(view, "g");
            Object count = adapter == null ? "none"
                    : XposedHelpers.callMethod(adapter, "getItemCount");
            Object recycler = view == null ? null : field(view, "e");
            boolean shown = recycler instanceof android.view.View
                    && ((android.view.View) recycler).isShown();
            Object rootMap = field(layer, "f");
            int viewCount = rootMap instanceof Map ? ((Map<?, ?>) rootMap).size() : -1;
            log("nativeReviewRendererTabSelected tab=" + tab + " pageViews=" + viewCount
                    + " itemCount=" + count + " recyclerShown=" + shown);
        } catch (Throwable error) {
            log("nativeReviewRendererTabProbeFailed error="
                    + error.getClass().getSimpleName());
        }
    }

    private static CommentRoute routeForRenderer(Object object) {
        try {
            String name = object == null ? "" : object.getClass().getName();
            Object layer = object;
            if ("com.bilibili.app.comment3.ui.adapter.b".equals(name)) {
                layer = field(field(object, "a"), "a");
            } else if ("com.bilibili.app.comment3.ui.view.CommentMainView".equals(name)) {
                layer = field(object, "a");
            }
            Object subject = XposedHelpers.callMethod(layer, "getSubjectId");
            long oid = readLong(subject, "a");
            CommentRoute route = ROUTES_BY_OID.get(oid);
            if (route != null && FOREGROUND.contains(route.token)) return route;
        } catch (Throwable ignored) {
            // The current tab may be created before the Fragment attaches its subject model.
        }
        return soleForegroundRoute();
    }

    private static CommentRoute routeForSyntheticCommentView(Object commentView) {
        try {
            Object subject = XposedHelpers.callMethod(commentView, "getSubjectId");
            long oid = readLong(subject, "a");
            CommentRoute route = ROUTES_BY_OID.get(oid);
            return route != null && FOREGROUND.contains(route.token) ? route : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Disables the official editor controls; RPC and reducer write guards remain independent. */
    private static void disableReadOnlyComposerControls(Object commentView, CommentRoute route) {
        if (route == null || ROUTES.get(route.token) != route
                || !FOREGROUND.contains(route.token)) return;
        boolean logResult = route.composerControlsProbeLogged.compareAndSet(false, true);
        try {
            Object rootObject = field(commentView, "f");
            if (!(rootObject instanceof android.view.View))
                throw new IllegalStateException("CommentV3 root view unavailable");
            android.view.View root = (android.view.View) rootObject;
            android.content.res.Resources resources = root.getResources();
            boolean inputDisabled = disableReadOnlyControl(root, resources, "input");
            boolean emotionDisabled = disableReadOnlyControl(root, resources, "emotion");
            if (inputDisabled && emotionDisabled && logResult) {
                log("nativeComposerControlsDisabled input=true emotion=true");
            } else if (logResult) {
                log("nativeComposerControlsPartial input=" + inputDisabled
                        + " emotion=" + emotionDisabled);
            }
        } catch (Throwable error) {
            if (logResult) log("nativeComposerControlsUnavailable error="
                    + error.getClass().getSimpleName());
        }
    }

    private static boolean disableReadOnlyControl(android.view.View root,
            android.content.res.Resources resources, String name) {
        int id = resources.getIdentifier(name, "id", "tv.danmaku.bili");
        if (id == 0) return false;
        android.view.View control = root.findViewById(id);
        if (control == null) return false;
        control.setEnabled(false);
        control.setClickable(false);
        control.setLongClickable(false);
        control.setFocusable(false);
        control.setFocusableInTouchMode(false);
        return true;
    }

    private static void captureFragmentDispatcher(Object fragment, ClassLoader loader,
                                                   boolean viewCreated) {
        try {
            Object args = XposedHelpers.callMethod(fragment, "getArguments");
            if (!(args instanceof android.os.Bundle)) return;
            long oid = Long.parseLong(((android.os.Bundle) args).getString("oid", "0"));
            CommentRoute route = ROUTES_BY_OID.get(oid);
            if (route == null || !FOREGROUND.contains(route.token)) return;
            if (viewCreated && route.fragmentProbeLogged.compareAndSet(false, true))
                log("nativeReviewFragmentCreated source=" + route.identity.provider);
            Object container = XposedHelpers.getObjectField(fragment, "d");
            if (container == null) return;
            Object dispatcher = XposedHelpers.callMethod(container, "getDispatcher");
            if (dispatcher != null) {
                ensureOfficialMainListView(route, container, loader);
                onDispatcherAvailable(route, dispatcher, loader);
            }
        } catch (Throwable error) {
            CommentRoute route = soleForegroundRoute();
            if (route != null && route.fragmentDispatcherProbeLogged.compareAndSet(false, true))
                log("nativeReviewFragmentDispatcherUnavailable error="
                        + error.getClass().getSimpleName());
        }
    }

    private static void onDispatcherAvailable(CommentRoute route, Object dispatcher,
                                               ClassLoader loader) {
        DISPATCHERS_BY_OID.put(route.syntheticOid, dispatcher);
        if (route.dispatcherProbeLogged.compareAndSet(false, true))
            log("nativeReviewDispatcherCaptured source=" + route.identity.provider);
        if (route.initialLoadRequested.compareAndSet(false, true))
            dispatchReadOnlyInitialLoad(route, dispatcher, loader);
        if (route.pendingRefresh.compareAndSet(true, false))
            dispatchReadOnlyReload(route, dispatcher);
    }

    /** Creates the exact official CommentMainLayer/CommentMainView for this synthetic read route. */
    private static void ensureOfficialMainListView(CommentRoute route, Object container,
                                                   ClassLoader loader) {
        if (ROUTES.get(route.token) != route || !FOREGROUND.contains(route.token)
                || !route.mainListViewRequested.compareAndSet(false, true)) return;
        try {
            Object commentView = XposedHelpers.callMethod(container, "e");
            Class<?> expectedView = XposedHelpers.findClass(
                    "com.bilibili.app.comment3.ui.view.o", loader);
            if (commentView == null || !expectedView.isInstance(commentView))
                throw new IllegalStateException("CommentV3 view unavailable");
            Method showMainList = expectedView.getDeclaredMethod("Z5", Boolean.class,
                    Long.class, List.class);
            showMainList.setAccessible(true);
            // The official Z5 path creates and binds CommentMainLayer; its own read action loads
            // the main list through the guarded provider adapter. Avoid issuing a duplicate load.
            route.initialLoadRequested.set(true);
            showMainList.invoke(commentView, null, null, Collections.emptyList());
            log("nativeReviewOfficialMainListRequested view="
                    + commentView.getClass().getName());
        } catch (Throwable error) {
            route.mainListViewRequested.set(false);
            route.initialLoadRequested.set(false);
            log("nativeReviewOfficialMainListFailed error="
                    + rootCause(error).getClass().getSimpleName());
        }
    }

    /** Starts the official CommentV3 main list only for the active synthetic OID. */
    private static void dispatchReadOnlyInitialLoad(CommentRoute route, Object dispatcher,
                                                    ClassLoader loader) {
        try {
            if (ROUTES.get(route.token) != route || !FOREGROUND.contains(route.token)) return;
            Class<?> actionClass = XposedHelpers.findClass("Oj.u$a", loader);
            Constructor<?> constructor = actionClass.getDeclaredConstructor(long.class,
                    Long.class, List.class);
            constructor.setAccessible(true);
            Object load = constructor.newInstance(0L, null, Collections.emptyList());
            XposedHelpers.callMethod(load, "a", dispatcher, false);
            log("nativeReviewInitialLoadDispatched tag=main_list");
        } catch (Throwable error) {
            route.initialLoadRequested.set(false);
            log("nativeReviewInitialLoadFailed error="
                    + error.getClass().getSimpleName());
        }
    }

    private static CommentRoute routeForCommentState(Object state) {
        try {
            Object subject = field(state, "a");
            return ROUTES_BY_OID.get(readLong(subject, "a"));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static CatalogProviderClient.PublicReviewPage fetchPage(CommentRoute route, int page)
            throws Exception {
        String key = route.token + ":" + page;
        long now = System.currentTimeMillis();
        synchronized (CACHE_LOCK) {
            CachedPage cached = PAGE_CACHE.get(key);
            if (cached != null && now - cached.createdAt < PAGE_CACHE_TTL_MS) {
                route.reviewProvider = cached.page.sourceProvider;
                return cached.page;
            }
            if (cached != null) {
                PAGE_CACHE.remove(key);
                PAGE_CACHE_ORDER.remove(key);
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            requestPageAsync(route, page);
            return null;
        }
        return fetchAndCachePage(route, page);
    }

    private static CatalogProviderClient.PublicReviewPage fetchAndCachePage(CommentRoute route,
            int page) throws Exception {
        String key = route.token + ":" + page;
        long now = System.currentTimeMillis();
        synchronized (CACHE_LOCK) {
            CachedPage cached = PAGE_CACHE.get(key);
            if (cached != null && now - cached.createdAt < PAGE_CACHE_TTL_MS) {
                route.reviewProvider = cached.page.sourceProvider;
                return cached.page;
            }
            if (cached != null) {
                PAGE_CACHE.remove(key);
                PAGE_CACHE_ORDER.remove(key);
            }
        }
        CatalogProviderClient.PublicReviewPage pageResult =
                CatalogProviderClient.fetchPublicReviews(NativeCatalogDetail.applicationContext(),
                        reviewIdentityFor(route), page, route.reviewProvider, null);
        route.reviewProvider = pageResult.sourceProvider;
        cachePage(key, pageResult, now);
        return pageResult;
    }

    /**
     * The identity the review adapters should be asked about.
     *
     * <p>A third-party subject carries a site identity, which no anonymous review source can match - that is why
     * those pages came up empty. Once one of its episodes has been matched to a standard episode, the standard
     * subject names the same work in a form AniList and Kitsu understand, so the reviews are asked for under
     * that identity instead. Nothing Bilibili-side is involved: the standard identity is Animeko's own.
     */
    private static CatalogIdentity reviewIdentityFor(CommentRoute route) {
        if (route.reviewIdentity != null) return route.reviewIdentity;
        CatalogIdentity identity = route.identity;
        if (identity == null) return null;
        if (!identity.provider.startsWith("animeko_src_")) {
            route.reviewIdentity = identity;
            return identity;
        }
        try {
            CatalogIdentity mapped = CatalogProviderClient.lookupStandardSubject(
                    NativeCatalogDetail.applicationContext(), identity);
            if (mapped != null) {
                route.reviewIdentity = mapped;
                log("reviewIdentityMapped from=" + identity.provider + " to=" + mapped.provider);
                return mapped;
            }
            if (!route.subjectMatchAttempted && !route.query.isEmpty()) {
                route.subjectMatchAttempted = true;
                CatalogIdentity resolved = CatalogProviderClient.matchCanonicalSubject(
                        NativeCatalogDetail.applicationContext(), identity, route.query, null);
                if (resolved != null) {
                    route.reviewIdentity = resolved;
                    log("reviewIdentityMatched from=" + identity.provider + " to=" + resolved.provider);
                    return resolved;
                }
            }
            log("reviewIdentityUnmapped provider=" + identity.provider);
        } catch (Throwable unavailable) {
            log("reviewIdentityMapFailed error=" + rootCause(unavailable).getClass().getSimpleName());
        }
        route.reviewIdentity = identity;
        return identity;
    }

    private static void requestPageAsync(CommentRoute route, int page) {
        String key = route.token + ":" + page;
        CancellationSignal signal = new CancellationSignal();
        if (IN_FLIGHT.putIfAbsent(key, signal) != null) return;
        try {
            REVIEW_EXECUTOR.execute(() -> {
                try {
                    long startedAt = System.currentTimeMillis();
                    int attempt = 1;
                    CatalogProviderClient.PublicReviewPage result = null;
                    while (true) {
                        try {
                            result = CatalogProviderClient.fetchPublicReviews(
                                    NativeCatalogDetail.applicationContext(),
                                    reviewIdentityFor(route), page, route.reviewProvider, signal);
                            break;
                        } catch (Throwable failure) {
                            if (signal.isCanceled()
                                    || ROUTES.get(route.token) != route) return;
                            String kind = rootCause(failure).getClass().getSimpleName();
                            long elapsed = System.currentTimeMillis() - startedAt;
                            if (!io.github.luckylca.bilienhance.data.catalog.ReviewFetchRetryPolicy
                                    .shouldRetry(attempt, elapsed,
                                            io.github.luckylca.bilienhance.data.catalog
                                                    .ReviewFetchRetryPolicy.isRetryable(kind))) {
                                throw failure;
                            }
                            long wait = io.github.luckylca.bilienhance.data.catalog
                                    .ReviewFetchRetryPolicy.waitBeforeNextAttempt(attempt);
                            log("nativeReviewPageRetry page=" + page + " attempt=" + attempt
                                    + " error=" + kind + " waitMs=" + wait);
                            try {
                                Thread.sleep(wait);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw failure;
                            }
                            attempt++;
                        }
                    }
                    if (signal.isCanceled() || ROUTES.get(route.token) != route) return;
                    route.reviewProvider = result.sourceProvider;
                    cachePage(key, result, System.currentTimeMillis());
                    log("nativeReviewPageFetched page=" + page + " source="
                            + result.sourceProvider + " rows="
                            + result.reviews.size() + " hasMore=" + result.hasMore);
                    if (FOREGROUND.contains(route.token)) {
                        Object dispatcher = DISPATCHERS_BY_OID.get(route.syntheticOid);
                        if (dispatcher != null) dispatchReadOnlyReload(route, dispatcher);
                        else route.pendingRefresh.set(true);
                    }
                } catch (Throwable error) {
                    if (!signal.isCanceled())
                        log("nativeReviewPageFetchFailed page=" + page + " error="
                                + rootCause(error).getClass().getSimpleName());
                } finally {
                    IN_FLIGHT.remove(key, signal);
                }
            });
        } catch (RejectedExecutionException error) {
            IN_FLIGHT.remove(key, signal);
            log("nativeReviewPageFetchRejected reason=queueFull");
        }
    }

    private static void cachePage(String key, CatalogProviderClient.PublicReviewPage page,
            long createdAt) {
        synchronized (CACHE_LOCK) {
            CachedPage replaced = PAGE_CACHE.remove(key);
            if (replaced != null) PAGE_CACHE_ORDER.remove(key);
            while (PAGE_CACHE.size() >= MAX_CACHED_PAGES) {
                String oldest = PAGE_CACHE_ORDER.pollFirst();
                if (oldest == null) break;
                PAGE_CACHE.remove(oldest);
            }
            PAGE_CACHE.put(key, new CachedPage(page, createdAt));
            PAGE_CACHE_ORDER.addLast(key);
        }
    }

    private static void dispatchReadOnlyReload(CommentRoute route, Object dispatcher) {
        try {
            ClassLoader loader = commentClassLoader;
            if (loader == null || ROUTES.get(route.token) != route
                    || !FOREGROUND.contains(route.token)) return;
            Class<?> actionClass = XposedHelpers.findClass("Oj.u$e", loader);
            Constructor<?> constructor = actionClass.getDeclaredConstructor(long.class);
            constructor.setAccessible(true);
            Object reload = constructor.newInstance(route.syntheticOid);
            XposedHelpers.callMethod(reload, "a", dispatcher, false);
            log("nativeReviewReloadDispatched");
        } catch (Throwable error) {
            route.pendingRefresh.set(true);
            log("nativeReviewReloadFailed error=" + error.getClass().getSimpleName());
        }
    }

    private static Object buildNativeList(ClassLoader loader, Object current,
            CommentRoute route, CatalogProviderClient.PublicReviewPage page) throws Exception {
        ArrayList<Object> items = new ArrayList<>();
        int skipped = 0;
        for (CatalogProviderClient.PublicReview review : page.reviews) {
            Object item = buildNativeItem(loader, route, review);
            if (item != null) items.add(item); else skipped++;
        }
        log("nativeReviewItemsBuilt built=" + items.size() + " skipped=" + skipped
                + " reviews=" + page.reviews.size());
        return buildNativeList(loader, current, page.page, page.hasMore, items);
    }

    private static Object buildPendingNativeList(ClassLoader loader, Object current,
            int page) throws Exception {
        return buildNativeList(loader, current, page, page < 100, Collections.emptyList());
    }

    private static Object buildNativeList(ClassLoader loader, Object current,
            int pageNumber, boolean hasMore, List<Object> items) throws Exception {
        Class<?> listClass = XposedHelpers.findClass("Qj.H", loader);
        log("nativeReviewListAssembling items=" + items.size() + " page=" + pageNumber
                + " hasMore=" + hasMore
                + " oldMode=" + String.valueOf(field(current, "b")));
        Object oldMode = field(current, "b");
        String oldContext = (String) field(current, "c");
        String oldSession = (String) field(current, "e");
        long tagId = readLong(current, "a");
        Class<?> paginationClass = XposedHelpers.findClass("Qj.Z", loader);
        Constructor<?> paginationCtor = paginationClass.getDeclaredConstructor(
                Long.class, String.class, String.class);
        paginationCtor.setAccessible(true);
        String previous = pageNumber > 1 ? Integer.toString(pageNumber - 1) : null;
        String next = hasMore ? Integer.toString(pageNumber + 1) : null;
        Object pagination = paginationCtor.newInstance(null, previous, next);
        Class<?> modeClass = XposedHelpers.findClass("Qj.g0", loader);
        Constructor<?> listCtor = listClass.getDeclaredConstructor(long.class, modeClass,
                String.class, paginationClass, String.class, List.class);
        listCtor.setAccessible(true);
        return listCtor.newInstance(tagId, oldMode, oldContext, pagination, oldSession, items);
    }

    private static void bindReviewAvatar(Object holder) throws Exception {
        if (holder == null) return;
        Object root = field(holder, "itemView");
        if (!(root instanceof View)) return;
        View item = (View) root;
        int slotId = item.getResources().getIdentifier("item_include_avatar", "id", "tv.danmaku.bili");
        View slotView = item.findViewById(slotId);
        if (!(slotView instanceof FrameLayout)) return;
        FrameLayout slot = (FrameLayout) slotView;
        ThirdPartyCommentAvatarView avatar = slot.findViewWithTag(ThirdPartyCommentAvatarView.class);
        Object bound = field(holder, "a");
        CommentRoute route = bound == null ? null : ROUTES_BY_OID.get(readLong(bound, "b"));
        if (route == null || !FOREGROUND.contains(route.token)
                || !isSyntheticOid(readLong(bound, "a"))) {
            if (avatar != null) avatar.removeFrom(slot);
            return;
        }
        int layerId = item.getResources().getIdentifier("avatar_layer", "id", "tv.danmaku.bili");
        View layer = slot.findViewById(layerId);
        if (layer == null) return;
        if (avatar == null) {
            avatar = new ThirdPartyCommentAvatarView(layer);
            int size = io.github.luckylca.bilienhance.data.catalog.AvatarLayerPolicy.avatarPixels(
                    item.getResources().getDisplayMetrics().density);
            slot.addView(avatar, new FrameLayout.LayoutParams(size, size, Gravity.CENTER));
        }
        Object member = field(bound, "h");
        Object memberInfo = member == null ? null : field(member, "a");
        Object faceUrl = memberInfo == null ? null : field(memberInfo, "b");
        avatar.bind(faceUrl instanceof String ? (String) faceUrl : "");
    }

    private static Object buildNativeItem(ClassLoader loader, CommentRoute route,
            CatalogProviderClient.PublicReview review) throws Exception {
        Class<?> commentClass = XposedHelpers.findClass(
                "com.bilibili.app.comm.comment2.model.BiliComment", loader);
        Class<?> contentClass = XposedHelpers.findClass(
                "com.bilibili.app.comm.comment2.model.BiliComment$Content", loader);
        Class<?> memberClass = XposedHelpers.findClass(
                "com.bilibili.app.comm.comment2.model.BiliComment$Member", loader);
        Object comment = commentClass.getDeclaredConstructor().newInstance();
        Object content = contentClass.getDeclaredConstructor().newInstance();
        Object member = memberClass.getDeclaredConstructor().newInstance();

        String author = review.authorName == null || review.authorName.trim().isEmpty()
                ? "匿名用户" : review.authorName.trim();
        String body = reviewText(review);
        long rowId = nextRowId();
        long createdAt = review.createdAt > 0 ? review.createdAt : 0L;
        set(comment, "mRpId", rowId);
        set(comment, "mOid", route.syntheticOid);
        set(comment, "mType", manuscriptType(loader));
        set(comment, "mMid", 0L);
        set(comment, "mCtime", createdAt);
        set(comment, "mContent", content);
        set(comment, "mMember", member);
        set(content, "mMsg", body);
        set(member, "mNick", review.sourceName + " · " + author);
        set(member, "mMid", "0");
        set(member, "mFace", review.avatarUrl == null ? "" : review.avatarUrl);
        Class<?> mapper = XposedHelpers.findClass(
                "com.bilibili.app.comment3.data.source.v1.d", loader);
        Object mapped = callCommentMapper(mapper, comment);
        if (mapped == null) return null;

        Class<?> commentItem = XposedHelpers.findClass(
                "com.bilibili.app.comment3.data.model.CommentItem", loader);
        Object thumbUp = readField(mapped, "n");
        Class<?> thumbClass = XposedHelpers.findClass(
                "com.bilibili.app.comment3.data.model.CommentItem$ThumbUp", loader);
        Class<?> statusClass = XposedHelpers.findClass(
                "com.bilibili.app.comment3.data.model.CommentItem$ThumbUp$Status", loader);
        @SuppressWarnings({"rawtypes", "unchecked"})
        Object defaultStatus = Enum.valueOf((Class<? extends Enum>) statusClass, "DEFAULT");
        thumbUp = thumbClass.getDeclaredConstructor(statusClass, long.class)
                .newInstance(defaultStatus, 0L);

        Object[] values = new Object[] {
                rowId, route.syntheticOid, manuscriptType(loader), 0L, 0L, 0L, createdAt,
                readField(mapped, "h"), readField(mapped, "i"), readField(mapped, "j"),
                readField(mapped, "k"), readField(mapped, "l"), readField(mapped, "m"),
                thumbUp, Collections.emptyList(), Collections.emptyList(), 0L, null,
                review.sourceName, Collections.emptyMap(), false, readField(mapped, "v"),
                Collections.emptyList(), readField(mapped, "x"), readField(mapped, "y")
        };
        for (Constructor<?> constructor : commentItem.getDeclaredConstructors()) {
            if (constructor.getParameterTypes().length != values.length) continue;
            constructor.setAccessible(true);
            return constructor.newInstance(values);
        }
        throw new NoSuchMethodException("CommentItem native constructor changed");
    }

    /**
     * Maps a {@code BiliComment} into the native {@code CommentItem}.
     *
     * <p>The third parameter is the mapper's "secondary reply" flag, and passing {@code true} was
     * the reason these rows never looked like ordinary comments. That flag flows straight into
     * {@code CommentItem.b.f}, and the Experiment3 content handler branches on it: when it is set,
     * the body is drawn into {@code secondary_message}, a plain non-expandable text view, and the
     * expandable {@code primary_message} is hidden; when it is clear, the body goes into
     * {@code primary_message} with fold/expand behaviour and the secondary view is hidden.
     *
     * <p>These reviews are top-level rows, so the flag must be {@code false}. The mapper is read
     * back here rather than assumed: the row reports what class handled its body, so a future
     * client that renames the views cannot silently send this back to the wrong one.
     */
    private static Object callCommentMapper(Class<?> mapper, Object comment) throws Exception {
        for (Method method : mapper.getDeclaredMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if (!Modifier.isStatic(method.getModifiers()) || parameters.length != 3
                    || !parameters[0].isInstance(comment) || parameters[2] != boolean.class)
                continue;
            method.setAccessible(true);
            return method.invoke(null, comment, null, false);
        }
        throw new NoSuchMethodException("native CommentItem mapper");
    }

    /**
     * The body a native comment row carries.
     *
     * <p>AniList and Kitsu reviews are long-form articles. Measured on device: one review of 3117
     * characters over seven paragraphs produced a single item 1745px tall inside a 1758px list, so
     * the row filled the viewport and no other review was reachable. The body is therefore folded
     * with {@link io.github.luckylca.bilienhance.data.catalog.ReviewBodyPolicy} to the length a native row
     * shows, and the fold is marked rather than hidden so a reader knows the text was cut.
     *
     * <p>The rating suffix is kept short and on one line for the same reason - it is metadata about
     * the row, not part of the review.
     */
    private static String reviewText(CatalogProviderClient.PublicReview review) {
        StringBuilder text = new StringBuilder();
        String summary = io.github.luckylca.bilienhance.data.catalog.ReviewBodyPolicy
                .normalise(review.summary);
        String body = io.github.luckylca.bilienhance.data.catalog.ReviewBodyPolicy
                .normalise(review.body);
        if (!summary.isEmpty()) text.append(summary);
        if (!body.isEmpty()) {
            if (text.length() > 0) text.append(" ");
            text.append(body);
        }
        String folded = io.github.luckylca.bilienhance.data.catalog.ReviewBodyPolicy
                .preview(text.toString());
        StringBuilder out = new StringBuilder(folded);
        if (review.rating > 0 && review.rating <= 100) {
            if (out.length() > 0) out.append("\n");
            out.append(review.sourceName).append(" · 评分 ").append(review.rating).append("/100");
        } else if ("Kitsu".equals(review.sourceName) && review.score > 0) {
            if (out.length() > 0) out.append("\n");
            out.append("Kitsu · 获赞 ").append(review.score);
        }
        return out.toString();
    }

    private static int manuscriptType(ClassLoader loader) throws Exception {
        Class<?> type = XposedHelpers.findClass(
                "com.bilibili.app.comment3.data.model.SubjectId$Type", loader);
        @SuppressWarnings({"rawtypes", "unchecked"})
        Object manuscript = Enum.valueOf((Class<? extends Enum>) type, "MANUSCRIPT");
        return ((Number) XposedHelpers.callMethod(manuscript, "getValue")).intValue();
    }

    private static int readRequestedPage(Object lambda) {
        try {
            Object offset = field(lambda, "$offset");
            if (offset == null || String.valueOf(offset).trim().isEmpty()) return 1;
            int parsed = Integer.parseInt(String.valueOf(offset).trim());
            return parsed >= 1 && parsed <= 100 ? parsed : 1;
        } catch (Throwable ignored) {
            return 1;
        }
    }

    private static long readSubjectOid(Object lambda) throws Exception {
        Object subjectId = field(lambda, "$subjectId");
        return readLong(subjectId, "a");
    }

    private static long requestOid(Object[] args) {
        if (args == null) return 0L;
        for (Object arg : args) {
            if (arg == null) continue;
            try {
                Object value = XposedHelpers.callMethod(arg, "getOid");
                if (value instanceof Number) return ((Number) value).longValue();
            } catch (Throwable ignored) {
                try {
                    Object subjectId = XposedHelpers.callMethod(arg, "getSubjectId");
                    Object value = XposedHelpers.callMethod(subjectId, "getOid");
                    if (value instanceof Number) return ((Number) value).longValue();
                } catch (Throwable ignoredAgain) {
                    // Other request fields are unrelated.
                }
            }
        }
        return 0L;
    }

    private static CommentRoute soleForegroundRoute() {
        CommentRoute found = null;
        for (String token : FOREGROUND) {
            CommentRoute candidate = ROUTES.get(token);
            if (candidate == null || System.currentTimeMillis() - candidate.createdAt > ROUTE_TTL_MS)
                continue;
            if (found != null) return null; // Multi-window ambiguity fails closed.
            found = candidate;
        }
        return found;
    }

    private static long nextOid() {
        return OID_BASE + NEXT_OID.getAndIncrement();
    }

    private static long nextRowId() {
        return ROW_BASE + NEXT_ROW.getAndIncrement();
    }

    private static Object field(Object target, String name) throws Exception {
        if (target == null) throw new IllegalArgumentException("model missing");
        Field field = null;
        for (Class<?> current = target.getClass(); current != null;
                current = current.getSuperclass()) {
            try {
                field = current.getDeclaredField(name);
                break;
            } catch (NoSuchFieldException ignored) {
                // Kotlin suspend lambdas keep their captured fields private on the concrete class.
            }
        }
        if (field == null) throw new NoSuchFieldException(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static Object readField(Object target, String name) throws Exception {
        return field(target, name);
    }

    private static long readLong(Object target, String name) throws Exception {
        Object value = field(target, name);
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = null;
        for (Class<?> current = target.getClass(); current != null;
                current = current.getSuperclass()) {
            try {
                field = current.getDeclaredField(name);
                break;
            } catch (NoSuchFieldException ignored) {
                // Some fields are inherited by the model generated from the native comment DTO.
            }
        }
        if (field == null) throw new NoSuchFieldException(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Throwable rootCause(Throwable error) {
        Throwable current = error;
        for (int i = 0; i < 8 && current.getCause() != null; i++) current = current.getCause();
        return current;
    }

    private static void log(String message) {
        XposedBridge.log(TAG + ": " + message);
    }

    private static final class CommentRoute {
        final String token;
        final CatalogIdentity identity;
        /** The query this site subject was found with; needed to resolve it without an episode key. */
        final String query;
        /** Resolved once: a site subject is asked about under its standard identity. */
        volatile CatalogIdentity reviewIdentity;
        /** True once the on-demand subject match has been attempted, so it is not retried per page. */
        volatile boolean subjectMatchAttempted;
        final long syntheticOid;
        final long createdAt = System.currentTimeMillis();
        final AtomicBoolean pendingRefresh = new AtomicBoolean();
        final AtomicBoolean commentConfigProbeLogged = new AtomicBoolean();
        final AtomicBoolean providerFlowProbeLogged = new AtomicBoolean();
        final AtomicBoolean commentEpisodeModelProbeLogged = new AtomicBoolean();
        final AtomicBoolean fragmentProbeLogged = new AtomicBoolean();
        final AtomicBoolean fragmentDispatcherProbeLogged = new AtomicBoolean();
        final AtomicBoolean dispatcherProbeLogged = new AtomicBoolean();
        final AtomicBoolean initialLoadRequested = new AtomicBoolean();
        final AtomicBoolean mainListViewRequested = new AtomicBoolean();
        final AtomicBoolean readActionProbeLogged = new AtomicBoolean();
        final AtomicBoolean descriptionFetchActionProbeLogged = new AtomicBoolean();
        final AtomicBoolean localDescriptionReplyProbeLogged = new AtomicBoolean();
        final AtomicBoolean descriptionResultProbeLogged = new AtomicBoolean();
        final AtomicBoolean resultActionProbeLogged = new AtomicBoolean();
        final AtomicBoolean reducerStateProbeLogged = new AtomicBoolean();
        final AtomicBoolean blockedActionProbeLogged = new AtomicBoolean();
        final AtomicBoolean mainListEntryProbeLogged = new AtomicBoolean();
        final AtomicBoolean mainListErrorProbeLogged = new AtomicBoolean();
        final AtomicBoolean rendererTabProbeLogged = new AtomicBoolean();
        final AtomicBoolean rendererMainLayerProbeLogged = new AtomicBoolean();
        final AtomicBoolean rendererMainViewProbeLogged = new AtomicBoolean();
        final AtomicBoolean rendererRootListActionProbeLogged = new AtomicBoolean();
        final AtomicBoolean rendererUpdateProbeLogged = new AtomicBoolean();
        final AtomicBoolean rendererUpdateReturnProbeLogged = new AtomicBoolean();
        final AtomicBoolean composerControlsProbeLogged = new AtomicBoolean();
        final AtomicLong episodeStateProbeCount = new AtomicLong();
        volatile String reviewProvider = "";

        CommentRoute(String token, CatalogIdentity identity, long syntheticOid, String query) {
            this.query = query == null ? "" : query;
            this.token = token;
            this.identity = identity;
            this.syntheticOid = syntheticOid;
        }
    }

    private static final class CachedPage {
        final CatalogProviderClient.PublicReviewPage page;
        final long createdAt;

        CachedPage(CatalogProviderClient.PublicReviewPage page, long createdAt) {
            this.page = page;
            this.createdAt = createdAt;
        }
    }
}
