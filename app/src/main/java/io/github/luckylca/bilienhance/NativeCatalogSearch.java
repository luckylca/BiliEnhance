package io.github.luckylca.bilienhance;

import android.app.Application;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.CancellationSignal;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import io.github.luckylca.bilienhance.data.catalog.CatalogModels;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;
import io.github.luckylca.bilienhance.data.media.CatalogCoverProxy;

/** Version-gated, provider-backed category using the official search pager and list. */
final class NativeCatalogSearch {
    private static final String TAG = "BiliCacheFix/NativeCatalogSearch";
    private static final String TARGET_PACKAGE = "tv.danmaku.bili";
    private static final String TARGET_VERSION = "8.98.0";
    private static final long TARGET_VERSION_CODE = 8980200L;
    private static final String ROOT_FRAGMENT =
            "com.bilibili.search2.result.BiliMainSearchResultFragment";
    private static final String ALL_FRAGMENT =
            "com.bilibili.search2.result.all.SearchResultAllFragment";
    private static final String VIEW_MODEL =
            "com.bilibili.search2.result.base.BaseSearchResultViewModel";
    private static final String PAGE_CLASS =
            "com.bilibili.search2.result.pages.BiliMainSearchResultPage";
    private static final String ADAPTER_CLASS = "Jt0.a";
    private static final String MARKER = "io.github.luckylca.bilienhance.extra.THIRD_PARTY_CATALOG";
    private static final String INTERNAL_ROUTE = "bilibili://bilicachefix/subject";

