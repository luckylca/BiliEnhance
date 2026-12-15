package io.github.luckylca.bilienhance;

import android.app.*;
import android.content.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import de.robv.android.xposed.*;
import io.github.luckylca.bilienhance.data.catalog.*;
import io.github.luckylca.bilienhance.data.media.OfflineCacheIdentity;
import io.github.luckylca.bilienhance.data.media.OfflinePlanCodec;
import io.github.luckylca.bilienhance.data.media.OfflineCachePathPolicy;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Adapter for own, provider-scoped records in the official offline queue. */
final class NativeCatalogDownloadBridge {
    private static final String ENTITY = "video.biz.offline.base.model.entity.OfflineVideoEntity";
    private static final String GROUP = "video.biz.offline.base.infra.download.TaskGroup";
    static final String PROBE = "io.github.luckylca.bilienhance.action.NATIVE_CACHE_FIXTURE";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORK = Executors.newFixedThreadPool(2);
    private static final Set<ClassLoader> INSTALLED = Collections.newSetFromMap(new WeakHashMap<>());
    private static final Map<String, CachedPlan> PLAN_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Long> COMPLETED_FILES = new ConcurrentHashMap<>();
    private static final ThreadLocal<UnknownSizeScope> UNKNOWN_SIZE = new ThreadLocal<>();
    private static volatile java.lang.ref.WeakReference<Activity> foreground = new java.lang.ref.WeakReference<>(null);

