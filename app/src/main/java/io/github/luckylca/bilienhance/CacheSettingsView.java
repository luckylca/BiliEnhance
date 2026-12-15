package io.github.luckylca.bilienhance;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

final class CacheSettingsView extends ScrollView {
    static final int BACKGROUND = 0xfff7f5f8;
    private static final int INK = 0xff241e29;
    private static final int SUBTLE = 0xff645868;
    private static final int ACCENT = 0xffa72562;
    private static final int PINK_SURFACE = 0xffffeef5;
    private static final int BORDER = 0xffe8e1ea;
    private static final int WHITE = 0xffffffff;
    private static final String RESTART_HINT = "更改后，强行停止 B 站并重新打开。";

    private final Switch enhancementSwitch;
    private final TextView enhancementHint;
    private final LinearLayout concurrencyRow;
    private final TextView concurrencyHint;
    private final TextView concurrencyValue;
    private final LinearLayout sourceRow;
    private final TextView sourceStatus;
    private final TextView danmakuStatus;
    private boolean displayingSettings;
    private boolean enhancementEnabled;
    private int customConcurrency;

    CacheSettingsView(Context context, Runnable checkSources, Runnable openLaboratory) {
        super(context);
        setFillViewport(true);
        setBackgroundColor(BACKGROUND);

        FrameLayout center = new FrameLayout(context);
        addView(center, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        LinearLayout page = column();
        page.setPadding(dp(24), dp(30), dp(24), dp(28));
        center.addView(page, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        center.addOnLayoutChangeListener((view, left, top, right, bottom,
                oldLeft, oldTop, oldRight, oldBottom) -> {
            int width = Math.min(right - left, dp(560));
            if (width > 0 && page.getLayoutParams().width != width) {
                FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) page.getLayoutParams();
                params.width = width;
                page.setLayoutParams(params);
            }
        });

        TextView appName = text(context.getString(R.string.app_name), 13, ACCENT, true);
        appName.setLetterSpacing(0.04f);
        page.addView(appName);
        TextView title = text("模块设置", 34, INK, true);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        addSection(page, title, 6);

        LinearLayout enhancement = column();
        enhancement.setPadding(dp(20), dp(18), dp(20), dp(18));
        enhancement.setBackground(surface(PINK_SURFACE, 24, 0xfff3d9e5));
        addSection(page, enhancement, 22);

        TextView download = text("↓", 24, ACCENT, true);
        download.setGravity(Gravity.CENTER);
        download.setBackground(surface(0xffffdbe9, 14, 0));
        download.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        enhancement.addView(download, new LinearLayout.LayoutParams(dp(44), dp(44)));

        LinearLayout enhancementRow = row();
        addSection(enhancement, enhancementRow, 6);
        TextView enhancementTitle = text("B 站缓存增强", 20, INK, true);
        enhancementRow.addView(enhancementTitle,
                new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        enhancementSwitch = new Switch(context);
        enhancementSwitch.setMinHeight(dp(48));
        enhancementSwitch.setContentDescription(enhancementTitle.getText());
        int[][] checkedStates = {{android.R.attr.state_checked}, {}};
        enhancementSwitch.setThumbTintList(new ColorStateList(checkedStates,
                new int[] {ACCENT, 0xff6d6170}));
        enhancementSwitch.setTrackTintList(new ColorStateList(checkedStates,
                new int[] {0xffdfa4bf, 0xffcfc5d0}));
        enhancementRow.addView(enhancementSwitch);
        addSection(enhancement, text("应用离线缓存和下载队列的兼容性调整。", 14, SUBTLE, false), 0);
        enhancementHint = text(RESTART_HINT, 13, SUBTLE, false);
        addSection(enhancement, enhancementHint, 10);

        concurrencyRow = actionRow();
        LinearLayout concurrencyLabels = column();
        concurrencyRow.addView(concurrencyLabels,
                new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        concurrencyLabels.addView(text("同时缓存数量", 16, INK, true));
        concurrencyHint = text("调整下载队列的并发任务数", 13, SUBTLE, false);
        addSection(concurrencyLabels, concurrencyHint, 3);
        concurrencyValue = text("", 14, ACCENT, true);
        concurrencyValue.setPaddingRelative(dp(12), 0, 0, 0);
        concurrencyRow.addView(concurrencyValue);
        concurrencyRow.setOnClickListener(view -> showConcurrencyDialog());
        addSection(page, concurrencyRow, 14);

        sourceRow = actionRow();
        LinearLayout sourceLabels = column();
        sourceRow.addView(sourceLabels,
                new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        sourceLabels.addView(text("同步 Animeko 源", 16, INK, true));
        sourceStatus = text("查看上游订阅变化和本机适配情况", 13, SUBTLE, false);
        sourceStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addSection(sourceLabels, sourceStatus, 4);
        TextView refresh = text("↻", 24, ACCENT, true);
        refresh.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        sourceRow.addView(refresh);
        sourceRow.setOnClickListener(view -> checkSources.run());
        addSection(page, sourceRow, 14);

        LinearLayout customSources = column();
        customSources.addView(text("自定义源", 16, INK, true));
        addSection(customSources, text("动漫巴士（DM84） · 默认启用", 13, SUBTLE, false), 4);
        addSection(page, customSources, 14);

        LinearLayout danmakuSources = actionRow();
        LinearLayout danmakuLabels = column();
        danmakuLabels.addView(text("弹幕源", 16, INK, true));
        danmakuStatus = text("", 13, SUBTLE, false);
        addSection(danmakuLabels, danmakuStatus, 3);
        danmakuSources.addView(danmakuLabels, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        danmakuSources.addView(text("›", 24, ACCENT, true));
        danmakuSources.setOnClickListener(view -> DanmakuSourceSettingsDialog.show(context,
                () -> danmakuStatus.setText(DanmakuSourceSettingsDialog.summary(context))));
        addSection(page, danmakuSources, 14);

        LinearLayout laboratory = actionRow();
        LinearLayout laboratoryLabels = column();
        laboratory.addView(laboratoryLabels,
                new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        laboratoryLabels.addView(text("实验工具", 16, INK, true));
        addSection(laboratoryLabels, text("目录、播放器和弹幕诊断", 13, SUBTLE, false), 3);
        TextView arrow = text("›", 24, ACCENT, true);
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        laboratory.addView(arrow);
        laboratory.setOnClickListener(view -> openLaboratory.run());
        addSection(page, laboratory, 14);

        enhancementSwitch.setOnCheckedChangeListener((view, checked) -> {
            if (displayingSettings) return;
            Bundle values = new Bundle();
            values.putBoolean(SettingsProvider.KEY_CACHE_ENHANCEMENT_ENABLED, checked);
            save(SettingsProvider.METHOD_SET_CACHE_ENHANCEMENT, values);
        });
    }

    void showSourceCheck(String status, boolean checking) {
        sourceStatus.setText(status);
        sourceRow.setEnabled(!checking);
    }

    void refreshSettings() {
        danmakuStatus.setText(DanmakuSourceSettingsDialog.summary(getContext()));
        try {
            display(callSettings(SettingsProvider.METHOD_GET, null));
        } catch (RuntimeException error) {
            enhancementSwitch.setEnabled(false);
            concurrencyRow.setEnabled(false);
            enhancementHint.setText("暂时无法读取设置，请重新打开模块。");
        }
    }

    private void display(Bundle settings) {
        enhancementEnabled = settings.getBoolean(SettingsProvider.KEY_CACHE_ENHANCEMENT_ENABLED,
                SettingsProvider.DEFAULT_CACHE_ENHANCEMENT_ENABLED);
        customConcurrency = settings.getInt(SettingsProvider.KEY_CUSTOM);
        int nativeCount = settings.getInt(SettingsProvider.KEY_NATIVE);
        displayingSettings = true;
        enhancementSwitch.setChecked(enhancementEnabled);
        displayingSettings = false;
        enhancementSwitch.setEnabled(true);
        enhancementHint.setText(RESTART_HINT);
        concurrencyRow.setEnabled(enhancementEnabled);
        concurrencyHint.setText(enhancementEnabled
                ? "调整下载队列的并发任务数" : "开启缓存增强后可调整");
        concurrencyValue.setTextColor(enhancementEnabled ? ACCENT : SUBTLE);
        if (customConcurrency > 0) {
            concurrencyValue.setText(customConcurrency + " 集 ›");
        } else {
            concurrencyValue.setText(nativeCount > 0 ? "跟随 B 站 · " + nativeCount + " 集 ›" : "跟随 B 站 ›");
        }
    }

    private void showConcurrencyDialog() {
        String[] options = new String[11];
        options[0] = "跟随 B 站";
        for (int count = 1; count < options.length; count++) options[count] = count + " 集";
        new AlertDialog.Builder(getContext())
                .setTitle("同时缓存数量")
                .setSingleChoiceItems(options, customConcurrency, (dialog, count) -> {
                    Bundle values = new Bundle();
                    values.putInt(SettingsProvider.KEY_CUSTOM, count);
                    save(SettingsProvider.METHOD_SET, values);
                    dialog.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void save(String method, Bundle values) {
        try {
            display(callSettings(method, values));
        } catch (RuntimeException error) {
            refreshSettings();
            Toast.makeText(getContext(), "保存设置失败", Toast.LENGTH_SHORT).show();
            return;
        }
        if (SettingsProvider.METHOD_SET.equals(method)) {
            getContext().sendBroadcast(new Intent(SettingsProvider.ACTION_APPLY_CONCURRENCY)
                    .setPackage("tv.danmaku.bili"));
        }
    }

    private Bundle callSettings(String method, Bundle values) {
        Bundle settings = getContext().getContentResolver().call(
                SettingsProvider.CONTENT_URI, method, null, values);
        if (settings == null) throw new IllegalStateException("settings provider returned no result");
        return settings;
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(getContext());
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private LinearLayout actionRow() {
        LinearLayout row = row();
        row.setPadding(dp(18), dp(16), dp(18), dp(16));
        row.setFocusable(true);
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(0x19a72562),
                surface(WHITE, 20, BORDER), null));
        return row;
    }

    private TextView text(String value, int size, int color, boolean emphasized) {
        TextView text = new TextView(getContext());
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        if (emphasized) text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return text;
    }

    private void addSection(LinearLayout parent, View view, int topMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(topMargin);
        parent.addView(view, params);
    }

    private GradientDrawable surface(int fill, int radius, int border) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radius));
        if (border != 0) drawable.setStroke(dp(1), border);
        return drawable;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
