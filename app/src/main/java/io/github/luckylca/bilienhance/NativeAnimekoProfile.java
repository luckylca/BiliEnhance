package io.github.luckylca.bilienhance;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Native-style details sheet, with provider-scoped, read-only Animeko information. */
final class NativeAnimekoProfile {
    private static final int INK = 0xff18191c, MUTED = 0xff9499a0, PINK = 0xfffb7299;
    private static final ExecutorService LOADER = Executors.newFixedThreadPool(2, task -> {
        Thread thread = new Thread(task, "bcf-animeko-profile"); thread.setDaemon(true); return thread;
    });
    private static final String[] SECTIONS = {"staff", "characters", "related-subjects", "relation-graph"};
    private final Activity activity;
    private final CatalogIdentity subject;
    private final String title;
    private final Dialog dialog;
    private final ScrollView scroll;
    private final LinearLayout body;
    private final TextView detailTab, reviewTab;
    private final Map<String, Section> sections = new LinkedHashMap<>();
    private final Map<String, LinearLayout> sectionViews = new HashMap<>();
    private Bundle overview;
    private CancellationSignal overviewRequest;
    private boolean reviews;
    private TextView production;
    private int sheetTop;

    private static final class Section {
        final ArrayList<Bundle> rows = new ArrayList<>();
        int next = 0, total; boolean loading, loaded, failed; CancellationSignal signal;
    }

    static void loadOverview(Activity activity, CatalogIdentity subject, java.util.function.Consumer<Bundle> done) {
        LOADER.execute(() -> {
            Bundle result = null;
            try { result = CatalogProviderClient.animekoProfile(activity.getApplicationContext(), subject, "overview", 0, null); }
            catch (IOException unavailable) { }
            Bundle loaded = result;
            activity.runOnUiThread(() -> { if (!activity.isDestroyed()) done.accept(loaded); });
        });
    }

    static void open(Activity activity, CatalogIdentity subject, String title, Bundle initial) {
        open(activity, subject, title, initial, activity.getResources().getDisplayMetrics().heightPixels * 2 / 5);
    }
    static void open(Activity activity, CatalogIdentity subject, String title, Bundle initial, int top) {
        new NativeAnimekoProfile(activity, subject, title, initial, top).show();
    }

