package io.github.luckylca.bilienhance;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.graphics.Typeface;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;

/** Streams current-episode source results into one player source list. */
final class NativeCatalogSourcePicker {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor WORK = new ThreadPoolExecutor(2, 3, 30L,
            TimeUnit.SECONDS, new ArrayBlockingQueue<>(12), runnable -> {
                Thread thread = new Thread(runnable, "bcf-source-picker");
                thread.setDaemon(true);
                return thread;
            });

    static void show(Activity activity, String route) {
        NativeCatalogPlaybackBridge.PlaybackSelection episode = NativeCatalogPlaybackBridge.btEpisode(route);
        if (episode == null) {
            Toast.makeText(activity, "剧集正在加载", Toast.LENGTH_SHORT).show();
            return;
        }
        new NativeCatalogSourcePicker(activity, episode).show();
    }

    static void close(Context context, String route, CatalogIdentity subject, CatalogIdentity episode) {
        if (context == null) return;
        try {
            WORK.execute(() -> {
                try {
                    CatalogProviderClient.animekoSourceScan(context, subject, episode, route, "close", "");
                } catch (IOException unavailable) { }
            });
        } catch (RejectedExecutionException busy) { }
    }

    static void releaseTorrent(Context context, String url) {
        try {
            WORK.execute(() -> {
                try { CatalogProviderClient.releaseAnimekoBt(context, url); }
                catch (IOException unavailable) { }
            });
        } catch (RejectedExecutionException busy) { }
    }

    private final Activity activity;
    private final Context context;
    private final NativeCatalogPlaybackBridge.PlaybackSelection episode;
    private final TextView status;
    private final ProgressBar progress;
    private final ListView list;
    private final ArrayAdapter<Row> adapter;
    private final Runnable poll = () -> request(false);
    private AlertDialog dialog;
    private boolean loading;
    private boolean refreshPending;
    private CancellationSignal connecting;
    private boolean connectingBt;
    private Bundle lastSnapshot;
    private final java.util.Map<String, Boolean> expanded = new java.util.HashMap<>();
    private final java.util.Map<String, Integer> sourcePositions = new java.util.HashMap<>();