    static synchronized void install(ClassLoader loader, boolean downloadProcess) {
        if (!INSTALLED.add(loader)) return;
        try {
            XposedHelpers.findAndHookMethod(XposedHelpers.findClass(ENTITY, loader), "i", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (plan(p.thisObject) != null) p.setResult(true);
                }
            });
            XposedHelpers.findAndHookMethod(XposedHelpers.findClass(ENTITY, loader), "j", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (plan(p.thisObject) != null) p.setResult(false);
                }
            });
            XposedBridge.hookAllMethods(XposedHelpers.findClass(ENTITY, loader), "g", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) { plan(p.thisObject); }
            });
            XposedBridge.hookAllMethods(XposedHelpers.findClass(
                    "video.biz.offline.base.infra.storage.diskfile.a", loader), "e", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    if (p.args.length == 2 && plan(p.args[0]) != null) p.setResult(directory(p.args[0]).getAbsolutePath());
                }
            });
            XposedBridge.hookAllMethods(XposedHelpers.findClass(
                    "video.biz.offline.base.infra.storage.diskfile.a", loader), "d", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    if (p.args.length != 1 || !(p.args[0] instanceof File)) return;
                    File removed = ((File) p.args[0]).getCanonicalFile();
                    if (removed.exists() || !OfflineCacheIdentity.validKey(removed.getName())) return;
                    Context app = AndroidAppHelper.currentApplication(); File root = app.getExternalFilesDir("download");
                    if (root == null || !new File(root, "bcf-offline").getCanonicalFile().equals(removed.getParentFile())) return;
                    COMPLETED_FILES.keySet().removeIf(path -> path.startsWith(removed.getPath() + File.separator));
                    WORK.execute(() -> {
                        try { CatalogProviderClient.offlineForgetPlan(app, removed.getName()); }
                        catch (IOException e) { log("nativeCachePlanCleanupDeferred"); }
                    });
                }
            });
            // Native removal uses storagePath directly when nonempty, bypassing diskfile.e.
            // Migrate old own rows before that path can reach recursive deletion.
            XposedBridge.hookAllMethods(XposedHelpers.findClass(
                    "video.biz.offline.base.infra.storage.DataStorageWrapper$removeVideo$2$1", loader),
                    "invokeSuspend", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    for (Object row : (List<?>) XposedHelpers.getObjectField(p.thisObject, "$removeVideos")) {
                        String key = (String) XposedHelpers.getObjectField(row, "h");
                        if (!OfflineCacheIdentity.validKey(key)) continue;
                        try { directory(row); }
                        catch (Exception invalid) {
                            p.setResult(unit(loader));
                            log("nativeCacheDeletionBlocked invalidDirectory=true");
                            return;
                        }
                    }
                }
            });
            if (downloadProcess) installQueue(loader); else installEntry(loader);
            log("nativeCacheHooksInstalled revision=queue1 downloadProcess=" + downloadProcess);
        } catch (Throwable e) { log("nativeCacheHookFailed error=" + e.getClass().getSimpleName()); }
    }

    private static void installQueue(ClassLoader loader) {
        Class<?> group = XposedHelpers.findClass(GROUP, loader);
        XposedBridge.hookAllMethods(group, "l", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                Object row = XposedHelpers.getObjectField(p.thisObject, "a");
                JSONObject local = plan(row);
                String key = (String) XposedHelpers.getObjectField(row, "h");
                if (local == null) {
                    if (key != null && key.startsWith(OfflineCacheIdentity.PREFIX))
                        p.setResult(XposedHelpers.newInstance(XposedHelpers.findClass(
                                "video.biz.offline.base.model.error.DownloadException", loader), 100010, "第三方缓存记录无效"));
                    return;
                }
                Object completion = p.args[0], target = p.thisObject;
                p.setResult(suspended(loader)); // Never call KPlayerMoss with third-party ids.
                WORK.execute(() -> {
                    Object result = null;
                    try {
                        JSONObject current = local;
                        if (!current.optBoolean("fixture")) {
                            boolean pending = current.optBoolean("pending");
                            current = new JSONObject(CatalogProviderClient.offlineDownloadPlan(AndroidAppHelper.currentApplication(),
                                    pending ? identity(local.getString("subject"), "subject") : null,
                                    pending ? identity(local.getString("episode"), "episode") : null,
                                    local.optString("query"), pending ? "" : current.getString("key"), null));
                        }
                        if (!samePlan(local, current)) throw new IOException("offline plan changed");
                        for (String name : new String[]{"title", "episodeTitle", "sort"})
                            if (local.has(name)) current.put(name, local.get(name));
                        XposedHelpers.setObjectField(row, "P", OfflinePlanCodec.pack(current.toString()));
                        if (plan(row) == null) throw new IOException("offline result identity");
                        prepareTasks(target, row, current, loader);
                    } catch (Throwable e) {
                        result = XposedHelpers.newInstance(XposedHelpers.findClass(
                                "video.biz.offline.base.model.error.DownloadException", loader), 100010, "第三方缓存准备失败，请重试");
                        log("nativeCachePrepareFailed error=" + e.getClass().getSimpleName());
                    }
                    Object value = result;
                    MAIN.post(() -> {
                        Object resumed = value;
                        if (!XposedHelpers.getBooleanField(target, "e")) resumed = XposedHelpers.callStaticMethod(
                                XposedHelpers.findClass("kotlin.ResultKt", loader), "createFailure",
                                new java.util.concurrent.CancellationException("offline selection cancelled"));
                        XposedHelpers.callMethod(completion, "resumeWith", resumed);
                    });
                });
            }
        });
        XposedBridge.hookAllMethods(group, "g", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                if (plan(XposedHelpers.getObjectField(p.thisObject, "a")) == null) return;
                File media = new File((String) XposedHelpers.callMethod(p.args[0], "d"));
                if (media.isFile() && media.length() > 0) {
                    write(new File(media + ".complete"), Long.toString(media.length()));
                    if (COMPLETED_FILES.size() > 8192) COMPLETED_FILES.clear();
                    COMPLETED_FILES.put(media.getAbsolutePath(), media.length());
                }
            }
        });
        // The native progress reducer divides by totalSize. HLS lengths are only known as
        // each response arrives; retain an honest unknown total, then commit actual bytes.
        XposedBridge.hookAllMethods(group, "q", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                Object row = XposedHelpers.getObjectField(p.thisObject, "a"); JSONObject data = plan(row);
                if (data == null || !"m3u8".equals(data.getString("format"))) return;
                p.setResult(unit(loader));
                if (!XposedHelpers.getBooleanField(p.thisObject, "e")
                        || XposedHelpers.getIntField(row, "D") == 5 || XposedHelpers.getIntField(row, "D") == 6) return;
                List<?> tasks = (List<?>) XposedHelpers.getObjectField(p.thisObject, "d");
                long total = 0;
                List<Long> sizes = new ArrayList<>();
                for (int index = 0; index < tasks.size(); index++) {
                    Object task = tasks.get(index);
                    long size;
                    if (Boolean.TRUE.equals(XposedHelpers.callMethod(task, "h"))) {
                        String path = (String) XposedHelpers.callMethod(task, "d");
                        Long known = COMPLETED_FILES.get(path);
                        size = known == null ? new File(path).length() : known;
                    } else size = ((Number) XposedHelpers.callMethod(task, "a")).longValue();
                    total = Math.addExact(total, size); sizes.add(size);
                }
                boolean done = Boolean.TRUE.equals(p.args[0]);
                XposedHelpers.setLongField(row, "G", total);
                XposedHelpers.setLongField(row, "F", done ? total : 0);
                XposedHelpers.setLongField(row, "J", System.currentTimeMillis());
                XposedHelpers.setObjectField(row, "U", new ArrayList<>(Arrays.asList(total, 0L)));
                if (done) {
                    XposedHelpers.setObjectField(row, "S", sizes);
                    XposedHelpers.callMethod(row, "k", XposedHelpers.getStaticObjectField(
                            XposedHelpers.findClass(ENTITY + "$c$a", loader), "a"));
                    XposedHelpers.setBooleanField(p.thisObject, "e", false);
                    log("nativeCacheCompleted assets=" + tasks.size() + " bytes=" + total);
                }
                Object callback = XposedHelpers.getObjectField(p.thisObject, "b");
                if (callback != null) XposedHelpers.callMethod(callback, "b", Collections.singletonList(row), done);
            }
        });
        XposedBridge.hookAllMethods(XposedHelpers.findClass(
                "video.biz.offline.base.infra.download.tasks.d", loader), "getSize", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                Object owner = XposedHelpers.getObjectField(p.thisObject, "j");
                if (owner == null || plan(XposedHelpers.getObjectField(owner, "a")) == null) return;
                if (XposedHelpers.getLongField(p.thisObject, "f") > 0) return;
                File media = new File((String) XposedHelpers.getObjectField(p.thisObject, "c"));
                if (complete(media)) p.setResult(media.length());
            }
        });
    }

    private static void prepareTasks(Object group, Object row, JSONObject data, ClassLoader loader) throws Exception {
        Object millis = Enum.valueOf((Class) XposedHelpers.findClass("kotlin.time.DurationUnit", loader), "MILLISECONDS");
        long duration = ((Number) XposedHelpers.callStaticMethod(XposedHelpers.findClass("kotlin.time.DurationKt", loader),
                "toDuration", data.getLong("duration"), millis)).longValue();
        XposedHelpers.setLongField(row, "u", duration);
        File home = directory(row), media = new File(home, "original");
        if (!media.isDirectory() && !media.mkdirs()) throw new IOException("cache directory");
        write(new File(home, "bcf-plan.json"), data.toString());
        if ("m3u8".equals(data.getString("format"))) write(new File(home, "index.m3u8"), data.getString("manifest"));
        JSONArray assets = data.getJSONArray("assets");
        List<Object> tasks = (List<Object>) XposedHelpers.getObjectField(group, "d"); tasks.clear();
        Object type = Enum.valueOf((Class) XposedHelpers.findClass(
                "video.biz.offline.base.infra.download.tasks.TaskType", loader), "VIDEO");
        for (int index = 0; index < assets.length(); index++) {
            JSONObject asset = assets.getJSONObject(index);
            File target = new File(media, index + ".blv");
            if (complete(target)) COMPLETED_FILES.put(target.getAbsolutePath(), target.length());
            Object task = XposedHelpers.newInstance(XposedHelpers.findClass(
                    "video.biz.offline.base.infra.download.tasks.d", loader), asset.getString("url"),
                    Collections.emptyList(), target.getAbsolutePath(), type, "",
                    asset.getLong("bytes"), data.getString("key"), "bcf-thirdparty");
            XposedHelpers.callMethod(task, "f", group); tasks.add(task);
        }
        XposedHelpers.callMethod(group, "s");
        if ("m3u8".equals(data.getString("format"))) XposedHelpers.setLongField(row, "F", 0L);
        log("nativeCacheTasksPrepared count=" + tasks.size() + " format=" + data.getString("format"));
    }

    private static File directory(Object row) throws Exception {
        String root = (String) XposedHelpers.getObjectField(row, "H"), key = (String) XposedHelpers.getObjectField(row, "h");
        File result = OfflineCachePathPolicy.directory(AndroidAppHelper.currentApplication().getExternalFilesDir("download"), key, root);
        XposedHelpers.setObjectField(row, "H", result.getAbsolutePath());
        return result;
    }
    private static CatalogIdentity identity(String value, String kind) {
        String[] pieces = value.split(":", 3);
        if (pieces.length != 3 || !kind.equals(pieces[1])) throw new IllegalArgumentException("offline identity");
        return CatalogIdentity.fromSource(pieces[0], pieces[1], pieces[2]);
    }
    private static JSONObject plan(Object row) {
        try {
            String key = (String) XposedHelpers.getObjectField(row, "h");
            if (!OfflineCacheIdentity.validKey(key)) return null;
            for (String field : new String[]{"c", "d", "e", "f", "j", "l"})
                if (XposedHelpers.getLongField(row, field) != 0L) return null;
            String encoded = (String) XposedHelpers.getObjectField(row, "P");
            CachedPlan cached = PLAN_CACHE.get(key);
            if (cached != null && key.equals(cached.key) && Objects.equals(encoded, cached.encoded)) return cached.data;
            JSONObject data = new JSONObject(OfflinePlanCodec.unpack(encoded));
            if (data.getInt("bcfVersion") != 1 || !key.equals(data.getString("key"))
                    || !key.equals(OfflineCacheIdentity.key(identity(data.getString("subject"), "subject"),
                    identity(data.getString("episode"), "episode")))) return null;
            JSONArray assets = data.getJSONArray("assets");
            if (data.optBoolean("pending") && "pending".equals(data.getString("format")) && assets.length() == 0) {
                if (PLAN_CACHE.size() > 128) PLAN_CACHE.clear();
                PLAN_CACHE.put(key, new CachedPlan(key, encoded, data)); return data;
            }
            if (assets.length() < 1 || assets.length() > 4096) return null;
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.getJSONObject(i);
                boolean fixture = BuildConfig.DEBUG && data.optBoolean("fixture") && assets.length() == 1
                        && "testmedia:subject:native-cache".equals(data.getString("subject"))
                        && data.getString("episode").matches("testmedia:episode:sample(?:-2)?")
                        && "http://127.0.0.1:18769/sample.mp4".equals(asset.getString("url"))
                        && asset.getLong("bytes") == 969201;
                if (!fixture && !asset.getString("url").matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/[a-f0-9]{32}/(?:media\\.mp4|r/[0-9]+(?:\\.[a-zA-Z0-9]+)?)")) return null;
                if (asset.getLong("bytes") < 0 || asset.getLong("bytes") > (1L << 40)) return null;
            }
            String format = data.getString("format");
            if (!("mp4".equals(format) && assets.length() == 1 && assets.getJSONObject(0).getLong("bytes") > 0)
                    && !("m3u8".equals(format) && data.getString("manifest").startsWith("#EXTM3U"))) return null;
            if (PLAN_CACHE.size() > 128) PLAN_CACHE.clear();
            PLAN_CACHE.put(key, new CachedPlan(key, encoded, data)); return data;
        } catch (Throwable ignored) { return null; }
    }
    private static boolean samePlan(JSONObject a, JSONObject b) throws Exception {
        if (a.optBoolean("pending")) {
            for (String field : new String[]{"key", "subject", "episode"})
                if (!a.getString(field).equals(b.getString(field))) return false;
            return !b.optBoolean("pending");
        }
        for (String field : new String[]{"key", "subject", "episode", "format", "manifest"})
            if (!a.optString(field).equals(b.optString(field))) return false;
        return a.getJSONArray("assets").length() == b.getJSONArray("assets").length();
    }
    private static final class CachedPlan {
        final String key, encoded; final JSONObject data;
        CachedPlan(String key, String encoded, JSONObject data) { this.key = key; this.encoded = encoded; this.data = data; }
    }
    private static void write(File file, String text) throws IOException {
        android.util.AtomicFile target = new android.util.AtomicFile(file); FileOutputStream out = target.startWrite();
        try { out.write(text.getBytes(StandardCharsets.UTF_8)); target.finishWrite(out); }
        catch (IOException e) { target.failWrite(out); throw e; }
    }
    static boolean complete(File file) {
        try { return file.isFile() && file.length() > 0 && Long.toString(file.length()).equals(
                new String(java.nio.file.Files.readAllBytes(new File(file + ".complete").toPath()), StandardCharsets.UTF_8)); }
        catch (IOException e) { return false; }
    }
    private static Object unit(ClassLoader l) { return XposedHelpers.getStaticObjectField(XposedHelpers.findClass("kotlin.Unit", l), "INSTANCE"); }
    private static Object suspended(ClassLoader l) { return XposedHelpers.callStaticMethod(XposedHelpers.findClass("kotlin.coroutines.intrinsics.IntrinsicsKt", l), "getCOROUTINE_SUSPENDED"); }

    static void showPicker(Activity activity, CatalogModels.Subject subject, List<CatalogModels.Episode> episodes, String query) {
        if (episodes.isEmpty()) { Toast.makeText(activity, "剧集资料尚未加载", Toast.LENGTH_SHORT).show(); return; }
        ArrayList<CatalogModels.Episode> owned = new ArrayList<>();
        for (CatalogModels.Episode ep : episodes) if (subject.identity.equals(ep.subjectIdentity)) owned.add(ep);
        owned.sort(Comparator.comparingInt((CatalogModels.Episode ep) -> ep.type).thenComparingDouble(ep -> ep.sort));
        String[] labels = new String[owned.size()]; boolean[] selected = new boolean[labels.length];
        for (int i = 0; i < labels.length; i++) {
            CatalogModels.Episode ep = owned.get(i);
            String sort = ep.sort == Math.rint(ep.sort) ? Long.toString((long) ep.sort) : Double.toString(ep.sort);
            labels[i] = (ep.type == 0 ? "第" + sort + "集" : "特别篇 " + sort) + "  " + ep.title;
        }
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("缓存选集 · " + subject.title)
                .setMultiChoiceItems(labels, selected, (d, index, checked) -> selected[index] = checked)
                .setNegativeButton("取消", null).setNeutralButton("查看缓存", (d, w) -> openManager(activity))
                .setPositiveButton("开始缓存", null).create();
        dialog.setOnShowListener(d -> dialog.getButton(-1).setOnClickListener(v -> {
            ArrayList<CatalogModels.Episode> chosen = new ArrayList<>();
            for (int i = 0; i < selected.length; i++) if (selected[i]) chosen.add(owned.get(i));
            if (chosen.isEmpty()) { Toast.makeText(activity, "请选择要缓存的剧集", Toast.LENGTH_SHORT).show(); return; }
            dialog.dismiss();
            Toast.makeText(activity, "正在加入官方缓存队列", Toast.LENGTH_SHORT).show();
            WORK.execute(() -> {
                int accepted = 0, failed = 0;
                for (CatalogModels.Episode ep : chosen) {
                    try {
                        JSONObject data = new JSONObject().put("bcfVersion", 1).put("pending", true)
                                .put("key", OfflineCacheIdentity.key(subject.identity, ep.identity))
                                .put("subject", subject.identity.key).put("episode", ep.identity.key)
                                .put("format", "pending").put("manifest", "").put("assets", new JSONArray())
                                .put("query", query == null ? "" : query).put("duration", 0)
                                .put("title", subject.title).put("episodeTitle", ep.title.isEmpty()
                                        ? "第" + (ep.sort == Math.rint(ep.sort) ? Long.toString((long) ep.sort) : Double.toString(ep.sort)) + "集"
                                        : ep.title).put("sort", ep.sort);
                        enqueue(activity, activity.getClassLoader(), data); accepted++;
                    } catch (Throwable e) { failed++; log("nativeCacheSelectionFailed error=" + e.getClass().getSimpleName()); }
                }
                String result = "已加入缓存 " + accepted + " 集" + (failed > 0 ? "，解析失败 " + failed + " 集" : "");
                MAIN.post(() -> Toast.makeText(activity, result, Toast.LENGTH_LONG).show());
            });
        }));
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) { window.setGravity(Gravity.BOTTOM); window.setLayout(-1, -2); }
    }
    private static void openManager(Context context) {
        Intent intent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("bilibili://offline/cache/hdHome"));
        intent.setClassName("tv.danmaku.bili", "tv.danmaku.bili.ui.intent.IntentHandlerActivity"); context.startActivity(intent);
    }

    private static void installEntry(ClassLoader loader) {
        try {
            XC_MethodHook scopeHook = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    p.setObjectExtra("bcf.previousSizeScope", UNKNOWN_SIZE.get());
                    UnknownSizeScope scope = null;
                    try {
                        Object model = p.args[0]; String key = (String) XposedHelpers.getObjectField(model, "a");
                        CachedPlan data = PLAN_CACHE.get(key);
                        if (data != null && !data.data.optBoolean("pending")
                                && XposedHelpers.getLongField(model, "h") == 0L
                                && XposedHelpers.getObjectField(model, "f").getClass().getName().endsWith("OfflineVideoEntity$c$b"))
                            scope = new UnknownSizeScope();
                    } catch (Throwable ignored) { }
                    if (scope == null) UNKNOWN_SIZE.remove(); else UNKNOWN_SIZE.set(scope);
                }
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    UnknownSizeScope previous = (UnknownSizeScope) p.getObjectExtra("bcf.previousSizeScope");
                    if (previous == null) UNKNOWN_SIZE.remove(); else UNKNOWN_SIZE.set(previous);
                }
            };
            Class<?> card = XposedHelpers.findClass("video.biz.offline.list.ui.widget.P", loader);
            XposedBridge.hookAllMethods(card, "a", scopeHook);
            XposedBridge.hookAllMethods(card, "b", scopeHook);
            XposedHelpers.findAndHookMethod("video.base.utils.b", loader, "a", long.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    UnknownSizeScope scope = UNKNOWN_SIZE.get();
                    // DownloadingContent formats downloaded bytes, then total bytes. Only the
                    // second value of this validated own HLS card has an unknown total.
                    if (scope != null && ++scope.calls == 2 && ((Long) p.args[0]) == 0L) p.setResult("未知");
                }
            });
        } catch (Throwable e) { log("nativeCacheUnknownSizeLabelUnavailable"); }
        XposedBridge.hookAllConstructors(XposedHelpers.findClass("video.biz.offline.list.logic.model.l", loader), new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                try {
                    List<?> rows = (List<?>) XposedHelpers.getObjectField(p.thisObject, "o");
                    if (rows.size() == 1 && plan(rows.get(0)) != null)
                        XposedHelpers.setObjectField(p.thisObject, "a", XposedHelpers.getObjectField(rows.get(0), "h"));
                } catch (Throwable ignored) { }
            }
        });
        for (String owner : new String[]{"OfflineCompletedPageStateMachine", "OfflineHomePageStateMachine"}) {
            try {
                XposedBridge.hookAllMethods(XposedHelpers.findClass("video.biz.offline.list.logic.statemachine." + owner, loader), "h", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                        if (p.args.length != 2) return;
                        Object state = XposedHelpers.getObjectField(p.args[0], "a");
                        Object mode = XposedHelpers.getObjectField(state, "d");
                        Object normal = XposedHelpers.getStaticObjectField(XposedHelpers.findClass(
                                "video.biz.offline.list.logic.model.q$b", loader), "a");
                        if (mode != normal) return;
                        String selected = (String) XposedHelpers.getObjectField(p.args[1], "a");
                        for (Object card : (List<?>) XposedHelpers.getObjectField(state, "b")) {
                            if (!Objects.equals(selected, XposedHelpers.getObjectField(card, "a"))) continue;
                            List<?> rows = (List<?>) XposedHelpers.getObjectField(card, "o");
                            if (rows.size() != 1 || plan(rows.get(0)) == null) return;
                            p.setResult(XposedHelpers.getStaticObjectField(XposedHelpers.findClass(
                                    "com.freeletics.flowredux.dsl.k", loader), "a"));
                            Activity activity = foreground.get();
                            if (activity != null) openCached(activity, rows.get(0));
                            return;
                        }
                    }
                });
            } catch (Throwable e) { log("nativeCacheCardHookUnavailable owner=" + owner); }
        }
        XposedHelpers.findAndHookMethod(Instrumentation.class, "callActivityOnCreate", Activity.class, Bundle.class,
                new XC_MethodHook(1000) {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                Activity activity = (Activity) p.args[0];
                if (activity.getClass().getName().endsWith("IntentHandlerActivity"))
                    log("nativeCacheEntryObserved fixture=" + (activity.getIntent() != null && PROBE.equals(activity.getIntent().getAction())));
            }
        });
        XposedBridge.hookAllMethods(XposedHelpers.findClass("video.biz.offline.list.logic.utils.UtilsKt", loader),
                "b", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (p.args.length != 2 || plan(p.args[0]) == null) return;
                Activity activity = foreground.get();
                p.setResult(""); // No native aid/cid playlist route is valid for this row.
                if (activity != null) openCached(activity, p.args[0]);
            }
        });
        XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                ((Application) p.thisObject).registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                    @Override public void onActivityPreCreated(Activity a, Bundle b) {
                        Intent intent = a.getIntent();
                        if (intent == null) return;
                        if (BuildConfig.DEBUG && (PROBE + "_HLS").equals(intent.getAction())) WORK.execute(() -> {
                            try {
                                CatalogIdentity subject = CatalogIdentity.fromSource("testmedia", "subject", "big-buck-bunny-cc-by");
                                CatalogIdentity episode = CatalogIdentity.fromSource("testmedia", "episode", "big-buck-bunny-30s-hls");
                                JSONObject data = new JSONObject(CatalogProviderClient.offlineDownloadPlan(a, subject, episode, "", "", null));
                                data.put("title", "Big Buck Bunny · CC BY 3.0").put("episodeTitle", "30秒 HLS 缓存验证");
                                enqueue(a, loader, data);
                            } catch (Throwable e) { log("nativeCacheHlsFixtureFailed error=" + e.getClass().getSimpleName()); }
                        });
                        if (BuildConfig.DEBUG && (PROBE.equals(intent.getAction()) || (PROBE + "_SECOND").equals(intent.getAction()))) WORK.execute(() -> {
                            try {
                                JSONObject data = new JSONObject().put("bcfVersion", 1).put("fixture", true)
                                        .put("subject", "testmedia:subject:native-cache").put("episode", "testmedia:episode:sample" +
                                                ((PROBE + "_SECOND").equals(intent.getAction()) ? "-2" : ""))
                                        .put("format", "mp4").put("manifest", "").put("duration", 30000)
                                        .put("title", "第三方缓存验证").put("episodeTitle", "授权样片")
                                        .put("assets", new JSONArray().put(new JSONObject().put("url", "http://127.0.0.1:18769/sample.mp4").put("bytes", 969201)));
                                data.put("key", OfflineCacheIdentity.key(identity(data.getString("subject"), "subject"), identity(data.getString("episode"), "episode")));
                                enqueue(a, loader, data);
                            } catch (Throwable e) {
                                Throwable root = e; for (int depth = 0; depth < 8 && root.getCause() != null; depth++) root = root.getCause();
                                log("nativeCacheFixtureFailed error=" + root.getClass().getSimpleName());
                            }
                        });
                    }
                    @Override public void onActivityCreated(Activity a, Bundle b) { }
                    @Override public void onActivityStarted(Activity a) { }
                    @Override public void onActivityResumed(Activity a) { foreground = new java.lang.ref.WeakReference<>(a); }
                    @Override public void onActivityPaused(Activity a) { }
                    @Override public void onActivityStopped(Activity a) { }
                    @Override public void onActivitySaveInstanceState(Activity a, Bundle b) { }
                    @Override public void onActivityDestroyed(Activity a) { }
                });
            }
        });
    }
    private static void openCached(Activity activity, Object row) {
        WORK.execute(() -> {
            try {
                JSONObject data = plan(row);
                if (data == null || XposedHelpers.getIntField(row, "D") != 5) throw new IOException("cache incomplete");
                File home = directory(row); JSONArray assets = data.getJSONArray("assets"); long bytes = 0;
                for (int i = 0; i < assets.length(); i++) {
                    File file = new File(home, "original/" + i + ".blv");
                    if (!complete(file)) throw new IOException("cache file incomplete");
                    bytes = Math.addExact(bytes, file.length());
                }
                String format = data.getString("format");
                String localUrl = OfflinePlaybackServer.open(home, format);
                String route = CatalogProviderClient.offlinePlaybackRoute(activity, localUrl, format);
                CatalogIdentity subjectId = identity(data.getString("subject"), "subject");
                CatalogIdentity episodeId = identity(data.getString("episode"), "episode");
                CatalogModels.Subject subject = new CatalogModels.Subject(subjectId,
                        data.optString("title", (String) XposedHelpers.getObjectField(row, "b")), "", "已缓存到本机", "", "", "离线缓存", 2, 1, 0);
                CatalogModels.Episode episode = new CatalogModels.Episode(episodeId, subjectId, 0,
                        data.optDouble("sort", 1), data.optString("episodeTitle", (String) XposedHelpers.getObjectField(row, "m")), "", "", "", "", 1);
                long duration = data.optLong("duration"); long total = bytes;
                MAIN.post(() -> {
                    if (!NativeCatalogDetail.openOffline(activity, subject, episode, route, duration, total))
                        Toast.makeText(activity, "缓存播放入口不可用", Toast.LENGTH_LONG).show();
                    else log("nativeCachePlaybackOpened assets=" + assets.length());
                });
            } catch (Throwable e) {
                log("nativeCachePlaybackFailed error=" + e.getClass().getSimpleName());
                MAIN.post(() -> Toast.makeText(activity, "缓存文件不完整或不可用，请重新缓存", Toast.LENGTH_LONG).show());
            }
        });
    }
    private static void enqueue(Context context, ClassLoader loader, JSONObject data) throws Exception {
        String key = data.getString("key");
        File storage = context.getExternalFilesDir("download");
        if (storage == null) throw new IOException("cache storage");
        long bytes = 0; JSONArray assets = data.getJSONArray("assets");
        for (int i = 0; i < assets.length(); i++) bytes = Math.addExact(bytes, assets.getJSONObject(i).getLong("bytes"));
        // groupId is a local grouping surrogate, never a Bilibili season/episode id.
        long group = OfflineCacheIdentity.groupId(identity(data.getString("subject"), "subject"));
        JSONObject row = new JSONObject().put("key", key).put("groupId", group)
                .put("groupTitle", data.optString("title")).put("bizType", "OGV")
                .put("videoTitle", data.optString("title")).put("pageTitle", data.optString("episodeTitle"))
                .put("preferredVideoQuality", 16).put("realVideoQuality", 16)
                .put("qualityDisplay", "源站画质").put("qualityName", "源站画质")
                .put("mediaType", "FLV").put("qnPath", "original")
                .put("duration", java.time.Duration.ofMillis(data.optLong("duration")).toString())
                .put("storagePath", OfflineCachePathPolicy.directory(storage, key, storage.getAbsolutePath()).getAbsolutePath())
                .put("totalSize", bytes)
                .put("createTime", System.currentTimeMillis()).put("from", "bcf-thirdparty")
                .put("extended", OfflinePlanCodec.pack(data.toString())).put("link", "bilicachefix://offline/" + key);
        Object json = XposedHelpers.getStaticObjectField(XposedHelpers.findClass("video.biz.offline.base.infra.utils.g", loader), "a");
        Object serializer = XposedHelpers.callMethod(XposedHelpers.getStaticObjectField(XposedHelpers.findClass(ENTITY, loader), "Companion"), "serializer");
        Object nativeRow = XposedHelpers.callMethod(json, "decodeFromString", serializer, row.toString());
        if (plan(nativeRow) == null) throw new IOException("offline record identity");
        Object client = XposedHelpers.getStaticObjectField(XposedHelpers.findClass("video.biz.offline.base.facade.b", loader), "a");
        Object wrapper = XposedHelpers.getObjectField(client, "a");
        java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
        CountDownLatch stored = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<Throwable> storageError = new java.util.concurrent.atomic.AtomicReference<>();
        Runnable ready = () -> { if (done.compareAndSet(false, true)) {
            log("nativeCacheRecordStored");
            stored.countDown();
            MAIN.post(() -> {
                XposedHelpers.callMethod(client, "z", context.getApplicationContext());
                bindQueue(context.getApplicationContext(), loader, new JSONArray().put(row).toString());
            });
        }};
        Object continuation = java.lang.reflect.Proxy.newProxyInstance(loader, new Class[]{XposedHelpers.findClass("kotlin.coroutines.Continuation", loader)}, (proxy, method, args) -> {
            if ("getContext".equals(method.getName())) return XposedHelpers.getStaticObjectField(XposedHelpers.findClass("kotlin.coroutines.EmptyCoroutineContext", loader), "INSTANCE");
            if ("resumeWith".equals(method.getName())) {
                try { XposedHelpers.callStaticMethod(XposedHelpers.findClass("kotlin.ResultKt", loader), "throwOnFailure", args[0]); ready.run(); }
                catch (Throwable e) { storageError.set(e); stored.countDown(); log("nativeCacheRecordFailed error=" + e.getClass().getSimpleName()); }
            }
            return null;
        });
        Object result = XposedHelpers.callMethod(wrapper, "b", Collections.singletonList(nativeRow), continuation);
        if (result != suspended(loader)) ready.run();
        if (!stored.await(30, TimeUnit.SECONDS) || storageError.get() != null) throw new IOException("native cache record not stored");
    }
    private static void bindQueue(Context app, ClassLoader loader, String payload) {
        Intent intent = new Intent().setClassName("tv.danmaku.bili",
                "video.biz.offline.base.facade.service.VideoDownloadServiceV2");
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                Object client = XposedHelpers.getStaticObjectField(XposedHelpers.findClass(
                        "video.biz.offline.base.facade.b", loader), "a");
                // Register the official client's update callback before the first task can finish.
                // Queue execution alone does not persist progress when no manager page is open.
                XposedHelpers.callMethod(client, "onServiceConnected", name, binder);
                new Thread(() -> {
                    try {
                        Parcel request = Parcel.obtain(), response = Parcel.obtain();
                        try {
                            request.writeInterfaceToken("video.biz.offline.base.facade.service.IOfflineService");
                            request.writeString(payload);
                            if (!binder.transact(3, request, response, 0)) throw new java.io.IOException("native addDownload transaction");
                            response.readException();
                        } finally { request.recycle(); response.recycle(); }
                        log("nativeCacheEnqueued");
                    } catch (Throwable failure) { log("nativeCacheBinderFailed error=" + failure.getClass().getSimpleName()); }
                    finally { app.unbindService(this); }
                }, "bcf-native-cache-fixture").start();
            }
            @Override public void onServiceDisconnected(ComponentName name) { }
        };
        if (!app.bindService(intent, connection, Context.BIND_AUTO_CREATE)) log("nativeCacheBinderUnavailable");
    }


    private static void log(String message) { XposedBridge.log("BiliCacheFix/NativeCache: " + message); }
    private static final class UnknownSizeScope { int calls; }
}
