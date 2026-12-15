package io.github.luckylca.bilienhance.data.media;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.Process;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONException;
import org.json.JSONTokener;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Resolves a built-in selector source's media request in a hidden, credential-free WebView.
 * The WebView is used only in the module's isolated catalog process to inspect a source page;
 * returned media is still passed to the official Bilibili player by the caller.
 */
final class AnimekoSelectorWebViewResolver {
    private static final long EXTRACTION_TIMEOUT_MS = 8_000L;
    private static final int MAX_NESTED_PAGES = 3;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean DATA_DIRECTORY_CONFIGURED = new AtomicBoolean();

    private AnimekoSelectorWebViewResolver() {}

    static Resolution resolve(Context context, String pageUrl, JSONObject matchConfig,
            String userAgent, long timeoutMs, CancellationSignal cancellationSignal) throws IOException {
        if (context == null || Looper.myLooper() == Looper.getMainLooper())
            throw new IOException("selector WebView requires an isolated worker thread");
        requireCatalogProcess(context);
        if (cancellationSignal != null && cancellationSignal.isCanceled())
            throw new IOException("selector WebView request cancelled");

        String videoRegex = matchConfig == null ? "" : matchConfig.optString("matchVideoUrl", "");
        String nestedRegex = matchConfig == null || !matchConfig.optBoolean("enableNestedUrl", true)
                ? "" : matchConfig.optString("matchNestedUrl", "");
        Pattern videoPattern = compile(videoRegex);
        Pattern nestedPattern = compile(nestedRegex);
        if (videoPattern == null) return Resolution.empty();

        URL initial = AnimekoWebSelectorAdapter.sourceUrl(pageUrl);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<String> foundUrl = new AtomicReference<>("");
        AtomicReference<WebView> webViewRef = new AtomicReference<>();
        AtomicBoolean disposed = new AtomicBoolean();
        AtomicBoolean webViewCreated = new AtomicBoolean();
        AtomicBoolean loadFailed = new AtomicBoolean();
        AtomicInteger pageLoads = new AtomicInteger();
        AtomicInteger requestCount = new AtomicInteger();
        AtomicInteger blockedRequests = new AtomicInteger();
        AtomicInteger nestedLoads = new AtomicInteger();
        Set<String> loadedPages = Collections.synchronizedSet(new LinkedHashSet<>());
        long startedAt = SystemClock.elapsedRealtime();

        Runnable cleanup = () -> {
            WebView webView = webViewRef.getAndSet(null);
            if (webView == null || !disposed.compareAndSet(false, true)) return;
            try { webView.stopLoading(); } catch (RuntimeException ignored) { }
            try { webView.setWebViewClient(null); } catch (RuntimeException ignored) { }
            try { webView.removeAllViews(); } catch (RuntimeException ignored) { }
            try { webView.destroy(); } catch (RuntimeException ignored) { }
        };

        if (cancellationSignal != null) {
            cancellationSignal.setOnCancelListener(() -> {
                completed.countDown();
                MAIN.post(cleanup);
            });
        }
        try {
            loadedPages.add(initial.toExternalForm());
            if (!MAIN.post(() -> createAndLoad(context.getApplicationContext(), initial,
                    matchConfig, userAgent, videoPattern, nestedPattern, loadedPages,
                    foundUrl, webViewRef, completed, cleanup, webViewCreated, loadFailed,
                    pageLoads, requestCount, blockedRequests, nestedLoads)))
                throw new IOException("selector WebView main looper is unavailable");
            long remaining = Math.max(1L, timeoutMs
                    - (SystemClock.elapsedRealtime() - startedAt));
            boolean completedInTime;
            try {
                completedInTime = completed.await(remaining, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("selector WebView request interrupted", interrupted);
            }
            if (cancellationSignal != null && cancellationSignal.isCanceled())
                throw new IOException("selector WebView request cancelled");
            String mediaUrl = foundUrl.get();
            return new Resolution(mediaUrl, !completedInTime, webViewCreated.get(),
                    loadFailed.get(), pageLoads.get(), requestCount.get(),
                    blockedRequests.get(), nestedLoads.get(),
                    capturePageCookies(mediaUrl));
        } finally {
            if (cancellationSignal != null)
                cancellationSignal.setOnCancelListener(null);
            completed.countDown();
            MAIN.post(cleanup);
        }
    }

    /**
     * Reads only the Animeko-configured episode selectors after the page DOM has rendered.
     * The isolated catalog process owns this WebView; no bridge or page content is exposed to
     * Bilibili. The returned JSON contains bounded episode labels and hrefs only.
     */
    static EpisodeDom inspectEpisodeDom(Context context, String pageUrl,
            JSONObject searchConfig, String userAgent, String script,
            CancellationSignal cancellationSignal) throws IOException {
        if (context == null || Looper.myLooper() == Looper.getMainLooper())
            throw new IOException("selector WebView requires an isolated worker thread");
        requireCatalogProcess(context);
        if (script == null || script.length() > 16_384)
            throw new IOException("selector episode script exceeds bound");
        if (cancellationSignal != null && cancellationSignal.isCanceled())
            throw new IOException("selector WebView request cancelled");

        URL initial = AnimekoWebSelectorAdapter.sourceUrl(pageUrl);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<String> rowsJson = new AtomicReference<>("");
        AtomicReference<WebView> webViewRef = new AtomicReference<>();
        AtomicBoolean disposed = new AtomicBoolean();
        AtomicBoolean webViewCreated = new AtomicBoolean();
        AtomicBoolean loadFailed = new AtomicBoolean();
        AtomicBoolean inspectionStarted = new AtomicBoolean();
        AtomicReference<String> failureType = new AtomicReference<>("");
        AtomicReference<String> failureStage = new AtomicReference<>("queued");
        AtomicInteger pageLoads = new AtomicInteger();
        AtomicInteger requestCount = new AtomicInteger();
        AtomicInteger blockedRequests = new AtomicInteger();
        long startedAt = SystemClock.elapsedRealtime();

        Runnable cleanup = () -> {
            WebView webView = webViewRef.getAndSet(null);
            if (webView == null || !disposed.compareAndSet(false, true)) return;
            try { webView.stopLoading(); } catch (RuntimeException ignored) { }
            try { webView.setWebViewClient(null); } catch (RuntimeException ignored) { }
            try { webView.removeAllViews(); } catch (RuntimeException ignored) { }
            try { webView.destroy(); } catch (RuntimeException ignored) { }
        };

        if (cancellationSignal != null) {
            cancellationSignal.setOnCancelListener(() -> {
                completed.countDown();
                MAIN.post(cleanup);
            });
        }
        try {
            if (!MAIN.post(() -> {
                if (completed.getCount() == 0L) return;
                try {
                    failureStage.set("configure_data_directory");
                    configureDataDirectory();
                    failureStage.set("construct_webview");
                    WebView webView = new WebView(context.getApplicationContext());
                    webViewRef.set(webView);
                    webViewCreated.set(true);
                    failureStage.set("get_settings");
                    WebSettings settings = webView.getSettings();
                    failureStage.set("apply_settings");
                    settings.setJavaScriptEnabled(true);
                    settings.setDomStorageEnabled(true);
                    settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
                    settings.setAllowFileAccess(false);
                    settings.setAllowContentAccess(false);
                    settings.setJavaScriptCanOpenWindowsAutomatically(false);
                    settings.setSupportMultipleWindows(false);
                    if (userAgent != null && !userAgent.trim().isEmpty())
                        settings.setUserAgentString(userAgent.trim());
                    failureStage.set("get_cookie_manager");
                    CookieManager cookies = CookieManager.getInstance();
                    cookies.setAcceptCookie(true);
                    cookies.setAcceptThirdPartyCookies(webView, false);
                    JSONObject match = searchConfig == null ? null
                            : searchConfig.optJSONObject("matchVideo");
                    failureStage.set("set_source_cookies");
                    setSourcePreferenceCookies(cookies, initial.toExternalForm(), match);

                    failureStage.set("install_webview_client");
                    webView.setWebViewClient(new WebViewClient() {
                        @Override public WebResourceResponse shouldInterceptRequest(WebView view,
                                WebResourceRequest request) {
                            requestCount.incrementAndGet();
                            URI uri;
                            try {
                                uri = request == null || request.getUrl() == null ? null
                                        : URI.create(request.getUrl().toString());
                            } catch (RuntimeException malformed) {
                                blockedRequests.incrementAndGet();
                                return emptyResponse(403);
                            }
                            if (uri == null || !isSupportedRequest(uri)) {
                                blockedRequests.incrementAndGet();
                                return emptyResponse(403);
                            }
                            return null;
                        }

                        @Override public boolean shouldOverrideUrlLoading(WebView view,
                                WebResourceRequest request) {
                            requestCount.incrementAndGet();
                            if (request == null || request.getUrl() == null) {
                                blockedRequests.incrementAndGet();
                                return true;
                            }
                            URI uri;
                            try { uri = URI.create(request.getUrl().toString()); }
                            catch (RuntimeException invalid) {
                                blockedRequests.incrementAndGet();
                                return true;
                            }
                            if (!isSupportedRequest(uri)) {
                                blockedRequests.incrementAndGet();
                                return true;
                            }
                            return false;
                        }

                        @Override public void onPageStarted(WebView view, String url,
                                android.graphics.Bitmap favicon) {
                            pageLoads.incrementAndGet();
                        }

                        @Override public void onPageFinished(WebView view, String url) {
                            if (completed.getCount() == 0L
                                    || !inspectionStarted.compareAndSet(false, true)) return;
                            try {
                                failureStage.set("evaluate_javascript");
                                view.evaluateJavascript(script, value -> {
                                    try {
                                        Object decoded = new JSONTokener(value == null ? "null" : value)
                                                .nextValue();
                                        rowsJson.set(decoded instanceof String
                                                ? (String) decoded : "");
                                    } catch (JSONException ignored) { }
                                    completed.countDown();
                                    MAIN.post(cleanup);
                                });
                            } catch (RuntimeException failed) {
                                loadFailed.set(true);
                                failureType.compareAndSet("", failed.getClass().getSimpleName());
                                failureStage.compareAndSet("evaluate_javascript",
                                        "evaluate_javascript_callback");
                                completed.countDown();
                                cleanup.run();
                            }
                        }
                    });
                    failureStage.set("load_url");
                    webView.loadUrl(initial.toExternalForm());
                } catch (RuntimeException failure) {
                    loadFailed.set(true);
                    failureType.compareAndSet("", failure.getClass().getSimpleName());
                    failureStage.compareAndSet("queued", "unknown");
                    completed.countDown();
                    cleanup.run();
                }
            })) throw new IOException("selector WebView main looper is unavailable");

            long remaining = Math.max(1L, EXTRACTION_TIMEOUT_MS
                    - (SystemClock.elapsedRealtime() - startedAt));
            boolean completedInTime;
            try {
                completedInTime = completed.await(remaining, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("selector WebView request interrupted", interrupted);
            }
            if (cancellationSignal != null && cancellationSignal.isCanceled())
                throw new IOException("selector WebView request cancelled");
            return new EpisodeDom(rowsJson.get(), !completedInTime, webViewCreated.get(),
                    loadFailed.get(), failureType.get(), failureStage.get(), pageLoads.get(),
                    requestCount.get(),
                    blockedRequests.get());
        } finally {
            if (cancellationSignal != null)
                cancellationSignal.setOnCancelListener(null);
            completed.countDown();
            MAIN.post(cleanup);
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private static void createAndLoad(Context context, URL initial, JSONObject matchConfig,
            String userAgent, Pattern videoPattern, Pattern nestedPattern,
            Set<String> loadedPages, AtomicReference<String> foundUrl,
            AtomicReference<WebView> webViewRef, CountDownLatch completed, Runnable cleanup,
            AtomicBoolean webViewCreated, AtomicBoolean loadFailed,
            AtomicInteger pageLoads, AtomicInteger requestCount,
            AtomicInteger blockedRequests, AtomicInteger nestedLoads) {
        if (completed.getCount() == 0L) return;
        try {
            configureDataDirectory();
            WebView webView = new WebView(context);
            webViewRef.set(webView);
            webViewCreated.set(true);
            WebSettings settings = webView.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setJavaScriptCanOpenWindowsAutomatically(false);
            settings.setSupportMultipleWindows(false);
            if (userAgent != null && !userAgent.trim().isEmpty())
                settings.setUserAgentString(userAgent.trim());

            CookieManager cookies = CookieManager.getInstance();
            cookies.setAcceptCookie(true);
            cookies.setAcceptThirdPartyCookies(webView, false);
            setSourcePreferenceCookies(cookies, initial.toExternalForm(), matchConfig);

            webView.setWebViewClient(new WebViewClient() {
                private boolean capture(String address, String callback) {
                    if (completed.getCount() == 0L) return false;
                    String candidate = AnimekoWebSelectorAdapter.matchingMediaUrl(address, videoPattern);
                    if (candidate.isEmpty())
                        return false;
                    if (foundUrl.compareAndSet("", candidate)) {
                        android.util.Log.i("BiliCacheFixAnimekoSource",
                                "selectorMediaCaptured callback=" + callback);
                        completed.countDown();
                        MAIN.post(cleanup);
                    }
                    return true;
                }

                @Override public void onLoadResource(WebView view, String address) {
                    // Android also reports media and redirected resources through this callback.
                    try {
                        if (address != null && isSupportedRequest(URI.create(address))
                                && capture(address, "load_resource")) return;
                    } catch (IllegalArgumentException malformed) {
                        return;
                    }
                    super.onLoadResource(view, address);
                }

                @Override public WebResourceResponse shouldInterceptRequest(WebView view,
                        WebResourceRequest request) {
                    requestCount.incrementAndGet();
                    URI uri;
                    try {
                        uri = request == null || request.getUrl() == null ? null
                                : URI.create(request.getUrl().toString());
                    } catch (RuntimeException malformed) {
                        blockedRequests.incrementAndGet();
                        return emptyResponse(403);
                    }
                    if (uri == null || !isSupportedRequest(uri)) {
                        blockedRequests.incrementAndGet();
                        return emptyResponse(403);
                    }
                    String address = uri.toString();
                    if (capture(address, "intercept")) return emptyResponse(204);
                    scheduleNestedPage(view, address, nestedPattern, loadedPages,
                            completed, MAX_NESTED_PAGES, nestedLoads);
                    return null;
                }

                @Override public boolean shouldOverrideUrlLoading(WebView view,
                        WebResourceRequest request) {
                    requestCount.incrementAndGet();
                    if (request == null || request.getUrl() == null) {
                        blockedRequests.incrementAndGet();
                        return true;
                    }
                    URI uri;
                    try { uri = URI.create(request.getUrl().toString()); }
                    catch (RuntimeException invalid) {
                        blockedRequests.incrementAndGet();
                        return true;
                    }
                    if (!isSupportedRequest(uri)) {
                        blockedRequests.incrementAndGet();
                        return true;
                    }
                    if (capture(uri.toString(), "navigation")) return true;
                    scheduleNestedPage(view, uri.toString(), nestedPattern, loadedPages,
                            completed, MAX_NESTED_PAGES, nestedLoads);
                    return false;
                }

                @Override public void onPageStarted(WebView view, String url,
                        android.graphics.Bitmap favicon) {
                    pageLoads.incrementAndGet();
                }
            });
            webView.loadUrl(initial.toExternalForm());
        } catch (RuntimeException failure) {
            loadFailed.set(true);
            completed.countDown();
            cleanup.run();
        }
    }

    private static void scheduleNestedPage(WebView webView, String url, Pattern nestedPattern,
            Set<String> loadedPages, CountDownLatch completed, int maxPages,
            AtomicInteger nestedLoads) {
        if (nestedPattern == null || completed.getCount() == 0L
                || !nestedPattern.matcher(url).find()) return;
        synchronized (loadedPages) {
            if (loadedPages.size() >= maxPages + 1 || !loadedPages.add(url)) return;
        }
        nestedLoads.incrementAndGet();
        MAIN.post(() -> {
            if (completed.getCount() == 0L || webView.getHandler() == null) return;
            try { webView.loadUrl(url); } catch (RuntimeException ignored) { }
        });
    }

    private static WebResourceResponse emptyResponse(int status) {
        return new WebResourceResponse("text/plain", "UTF-8", status,
                status == 204 ? "No Content" : "Blocked", Collections.emptyMap(),
                new ByteArrayInputStream(new byte[0]));
    }

    private static boolean isSupportedRequest(URI uri) {
        if (uri == null || uri.getHost() == null || uri.getHost().isEmpty()) return false;
        String scheme = uri.getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    private static Pattern compile(String regex) {
        if (regex == null || regex.isEmpty() || "$^".equals(regex)) return null;
        if (regex.length() > 2048) return null;
        try { return Pattern.compile(regex, Pattern.CASE_INSENSITIVE); }
        catch (RuntimeException invalid) { return null; }
    }

    private static void configureDataDirectory() {
        if (Build.VERSION.SDK_INT < 28 || DATA_DIRECTORY_CONFIGURED.get()) return;
        synchronized (DATA_DIRECTORY_CONFIGURED) {
            if (DATA_DIRECTORY_CONFIGURED.get()) return;
            try { WebView.setDataDirectorySuffix("catalog-sources"); }
            catch (IllegalStateException alreadyConfigured) { }
            DATA_DIRECTORY_CONFIGURED.set(true);
        }
    }

    static void requireCatalogProcess(Context context) throws IOException {
        String currentProcess = "";
        if (Build.VERSION.SDK_INT >= 28) {
            currentProcess = Application.getProcessName();
        } else {
            Object service = context.getSystemService(Context.ACTIVITY_SERVICE);
            if (service instanceof ActivityManager) {
                for (ActivityManager.RunningAppProcessInfo process
                        : ((ActivityManager) service).getRunningAppProcesses()) {
                    if (process.pid == Process.myPid()) {
                        currentProcess = process.processName;
                        break;
                    }
                }
            }
        }
        String expected = context.getPackageName() + ":catalog";
        if (!expected.equals(currentProcess))
            throw new IOException("selector WebView restricted to catalog process");
    }

    private static void setSourcePreferenceCookies(CookieManager manager, String pageUrl,
            JSONObject matchConfig) {
        String configured = matchConfig == null ? "" : matchConfig.optString("cookies", "");
        if (configured.length() > 4096) return;
        for (String cookie : configured.split("\\R")) {
            String value = cookie.trim();
            if (value.isEmpty() || value.length() > 512 || value.indexOf('\n') >= 0
                    || value.indexOf('\r') >= 0) continue;
            try { manager.setCookie(pageUrl, value); } catch (RuntimeException ignored) { }
        }
        if (Build.VERSION.SDK_INT >= 21) {
            try { manager.flush(); } catch (RuntimeException ignored) { }
        }
    }

    /**
     * The site's own cookies for the media URL. A player page usually sets a session or
     * anti-hotlink cookie through JavaScript, and a later fetch that omits it is answered with
     * 403 even though the URL itself is correct.
     */
    private static String capturePageCookies(String mediaUrl) {
        if (mediaUrl == null || mediaUrl.isEmpty()) return "";
        try {
            String cookies = CookieManager.getInstance().getCookie(mediaUrl);
            return MediaRequestHeaders.safeCookieHeader(cookies);
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    static final class Resolution {
        final String url;
        final boolean timedOut;
        final boolean webViewCreated;
        final boolean failed;
        final int pageLoads;
        final int requestCount;
        final int blockedRequests;
        final int nestedLoads;
        final String cookie;

        Resolution(String url, boolean timedOut, boolean webViewCreated, boolean failed,
                int pageLoads, int requestCount, int blockedRequests, int nestedLoads,
                String cookie) {
            this.cookie = cookie == null ? "" : cookie;
            this.url = url == null ? "" : url;
            this.timedOut = timedOut;
            this.webViewCreated = webViewCreated;
            this.failed = failed;
            this.pageLoads = pageLoads;
            this.requestCount = requestCount;
            this.blockedRequests = blockedRequests;
            this.nestedLoads = nestedLoads;
        }

        static Resolution empty() {
            return new Resolution("", false, false, false, 0, 0, 0, 0, "");
        }
    }

    static final class EpisodeDom {
        final String rowsJson;
        final boolean timedOut;
        final boolean webViewCreated;
        final boolean failed;
        final String failureType;
        final String failureStage;
        final int pageLoads;
        final int requestCount;
        final int blockedRequests;

        EpisodeDom(String rowsJson, boolean timedOut, boolean webViewCreated, boolean failed,
                String failureType, String failureStage, int pageLoads, int requestCount,
                int blockedRequests) {
            this.rowsJson = rowsJson == null ? "" : rowsJson;
            this.timedOut = timedOut;
            this.webViewCreated = webViewCreated;
            this.failed = failed;
            this.failureType = failureType == null ? "" : failureType;
            this.failureStage = failureStage == null ? "" : failureStage;
            this.pageLoads = pageLoads;
            this.requestCount = requestCount;
            this.blockedRequests = blockedRequests;
        }
    }
}
