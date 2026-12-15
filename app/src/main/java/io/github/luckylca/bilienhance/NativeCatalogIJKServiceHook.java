package io.github.luckylca.bilienhance;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * IJK's remote service process has its own media item and URL hook stack. Unwrap only the
 * short-lived, random loopback routes minted by CatalogProvider so native HLS child requests
 * return to the isolated catalog proxy. All other Bilibili and third-party URLs are untouched.
 */
final class NativeCatalogIJKServiceHook {
    private static final String TAG = "BiliCacheFix/NativeCatalogIJKService";
    private static final String ITEM_CLASS = "tv.danmaku.ijk.media.player.IjkMediaPlayerItem";
    private static final AtomicBoolean INSTALLED = new AtomicBoolean();
    private static final Pattern AUTHORIZED_LOCAL_ROUTE = Pattern.compile(
            "^http://127\\.0\\.0\\.1:[0-9]{1,5}/[0-9a-f]{32}/"
                    + "(?:media\\.mp4|index\\.m3u8|r/[0-9]+)$");
    private static final String[] WRAPPERS = {
            "ijkio:cache:ffio:ijkhttphook:ijkp2p:",
            "ijkhttphook:",
            "ijkp2p:"
    };

    private NativeCatalogIJKServiceHook() {}

    static void install(ClassLoader loader) {
        if (!INSTALLED.compareAndSet(false, true)) return;
        try {
            Class<?> item = XposedHelpers.findClass(ITEM_CLASS, loader);
            XposedHelpers.findAndHookMethod(item, "getDataSource", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    Object value = param.getResult();
                    if (!(value instanceof String)) return;
                    String source = (String) value;
                    String unwrapped = unwrapLocalCatalogRoute(source);
                    if (unwrapped == null || unwrapped.equals(source)) return;
                    param.setResult(unwrapped);
                    XposedBridge.log(TAG + ": localCatalogRouteUnwrapped format="
                            + (unwrapped.endsWith(".m3u8") ? "m3u8" : "mp4"));
                }
            });
            XposedBridge.log(TAG + ": installed item=" + ITEM_CLASS
                    + " scope=exactRandomLoopbackRoute");
        } catch (Throwable error) {
            INSTALLED.set(false);
            XposedBridge.log(TAG + ": installFailed error="
                    + error.getClass().getSimpleName());
        }
    }

    static String unwrapLocalCatalogRoute(String value) {
        if (value == null) return null;
        String candidate = value;
        boolean unwrapped = false;
        for (int index = 0; index < WRAPPERS.length + 1; index++) {
            boolean stripped = false;
            for (String wrapper : WRAPPERS) {
                if (candidate.startsWith(wrapper)) {
                    candidate = candidate.substring(wrapper.length());
                    unwrapped = true;
                    stripped = true;
                    break;
                }
            }
            if (!stripped) break;
        }
        return unwrapped && AUTHORIZED_LOCAL_ROUTE.matcher(candidate).matches()
                ? candidate : null;
    }
}
