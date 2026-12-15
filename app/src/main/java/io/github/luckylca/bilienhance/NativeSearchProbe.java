package io.github.luckylca.bilienhance;

import android.os.Bundle;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/** Read-only, version-specific probe for the official 8.98.0 search pager. */
final class NativeSearchProbe {
    private static final String TAG = "BiliCacheFix/NativeSearchProbe";
    private static final String ADAPTER_CLASS = "Jt0.a";
    private static final String ALL_FRAGMENT =
            "com.bilibili.search2.result.all.SearchResultAllFragment";
    private static final Map<Object, String> LAST_PAGE_SIGNATURES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, List<String>> OBSERVED_ITEMS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private NativeSearchProbe() {}

    static void install(ClassLoader classLoader) {
        Class<?> adapterClass = XposedHelpers.findClass(ADAPTER_CLASS, classLoader);
        XposedHelpers.findAndHookMethod(adapterClass, "getCount", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                recordPages(param.thisObject);
            }
        });
        XposedHelpers.findAndHookMethod(adapterClass, "getItem", int.class, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                recordItem(param.thisObject, (Integer) param.args[0], param.getResult());
            }
        });
        XposedBridge.log(TAG + ": installed adapter=" + ADAPTER_CLASS
                + " methods=getCount,getItem(int) scope=tv.danmaku.bili/main");
        installAllPageProbe(classLoader);
    }

    private static void installAllPageProbe(ClassLoader classLoader) {
        try {
            Class<?> fragmentClass = XposedHelpers.findClass(ALL_FRAGMENT, classLoader);
            XposedHelpers.findAndHookMethod(fragmentClass, "onCreate", Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Bundle args = (Bundle) XposedHelpers.callMethod(
                                        param.thisObject, "getArguments");
                                Bundle defaultExtra = args == null ? null
                                        : args.getBundle("default_extra_bundle");
                                XposedBridge.log(TAG + ": allFragment onCreate argumentKeys="
                                        + keys(args) + " defaultExtraKeys=" + keys(defaultExtra));
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + ": allFragmentArgsFailed error="
                                        + t.getClass().getSimpleName());
                            }
                        }
                    });
            Class<?> viewModelClass = XposedHelpers.findClass(
                    "com.bilibili.search2.result.base.BaseSearchResultViewModel", classLoader);
            XposedHelpers.findAndHookMethod(fragmentClass, "vf", List.class, viewModelClass,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Object raw = param.args[0];
                            if (!(raw instanceof List)) return;
                            List<?> rows = (List<?>) raw;
                            Set<String> modelTypes = new LinkedHashSet<>();
                            for (int i = 0; i < rows.size() && i < 8; i++) {
                                Object row = rows.get(i);
                                modelTypes.add(row == null ? "null" : row.getClass().getName());
                            }
                            XposedBridge.log(TAG + ": allRows count=" + rows.size()
                                    + " firstModelTypes=" + modelTypes);
                        }
                    });
            XposedBridge.log(TAG + ": installed allPageProbe fragment=" + ALL_FRAGMENT
                    + " methods=onCreate(Bundle),vf(List,BaseSearchResultViewModel)");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": allPageProbeInstallFailed error="
                    + t.getClass().getSimpleName());
        }
    }

    private static void recordPages(Object adapter) {
        try {
            Object rawPages = field(adapter, "c");
            if (!(rawPages instanceof List)) return;
            List<?> pages = (List<?>) rawPages;
            if (pages.isEmpty()) return;

            StringBuilder signature = new StringBuilder();
            List<String> pageSummary = new ArrayList<>(pages.size());
            for (int i = 0; i < pages.size(); i++) {
                Object page = pages.get(i);
                String title = stringField(page, "a");
                String route = stringField(page, "b");
                Object type = field(page, "g");
                String entry = i + ":title=" + safe(title)
                        + ",type=" + safe(String.valueOf(type))
                        + ",route=" + safe(route);
                pageSummary.add(entry);
                signature.append(entry).append(';');
            }

            String value = signature.toString();
            synchronized (LAST_PAGE_SIGNATURES) {
                if (value.equals(LAST_PAGE_SIGNATURES.get(adapter))) return;
                LAST_PAGE_SIGNATURES.put(adapter, value);
            }
            XposedBridge.log(TAG + ": pages count=" + pages.size()
                    + " entries=[" + join(pageSummary) + "]");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": pageReadFailed error=" + t.getClass().getSimpleName());
        }
    }

    private static void recordItem(Object adapter, int position, Object fragment) {
        try {
            Object rawPages = field(adapter, "c");
            if (!(rawPages instanceof List)) return;
            List<?> pages = (List<?>) rawPages;
            if (position < 0 || position >= pages.size()) return;
            Object page = pages.get(position);
            String title = stringField(page, "a");
            String route = stringField(page, "b");
            Object type = field(page, "g");
            String key = position + "|" + title + "|" + route + "|" + type
                    + "|" + (fragment == null ? "null" : fragment.getClass().getName());
            synchronized (OBSERVED_ITEMS) {
                List<String> seen = OBSERVED_ITEMS.get(adapter);
                if (seen == null) {
                    seen = new ArrayList<>();
                    OBSERVED_ITEMS.put(adapter, seen);
                }
                if (seen.contains(key)) return;
                seen.add(key);
            }
            XposedBridge.log(TAG + ": item position=" + position
                    + " title=" + safe(title)
                    + " type=" + safe(String.valueOf(type))
                    + " route=" + safe(route)
                    + " fragment=" + (fragment == null ? "null" : fragment.getClass().getName()));
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": itemReadFailed position=" + position
                    + " error=" + t.getClass().getSimpleName());
        }
    }

    private static Object field(Object target, String name) throws ReflectiveOperationException {
        if (target == null) return null;
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static String stringField(Object target, String name) throws ReflectiveOperationException {
        Object value = field(target, name);
        return value instanceof String ? (String) value : "";
    }

    private static String safe(String value) {
        if (value == null) return "";
        return value.replace('\n', ' ').replace('\r', ' ').replace(',', ' ');
    }

    private static String join(List<String> values) {
        StringBuilder out = new StringBuilder();
        for (String value : values) {
            if (out.length() > 0) out.append("; ");
            out.append(value);
        }
        return out.toString();
    }

    private static List<String> keys(Bundle bundle) {
        if (bundle == null) return Collections.emptyList();
        List<String> result = new ArrayList<>(bundle.keySet());
        Collections.sort(result);
        return result;
    }
}