    private NativeCatalogSourcePicker(Activity activity,
            NativeCatalogPlaybackBridge.PlaybackSelection episode) {
        this.activity = activity;
        this.context = activity.getApplicationContext();
        this.episode = episode;
        status = new TextView(activity);
        status.setTextSize(14);
        status.setText("正在加载本集播放源…");
        progress = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        list = new ListView(activity);
        adapter = new ArrayAdapter<Row>(activity, android.R.layout.simple_list_item_1) {
            @Override public boolean areAllItemsEnabled() { return false; }
            @Override public boolean isEnabled(int position) {
                Row row = getItem(position);
                return row != null && (row.sourceKey != null || row.action != null);
            }
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                Row row = getItem(position);
                TextView text = new TextView(activity);
                boolean heading = row.sourceKey != null;
                text.setText(row.label);
                text.setTextSize(heading ? 16 : 14);
                text.setTypeface(null, heading ? Typeface.BOLD : Typeface.NORMAL);
                text.setTextColor(row.selected ? 0xffd94f83 : heading ? 0xff242424 : 0xff555555);
                text.setBackgroundColor(heading ? 0xfff3f4f6 : 0xffffffff);
                text.setPadding(dp(heading ? 12 : 30), dp(13), dp(12), dp(13));
                return text;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            Row row = adapter.getItem(position);
            if (row == null) return;
            if (row.sourceKey != null) {
                expanded.put(row.sourceKey, !row.expanded);
                if (lastSnapshot != null) render(lastSnapshot);
            } else if (row.action != null) select(row);
        });
    }

    private void show() {
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(18);
        panel.setPadding(padding, dp(8), padding, 0);
        panel.addView(status);
        TextView explanation = new TextView(activity);
        explanation.setText("数据源是站点，线路是该站点内本集的播放入口；点开数据源查看。BT 按发布版本列出。");
        explanation.setTextSize(12);
        explanation.setPadding(0, dp(6), 0, dp(6));
        panel.addView(explanation);
        panel.addView(progress, new LinearLayout.LayoutParams(-1, dp(12)));
        panel.addView(list, new LinearLayout.LayoutParams(-1,
                Math.min(dp(430), activity.getResources().getDisplayMetrics().heightPixels / 2)));
        dialog = new AlertDialog.Builder(activity).setTitle("数据源与线路")
                .setView(panel).setNegativeButton("关闭", null)
                .setNeutralButton("重新搜索", null).create();
        dialog.setOnDismissListener(ignored -> {
            MAIN.removeCallbacks(poll);
        });
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> request(true));
        request(false);
    }

    private int dp(int size) {
        return Math.round(size * activity.getResources().getDisplayMetrics().density);
    }

    private boolean current() {
        return dialog.isShowing() && ownsEpisode();
    }

    private boolean ownsEpisode() {
        return !activity.isFinishing() && !activity.isDestroyed()
                && NativeCatalogDetail.isForegroundRoute(activity, episode.routeToken)
                && episode.sameAs(NativeCatalogPlaybackBridge.btEpisode(episode.routeToken));
    }

    private void request(boolean refresh) {
        if (!current()) {
            if (dialog.isShowing()) dialog.dismiss();
            return;
        }
        MAIN.removeCallbacks(poll);
        if (loading) {
            refreshPending |= refresh;
            return;
        }
        if (refresh && connecting != null) return;
        loading = true;
        if (refresh) {
            status.setText("正在重新测试本集播放源…");
            progress.setIndeterminate(true);
        }
        try {
            WORK.execute(() -> {
                Bundle result = null;
                try {
                    result = CatalogProviderClient.animekoSourceScan(context, episode.subjectIdentity,
                            episode.episodeIdentity, episode.routeToken, refresh ? "refresh" : "snapshot", "");
                } catch (IOException unavailable) { }
                Bundle snapshot = result;
                MAIN.post(() -> {
                    loading = false;
                    if (!current()) {
                        if (dialog.isShowing()) dialog.dismiss();
                        return;
                    }
                    if (refreshPending) {
                        refreshPending = false;
                        request(true);
                    } else if (snapshot == null) {
                        status.setText("暂时无法读取进度，可重新测试");
                        progress.setIndeterminate(false);
                        MAIN.postDelayed(poll, 1400L);
                    } else {
                        render(snapshot);
                        if (refresh) NativeCatalogPlaybackBridge.retryAutomaticPlayback(episode.routeToken);
                    }
                });
            });
        } catch (RejectedExecutionException busy) {
            loading = false;
            MAIN.postDelayed(poll, 1400L);
        }
    }

    private void render(Bundle snapshot) {
        lastSnapshot = snapshot;
        int total = snapshot.getInt("total");
        int completed = snapshot.getInt("completed");
        String recommended = snapshot.getString("recommended_url", "");
        progress.setIndeterminate(false);
        progress.setMax(Math.max(1, total));
        progress.setProgress(completed);
        List<Row> rows = new ArrayList<>();
        int matched = 0, resolving = 0, resolved = 0;
        String active = NativeCatalogPlaybackBridge.activeScannedUrl(episode.routeToken);
        ArrayList<Bundle> sources = snapshot.getParcelableArrayList("sources");
        List<Bundle> groupedSources = sources == null ? new ArrayList<>() : new ArrayList<>(sources);
        if (sourcePositions.isEmpty())
            groupedSources.sort(java.util.Comparator.comparingInt(source -> sourceOrder(source, active)));
        for (Bundle source : groupedSources) {
            String key = source.getString("source_key", source.getString("source", ""));
            if (!sourcePositions.containsKey(key)) sourcePositions.put(key, sourcePositions.size());
        }
        groupedSources.sort(java.util.Comparator.comparingInt(source -> sourcePositions.get(
                source.getString("source_key", source.getString("source", "")))));
        for (Bundle source : groupedSources) {
            boolean bt = "rss".equals(source.getString("kind", ""));
            ArrayList<Bundle> variants = source.getParcelableArrayList("variants");
            ArrayList<Bundle> releases = source.getParcelableArrayList("releases");
            int matches = releases == null ? 0 : releases.size();
            String detail = source.getString("detail", "");
            String sourceState = stateLabel(source.getString("state", ""), detail, matches > 0);
            if ("ready".equals(source.getString("state")) && variants != null
                    && variants.stream().anyMatch(option -> option.getBoolean("needs_resolution")))
                sourceState = "已匹配线路";
            if (variants != null && variants.stream().anyMatch(option -> "resolved".equals(option.getString("resolution_state"))))
                sourceState = "地址已解析";
            if (variants != null && variants.stream().anyMatch(option -> "resolving".equals(option.getString("resolution_state"))))
                sourceState = "正在解析";
            else if (variants != null && !variants.isEmpty()
                    && variants.stream().allMatch(option -> "failed".equals(option.getString("resolution_state"))))
                sourceState = "解析失败";
            String sourceKey = source.getString("source_key", source.getString("source", ""));
            boolean activeSource = variants != null && variants.stream().anyMatch(option ->
                    !active.isEmpty() && (active.equals(option.getString("playback_url"))
                            || active.equals(option.getString("resolved_playback_url"))));
            // Keep groups still while the user is reading/selecting; live state changes
            // must not reshuffle source rows or suddenly expand another source's lines.
            if (!expanded.containsKey(sourceKey)) expanded.put(sourceKey, activeSource);
            boolean open = expanded.get(sourceKey);
            int lineCount = variants == null ? 0 : variants.size();
            rows.add(new Row((open ? "▾ " : "▸ ") + source.getString("source", "")
                    + (activeSource ? " · 当前数据源" : "") + "\n"
                    + (bt ? "BT 发布源" : "在线站点") + (source.getBoolean("custom") ? " · 自定义" : "")
                    + " · " + sourceState + (lineCount == 0 ? "" : " · " + lineCount + (bt ? " 个版本" : " 条线路")),
                    null, sourceKey, open, false));
            if (variants != null) for (Bundle option : variants) {
                String url = option.getString("playback_url", "");
                boolean selected = !active.isEmpty() && (url.equals(active)
                        || active.equals(option.getString("resolved_playback_url", "")));
                String title = bt ? option.getString("release_title", "")
                        : option.getString("channel_name", "");
                String format = bt ? "BT" : option.getString("format", "").toUpperCase(java.util.Locale.ROOT);
                String resolution = option.getString("resolution_state", "");
                matched++;
                String phase;
                if ("resolving".equals(resolution)) { phase = "正在解析…"; resolving++; }
                else if ("resolved".equals(resolution) || !option.getBoolean("needs_resolution")) {
                    phase = "地址已解析" + (format.isEmpty() ? "" : " · " + format); resolved++;
                } else if ("failed".equals(resolution)) {
                    String stage = option.getString("resolution_stage", "extract");
                    phase = ("manifest".equals(stage) ? "播放清单校验失败"
                            : "media_probe".equals(stage) ? "媒体读取校验失败" : "播放地址提取失败")
                            + " · " + stateLabel("error", option.getString("resolution_detail", ""), false);
                } else if ("cancelled".equals(resolution)) phase = "已取消，可点选重试";
                else phase = "已匹配，等待解析";
                if (selected) {
                    String playback = CatalogMedia3Kernel.playbackStatus(episode.routeToken, active);
                    if (!playback.isEmpty()) phase += " · " + playback;
                }
                String lineLabel = title.isEmpty() ? (bt ? "发布版本" : "未命名线路") : title;
                if (open) rows.add(new Row((selected ? "✓ " : "") + lineLabel
                        + (selected ? " · 当前线路" : "") + "\n" + phase
                        + (completed == total && url.equals(recommended) ? " · 推荐" : ""),
                        selected ? null : option, null, false, selected));
            }
            if (releases != null) for (Bundle release : releases) {
                boolean verified = false;
                if (variants != null) for (Bundle option : variants) {
                    if (release.getString("title", "").equals(option.getString("release_title", "")))
                        verified = true;
                }
                if (open && !verified) rows.add(new Row(release.getString("title", "") + "\n待连接的发布版本", release));
            }
        }
        if (!rows.equals(currentRows)) {
            currentRows = rows;
            int first = list.getFirstVisiblePosition();
            View top = list.getChildAt(0);
            int offset = top == null ? 0 : top.getTop();
            adapter.setNotifyOnChange(false);
            adapter.clear();
            adapter.addAll(rows);
            adapter.notifyDataSetChanged();
            if (first > 0 || offset < 0)
                list.setSelectionFromTop(Math.min(first, Math.max(0, rows.size() - 1)), offset);
        }
        status.setText(connecting != null ? (connectingBt ? "正在连接所选 BT 发布版本…" : "正在解析所选线路…")
                : "数据源搜索 " + completed + " / " + total + "\n本集匹配 " + matched
                        + " 个播放选项 · 解析中 " + resolving + " · 地址已解析 " + resolved);
        MAIN.postDelayed(poll, 750L);
    }

    private List<Row> currentRows = java.util.Collections.emptyList();

    private static int sourceOrder(Bundle source, String active) {
        ArrayList<Bundle> variants = source.getParcelableArrayList("variants");
        int rank = "rss".equals(source.getString("kind")) ? 6 : source.getBoolean("custom") ? 3 : 4;
        if (variants != null) for (Bundle option : variants) {
            if (!active.isEmpty() && (active.equals(option.getString("playback_url"))
                    || active.equals(option.getString("resolved_playback_url")))) return 0;
            if ("resolving".equals(option.getString("resolution_state"))) rank = Math.min(rank, 1);
            else if ("resolved".equals(option.getString("resolution_state"))) rank = Math.min(rank, 2);
        }
        return rank;
    }

    private static String stateLabel(String state, String detail, boolean releases) {
        switch (state) {
            case "queued": return "等待搜索";
            case "searching": return "正在搜索";
            case "testing": return releases ? "已找到发布版本，正在连接节点" : "正在测试媒体";
            case "ready": return "可播放";
            case "empty":
                if ("bt_episode".equals(detail)) return "本集无正片集号";
                if ("bt_release_missing".equals(detail)) return "未匹配到本集发布版本";
                if ("subject_missing".equals(detail)) return "作品名未匹配";
                if ("subject_other_part".equals(detail)) return "搜到同系列其他分部";
                if ("search_empty".equals(detail)) return "源搜索无结果";
                if ("subject_ambiguous".equals(detail)) return "多个作品候选，未能确认";
                if ("subject_year".equals(detail)) return "作品年份不符";
                if ("source_lists_no_playback".equals(detail)) return "站点暂无播放链接";
                if ("episode_list_empty".equals(detail)) return "源未返回剧集列表";
                if ("episode_ambiguous".equals(detail)) return "集号有冲突，未能确认";
                if ("episode_number".equals(detail)) return "源剧集表未匹配到集号";
                return "未取得匹配结果";
            case "timeout": return releases ? "已找到发布版本，测试超时" : "测试超时";
            default:
                if (detail.startsWith("HTTP ")) return detail;
                if ("bt_metadata".equals(detail)) return "已找到发布版本，种子元数据超时";
                if ("bt_piece".equals(detail)) return "已找到发布版本，首个分片超时";
                if ("bt_file".equals(detail)) return "种子缺少可唯一匹配的本集视频";
                if ("bt_expired".equals(detail)) return "BT 会话已结束，可重新连接";
                if ("media".equals(detail)) return "已找到线路，媒体测试未通过";
                if ("media_unresolved".equals(detail)) return "剧集已匹配，播放地址解析失败";
                if ("media_manifest".equals(detail)) return "播放清单无效或暂不可读";
                if ("media_probe".equals(detail)) return "未取得有效媒体数据";
                if ("catalog".equals(detail)) return "剧集目录读取失败";
                if ("network_timeout".equals(detail)) return "网络请求超时";
                if ("dns".equals(detail)) return "域名解析失败";
                if ("connect".equals(detail)) return "连接源站失败";
                if ("tls".equals(detail)) return "TLS 连接失败";
                if ("busy".equals(detail)) return "源测试繁忙";
                return "网络请求失败";
        }
    }

    private void select(Row row) {
        if (connecting != null || !current()) return;
        String token = row.action.getString("token", "");
        CancellationSignal signal = new CancellationSignal();
        connecting = signal;
        connectingBt = !token.isEmpty();
        NativeCatalogPlaybackBridge.manualSourceSelectionStarted(episode.routeToken);
        status.setText(token.isEmpty() ? "正在切换播放源…" : "正在连接所选 BT 发布版本…");
        try {
            WORK.execute(() -> {
                Bundle result = null;
                try {
                    if (token.isEmpty()) {
                        result = CatalogProviderClient.animekoSourceScan(context, episode.subjectIdentity,
                                episode.episodeIdentity, episode.routeToken, "choose",
                                row.action.getString("playback_url", ""), false, signal);
                        try {
                            result.putLong("resume_position_ms", CatalogProviderClient.catalogProgress(context,
                                    episode.subjectIdentity, episode.episodeIdentity, false, 0L));
                        } catch (IOException unavailable) { }
                    } else {
                        result = CatalogProviderClient.openAnimekoBt(context, episode.subjectIdentity,
                                episode.episodeIdentity, token, signal);
                        result.putString("format", "mp4");
                        result.putString("source_kind", "rss");
                        result.putString("source_name", result.getString("source", ""));
                    }
                } catch (IOException | RuntimeException unavailable) { }
                Bundle option = result;
                MAIN.post(() -> {
                    connecting = null;
                    boolean selected = ownsEpisode() && option != null
                            && NativeCatalogPlaybackBridge.selectScannedSource(episode, option);
                    NativeCatalogPlaybackBridge.manualSourceSelectionFinished(episode.routeToken);
                    if (!selected && option != null && !token.isEmpty())
                        releaseTorrent(context, option.getString("playback_url", ""));
                    if (selected) {
                        dialog.dismiss();
                    } else if (current()) {
                        Toast.makeText(activity, token.isEmpty() ? "切换失败，可重新测试"
                                : "BT 暂未取得视频，可尝试其他发布版本", Toast.LENGTH_SHORT).show();
                        request(false);
                    }
                    if (!selected && ownsEpisode()) NativeCatalogPlaybackBridge.retryAutomaticPlayback(episode.routeToken);
                });
            });
        } catch (RejectedExecutionException busy) {
            connecting = null;
            NativeCatalogPlaybackBridge.manualSourceSelectionFinished(episode.routeToken);
            request(false);
        }
    }

    private static final class Row {
        final String label;
        final Bundle action;
        final String sourceKey;
        final boolean expanded, selected;

        Row(String label, Bundle action) {
            this(label, action, null, false, false);
        }

        Row(String label, Bundle action, String sourceKey, boolean expanded, boolean selected) {
            this.label = label;
            this.action = action;
            this.sourceKey = sourceKey;
            this.expanded = expanded;
            this.selected = selected;
        }

        @Override public String toString() { return label; }

        private String key() {
            if (sourceKey != null) return sourceKey;
            if (action == null) return "";
            return action.getString("playback_url", action.getString("token", ""));
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Row)) return false;
            Row row = (Row) other;
            return label.equals(row.label) && key().equals(row.key());
        }

        @Override public int hashCode() { return 31 * label.hashCode() + key().hashCode(); }
    }
}