    private NativeAnimekoProfile(Activity activity, CatalogIdentity subject, String title, Bundle initial, int top) {
        this.activity = activity; this.subject = subject; this.title = title; this.overview = initial; this.sheetTop = top;
        for (String section : SECTIONS) sections.put(section, new Section());
        dialog = new Dialog(activity, android.R.style.Theme_Material_Light_NoActionBar);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout panel = vertical(); panel.setBackgroundColor(Color.WHITE);
        LinearLayout bar = new LinearLayout(activity); bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(14), 0, dp(12), 0);
        detailTab = tab("详情", () -> selectTab(false));
        reviewTab = tab("点评", () -> selectTab(true));
        bar.addView(detailTab, new LinearLayout.LayoutParams(dp(64), dp(48)));
        bar.addView(reviewTab, new LinearLayout.LayoutParams(dp(64), dp(48)));
        bar.addView(new View(activity), new LinearLayout.LayoutParams(0, 1, 1));
        TextView close = text("×", 30, 0xff61666d); close.setContentDescription("关闭详情"); close.setGravity(Gravity.CENTER);
        close.setOnClickListener(v -> dialog.dismiss()); bar.addView(close, new LinearLayout.LayoutParams(dp(44), dp(48)));
        panel.addView(bar);
        View separator = new View(activity); separator.setBackgroundColor(0xfff6f7f8); panel.addView(separator, new LinearLayout.LayoutParams(-1, dp(1)));
        scroll = new ScrollView(activity); scroll.setFillViewport(true);
        body = vertical(); body.setPadding(dp(20), dp(12), dp(20), dp(26)); scroll.addView(body);
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        dialog.setContentView(panel);
        dialog.setOnDismissListener(ignored -> {
            if (overviewRequest != null) overviewRequest.cancel();
            for (Section section : sections.values()) if (section.signal != null) section.signal.cancel();
        });
        dialog.setCanceledOnTouchOutside(false);
    }

    private void show() {
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            android.graphics.Rect visible = new android.graphics.Rect();
            activity.getWindow().getDecorView().getWindowVisibleDisplayFrame(visible);
            int top = Math.max(visible.top, Math.min(sheetTop, visible.bottom - dp(240)));
            window.setDimAmount(0f);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            window.setLayout(-1, visible.bottom - top);
            WindowManager.LayoutParams placement = window.getAttributes();
            // The client's edge-to-edge window uses screen coordinates, including the status bar.
            placement.y = top;
            window.setAttributes(placement);
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
            window.setNavigationBarColor(Color.WHITE);
        }
        selectTab(false);
        if (overview == null) fetchOverview();
        if ("animeko".equals(subject.provider)) for (String section : SECTIONS) fetchSection(section);
    }

    private void selectTab(boolean next) {
        reviews = next; detailTab.setTextColor(next ? MUTED : PINK); reviewTab.setTextColor(next ? PINK : MUTED);
        detailTab.setTypeface(Typeface.DEFAULT, next ? Typeface.NORMAL : Typeface.BOLD);
        reviewTab.setTypeface(Typeface.DEFAULT, next ? Typeface.BOLD : Typeface.NORMAL);
        detailTab.setBackground(underline(!next)); reviewTab.setBackground(underline(next));
        body.removeAllViews(); sectionViews.clear(); production = null; scroll.scrollTo(0, 0);
        if (overview == null) { body.addView(text("正在加载作品资料…", 14, MUTED)); return; }
        if (reviews) renderReviews(); else renderDetails();
    }

    private android.graphics.drawable.Drawable underline(boolean selected) {
        return new android.graphics.drawable.Drawable() {
            final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            @Override public void draw(android.graphics.Canvas canvas) {
                if (!selected) return; paint.setColor(PINK);
                canvas.drawRect(getBounds().centerX() - dp(12), getBounds().bottom - dp(2), getBounds().centerX() + dp(12), getBounds().bottom, paint);
            }
            @Override public void setAlpha(int alpha) { }
            @Override public void setColorFilter(android.graphics.ColorFilter filter) { }
            @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
        };
    }

    private void fetchOverview() {
        CancellationSignal signal = new CancellationSignal(); overviewRequest = signal;
        LOADER.execute(() -> {
            try {
                Bundle result = CatalogProviderClient.animekoProfile(activity.getApplicationContext(), subject, "overview", 0, signal);
                activity.runOnUiThread(() -> {
                    if (signal.isCanceled() || !dialog.isShowing()) return;
                    overview = result; selectTab(reviews);
                });
            } catch (IOException | android.os.OperationCanceledException failed) {
                activity.runOnUiThread(() -> {
                    if (signal.isCanceled() || !dialog.isShowing()) return;
                    body.removeAllViews(); body.addView(action("作品资料暂时不可用，点击重试", this::fetchOverview));
                });
            }
        });
    }

    private void renderDetails() {
        LinearLayout top = new LinearLayout(activity); top.setGravity(Gravity.TOP);
        String poster = overview.getString("poster", "");
        ImageView cover = image(poster, "作品封面");
        top.addView(cover, new LinearLayout.LayoutParams(dp(88), dp(120)));
        LinearLayout information = vertical(); information.setPadding(dp(12), 0, dp(10), 0);
        TextView name = text(title, 18, INK); name.setTypeface(Typeface.DEFAULT, Typeface.BOLD); name.setMaxLines(3);
        information.addView(name, new LinearLayout.LayoutParams(-1, 0, 1));
        String platform = overview.getString("platform", ""), date = overview.getString("air_date", "");
        String metadata = platform + (date.isEmpty() ? "" : (platform.isEmpty() ? "" : "\n") + date + " 开播");
        int episodes = overview.getInt("main_episodes");
        if (episodes > 0) metadata += (metadata.isEmpty() ? "" : "\n") + "正片 " + episodes + " 集";
        information.addView(text(metadata, 12, MUTED));
        top.addView(information, new LinearLayout.LayoutParams(0, dp(120), 1));
        String score = overview.getString("score", "");
        if (!score.isEmpty()) {
            LinearLayout rating = vertical(); rating.setGravity(Gravity.CENTER); rating.setPadding(dp(12), dp(45), 0, 0);
            TextView number = text(score, 26, 0xffff7b38); number.setGravity(Gravity.CENTER); rating.addView(number);
            rating.addView(text("Bangumi 评分", 10, MUTED));
            rating.setOnClickListener(v -> selectTab(true)); top.addView(rating, new LinearLayout.LayoutParams(dp(84), dp(120)));
        }
        body.addView(top);
        ArrayList<String> aliases = overview.getStringArrayList("aliases");
        String original = overview.getString("original", "");
        LinkedHashSet<String> names = new LinkedHashSet<>();
        if (!original.isEmpty() && !original.equals(title)) names.add(original);
        if (aliases != null) for (String alias : aliases) if (!alias.equals(title)) names.add(alias);
        if (!names.isEmpty()) field("别名", String.join(" / ", names));
        ArrayList<String> tags = overview.getStringArrayList("tags");
        if (tags != null && !tags.isEmpty()) {
            LinearLayout row = new LinearLayout(activity); row.setGravity(Gravity.CENTER_VERTICAL); row.setPadding(0, dp(14), 0, dp(4));
            row.addView(text("风格", 13, MUTED), new LinearLayout.LayoutParams(dp(40), -2));
            HorizontalScrollView scroller = new HorizontalScrollView(activity); scroller.setHorizontalScrollBarEnabled(false);
            LinearLayout chips = new LinearLayout(activity);
            for (String tag : tags) {
                TextView chip = text(tag, 12, 0xff61666d); chip.setPadding(dp(12), dp(5), dp(12), dp(5));
                GradientDrawable pill = new GradientDrawable(); pill.setColor(0xfff1f2f3); pill.setCornerRadius(dp(20)); chip.setBackground(pill);
                LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-2, -2); size.setMargins(0, 0, dp(8), 0); chips.addView(chip, size);
            }
            scroller.addView(chips); row.addView(scroller, new LinearLayout.LayoutParams(0, -2, 1)); body.addView(row);
        }
        if ("animeko".equals(subject.provider)) {
            addSection("staff", "演职人员");
            heading("制作信息"); production = text("", 14, 0xff61666d); production.setLineSpacing(dp(4), 1f);
            body.addView(production); updateProduction();
        }
        String summary = overview.getString("summary", "");
        if (!summary.isEmpty()) { heading("简介"); addExpandable(summary, 5); }
        if ("animeko".equals(subject.provider)) {
            addSection("characters", "角色与声优"); addSection("related-subjects", "关联作品"); addSection("relation-graph", "系列顺序");
        }
        field("放送结束", overview.getString("air_end", ""));
        TextView origin = text("资料来源：" + ("animeko".equals(subject.provider) ? "Animeko" : subject.provider), 11, MUTED);
        origin.setPadding(0, dp(22), 0, 0); body.addView(origin);
    }

    private void renderReviews() {
        heading("Bangumi 评分");
        String score = overview.getString("score", ""); int[] votes = overview.getIntArray("scores");
        TextView number = text(score.isEmpty() ? "暂无评分" : score + " 分", 30, 0xffff7b38); body.addView(number);
        int rank = overview.getInt("rank"); if (rank > 0) body.addView(text("排名 " + rank, 13, MUTED));
        int max = 1; long total = 0;
        if (votes != null) for (int count : votes) { max = Math.max(max, count); total += count; }
        if (total > 0) {
            body.addView(text(total + " 人评分", 13, MUTED));
            for (int i = Math.min(9, votes.length - 1); i >= 0; i--) {
                LinearLayout row = new LinearLayout(activity); row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, dp(4), 0, dp(4)); row.addView(text(Integer.toString(i + 1), 12, MUTED), new LinearLayout.LayoutParams(dp(28), -2));
                FrameLayout track = new FrameLayout(activity); track.setBackgroundColor(0xfff1f2f3);
                View fill = new View(activity); fill.setBackgroundColor(0xffffb27a);
                track.addView(fill, new FrameLayout.LayoutParams(dp(220f * votes[i] / max), -1));
                row.addView(track, new LinearLayout.LayoutParams(dp(220), dp(5)));
                TextView count = text(Integer.toString(votes[i]), 12, MUTED); count.setPadding(dp(12), 0, 0, 0); row.addView(count); body.addView(row);
            }
        }
        ArrayList<String> collections = overview.getStringArrayList("collections");
        if (collections != null && !collections.isEmpty()) { heading("观看记录统计"); for (String item : collections) body.addView(text(item, 14, 0xff61666d)); }
        field("评分来源", "Bangumi，由 Animeko 提供");
    }

    private void addSection(String section, String label) {
        heading(label); LinearLayout target = vertical(); sectionViews.put(section, target); body.addView(target); renderSection(section);
    }
    private void fetchSection(String section) {
        Section data = sections.get(section);
        if (data.loading || data.loaded && data.next < 0) return;
        int offset = data.loaded ? data.next : 0;
        data.loading = true; data.failed = false; CancellationSignal signal = new CancellationSignal(); data.signal = signal;
        renderSection(section);
        LOADER.execute(() -> {
            try {
                Bundle page = CatalogProviderClient.animekoProfile(activity.getApplicationContext(), subject, section, offset, signal);
                activity.runOnUiThread(() -> {
                    if (signal.isCanceled() || !dialog.isShowing()) return;
                    ArrayList<Bundle> rows = page.getParcelableArrayList("rows"); if (rows != null) data.rows.addAll(rows);
                    data.total = page.getInt("total"); data.next = page.getInt("next", -1); data.loaded = true; data.loading = false;
                    renderSection(section); if ("staff".equals(section)) updateProduction();
                });
            } catch (IOException | android.os.OperationCanceledException failed) {
                activity.runOnUiThread(() -> {
                    if (signal.isCanceled() || !dialog.isShowing()) return;
                    data.loading = false; data.failed = true; renderSection(section); if ("staff".equals(section)) updateProduction();
                });
            }
        });
    }

    private void renderSection(String section) {
        LinearLayout target = sectionViews.get(section); if (target == null) return;
        Section data = sections.get(section); target.removeAllViews();
        if (data.rows.isEmpty()) {
            if (data.failed) target.addView(action("暂时无法加载，点击重试", () -> fetchSection(section)));
            else target.addView(text(data.loaded ? "暂无资料" : "正在加载…", 13, MUTED));
            return;
        }
        HorizontalScrollView strip = new HorizontalScrollView(activity); strip.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(activity);
        for (Bundle item : data.rows) {
            LinearLayout card = vertical();
            String name = item.getString("title", "");
            card.addView(image(item.getString("image", ""), name), new LinearLayout.LayoutParams(-1, dp("staff".equals(section) ? 108 : 118)));
            TextView label = text(name, 14, INK); label.setMaxLines(2); label.setEllipsize(TextUtils.TruncateAt.END); label.setPadding(0, dp(5), 0, 0); card.addView(label);
            TextView secondary = text(item.getString("secondary", ""), 12, MUTED); secondary.setMaxLines(3); card.addView(secondary);
            if (("related-subjects".equals(section) || "relation-graph".equals(section)) && !item.getBoolean("current") && item.getLong("id") > 0)
                card.setOnClickListener(v -> {
                    CatalogIdentity destination = CatalogIdentity.fromSource("animeko", "subject", Long.toString(item.getLong("id")));
                    if (NativeCatalogDetail.openFromRoute(activity, destination.key)) dialog.dismiss();
                });
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(dp("staff".equals(section) ? 80 : 90), -2);
            size.setMargins(0, 0, dp(10), 0); row.addView(card, size);
        }
        strip.addView(row); target.addView(strip);
        if (data.failed) target.addView(action("加载失败，点击重试", () -> fetchSection(section)));
        else if (data.next >= 0) target.addView(action(data.loading ? "正在加载…" : "查看更多  ›", () -> fetchSection(section)));
    }

    private void updateProduction() {
        if (production == null) return;
        Section staff = sections.get("staff"); StringBuilder copy = new StringBuilder();
        for (Bundle row : staff.rows) {
            if (copy.length() > 0) copy.append('\n');
            String role = row.getString("secondary", "");
            if (!role.isEmpty()) copy.append(role).append("："); copy.append(row.getString("title", ""));
        }
        production.setText(copy.length() > 0 ? copy.toString() : staff.failed ? "制作信息暂时不可用" : staff.loaded ? "暂无制作信息" : "正在加载…");
        production.setMaxLines(4); production.setEllipsize(TextUtils.TruncateAt.END);
        production.setOnClickListener(v -> { production.setMaxLines(Integer.MAX_VALUE); production.setEllipsize(null); });
        production.setContentDescription("制作信息，点击展开");
    }
    private void addExpandable(String value, int lines) {
        TextView copy = text(value, 14, 0xff61666d); copy.setLineSpacing(dp(4), 1f); copy.setMaxLines(lines); copy.setEllipsize(TextUtils.TruncateAt.END); body.addView(copy);
        if (value.length() > 120) body.addView(action("展开  ﹀", () -> { copy.setMaxLines(Integer.MAX_VALUE); copy.setEllipsize(null); }));
    }
    private void field(String label, String value) {
        if (value == null || value.isEmpty()) return;
        LinearLayout row = new LinearLayout(activity); row.setPadding(0, dp(14), 0, 0);
        row.addView(text(label, 13, MUTED), new LinearLayout.LayoutParams(dp(42), -2));
        row.addView(text(value, 13, 0xff61666d), new LinearLayout.LayoutParams(0, -2, 1)); body.addView(row);
    }
    private void heading(String value) { TextView heading = text(value, 16, INK); heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD); heading.setPadding(0, dp(20), 0, dp(10)); body.addView(heading); }
    private TextView tab(String value, Runnable click) { TextView tab = text(value, 15, PINK); tab.setGravity(Gravity.CENTER); tab.setOnClickListener(v -> click.run()); return tab; }
    private TextView action(String value, Runnable click) { TextView action = text(value, 13, MUTED); action.setPadding(0, dp(10), 0, dp(8)); action.setMinHeight(dp(40)); action.setOnClickListener(v -> click.run()); return action; }
    private TextView text(String value, int size, int color) { TextView view = new TextView(activity); view.setText(value); view.setTextSize(size); view.setTextColor(color); return view; }
    private LinearLayout vertical() { LinearLayout view = new LinearLayout(activity); view.setOrientation(LinearLayout.VERTICAL); return view; }
    private ImageView image(String url, String name) { ImageView view = new ImageView(activity); view.setScaleType(ImageView.ScaleType.CENTER_CROP); view.setBackgroundColor(0xfff1f2f3); view.setContentDescription(name); if (!url.isEmpty()) NativeCatalogDetail.loadDetailCover(view, url); return view; }
    private int dp(float value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }
}