    private static final AtomicBoolean ATTACH_HOOK_INSTALLED = new AtomicBoolean();
    private static final AtomicBoolean VERSION_HOOKS_ATTEMPTED = new AtomicBoolean();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor FETCHERS = new ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(4),
            daemonFactory("BiliCacheFix-CatalogFetch"), new ThreadPoolExecutor.AbortPolicy());
    private static final ThreadPoolExecutor COORDINATOR = new ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(8),
            daemonFactory("BiliCacheFix-CatalogMerge"), new ThreadPoolExecutor.AbortPolicy());
    private static final Map<Object, PageState> STATES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, PageState> LIST_STATES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Set<Object> MARKED_FRAGMENTS =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final ThreadLocal<Boolean> CLEARING_NATIVE_LIST =
            ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static volatile ClassLoader targetClassLoader;

    private NativeCatalogSearch() {}

    static void install(XC_LoadPackage.LoadPackageParam loadPackage) {
        if (!TARGET_PACKAGE.equals(loadPackage.packageName)
                || !TARGET_PACKAGE.equals(loadPackage.processName)
                || !ATTACH_HOOK_INSTALLED.compareAndSet(false, true)) return;
        final ClassLoader classLoader = loadPackage.classLoader;
        try {
            XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Context base = (Context) param.args[0];
                            if (base == null || !TARGET_PACKAGE.equals(base.getPackageName())) return;
                            PackageInfo info = installedInfo(base);
                            long versionCode = info == null ? -1L : info.getLongVersionCode();
                            String versionName = info == null || info.versionName == null
                                    ? "" : info.versionName;
                            if (!TARGET_VERSION.equals(versionName)
                                    || versionCode != TARGET_VERSION_CODE) {
                                XposedBridge.log(TAG + ": disabled incompatibleVersion="
                                        + versionName + "/" + versionCode);
                                return;
                            }
                            installVersionHooks(classLoader);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": attachHookFailed error=" + t.getClass().getSimpleName());
        }
    }

    private static PackageInfo installedInfo(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(TARGET_PACKAGE, 0);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void installVersionHooks(ClassLoader classLoader) {
        if (!VERSION_HOOKS_ATTEMPTED.compareAndSet(false, true)) return;
        targetClassLoader = classLoader;
        try {
            // Install the suppressor and click guard before exposing a tab. If either target
            // is absent, the pager hook is not installed and ordinary search stays untouched.
            if (!NativeCatalogDetail.install(classLoader))
                throw new IllegalStateException("native detail bridge unavailable");
            installAllPageHooks(classLoader);
            installResultClickGuard(classLoader);
            installMarkedPageFragmentHook(classLoader);
            installNativeListPaginationHook(classLoader);
            installPagerHook(classLoader);
            XposedBridge.log(TAG + ": installed version=" + TARGET_VERSION + "/"
                    + TARGET_VERSION_CODE + " providerProcess=module:catalog");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": installAborted categoryNotExposed=true error="
                    + t.getClass().getSimpleName());
        }
    }

    private static void installPagerHook(ClassLoader classLoader) {
        Class<?> callbackClass = XposedHelpers.findClass("Ry0.a", classLoader);
        XposedHelpers.findAndHookMethod(callbackClass, "invoke", Object.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (XposedHelpers.getIntField(param.thisObject, "a") != 3) return;
                            Object root = XposedHelpers.getObjectField(param.thisObject, "b");
                            if (root == null || !ROOT_FRAGMENT.equals(root.getClass().getName())) return;
                            appendCatalogPage(root);
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + ": pageAppendFailed error="
                                    + t.getClass().getSimpleName());
                        }
                    }
                });
    }

    private static void installMarkedPageFragmentHook(ClassLoader classLoader) {
        Class<?> adapterClass = XposedHelpers.findClass(ADAPTER_CLASS, classLoader);
        XposedHelpers.findAndHookMethod(adapterClass, "getItem", int.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object pagesObject = field(param.thisObject, "c");
                            if (!(pagesObject instanceof List)) return;
                            List<?> pages = (List<?>) pagesObject;
                            int position = (Integer) param.args[0];
                            if (position < 0 || position >= pages.size()) return;
                            Bundle extras = (Bundle) field(pages.get(position), "e");
                            Object fragment = param.getResult();
                            if (extras != null && extras.getBoolean(MARKER, false)
                                    && fragment != null) {
                                synchronized (MARKED_FRAGMENTS) {
                                    MARKED_FRAGMENTS.add(fragment);
                                }
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + ": markedFragmentTrackFailed error="
                                    + t.getClass().getSimpleName());
                        }
                    }
                });
    }

    /**
     * The official ViewModel only knows about Bilibili SearchMoss pages. Third-party rows are
     * supplied directly to its native adapter, so its own load-more state never becomes true.
     * Observe RecyclerView scroll dispatch only for the exact list belonging to our marked page.
     */
    private static void installNativeListPaginationHook(ClassLoader classLoader) {
        try {
            Class<?> recyclerView = XposedHelpers.findClass(
                    "androidx.recyclerview.widget.RecyclerView", classLoader);
            XposedHelpers.findAndHookMethod(recyclerView, "dispatchOnScrolled",
                    int.class, int.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            PageState state;
                            synchronized (LIST_STATES) {
                                state = LIST_STATES.get(param.thisObject);
                            }
                            if (state == null || (Integer) param.args[1] <= 0 || state.loading
                                    || !state.loaded || !hasMore(state)) return;
                            try {
                                Object manager = XposedHelpers.callMethod(
                                        param.thisObject, "getLayoutManager");
                                Object adapter = XposedHelpers.callMethod(
                                        param.thisObject, "getAdapter");
                                if (manager == null || adapter == null) return;
                                int last = (Integer) XposedHelpers.callMethod(
                                        manager, "findLastVisibleItemPosition");
                                int count = (Integer) XposedHelpers.callMethod(
                                        adapter, "getItemCount");
                                if (count > 0 && last >= count - 3) {
                                    XposedBridge.log(TAG + ": paginationReachedEnd rows=" + count);
                                    startSearch(state, true);
                                }
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + ": paginationCheckFailed error="
                                        + t.getClass().getSimpleName());
                            }
                        }
                    });
            XposedBridge.log(TAG + ": nativePaginationHookInstalled");
        } catch (Throwable t) {
            // Keep the category usable on this exact client even if RecyclerView internals move;
            // paging remains disabled and the compatibility log makes the limitation visible.
            XposedBridge.log(TAG + ": nativePaginationUnavailable error="
                    + t.getClass().getSimpleName());
        }
    }

    @SuppressWarnings("unchecked")
    private static void appendCatalogPage(Object root) throws Exception {
        Object adapter = field(root, "p");
        Object pageListObject = field(adapter, "c");
        if (!(pageListObject instanceof List)) return;
        List<Object> pages = (List<Object>) pageListObject;
        if (pages.isEmpty()) return;
        for (Object existing : pages) {
            Bundle extras = (Bundle) field(existing, "e");
            if (extras != null && extras.getBoolean(MARKER, false)) return;
        }
        cancelStaleSearchStates();

        Bundle baseExtras = (Bundle) field(pages.get(0), "e");
        String keyword = baseExtras == null ? null : baseExtras.getString("keyword");
        if (keyword == null || keyword.trim().isEmpty() || keyword.length() > 100) return;
        Bundle extras = new Bundle(baseExtras);
        extras.putBoolean(MARKER, true);

        Class<?> pageClass = XposedHelpers.findClass(PAGE_CLASS, root.getClass().getClassLoader());
        Object page = XposedHelpers.newInstance(pageClass);
        setField(page, "a", "第三方番剧");
        setField(page, "b", "bilibili://search-result/all");
        setField(page, "c", 0);
        setField(page, "d", pages.size());
        setField(page, "e", extras);
        setField(page, "f", "third_party_catalog");
        setField(page, "g", Integer.valueOf(0));
        pages.add(page);

        XposedHelpers.callMethod(adapter, "notifyDataSetChanged");
        Object tabStrip = field(root, "n");
        if (tabStrip != null) XposedHelpers.callMethod(tabStrip, "notifyDataSetChanged");
        scrollCatalogTabIntoView(root, pages.size() - 1);
        XposedBridge.log(TAG + ": nativeTabAdded route=official-all sources=2");
    }

    /** Keep the appended official tab reachable when the 8.98.0 tab strip overflows. */
    private static void scrollCatalogTabIntoView(Object root, int position) {
        scrollCatalogTabIntoView(new WeakReference<>(root), position, 0);
    }

    private static void scrollCatalogTabIntoView(WeakReference<Object> rootRef, int position,
                                                  int attempt) {
        View rootView = null;
        try {
            Object root = rootRef.get();
            if (root == null) return;
            Context context = (Context) XposedHelpers.callMethod(root, "getContext");
            rootView = (View) XposedHelpers.callMethod(root, "getView");
            if (context == null || rootView == null) {
                retryCatalogTabScroll(rootRef, rootView, position, attempt);
                return;
            }
            int tabsId = context.getResources().getIdentifier("tabs", "id", TARGET_PACKAGE);
            if (tabsId == 0) {
                retryCatalogTabScroll(rootRef, rootView, position, attempt);
                return;
            }
            View tabsView = rootView.findViewById(tabsId);
            if (!(tabsView instanceof HorizontalScrollView)) {
                retryCatalogTabScroll(rootRef, rootView, position, attempt);
                return;
            }
            HorizontalScrollView tabs = (HorizontalScrollView) tabsView;
            tabs.post(() -> {
                boolean moved = tabs.fullScroll(View.FOCUS_RIGHT);
                XposedBridge.log(TAG + ": nativeTabScrolled position=" + position
                        + " moved=" + moved + " scrollX=" + tabs.getScrollX());
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": nativeTabScrollFailed error="
                    + t.getClass().getSimpleName());
        }
    }

    private static void retryCatalogTabScroll(WeakReference<Object> rootRef, View rootView,
                                               int position, int attempt) {
        if (attempt >= 10) {
            XposedBridge.log(TAG + ": nativeTabScrollSkipped reason=officialTabsUnavailable");
            return;
        }
        Runnable retry = () -> scrollCatalogTabIntoView(rootRef, position, attempt + 1);
        if (rootView != null) rootView.postDelayed(retry, 120L);
        else MAIN.postDelayed(retry, 120L);
    }

    private static void installAllPageHooks(ClassLoader classLoader) {
        Class<?> fragmentClass = XposedHelpers.findClass(ALL_FRAGMENT, classLoader);
        Class<?> viewModelClass = XposedHelpers.findClass(VIEW_MODEL, classLoader);

        XposedHelpers.findAndHookMethod(fragmentClass, "onViewCreated", View.class, Bundle.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        PageState state = stateForMarkedFragment(param.thisObject, true);
                        if (state != null) {
                            hideOfficialFacets(state);
                            startSearch(state, false);
                        }
                    }
                });

        XposedHelpers.findAndHookMethod(fragmentClass, "loadData", boolean.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        PageState state = stateForMarkedFragment(param.thisObject, true);
                        if (state == null) return;
                        XposedBridge.log(TAG + ": nativeLoadRequest more=" + param.args[0]
                                + " loaded=" + state.loaded + " hasMore=" + hasMore(state));
                        if (state.invalidKeyword) {
                            param.setResult(null);
                            return;
                        }
                        if (Boolean.TRUE.equals(param.args[0])) {
                            if (state.loaded && hasMore(state) && !state.loading)
                                startSearch(state, true);
                        } else if (!state.loading) {
                            startSearch(state, false);
                        }
                        param.setResult(null);
                    }
                });

        XposedHelpers.findAndHookMethod(fragmentClass, "vf", List.class, viewModelClass,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (Boolean.TRUE.equals(CLEARING_NATIVE_LIST.get())) return;
                        PageState state = stateForMarkedFragment(param.thisObject, true);
                        if (state != null) param.args[0] = state.rows;
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (Boolean.TRUE.equals(CLEARING_NATIVE_LIST.get())) return;
                        PageState state = stateForMarkedFragment(param.thisObject, false);
                        if (state != null) hideOfficialFacets(state);
                    }
                });
    }

    /** The official all-search facet chips describe Bilibili's result set, not third-party rows. */
    private static void hideOfficialFacets(PageState state) {
        Object fragment = state.fragment.get();
        if (fragment == null) return;
        try {
            Object raw = XposedHelpers.getObjectField(fragment, "K");
            if (!(raw instanceof View)) return;
            View facets = (View) raw;
            if (facets.getVisibility() == View.GONE) return;
            facets.setVisibility(View.GONE);
            View parent = facets.getParent() instanceof View ? (View) facets.getParent() : null;
            if (parent != null) parent.requestLayout();
            if (!state.facetsHidden) {
                state.facetsHidden = true;
                XposedBridge.log(TAG + ": officialFacetsHidden");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": officialFacetHideFailed error="
                    + t.getClass().getSimpleName());
        }
    }

    private static void installResultClickGuard(ClassLoader classLoader) {
        Class<?> routerHelper = XposedHelpers.findClass("Ns0.e", classLoader);
        XposedHelpers.findAndHookMethod(routerHelper, "g", routerHelper,
                Context.class, String.class, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        String value = (String) param.args[2];
                        if (value == null) return;
                        Uri route = Uri.parse(value);
                        if (!"bilibili".equals(route.getScheme())
                                || !"bilicachefix".equals(route.getHost())) return;
                        param.setResult(null);
                        Context context = (Context) param.args[1];
                        boolean opened = context != null && NativeCatalogDetail.openFromRoute(
                                context, route.getQueryParameter("identity"),
                                route.getQueryParameter("source_query"),
                                route.getQueryParameter("source_name"),
                                route.getQueryParameter("source_title"));
                        if (!opened && context != null) {
                            Toast.makeText(context,
                                    "第三方详情暂不可用，未调用 B 站番剧接口",
                                    Toast.LENGTH_SHORT).show();
                        }
                        XposedBridge.log(TAG + (opened
                                ? ": thirdPartyNativeDetailOpened"
                                : ": thirdPartyClickSafelyStopped"));
                    }
                });
    }

    private static PageState stateForMarkedFragment(Object fragment, boolean create) {
        boolean marked = false;
        synchronized (MARKED_FRAGMENTS) {
            marked = MARKED_FRAGMENTS.contains(fragment);
        }
        try {
            Bundle args = (Bundle) XposedHelpers.callMethod(fragment, "getArguments");
            Bundle extras = args == null ? null : args.getBundle("default_extra_bundle");
            marked |= extras != null && extras.getBoolean(MARKER, false);
        } catch (Throwable ignored) {
            // The adapter identity above remains an independent marker path.
        }
        if (!marked) return null;

        String keyword = "";
        try {
            Bundle args = (Bundle) XposedHelpers.callMethod(fragment, "getArguments");
            Bundle extras = args == null ? null : args.getBundle("default_extra_bundle");
            keyword = extras == null ? "" : extras.getString("keyword", "").trim();
        } catch (Throwable ignored) {
            // A marked page with no keyword is still suppressed below.
        }
        synchronized (STATES) {
            PageState state = STATES.get(fragment);
            if (state == null && create) {
                boolean invalid = keyword.isEmpty() || keyword.length() > 100;
                state = new PageState(fragment, keyword, invalid);
                STATES.put(fragment, state);
            }
            return state;
        }
    }

    private static void cancelStaleSearchStates() {
        synchronized (STATES) {
            for (PageState state : STATES.values()) state.invalidate();
            STATES.clear();
        }
        synchronized (MARKED_FRAGMENTS) { MARKED_FRAGMENTS.clear(); }
        synchronized (LIST_STATES) { LIST_STATES.clear(); }
    }

    private static void startSearch(PageState state, boolean loadMore) {
        if (state.loading || state.invalidKeyword || (loadMore && !hasMore(state))) return;
        Object fragment = state.fragment.get();
        if (fragment == null) return;
        Context context;
        try {
            context = (Context) XposedHelpers.callMethod(fragment, "getContext");
        } catch (Throwable t) {
            return;
        }
        if (context == null) return;

        if (!loadMore) {
            state.cancelActiveRequests();
            state.subjects.clear();
            state.identities.clear();
            state.animekoOffset = 0;
            state.animekoHasMore = true;
            state.loaded = false;
            state.rows.clear();
        }

        state.loading = true;
        long token = ++state.generation;
        int offset = state.animekoOffset;
        CancellationSignal signal = new CancellationSignal();
        state.activeSignal = signal;
        Context appContext = context.getApplicationContext();
        try {
            // Match the upstream HTTP request budget. A 25s UI deadline cancelled a
            // valid 30s source request (or its one retry) before it could return.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(300);
            Future<SourceResult> future = FETCHERS.submit(() ->
                    fetch(appContext, state.keyword, offset, signal));
            COORDINATOR.execute(() -> {
                SourceResult result = collect(future, deadline, signal);
                MAIN.post(() -> applyResult(state, token, result));
            });
        } catch (RejectedExecutionException busy) {
            state.cancelActiveRequests();
            state.loading = false;
            showToast(fragment, "第三方目录繁忙，请稍后重试");
            XposedBridge.log(TAG + ": searchRejected");
        }
    }

    private static SourceResult fetch(Context context, String keyword, int offset,
                                      CancellationSignal signal) {
        try {
            return new SourceResult(CatalogProviderClient.search(
                    context, "animeko", keyword, offset, signal), null);
        } catch (io.github.luckylca.bilienhance.data.catalog.AnimekoCatalogSource.CatalogHttpException error) {
            return new SourceResult(null, "HTTP_" + error.statusCode);
        } catch (CatalogProviderClient.SearchUnavailableException error) {
            String reason = error.reason;
            if (error.getCause() != null)
                reason += "->" + error.getCause().getClass().getSimpleName();
            return new SourceResult(null, reason);
        } catch (Exception error) {
            return new SourceResult(null, error.getClass().getSimpleName());
        }
    }

    private static SourceResult collect(Future<SourceResult> future,
                                        long deadlineNanos, CancellationSignal signal) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
            if (signal != null) signal.cancel();
            future.cancel(true);
            return new SourceResult(null, "Timeout");
        }
        try {
            return future.get(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (signal != null) signal.cancel();
            future.cancel(true);
            return new SourceResult(null, "Interrupted");
        } catch (ExecutionException | java.util.concurrent.TimeoutException e) {
            if (signal != null) signal.cancel();
            future.cancel(true);
            return new SourceResult(null, e.getClass().getSimpleName());
        } catch (CancellationException e) {
            if (signal != null) signal.cancel();
            return new SourceResult(null, "Cancelled");
        }
    }

    private static void applyResult(PageState state, long token, SourceResult result) {
        if (state.generation != token) return;
        state.activeSignal = null;
        state.loading = false;
        if (result.page == null) {
            if (result.error != null && result.error.startsWith("provider_unavailable")
                    && bootstrapCatalog(state, token)) return;
            if (!state.loaded) clearNativeList(state);
            showToast(state.fragment.get(), searchFailureMessage(result.error));
            XposedBridge.log(TAG + ": searchFailed provider=animeko error=" + result.error);
            return;
        }

        state.loaded = true;
        state.animekoHasMore = result.page.hasMore;
        state.animekoOffset = result.page.nextOffset();
        int appended = 0;
        for (CatalogModels.Subject subject : result.page.items) {
            if ("animeko".equals(subject.identity.provider) && "subject".equals(subject.identity.kind)
                    && state.identities.add(subject.identity.key)) {
                state.subjects.add(subject);
                appended++;
            }
        }
        state.rows = buildRows(state.subjects, state.keyword);
        if (state.rows.isEmpty()) clearNativeList(state);
        else render(state);
        XposedBridge.log(TAG + ": workSearchComplete provider=animeko appended=" + appended
                + " rows=" + state.rows.size() + " hasMore=" + hasMore(state));
    }

    /** Retry a cold bind once, only while the user is actually on this marked search page. */
    private static boolean bootstrapCatalog(PageState state, long token) {
        if (state.bootstrapAttempted) return false;
        Object fragment = state.fragment.get();
        if (fragment == null) return false;
        try {
            if (!Boolean.TRUE.equals(XposedHelpers.callMethod(fragment, "isVisible"))) return false;
            if (!Boolean.TRUE.equals(XposedHelpers.callMethod(fragment, "isResumed"))) return false;
            if (!Boolean.TRUE.equals(XposedHelpers.callMethod(fragment, "getUserVisibleHint"))) return false;
            android.app.Activity activity = (android.app.Activity) XposedHelpers.callMethod(fragment, "getActivity");
            if (activity == null || activity.isFinishing() || activity.isDestroyed()
                    || !activity.hasWindowFocus()) return false;
            state.bootstrapAttempted = true;
            android.content.Intent intent = new android.content.Intent();
            intent.setClassName("io.github.luckylca.bilienhance",
                    "io.github.luckylca.bilienhance.CatalogBootstrapActivity");
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION);
            activity.startActivityForResult(intent, 0x7bce);
            state.loading = true;
            MAIN.postDelayed(() -> {
                if (state.generation != token || state.fragment.get() == null) return;
                state.loading = false;
                startSearch(state, false);
            }, 500L);
            XposedBridge.log(TAG + ": catalogBootstrapStarted retry=once");
            return true;
        } catch (Throwable unavailable) {
            XposedBridge.log(TAG + ": catalogBootstrapUnavailable type="
                    + unavailable.getClass().getSimpleName());
            return false;
        }
    }

    private static String searchFailureMessage(String error) {
        if (error.startsWith("provider_unavailable"))
            return "无法连接第三方目录，请打开 BiliEnhance，再返回重试";
        if (error.contains("Timeout"))
            return "Animeko 目录请求超时，请重试";
        if (error.contains("UnknownHostException") || error.contains("ConnectException")
                || error.contains("NoRouteToHostException") || error.contains("SSL"))
            return "无法连接 Animeko 目录，请检查网络后重试";
        if (error.startsWith("HTTP_"))
            return "Animeko 目录返回 HTTP " + error.substring(5) + "，请稍后重试";
        return "第三方目录请求失败，请稍后重试";
    }

    private static ArrayList<Object> buildRows(List<CatalogModels.Subject> subjects,
                                               String searchQuery) {
        ArrayList<Object> rows = new ArrayList<>(subjects.size());
        ClassLoader classLoader = targetClassLoader;
        if (classLoader == null) return rows;
        for (CatalogModels.Subject subject : subjects) {
            try {
                Class<?> itemClass = XposedHelpers.findClass(
                        "com.bilibili.search2.api.SearchBangumiItem", classLoader);
                Object item = XposedHelpers.newInstance(itemClass);
                String cardType = "bangumi_p";
                XposedHelpers.callMethod(item, "setCardType", cardType);
                // SearchBangumiItem's no-arg constructor leaves the inherited L90.c viewType
                // at 0. The native adapter dispatches holders by this integer, which is the
                // card_type hash (the adapter registry uses the same String.hashCode mapping).
                XposedHelpers.setIntField(item, "viewType", cardType.hashCode());
                XposedHelpers.callMethod(item, "setTitle", subject.title);
                XposedHelpers.callMethod(item, "setCover", safeHttpsUrl(subject.coverUrl));
                XposedHelpers.callMethod(item, "setViewContent", subject.summary);
                String route = INTERNAL_ROUTE + "?identity=" + Uri.encode(subject.identity.key)
                        + "&source_query=" + Uri.encode(searchQuery);
                XposedHelpers.callMethod(item, "setUri", route);
                // No Bilibili season, episode, aid, or cid fields are populated.
                rows.add(item);
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": nativeCardBuildFailed error="
                        + t.getClass().getSimpleName());
            }
        }
        return rows;
    }

    /**
     * Resolve the artwork URL handed to the native search card.
     *
     * <p>Source covers arrive as opaque loopback proxy URLs; a plain https URL is only used when
     * the proxy could not be created, so the native loader still has a chance to render something.
     * A missing URL is reported instead of silently producing a blank card.
     */
    private static String safeHttpsUrl(String raw) {
        String resolved = CatalogCoverProxy.displayUrl(raw);
        if (resolved == null) {
            if (raw != null && !raw.isEmpty()) {
                XposedBridge.log(TAG + ": searchCoverState state=NO_USABLE_URL");
            }
            return null;
        }
        return resolved;
    }

    private static void clearNativeList(PageState state) {
        Object fragment = state.fragment.get();
        if (fragment == null) return;
        try {
            Object viewModel = XposedHelpers.callMethod(fragment, "nf");
            if (viewModel == null) {
                XposedBridge.log(TAG + ": nativeListClearDeferred reason=noViewModel");
                return;
            }
            CLEARING_NATIVE_LIST.set(Boolean.TRUE);
            // SearchResultAllFragment.vf(List, BaseSearchResultViewModel) forwards the supplied
            // list into the native adapter. Passing null throws before the empty third-party
            // state can replace the previous page, so always use a real empty List here.
            XposedHelpers.callMethod(fragment, "vf", Collections.emptyList(), viewModel);
            XposedBridge.log(TAG + ": nativeListCleared");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": nativeListClearFailed error="
                    + t.getClass().getSimpleName());
        } finally {
            CLEARING_NATIVE_LIST.remove();
        }
    }

    private static void render(PageState state) {
        Object fragment = state.fragment.get();
        if (fragment == null) {
            XposedBridge.log(TAG + ": nativeListRenderSkipped reason=fragmentGone");
            return;
        }
        try {
            boolean added = Boolean.TRUE.equals(XposedHelpers.callMethod(fragment, "isAdded"));
            Object view = XposedHelpers.callMethod(fragment, "getView");
            Object viewModel = XposedHelpers.callMethod(fragment, "nf");
            if (!added || view == null || viewModel == null) {
                if (state.renderAttempts < 8) {
                    state.renderAttempts++;
                    XposedBridge.log(TAG + ": nativeListRenderDeferred attempt="
                            + state.renderAttempts + " added=" + added + " hasView="
                            + (view != null) + " hasViewModel=" + (viewModel != null));
                    MAIN.postDelayed(() -> render(state), 300L);
                } else {
                    XposedBridge.log(TAG + ": nativeListRenderAbandoned reason=lifecycleUnavailable");
                }
                return;
            }
            XposedHelpers.callMethod(fragment, "vf", state.rows, viewModel);
            Object list = XposedHelpers.getObjectField(fragment, "h");
            if (list != null) {
                synchronized (LIST_STATES) {
                    LIST_STATES.put(list, state);
                }
            }
            state.renderAttempts = 0;
            XposedBridge.log(TAG + ": nativeListRendered rows=" + state.rows.size());
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": nativeListRenderFailed error="
                    + t.getClass().getSimpleName());
        }
    }

    private static boolean hasMore(PageState state) {
        return state.animekoHasMore;
    }

    private static void showToast(Object fragment, String message) {
        if (fragment == null) return;
        try {
            Context context = (Context) XposedHelpers.callMethod(fragment, "getContext");
            if (context != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
            // The Fragment can detach while a provider request is completing.
        }
    }

    private static ThreadFactory daemonFactory(String prefix) {
        return new ThreadFactory() {
            private int index;
            @Override public synchronized Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, prefix + "-" + (++index));
                thread.setDaemon(true);
                return thread;
            }
        };
    }

    private static Object field(Object target, String name) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setField(Object target, String name, Object value)
            throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void setField(Object target, String name, int value)
            throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.setInt(target, value);
    }

    private static final class PageState {
        final WeakReference<Object> fragment;
        final String keyword;
        final boolean invalidKeyword;
        final List<CatalogModels.Subject> subjects = new ArrayList<>();
        final Set<String> identities = new HashSet<>();
        ArrayList<Object> rows = new ArrayList<>();
        CancellationSignal activeSignal;
        int animekoOffset;
        long generation;
        boolean animekoHasMore = true;
        boolean loading;
        boolean loaded;
        boolean facetsHidden;
        boolean bootstrapAttempted;
        int renderAttempts;

        PageState(Object fragment, String keyword, boolean invalidKeyword) {
            this.fragment = new WeakReference<>(fragment);
            this.keyword = keyword;
            this.invalidKeyword = invalidKeyword;
        }

        void cancelActiveRequests() {
            CancellationSignal signal = activeSignal;
            activeSignal = null;
            if (signal != null) signal.cancel();
        }

        void invalidate() {
            generation++;
            loading = false;
            cancelActiveRequests();
        }
    }

    private static final class SourceResult {
        final CatalogModels.Page<CatalogModels.Subject> page;
        final String error;

        SourceResult(CatalogModels.Page<CatalogModels.Subject> page, String error) {
            this.page = page;
            this.error = error;
        }
    }
}
