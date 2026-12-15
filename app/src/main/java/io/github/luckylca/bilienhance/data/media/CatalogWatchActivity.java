package io.github.luckylca.bilienhance.data.media;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.ui.PlayerView;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogModels;
import io.github.luckylca.bilienhance.data.catalog.CatalogProvider;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;
import io.github.luckylca.bilienhance.data.catalog.AutomaticSourceSelection;
import io.github.luckylca.bilienhance.DanmakuOverlayView;
import io.github.luckylca.bilienhance.data.danmaku.DanmakuTimeline;
import io.github.luckylca.bilienhance.data.danmaku.ThirdPartyDanmaku;
import io.github.luckylca.bilienhance.data.media.hls.HlsFilteringSession;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** An isolated Media3 player for the catalog episode selected in the detail page. */
@OptIn(markerClass = UnstableApi.class)
public final class CatalogWatchActivity extends Activity {
    public static final String SUBJECT = "catalog_subject";
    public static final String EPISODE = "catalog_episode";
    public static final String RESUME = "catalog_resume";
    private static final String TAG = "BiliCacheFixWatch";
    private static final int PLAYBACK_BUFFER_MS = 30_000;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<CatalogModels.Episode> episodes = new ArrayList<>();
    private final ExecutorService actions = Executors.newSingleThreadExecutor();
    private final ExecutorService danmakuLoader = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Set<String> attempted = new HashSet<>();
    private String manualTorrentRoute = "";
    private Bundle sourceSnapshot;
    private AlertDialog sourceDialog;
    private ArrayAdapter<String> sourceAdapter;
    private final List<Bundle> sourceActions = new ArrayList<>();
    private CatalogIdentity subject;
    private CatalogWatchProgress history;
    private CatalogPlaybackPreferences playbackPreferences;
    private HlsFilteringSession hlsFiltering;
    private CatalogModels.Episode episode;
    private String scanRoute;
    private CancellationSignal loading;
    private ExoPlayer player;
    private PlayerView playerView;
    private DanmakuOverlayView danmaku;
    private final DanmakuTimeline timeline = new DanmakuTimeline();
    private List<ThirdPartyDanmaku> danmakuRows = Collections.emptyList();
    private CancellationSignal danmakuRequest;
    private boolean danmakuEnabled = true;
    private TextView status;
    private TextView heading;
    private Button episodeButton;
    private Button nextButton;
    private Button sourceButton;
    private int generation;
    private boolean resumed;
    private boolean wantsPlayback = true;
    private boolean choosing;
    private boolean tryingAlternatives;
    private long resumePosition;
    private long bufferStartedAt;
    private long bufferMs;
    private long playingAt;
    private long startedAt;
    private long lastProgressSaveAt;
    private String playbackUrl = "";
    private String selectedCandidate = "";
    private String resolvingCandidate = "";
    private int selectionVersion;
    private CancellationSignal selectionRequest;
    private boolean changedSlowSource;
    private boolean episodeEnded;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String caller = getCallingPackage();
        String subjectId = getIntent().getStringExtra(SUBJECT);
        String episodeId = savedInstanceState == null ? getIntent().getStringExtra(EPISODE)
                : savedInstanceState.getString(EPISODE, getIntent().getStringExtra(EPISODE));
        if (!("tv.danmaku.bili".equals(caller) || getPackageName().equals(caller))
                || !validId(subjectId) || !validId(episodeId)) {
            finish();
            return;
        }
        subject = CatalogIdentity.fromSource("animeko", "subject", subjectId);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        history = new CatalogWatchProgress(this);
        playbackPreferences = new CatalogPlaybackPreferences(this);
        buildView();
        status.setText("正在加载剧集…");
        CancellationSignal request = new CancellationSignal();
        loading = request;
        long position = savedInstanceState == null ? -1 : savedInstanceState.getLong("position");
        boolean resume = savedInstanceState == null && getIntent().getBooleanExtra(RESUME, false);
        boolean autoplay = savedInstanceState == null || savedInstanceState.getBoolean("autoplay", true);
        worker.execute(() -> loadEpisodes(episodeId, request, position, autoplay, resume));
    }

    private static boolean validId(String id) {
        return id != null && id.matches("[1-9][0-9]{0,9}");
    }

    private void buildView() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(0xff111318);
        page.setOnApplyWindowInsetsListener((view, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        Button back = new Button(this);
        back.setText("返回");
        back.setOnClickListener(view -> finish());
        bar.addView(back);
        heading = new TextView(this);
        heading.setTextSize(17);
        heading.setTextColor(0xfff3f5f9);
        heading.setMaxLines(1);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(heading, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        episodeButton = new Button(this);
        episodeButton.setText("选集");
        episodeButton.setEnabled(false);
        episodeButton.setOnClickListener(view -> showEpisodes());
        bar.addView(episodeButton);
        nextButton = new Button(this);
        nextButton.setText("下一集");
        nextButton.setEnabled(false);
        nextButton.setOnClickListener(view -> {
            CatalogModels.Episode next = nextEpisode();
            if (next != null) selectEpisode(next, history.position(subject, next.identity), true);
        });
        bar.addView(nextButton);
        sourceButton = new Button(this);
        sourceButton.setText("播放源");
        sourceButton.setEnabled(false);
        sourceButton.setOnClickListener(view -> showSources());
        bar.addView(sourceButton);
        Button danmakuButton = new Button(this);
        danmakuButton.setText("弹幕开");
        danmakuButton.setOnClickListener(view -> {
            danmakuEnabled = !danmakuEnabled;
            danmakuButton.setText(danmakuEnabled ? "弹幕开" : "弹幕关");
            danmaku.clear();
        });
        bar.addView(danmakuButton);
        Button settings = new Button(this);
        settings.setText("播放设置");
        settings.setOnClickListener(view -> showPlaybackSettings());
        bar.addView(settings);
        page.addView(bar);
        playerView = new PlayerView(this);
        playerView.setShutterBackgroundColor(0xff000000);
        danmaku = new DanmakuOverlayView(this);
        android.widget.FrameLayout overlay = playerView.getOverlayFrameLayout();
        if (overlay != null) overlay.addView(danmaku, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        page.addView(playerView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        status = new TextView(this);
        status.setTextColor(0xffe2e8f0);
        status.setGravity(Gravity.CENTER);
        status.setMinHeight((int) (36 * getResources().getDisplayMetrics().density));
        page.addView(status, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(page);
    }

    private void showPlaybackSettings() {
        String[] modes = {"智能", "所有 HLS", "关闭"};
        new AlertDialog.Builder(this).setTitle("播放设置")
                .setItems(new String[]{"HLS 插播过滤：" + modes[playbackPreferences.hlsMode().ordinal()],
                        "默认播放速度：" + playbackPreferences.speed() + "×",
                        "选源画质偏好：" + preferenceLabel(playbackPreferences.sourcePreference().resolution, false),
                        "选源字幕偏好：" + preferenceLabel(playbackPreferences.sourcePreference().language, true)}, (dialog, item) -> {
                    if (item == 0) {
                        new AlertDialog.Builder(this).setTitle("HLS 插播过滤")
                                .setSingleChoiceItems(new String[]{"智能（按来源标记）", "所有 HLS", "关闭"},
                                        playbackPreferences.hlsMode().ordinal(), (choice, mode) -> {
                                            playbackPreferences.setHlsMode(CatalogPlaybackPreferences.HlsMode.values()[mode]);
                                            choice.dismiss();
                                            android.widget.Toast.makeText(this, "下次打开播放线路时生效",
                                                    android.widget.Toast.LENGTH_SHORT).show();
                                        }).setNegativeButton("取消", null).show();
                    } else if (item == 1) {
                        float[] speeds = {.5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f};
                        String[] labels = new String[speeds.length];
                        int checked = -1;
                        for (int i = 0; i < speeds.length; i++) {
                            labels[i] = speeds[i] + "×";
                            if (speeds[i] == playbackPreferences.speed()) checked = i;
                        }
                        new AlertDialog.Builder(this).setTitle("默认播放速度")
                                .setSingleChoiceItems(labels, checked, (choice, speed) -> {
                                    playbackPreferences.setSpeed(speeds[speed]);
                                    if (player != null) player.setPlaybackSpeed(speeds[speed]);
                                    choice.dismiss();
                                }).setNegativeButton("取消", null).show();
                    } else {
                        showSourcePreference(item == 3);
                    }
                }).setNegativeButton("关闭", null).show();
    }

    private static String preferenceLabel(String value, boolean language) {
        if (value.isEmpty()) return "自动";
        if ("*".equals(value)) return "不限";
        return language ? SourceMediaProperties.languageLabel(value) : value;
    }

    private void showSourcePreference(boolean language) {
        String[] values = language ? new String[]{"", "*", "CHS", "CHT", "JPN", "ENG", "CHC"}
                : new String[]{"", "*", "2160P", "1440P", "1080P", "720P", "480P"};
        String[] labels = new String[values.length];
        AutomaticSourceSelection.Preference preference = playbackPreferences.sourcePreference();
        int checked = 0;
        for (int i = 0; i < values.length; i++) {
            labels[i] = preferenceLabel(values[i], language);
            if (values[i].equals(language ? preference.language : preference.resolution)) checked = i;
        }
        new AlertDialog.Builder(this).setTitle(language ? "选源字幕偏好（线路标记）" : "选源画质偏好（来源声明）")
                .setSingleChoiceItems(labels, checked, (dialog, index) -> {
                    playbackPreferences.setSourcePreference(language ? preference.resolution : values[index],
                            language ? values[index] : preference.language);
                    dialog.dismiss();
                    android.widget.Toast.makeText(this, "下次自动选源生效；无匹配时尝试同集其他线路",
                            android.widget.Toast.LENGTH_LONG).show();
                }).setNegativeButton("取消", null).show();
    }

    private void loadEpisodes(String episodeId, CancellationSignal request, long position,
            boolean autoplay, boolean resume) {
        try {
            String title = CatalogProviderClient.detail(this, subject, request).title;
            List<CatalogModels.Episode> available = new ArrayList<>();
            int offset = 0;
            while (true) {
                CatalogModels.Page<CatalogModels.Episode> page = CatalogProviderClient.episodes(
                        this, subject, offset, request);
                available.addAll(page.items);
                if (!page.hasMore || page.items.isEmpty()) break;
                offset += page.items.size();
            }
            CatalogModels.Episode requested = available.stream()
                    .filter(row -> episodeId.equals(row.identity.remoteKey))
                    .findFirst().orElse(null);
            String last = resume ? history.lastEpisode(subject) : "";
            CatalogModels.Episode selected = available.stream()
                    .filter(row -> last.equals(row.identity.remoteKey)).findFirst().orElse(requested);
            long start = position >= 0 || selected == null ? Math.max(0, position)
                    : history.position(subject, selected.identity);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                heading.setText(title);
                episodes.addAll(available);
                episodeButton.setEnabled(!episodes.isEmpty());
                if (selected == null) status.setText("未找到所选剧集");
                else selectEpisode(selected, start, autoplay);
            });
        } catch (Exception error) {
            displayError("剧集加载失败", 0);
        }
    }

    private void showEpisodes() {
        String[] labels = episodes.stream().map(row ->
                "第 " + episodeLabel(row) + " 集　" + row.title).toArray(String[]::new);
        new AlertDialog.Builder(this).setTitle("选集").setSingleChoiceItems(labels,
                episodes.indexOf(episode), (dialog, index) -> {
                    dialog.dismiss();
                    CatalogModels.Episode selected = episodes.get(index);
                    if (selected != episode)
                        selectEpisode(selected, history.position(subject, selected.identity), true);
                }).show();
    }

    private void selectEpisode(CatalogModels.Episode selected, long position, boolean autoplay) {
        savePosition();
        releasePlayer();
        closeScan();
        episode = selected;
        episodeEnded = false;
        nextButton.setEnabled(nextEpisode() != null);
        scanRoute = UUID.randomUUID().toString().replace("-", "");
        playbackUrl = "";
        attempted.clear();
        sourceSnapshot = null;
        choosing = false;
        tryingAlternatives = false;
        wantsPlayback = autoplay;
        resumePosition = position;
        playingAt = 0;
        bufferMs = 0;
        bufferStartedAt = 0;
        lastProgressSaveAt = 0;
        changedSlowSource = false;
        int version = ++generation;
        if (danmakuRequest != null) danmakuRequest.cancel();
        danmakuRows = Collections.emptyList();
        danmaku.clear();
        CancellationSignal request = new CancellationSignal();
        danmakuRequest = request;
        danmakuLoader.execute(() -> {
            try {
                CatalogProviderClient.loadDanmakuSources(this, selected.subjectIdentity, selected.identity,
                        AnimekoJsonApiAdapter.parseDurationMs(selected.duration), request, loaded -> {
                    ui.post(() -> {
                        if (current(version)) danmakuRows = loaded.items;
                    });
                });
            } catch (Exception unavailable) {
                if (!request.isCanceled()) Log.i(TAG, "danmakuUnavailable");
            }
        });
        sourceButton.setEnabled(true);
        sourceButton.setText("播放源");
        startedAt = SystemClock.elapsedRealtime();
        heading.setContentDescription("第 " + episodeLabel(selected) + " 集 " + selected.title);
        Log.i(TAG, "episodeSelected subject=" + subject.remoteKey
                + " episode=" + selected.identity.remoteKey + " sort=" + selected.sort);
        status.setText("第 " + episodeLabel(selected) + " 集　正在搜索播放源…");
        pollSources(version);
    }

    private void pollSources(int version) {
        if (!current(version)) return;
        CatalogIdentity selected = episode.identity;
        String route = scanRoute;
        worker.execute(() -> {
            Bundle snapshot = null;
            try {
                snapshot = CatalogProviderClient.animekoSourceScan(this, subject, selected,
                        route, "status", "", true);
            } catch (Exception error) {
                Log.i(TAG, "scanStatusFailed type=" + error.getClass().getSimpleName());
            }
            Bundle result = snapshot;
            ui.post(() -> {
                if (!current(version)) return;
                if (result == null) {
                    if (player == null && !choosing) status.setText("正在重试播放源搜索…");
                    ui.postDelayed(() -> pollSources(version), 1_500);
                    return;
                }
                sourceSnapshot = result;
                int completed = result.getInt("completed");
                int total = result.getInt("total");
                sourceButton.setText("播放源 " + completed + " / " + total);
                updateSourceDialog();
                selectAutomatic();
                if (completed < total) ui.postDelayed(() -> pollSources(version), 650);
            });
        });
    }

    private void selectAutomatic() {
        if (player != null || choosing || sourceSnapshot == null) return;
        String recommended = sourceSnapshot.getString("automatic_url", "");
        Bundle candidate = availableVariant(recommended, tryingAlternatives, "");
        if (candidate != null) openCandidate(candidate, false);
        else if (sourceSnapshot.getInt("completed") == sourceSnapshot.getInt("total"))
            status.setText(attempted.isEmpty() ? "暂无可播放线路" : "播放失败，可手动选择线路");
    }

    private Bundle availableVariant(String recommended, boolean allowAlternative, String excludeSource) {
        List<AutomaticSourceSelection.Source<Bundle>> options = new ArrayList<>();
        ArrayList<Bundle> sources = sourceSnapshot.getParcelableArrayList("sources");
        if (sources != null) {
            for (Bundle source : sources) {
                ArrayList<Bundle> variants = source.getParcelableArrayList("variants");
                if (variants == null) continue;
                List<AutomaticSourceSelection.Candidate<Bundle>> candidates = new ArrayList<>();
                for (Bundle variant : variants) {
                    String url = variant.getString("playback_url", "");
                    if (url.isEmpty() || attempted.contains(url)
                            || excludeSource.equals(variant.getString("source_key", ""))) continue;
                    if (!allowAlternative && url.equals(recommended)) return variant;
                    candidates.add(new AutomaticSourceSelection.Candidate<>(
                            variant.getInt("source_tier", 0), variant,
                            variant.getString("declared_resolution", ""),
                            variant.getStringArrayList("subtitle_languages")));
                }
                options.add(new AutomaticSourceSelection.Source<>(source.getString("source", ""),
                        !"rss".equals(source.getString("kind")), false, candidates));
            }
        }
        return allowAlternative ? AutomaticSourceSelection.chooseWebReplacement(options, item -> true,
                playbackPreferences.sourcePreference()) : null;
    }

    private void play(Bundle variant, long position, boolean manual) {
        String url = variant.getString("playback_url", "");
        String format = variant.getString("format", "");
        String sourceName = variant.getString("source_name", "播放源");
        attempted.add(url);
        playbackUrl = url;
        bufferMs = 0;
        bufferStartedAt = 0;
        playingAt = 0;
        int version = generation;
        try {
            AuthorizedMediaProxy.RouteMedia media = AuthorizedMediaProxy.playerMedia(url, format);
            DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                    .setDefaultRequestProperties(media.headers)
                    .setAllowCrossProtocolRedirects(true);
            MediaSource.Factory mediaSources = new DefaultMediaSourceFactory(http);
            if ("m3u8".equals(format) && playbackPreferences.filterHls(variant.getBoolean("source_hls_ads"))) {
                hlsFiltering = new HlsFilteringSession(http, variant.getString("source_key", ""));
                mediaSources = new HlsMediaSource.Factory(http).setPlaylistParserFactory(hlsFiltering);
            }
            ExoPlayer active = new ExoPlayer.Builder(this)
                    .setMediaSourceFactory(mediaSources)
                    .setLoadControl(new DefaultLoadControl.Builder()
                            .setBufferDurationsMs(PLAYBACK_BUFFER_MS, PLAYBACK_BUFFER_MS,
                                    DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
                                    DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
                            .setBackBuffer(PLAYBACK_BUFFER_MS, true)
                            .build())
                    .build();
            player = active;
            playerView.setPlayer(active);
            active.setPlaybackSpeed(playbackPreferences.speed());
            active.addListener(new Player.Listener() {
                private boolean rendered;

                @Override public void onPlaybackParametersChanged(PlaybackParameters parameters) {
                    if (active != player) return;
                    playbackPreferences.setSpeed(parameters.speed);
                    Log.i(TAG, "playbackSpeed value=" + parameters.speed);
                }

                @Override public void onPlaybackStateChanged(int state) {
                    if (active != player) return;
                    long now = SystemClock.elapsedRealtime();
                    if (state == Player.STATE_BUFFERING) {
                        if (rendered && bufferStartedAt == 0) bufferStartedAt = now;
                        status.setText(sourceName + " · 正在缓冲…");
                    } else {
                        if (bufferStartedAt > 0) {
                            bufferMs += now - bufferStartedAt;
                            bufferStartedAt = 0;
                        }
                        if (state == Player.STATE_READY) status.setText(sourceName + " · 第 "
                                + episodeLabel(episode) + " 集"
                                + (episode.title.isEmpty() ? "" : " · " + episode.title));
                        if (state == Player.STATE_ENDED) {
                            episodeEnded = true;
                            history.save(subject, episode.identity, 0);
                            status.setText("播放结束");
                            CatalogModels.Episode next = nextEpisode();
                            ui.post(() -> {
                                if (next != null && active == player && resumed && active.getPlayWhenReady())
                                    selectEpisode(next, history.position(subject, next.identity), true);
                            });
                        }
                    }
                }

                @Override public void onRenderedFirstFrame() {
                    if (active != player || rendered) return;
                    rendered = true;
                    playingAt = SystemClock.elapsedRealtime();
                    savePosition();
                    Log.i(TAG, "firstFrame episode=" + episode.identity.remoteKey
                            + " source=" + variant.getString("source_key", "") + " format=" + format + " elapsedMs="
                            + (playingAt - startedAt) + " durationMs=" + Math.max(0, active.getDuration()));
                    AutomaticSourceSelection.Preference preference = playbackPreferences.sourcePreference();
                    androidx.media3.common.Format video = active.getVideoFormat();
                    Log.i(TAG, "sourceProperties declaredResolution=" + variant.getString("declared_resolution", "")
                            + " subtitleLanguages=" + variant.getStringArrayList("subtitle_languages")
                            + " preferenceResolution=" + preference.resolution + " preferenceLanguage=" + preference.language
                            + " decodedWidth=" + (video == null ? -1 : video.width)
                            + " decodedHeight=" + (video == null ? -1 : video.height));
                    reportClock(version, active, variant.getString("source_key", ""), manual);
                    renderDanmaku(version, active);
                }

                @Override public void onPositionDiscontinuity(Player.PositionInfo oldPosition,
                        Player.PositionInfo newPosition, int reason) {
                    if (active != player) return;
                    danmaku.clear();
                    if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                        bufferMs = 0;
                        bufferStartedAt = 0;
                    }
                }

                @Override public void onPlayerError(PlaybackException error) {
                    if (active != player) return;
                    int httpStatus = 0;
                    Throwable cause = error;
                    for (int depth = 0; cause != null && depth < 8; depth++, cause = cause.getCause()) {
                        if (cause instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                            httpStatus = ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)
                                    cause).responseCode;
                            break;
                        }
                    }
                    Log.i(TAG, "playerError source=" + variant.getString("source_key", "")
                            + " format=" + format + " code=" + error.errorCode + " httpStatus=" + httpStatus);
                    long failedAt = active.getCurrentPosition();
                    ui.post(() -> {
                        if (active == player && current(version)) playbackFailed(failedAt);
                    });
                }
            });
            MediaItem item = new MediaItem.Builder().setUri(media.url)
                    .setMimeType("m3u8".equals(format) ? MimeTypes.APPLICATION_M3U8 : MimeTypes.VIDEO_MP4)
                    .build();
            active.setMediaItem(item, position);
            active.setPlayWhenReady(resumed && wantsPlayback);
            active.prepare();
            if (!manual && !changedSlowSource) {
                long preparingAt = SystemClock.elapsedRealtime();
                ui.postDelayed(() -> checkOpening(version, active,
                        variant.getString("source_key", ""), preparingAt), 12_000);
            }
        } catch (Exception error) {
            Log.i(TAG, "routeOpenFailed type=" + error.getClass().getSimpleName());
            ui.post(() -> {
                if (current(version) && url.equals(playbackUrl)) playbackFailed(position);
            });
        }
    }

    private void playbackFailed(long position) {
        resumePosition = position;
        if (player != null && resumed) wantsPlayback = player.getPlayWhenReady();
        releasePlayer();
        tryingAlternatives = true;
        status.setText("当前线路播放失败，正在检查备选线路…");
        selectAutomatic();
    }

    private void checkOpening(int version, ExoPlayer active, String sourceKey, long preparingAt) {
        if (!current(version) || player != active || playingAt != 0 || changedSlowSource
                || !resumed || !active.getPlayWhenReady() || choosing) return;
        long filterDelay = hlsFiltering == null ? 0 : hlsFiltering.preparationDelayMs();
        if (SystemClock.elapsedRealtime() - preparingAt < 12_000 + filterDelay) {
            ui.postDelayed(() -> checkOpening(version, active, sourceKey, preparingAt), 1_000);
            return;
        }
        if (switchSlowSource(active, sourceKey, "opening")) return;
        if (sourceSnapshot != null && sourceSnapshot.getInt("completed") < sourceSnapshot.getInt("total")
                && SystemClock.elapsedRealtime() - preparingAt < 60_000) {
            ui.postDelayed(() -> checkOpening(version, active, sourceKey, preparingAt), 2_000);
        }
    }

    private void reportClock(int version, ExoPlayer active, String sourceKey, boolean manual) {
        if (!current(version) || active != player) return;
        long now = SystemClock.elapsedRealtime();
        long stalledMs = bufferMs + (bufferStartedAt > 0 ? now - bufferStartedAt : 0);
        if (resumed && active.isPlaying() && now - lastProgressSaveAt >= 10_000) {
            savePosition();
            lastProgressSaveAt = now;
        }
        Log.i(TAG, "playbackClock episode=" + episode.identity.remoteKey
                + " positionMs=" + active.getCurrentPosition()
                + " bufferedMs=" + active.getBufferedPosition()
                + " speed=" + active.getPlaybackParameters().speed
                + " playing=" + active.isPlaying() + " rebufferMs=" + stalledMs);
        // During the opening minute, recurring stalls indicate that the chosen CDN cannot
        // keep up. Switch once, only to an already discovered online source for this episode.
        long playingMs = now - playingAt;
        if (!manual && !changedSlowSource && !choosing && resumed && active.getPlayWhenReady()
                && sourceSnapshot != null && playingMs <= 60_000 && stalledMs >= 8_000
                && stalledMs * 3 >= playingMs) switchSlowSource(active, sourceKey, "rebuffer");
        // A replacement is resolved asynchronously while this player is still alive. Keep
        // observing it until the actual handoff, including when the replacement fails.
        ui.postDelayed(() -> reportClock(version, active, sourceKey, manual), 3_000);
    }

    private boolean switchSlowSource(ExoPlayer active, String sourceKey, String phase) {
        if (sourceSnapshot == null) return false;
        Bundle alternative = availableVariant("", true, sourceKey);
        if (alternative == null || "rss".equals(alternative.getString("source_kind"))) return false;
        changedSlowSource = true;
        long position = active.getCurrentPosition();
        Log.i(TAG, "slowSourceSwitch episode=" + episode.identity.remoteKey + " phase=" + phase
                + " positionMs=" + position);
        openCandidate(alternative, false);
        return true;
    }

    private void renderDanmaku(int version, ExoPlayer active) {
        if (!current(version) || active != player) return;
        if (resumed && danmakuEnabled && active.isPlaying() && !danmakuRows.isEmpty()) {
            long position = active.getCurrentPosition();
            danmaku.setPosition(position);
            danmaku.submit(timeline.poll(scanRoute, danmakuRows, position,
                    active.getPlaybackParameters().speed).items);
        }
        ui.postDelayed(() -> renderDanmaku(version, active), 50);
    }

    private void showSources() {
        sourceAdapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1) {
            @Override public boolean areAllItemsEnabled() { return false; }
            @Override public boolean isEnabled(int position) { return sourceActions.get(position) != null; }
        };
        sourceDialog = new AlertDialog.Builder(this).setTitle("播放源")
                .setAdapter(sourceAdapter, null).setNegativeButton("关闭", null).create();
        sourceDialog.setOnDismissListener(dialog -> {
            sourceDialog = null;
            sourceAdapter = null;
            sourceActions.clear();
        });
        sourceDialog.show();
        sourceDialog.getListView().setOnItemClickListener((parent, view, index, id) -> {
            Bundle option = sourceActions.get(index);
            sourceDialog.dismiss();
            if (option != null) choose(option);
        });
        updateSourceDialog();
    }

    private void updateSourceDialog() {
        if (sourceDialog == null || sourceSnapshot == null) return;
        ArrayList<Bundle> sources = sourceSnapshot.getParcelableArrayList("sources");
        if (sources == null) return;
        List<String> labels = new ArrayList<>();
        sourceActions.clear();
        for (Bundle source : sources) {
            String name = source.getString("source", "");
            ArrayList<Bundle> variants = source.getParcelableArrayList("variants");
            ArrayList<Bundle> releases = source.getParcelableArrayList("releases");
            if (variants != null) for (Bundle variant : variants) {
                String channel = variant.getString("channel_name", variant.getString("release_title", ""));
                boolean selected = selectedCandidate.equals(variant.getString("candidate_id",
                        variant.getString("playback_url", "")));
                String resolution = variant.getString("declared_resolution", "");
                ArrayList<String> languages = variant.getStringArrayList("subtitle_languages");
                StringBuilder properties = new StringBuilder();
                if (!resolution.isEmpty()) properties.append(" · 声明 ").append(resolution);
                if (languages != null && !languages.isEmpty()) {
                    properties.append(variant.getBoolean("subtitle_from_label") ? " · 标记 " : " · 默认 ");
                    for (int i = 0; i < languages.size(); i++) {
                        if (i > 0) properties.append("/");
                        properties.append(SourceMediaProperties.languageLabel(languages.get(i)));
                    }
                }
                labels.add((selected ? "✓ " : "") + name + (channel.isEmpty() ? "" : " · " + channel) + properties);
                sourceActions.add(variant);
            }
            if (releases != null) for (Bundle release : releases) {
                labels.add(name + " · " + release.getString("title", "BT"));
                sourceActions.add(release);
            }
            if ((variants == null || variants.isEmpty()) && (releases == null || releases.isEmpty())) {
                labels.add(name + " · " + sourceState(source));
                sourceActions.add(null);
            }
        }
        sourceDialog.setTitle("播放源 " + sourceSnapshot.getInt("completed")
                + " / " + sourceSnapshot.getInt("total"));
        // Keep the list position while background sources finish.
        int firstVisible = sourceDialog.getListView().getFirstVisiblePosition();
        android.view.View firstRow = sourceDialog.getListView().getChildAt(0);
        int offset = firstRow == null ? 0 : firstRow.getTop();
        sourceAdapter.setNotifyOnChange(false);
        sourceAdapter.clear();
        sourceAdapter.addAll(labels);
        sourceAdapter.notifyDataSetChanged();
        sourceDialog.getListView().setSelectionFromTop(firstVisible, offset);
    }

    private static String sourceState(Bundle source) {
        String detail = source.getString("detail", "");
        switch (source.getString("state", "")) {
            case "queued": return "等待搜索";
            case "searching": return "搜索作品和剧集";
            case "testing": return "解析线路";
            case "timeout": return "搜索超时";
            case "empty":
                if ("source_lists_no_playback".equals(detail)) return "站点暂无播放链接";
                if ("subject_missing".equals(detail)) return "作品名未匹配";
                if (detail.startsWith("episode_")) return "未找到本集";
                return "无匹配结果";
            default: return detail.startsWith("HTTP ") ? detail : "线路不可用";
        }
    }

    private void choose(Bundle option) {
        openCandidate(option, true);
    }

    private void openCandidate(Bundle option, boolean manual) {
        String candidateId = option.getString("candidate_id", option.getString("playback_url", ""));
        if (choosing && (!manual || candidateId.equals(resolvingCandidate))) return;
        int version = generation;
        int choiceVersion = ++selectionVersion;
        CatalogIdentity selected = episode.identity;
        String route = scanRoute;
        long position = player == null ? resumePosition : player.getCurrentPosition();
        if (selectionRequest != null) selectionRequest.cancel();
        CancellationSignal choiceRequest = new CancellationSignal();
        selectionRequest = choiceRequest;
        choosing = true;
        resolvingCandidate = candidateId;
        attempted.add(candidateId);
        status.setText(option.getString("source_name", "播放源") + " · 正在解析播放地址…");
        actions.execute(() -> {
            String token = option.getString("token", "");
            Bundle resolved = null;
            long resolvingAt = SystemClock.elapsedRealtime();
            try {
                resolved = token.isEmpty()
                        ? CatalogProviderClient.animekoSourceScan(this, subject, selected, route,
                                manual ? "choose" : "open", option.getString("playback_url", ""), true, choiceRequest)
                        : CatalogProviderClient.openAnimekoBt(this, subject, selected, token, choiceRequest);
            } catch (Exception unavailable) {
                Log.i(TAG, "sourceResolveFailed source=" + option.getString("source_key", "")
                        + " type=" + unavailable.getClass().getSimpleName()
                        + " elapsedMs=" + (SystemClock.elapsedRealtime() - resolvingAt));
            }
            Bundle result = resolved;
            ui.post(() -> {
                if (!current(version) || choiceVersion != selectionVersion) {
                    if (result != null) AuthorizedMediaProxy.releaseRoute(result.getString("playback_url", ""));
                    return;
                }
                choosing = false;
                resolvingCandidate = "";
                selectionRequest = null;
                if (result == null || !result.getBoolean(CatalogProvider.KEY_OK, false)) {
                    if (player != null) {
                        changedSlowSource = false;
                        if (!manual && resumed && player.getPlayWhenReady() && !player.isPlaying()) {
                            // The old route is still stalled and the proposed replacement did
                            // not resolve. Release the stalled player so selection can advance.
                            playbackFailed(player.getCurrentPosition());
                        } else status.setText("切源未成功，保留当前播放");
                        return;
                    }
                    tryingAlternatives = true;
                    status.setText("所选线路暂不可用，正在检查其他线路…");
                    selectAutomatic();
                    return;
                }
                long switchPosition = player == null ? position : player.getCurrentPosition();
                if (player != null && resumed) wantsPlayback = player.getPlayWhenReady();
                releasePlayer();
                if (!token.isEmpty()) manualTorrentRoute = result.getString("playback_url", "");
                selectedCandidate = candidateId;
                if (manual) startedAt = SystemClock.elapsedRealtime();
                play(result, switchPosition, manual);
            });
        });
    }

    private boolean current(int version) {
        return !isFinishing() && !isDestroyed() && version == generation;
    }

    private static String episodeLabel(CatalogModels.Episode episode) {
        return episode.sort == Math.rint(episode.sort)
                ? Long.toString((long) episode.sort) : Double.toString(episode.sort);
    }

    private void displayError(String message, int version) {
        runOnUiThread(() -> {
            if (current(version)) status.setText(message);
        });
    }

    private void closeScan() {
        if (selectionRequest != null) selectionRequest.cancel();
        selectionRequest = null;
        if (loading != null) loading.cancel();
        if (scanRoute == null || episode == null) return;
        String route = scanRoute;
        CatalogIdentity selected = episode.identity;
        worker.execute(() -> {
            try {
                CatalogProviderClient.animekoSourceScan(this, subject, selected, route, "close", "", true);
            } catch (Exception ignored) { }
        });
        scanRoute = null;
    }

    private void releasePlayer() {
        if (hlsFiltering != null) {
            hlsFiltering.close();
            hlsFiltering = null;
        }
        if (player != null) {
            ExoPlayer active = player;
            player = null;
            playerView.setPlayer(null);
            active.release();
        }
        if (!manualTorrentRoute.isEmpty()) {
            AuthorizedMediaProxy.releaseTorrentRoute(manualTorrentRoute);
            manualTorrentRoute = "";
        }
    }

    private CatalogModels.Episode nextEpisode() {
        if (episode == null || episode.type != 0) return null;
        String today = java.time.LocalDate.now().toString();
        CatalogModels.Episode next = null;
        for (CatalogModels.Episode row : episodes) {
            if (row.type != 0 || row.sort <= episode.sort
                    || (next != null && row.sort >= next.sort)) continue;
            next = row;
        }
        return next != null && next.airDate.compareTo(today) <= 0 ? next : null;
    }

    private void savePosition() {
        if (player != null && playingAt != 0 && !episodeEnded)
            history.save(subject, episode.identity, player.getCurrentPosition());
    }

    @Override protected void onPause() {
        super.onPause();
        savePosition();
        resumed = false;
        if (player != null) {
            wantsPlayback = player.getPlayWhenReady();
            player.pause();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (player != null) player.setPlayWhenReady(wantsPlayback);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (episode == null) return;
        state.putString(EPISODE, episode.identity.remoteKey);
        state.putLong("position", player == null ? resumePosition : player.getCurrentPosition());
        state.putBoolean("autoplay", player == null || !resumed ? wantsPlayback : player.getPlayWhenReady());
    }

    @Override protected void onDestroy() {
        generation++;
        ui.removeCallbacksAndMessages(null);
        if (sourceDialog != null) sourceDialog.dismiss();
        releasePlayer();
        closeScan();
        worker.shutdown();
        actions.shutdown();
        if (danmakuRequest != null) danmakuRequest.cancel();
        danmakuLoader.shutdown();
        super.onDestroy();
    }
}
