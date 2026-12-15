package io.github.luckylca.bilienhance;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;

public final class SettingsProvider extends ContentProvider {
    public static final String AUTHORITY = "io.github.luckylca.bilienhance.settings";
    public static final Uri CONTENT_URI = Uri.parse("content://" + AUTHORITY + "/concurrency");
    public static final String METHOD_GET = "getConcurrencySettings";
    public static final String METHOD_SET = "setConcurrencySettings";
    public static final String METHOD_SET_CACHE_ENHANCEMENT = "setCacheEnhancement";
    public static final String METHOD_RECORD_NATIVE = "recordNativeConcurrency";
    public static final String ACTION_APPLY_CONCURRENCY = "io.github.luckylca.bilienhance.APPLY_CONCURRENCY";
    public static final String KEY_CUSTOM = "custom_count";
    public static final String KEY_NATIVE = "native_count";
    public static final String KEY_VALUE = "value";
    public static final String KEY_CACHE_ENHANCEMENT_ENABLED = "cache_enhancement_enabled";
    public static final boolean DEFAULT_CACHE_ENHANCEMENT_ENABLED = true;

    private static final String PREFS = "cache_settings";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (METHOD_GET.equals(method)) return getSettings();
        if (METHOD_SET_CACHE_ENHANCEMENT.equals(method)) {
            requireOwnUid();
            if (extras == null || !extras.containsKey(KEY_CACHE_ENHANCEMENT_ENABLED)) {
                throw new IllegalArgumentException("cache enhancement setting is required");
            }
            boolean enabled = extras.getBoolean(KEY_CACHE_ENHANCEMENT_ENABLED);
            if (!preferences().edit().putBoolean(KEY_CACHE_ENHANCEMENT_ENABLED, enabled).commit()) {
                throw new IllegalStateException("unable to save cache enhancement setting");
            }
            return getSettings();
        }
        if (METHOD_SET.equals(method)) {
            requireOwnUid();
            int custom = extras == null ? 0 : extras.getInt(KEY_CUSTOM, 0);
            if (custom < 0 || custom > 10) throw new IllegalArgumentException("custom count must be 0–10");
            SharedPreferences preferences = preferences();
            if (!preferences.edit().putInt(KEY_CUSTOM, custom).commit()) {
                throw new IllegalStateException("unable to save concurrency setting");
            }
            return getSettings();
        }
        if (METHOD_RECORD_NATIVE.equals(method)) {
            requireBilibiliUid();
            int value = extras == null ? 0 : extras.getInt(KEY_VALUE, 0);
            if (value >= 1 && value <= 10) {
                preferences().edit().putInt(KEY_NATIVE, value).commit();
            }
            return getSettings();
        }
        return super.call(method, arg, extras);
    }

    private Bundle getSettings() {
        SharedPreferences preferences = preferences();
        Bundle result = new Bundle();
        result.putInt(KEY_CUSTOM, preferences.getInt(KEY_CUSTOM, 0));
        result.putInt(KEY_NATIVE, preferences.getInt(KEY_NATIVE, 0));
        result.putBoolean(KEY_CACHE_ENHANCEMENT_ENABLED, preferences.getBoolean(
                KEY_CACHE_ENHANCEMENT_ENABLED, DEFAULT_CACHE_ENHANCEMENT_ENABLED));
        return result;
    }

    private SharedPreferences preferences() {
        return getContext().getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE);
    }

    private void requireOwnUid() {
        if (Binder.getCallingUid() != Process.myUid()) {
            throw new SecurityException("only the settings app can change module settings");
        }
    }

    private void requireBilibiliUid() {
        int caller = Binder.getCallingUid();
        if (caller == Process.myUid()) return;
        String[] packages = getContext().getPackageManager().getPackagesForUid(caller);
        if (packages != null) {
            for (String packageName : packages) {
                if ("tv.danmaku.bili".equals(packageName)) return;
            }
        }
        throw new SecurityException("only Bilibili can record its native concurrency value");
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return "vnd.android.cursor.item/vnd.io.github.luckylca.bilienhance.concurrency";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("insert is not supported");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("delete is not supported");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("update is not supported");
    }
}
