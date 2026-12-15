package io.github.luckylca.bilienhance;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import android.os.OperationCanceledException;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;
import android.widget.MediaController;

import io.github.luckylca.bilienhance.data.danmaku.AnimekoDanmakuSource;
import io.github.luckylca.bilienhance.data.danmaku.ThirdPartyDanmaku;
import io.github.luckylca.bilienhance.data.danmaku.DanmakuTimeline;
import io.github.luckylca.bilienhance.data.danmaku.DanmakuWindowLoader;
import io.github.luckylca.bilienhance.data.catalog.BangumiCatalogAdapter;
import io.github.luckylca.bilienhance.data.catalog.AnimekoCatalogAdapter;
import io.github.luckylca.bilienhance.data.catalog.AnimekoCatalogSource;
import io.github.luckylca.bilienhance.data.catalog.BangumiCatalogSource;
import io.github.luckylca.bilienhance.data.catalog.CatalogSource;
import io.github.luckylca.bilienhance.data.catalog.AnimekoMediaSourceCatalog;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;
import io.github.luckylca.bilienhance.data.catalog.CatalogModels;
import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.media.BuiltinMediaSourceRegistry;
import io.github.luckylca.bilienhance.data.media.MediaPlaybackAuthorization;
import io.github.luckylca.bilienhance.data.media.PlaybackObservation;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final String STATE_LAB_OPEN = "lab_open";
    private FrameLayout screens;
    private CacheSettingsView settingsView;
    private ScrollView laboratoryView;
    private TextView danmakuSourceStatus;
    private TextView catalogSourceStatus;
    private TextView builtInMediaSourcesStatus;
    private EditText catalogKeyword;
    private Button catalogSearchButton;
    private Button catalogSourceButton;
    private Button catalogSelectSubjectButton;
    private Button catalogSearchPrevious;
    private Button catalogSearchNext;
    private Button catalogEpisodePrevious;
    private Button catalogEpisodeNext;
    private Button catalogSelectEpisodeButton;
    private Button catalogMatchButton;
    private Button labChannelButton;
    private Button labSourceSwitchButton;
    private Button labPlayButton;
    private Button labPreviewButton;
    private Button labSpeedButton;
    private Button labAlignDanmakuButton;
    private TextView labPlaybackStatus;
    private VideoView labVideo;
    private DanmakuOverlayView labDanmakuOverlay;
    /** Persisted site -> standard mappings; the lab reuses them instead of matching again. */
    private io.github.luckylca.bilienhance.data.catalog.StandardEpisodeMappingStore standardMappings;
    private double selectedCatalogEpisodeSort = Double.NaN;
    private TextView labDanmakuStatus;
    private CatalogIdentity labCanonicalEpisode;
    private CancellationSignal activeLabDanmaku;
    private List<ThirdPartyDanmaku> labDanmaku = java.util.Collections.emptyList();
    private DanmakuTimeline labTimeline = new DanmakuTimeline();
    private String labDanmakuSummary = "";
    private boolean labDanmakuNeedsDuration;
    private CancellationSignal activeLabPlayback;
    private CancellationSignal activeLabSwitch;
    private boolean labLeaseBound;
    private String labSourceLabel = "";
    private String labCurrentSourceProvider = "";
    private String labPlaybackUrl = "";
    private IBinder labPreviewClient;
    private boolean labPrepared;
    private boolean labBuffering;
    private final PlaybackObservation labObservation = new PlaybackObservation();
    private long labLastPosition = -1;
    private MediaPlayer labPlayer;
    private float labSpeed = 1.0f;
    private CatalogIdentity labChannelEpisodeIdentity;
    private int labNextStartMs;
    private boolean labResumePlaying = true;
    private boolean labTimelineNeedsCalibration;
    private long labTimelineOffsetMs;
    private final Handler labHandler = new Handler(Looper.getMainLooper());
    private final Runnable labPositionUpdate = new Runnable() {
        @Override public void run() {
            if (!labPrepared || labVideo == null || activeLabPlayback == null) return;
            try {
                int position = labVideo.getCurrentPosition();
                boolean playing = labVideo.isPlaying();
                boolean observed = labObservation.sample(android.os.SystemClock.elapsedRealtime(),
                        position, playing, labBuffering);
                if (labLastPosition >= 0 && Math.abs(position - labLastPosition) > 2000
                        && labCanonicalEpisode != null && !labTimelineNeedsCalibration)
                    labDanmakuStatus.setText(labDanmakuSummary + "\n已定位，等待当前位置的弹幕。");
                labLastPosition = position;
                labPlaybackStatus.setText("来源：" + labSourceLabel + "；位置 "
                        + position / 1000 + " / "
                        + labVideo.getDuration() / 1000 + " 秒；状态："
                        + (labBuffering ? "缓冲" : playing ? "播放" : "暂停或等待") + "；倍速 " + labSpeed
                        + (observed ? "；播放位置连续推进 10 秒" : "；连续播放待观察"));
                if (playing && labCanonicalEpisode != null
                        && !labTimelineNeedsCalibration) {
                    DanmakuTimeline.Batch due = labTimeline.poll("lab|" + labCanonicalEpisode.key,
                            labDanmaku, DanmakuTimeline.positionWithOffset(position,
                                    labTimelineOffsetMs), labSpeed);
                    if (labDanmakuOverlay != null) {
                        labDanmakuOverlay.setPosition(DanmakuTimeline.positionWithOffset(
                                position, labTimelineOffsetMs));
                        labDanmakuOverlay.submit(due.items);
                    }
                    if (!due.items.isEmpty()) {
                        ThirdPartyDanmaku item = due.items.get(due.items.size() - 1);
                        labDanmakuStatus.setText(labDanmakuSummary + "\n叠加层绘制 "
                                + (labDanmakuOverlay == null ? -1 : labDanmakuOverlay.lastPainted())
                                + " 条 · 同步弹幕 " + item.playTimeMillis + " ms · "
                                + item.location.name() + " · #"
                                + String.format(java.util.Locale.ROOT, "%06X", item.nativeRgbColor())
                                + "：" + item.text);
                    }
                }
            } catch (RuntimeException ignored) { }
            labHandler.postDelayed(this, 250);
        }
    };
    private final ServiceConnection labLease = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) { }
        @Override public void onServiceDisconnected(ComponentName name) { }
    };
    private Button animekoDanmakuButton;
    private Button animekoMediaProbeButton;
    private TextView animekoMediaProbeStatus;
    private Button subjectReviewsButton;
    private TextView subjectReviewsStatus;
    // Catalog state is only read or changed on the activity UI thread.
    private List<CatalogModels.Subject> catalogResults = java.util.Collections.emptyList();
    private CatalogModels.Page<CatalogModels.Subject> catalogPage;
    private CatalogModels.Subject selectedCatalogSubject;
    private CatalogModels.Page<CatalogModels.Episode> catalogEpisodePage;
    private String lastCatalogKeyword = "";
    private CancellationSignal activeCatalogRequest;
    private String selectedCatalogProvider = "bangumi";
    private static final ExecutorService SOURCE_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final ExecutorService MEDIA_SOURCE_EXECUTOR = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "BiliCacheFix-MediaSourceRegistry");
        thread.setDaemon(true);
        return thread;
    });
    private CatalogIdentity selectedCatalogEpisodeIdentity;
    private CancellationSignal activeDanmakuRequest;
    private CancellationSignal activeCommentRequest;
    private CancellationSignal activeMediaSourceRequest;
    private String sourceCheckResult;

    @Override
    protected void onDestroy() {
        stopLabPlayback();
        cancelCatalogRequest();
        cancelDanmakuRequest();
        cancelCommentRequest();
        cancelMediaSourceRequest();
        super.onDestroy();
    }

    @Override protected void onStop() {
        stopLabPlayback();
        clearLabDanmaku();
        super.onStop();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        screens = new FrameLayout(this);
        screens.setFitsSystemWindows(true);
        screens.setBackgroundColor(CacheSettingsView.BACKGROUND);
        getWindow().getDecorView().setSystemUiVisibility(
                android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                        | android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        getWindow().setStatusBarColor(CacheSettingsView.BACKGROUND);
        getWindow().setNavigationBarColor(CacheSettingsView.BACKGROUND);
        settingsView = new CacheSettingsView(this, () -> refreshAnimekoDefaultMediaSources(true),
                this::showLaboratory);
        screens.addView(settingsView);
        setContentView(screens);
        if (savedInstanceState != null && savedInstanceState.getBoolean(STATE_LAB_OPEN)) {
            showLaboratory();
        }
        dispatchLabAction(getIntent());
    }

    @Override
    protected void onResume() {
        super.onResume();
        settingsView.refreshSettings();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean(STATE_LAB_OPEN, isLaboratoryVisible());
    }

    @Override
    public void onBackPressed() {
        if (isLaboratoryVisible()) showSettings();
        else super.onBackPressed();
    }

    private boolean isLaboratoryVisible() {
        return laboratoryView != null && laboratoryView.getVisibility() == android.view.View.VISIBLE;
    }

    private void showLaboratory() {
        if (laboratoryView == null) {
            laboratoryView = createLaboratoryPage();
            screens.addView(laboratoryView);
            standardMappings = new io.github.luckylca.bilienhance.data.catalog.StandardEpisodeMappingStore(
                    new java.io.File(getFilesDir(), "catalog-mappings"));
            standardMappings.load();
            if (activeMediaSourceRequest == null && sourceCheckResult == null) {
                refreshAnimekoDefaultMediaSources(false);
            } else if (sourceCheckResult != null) {
                builtInMediaSourcesStatus.setText(sourceCheckResult);
            }
        }
        settingsView.setVisibility(android.view.View.GONE);
        laboratoryView.setVisibility(android.view.View.VISIBLE);
    }

    private void showSettings() {
        stopLabPlayback();
        clearLabDanmaku();
        cancelCommentRequest();
        laboratoryView.setVisibility(android.view.View.GONE);
        settingsView.setVisibility(android.view.View.VISIBLE);
        settingsView.refreshSettings();
    }

    private ScrollView createLaboratoryPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setFocusableInTouchMode(true);
        int padding = dp(24);
        page.setPadding(padding, padding, padding, padding);

        Button back = new Button(this);
        back.setText("返回设置");
        back.setOnClickListener(view -> showSettings());
        page.addView(back, matchWrap());

        TextView title = new TextView(this);
        title.setText("实验工具");
        title.setTextSize(24);
        page.addView(title, matchWrap());

        TextView experimentNote = new TextView(this);
        experimentNote.setText("阶段一实验：在 B 站官方播放器中播放 Creative Commons Attribution 3.0 授权的 Big Buck Bunny MP4/HLS 测试媒体，不使用 B 站稿件或账号接口。");
        experimentNote.setTextSize(14);
        experimentNote.setPadding(0, dp(28), 0, dp(8));
        page.addView(experimentNote, matchWrap());

        Button nativePlayerTest = new Button(this);
        nativePlayerTest.setText("在 B 站原生播放器测试 MP4");
        page.addView(nativePlayerTest, matchWrap());

        Button nativeHlsTest = new Button(this);
        nativeHlsTest.setText("在 B 站原生播放器测试本地 HLS");
        page.addView(nativeHlsTest, matchWrap());

        Button nativeHlsUnknownDurationTest = new Button(this);
        nativeHlsUnknownDurationTest.setText("测试本地 HLS 未知时长能否播放");
        page.addView(nativeHlsUnknownDurationTest, matchWrap());

        Button nativeChronosRenderTest = new Button(this);
        nativeChronosRenderTest.setText("本地 HLS 验证 B 站原生弹幕绘制");
        page.addView(nativeChronosRenderTest, matchWrap());
        TextView nativeChronosRenderNote = new TextView(this);
        nativeChronosRenderNote.setText("使用本机 CC BY Big Buck Bunny HLS 夹具和测试标记，确认 B 站 Chronos 是否实际绘制；不代表 Animeko 弹幕已通过端到端验收。");
        nativeChronosRenderNote.setTextSize(13);
        page.addView(nativeChronosRenderNote, matchWrap());

        Button nativeCatalogPlayerBridgeTest = new Button(this);
        nativeCatalogPlayerBridgeTest.setText("测试原生番剧页播放授权测试片");
        page.addView(nativeCatalogPlayerBridgeTest, matchWrap());
        Button nativeCatalogPlayerHlsBridgeTest = new Button(this);
        nativeCatalogPlayerHlsBridgeTest.setText("测试原生番剧页播放本地授权 HLS");
        page.addView(nativeCatalogPlayerHlsBridgeTest, matchWrap());
        TextView nativeCatalogPlayerBridgeNote = new TextView(this);
        nativeCatalogPlayerBridgeNote.setText("独立测试作品：Big Buck Bunny（CC BY 3.0）。MP4/HLS 入口只验证 B 站原生 OGV 播放链，不代表 Animeko/Bangumi 条目已获得播放源。");
        nativeCatalogPlayerBridgeNote.setTextSize(13);
        page.addView(nativeCatalogPlayerBridgeNote, matchWrap());

        animekoDanmakuButton = new Button(this);
        animekoDanmakuButton.setText("读取所选 Animeko 剧集弹幕");
        page.addView(animekoDanmakuButton, matchWrap());
        danmakuSourceStatus = new TextView(this);
        danmakuSourceStatus.setTextSize(14);
        danmakuSourceStatus.setPadding(0, dp(8), 0, dp(8));
        danmakuSourceStatus.setText("此数据源样例仅验证读取与字段映射，不会注入不匹配的测试视频。");
        page.addView(danmakuSourceStatus, matchWrap());

        TextView catalogNote = new TextView(this);
        catalogNote.setText("第三方目录诊断：Bangumi 与 Animeko 公开动画目录在独立模块进程只读访问。B 站原生搜索及 OGV 原生详情/分集列表已接入；授权媒体播放、弹幕和评论仍在开发。");
        catalogNote.setTextSize(14);
        catalogNote.setPadding(0, dp(20), 0, dp(8));
        page.addView(catalogNote, matchWrap());

        builtInMediaSourcesStatus = new TextView(this);
        builtInMediaSourcesStatus.setTextSize(14);
        builtInMediaSourcesStatus.setPadding(0, dp(4), 0, dp(8));
        builtInMediaSourcesStatus.setText("已内置 Animeko 默认源快照，无需手工设置；正在检查更新与播放授权…");
        page.addView(builtInMediaSourcesStatus, matchWrap());

        catalogKeyword = new EditText(this);
        catalogKeyword.setSingleLine(true);
        catalogKeyword.setHint("输入作品名称（动画或电视剧）");
        catalogKeyword.setText("葬送的芙莉莲");
        page.addView(catalogKeyword, matchWrap());

        catalogSourceButton = new Button(this);
        catalogSourceButton.setText("目录来源：Bangumi（点击切换 Animeko）");
        page.addView(catalogSourceButton, matchWrap());

        catalogSearchButton = new Button(this);
        catalogSearchButton.setText("搜索当前目录来源");
        page.addView(catalogSearchButton, matchWrap());

        LinearLayout searchPaging = new LinearLayout(this);
        searchPaging.setOrientation(LinearLayout.HORIZONTAL);
        catalogSearchPrevious = new Button(this);
        catalogSearchPrevious.setText("上一页");
        catalogSearchNext = new Button(this);
        catalogSearchNext.setText("下一页");
        searchPaging.addView(catalogSearchPrevious, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        searchPaging.addView(catalogSearchNext, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        page.addView(searchPaging, matchWrap());

        catalogSelectSubjectButton = new Button(this);
        catalogSelectSubjectButton.setText("选择作品并读取详情/剧集");
        page.addView(catalogSelectSubjectButton, matchWrap());

        LinearLayout episodePaging = new LinearLayout(this);
        episodePaging.setOrientation(LinearLayout.HORIZONTAL);
        catalogEpisodePrevious = new Button(this);
        catalogEpisodePrevious.setText("剧集上一页");
        catalogEpisodeNext = new Button(this);
        catalogEpisodeNext.setText("剧集下一页");
        episodePaging.addView(catalogEpisodePrevious, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        episodePaging.addView(catalogEpisodeNext, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        page.addView(episodePaging, matchWrap());

        catalogSelectEpisodeButton = new Button(this);
        catalogSelectEpisodeButton.setText("选择剧集并检查命名空间 ID");
        page.addView(catalogSelectEpisodeButton, matchWrap());

        catalogMatchButton = new Button(this);
        catalogMatchButton.setText("检查站源剧集与 Animeko 的标准身份");
        page.addView(catalogMatchButton, matchWrap());

        labChannelButton = new Button(this);
        labChannelButton.setText("选择当前剧集的线路");
        page.addView(labChannelButton, matchWrap());
        labSourceSwitchButton = new Button(this);
        labSourceSwitchButton.setText("切换同一标准剧集的播放源");
        page.addView(labSourceSwitchButton, matchWrap());
        labPlayButton = new Button(this);
        labPlayButton.setText("独立播放所选站源剧集");
        page.addView(labPlayButton, matchWrap());
        labPreviewButton = new Button(this);
        labPreviewButton.setText("独立试听待验证的源规则");
        page.addView(labPreviewButton, matchWrap());
        labSpeedButton = new Button(this);
        labSpeedButton.setText("独立播放器倍速：1.0×");
        page.addView(labSpeedButton, matchWrap());
        labAlignDanmakuButton = new Button(this);
        labAlignDanmakuButton.setText("校准弹幕时间偏移");
        page.addView(labAlignDanmakuButton, matchWrap());
        labPlaybackStatus = new TextView(this);
        labPlaybackStatus.setText("仅使用所选源；视频和弹幕同步功能仍在开发。");
        page.addView(labPlaybackStatus, matchWrap());
        labDanmakuStatus = new TextView(this);
        labDanmakuStatus.setText("标准剧集身份尚未确认，未加载弹幕。");
        page.addView(labDanmakuStatus, matchWrap());
        labVideo = new VideoView(this);
        // Visible: the surface has to be on screen for a person to watch it, and a hidden surface also
        // makes "is the overlay really drawn" impossible to answer from a screenshot.
        labVideo.setVisibility(android.view.View.VISIBLE);
        android.widget.FrameLayout videoBox = new android.widget.FrameLayout(this);
        videoBox.addView(labVideo, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        labDanmakuOverlay = new DanmakuOverlayView(this);
        videoBox.addView(labDanmakuOverlay, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        page.addView(videoBox, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(220)));
        MediaController labController = new MediaController(this);
        labController.setAnchorView(labVideo);
        labVideo.setMediaController(labController);
        labVideo.setOnInfoListener((player, what, extra) -> {
            if (player != labPlayer) return false;
            if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START)
                labObservation.renderedVideoFrame();
            else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) labBuffering = true;
            else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) labBuffering = false;
            return false;
        });
        labVideo.setOnPreparedListener(player -> {
            labPrepared = true;
            labPlayer = player;
            labBuffering = false;
            labObservation.reset();
            try { player.setPlaybackParams(player.getPlaybackParams().setSpeed(labSpeed)); }
            catch (RuntimeException unsupported) { labSpeed = 1.0f; }
            labSpeedButton.setText("独立播放器倍速：" + labSpeed + "×");
            if (labNextStartMs > 0) labVideo.seekTo(labNextStartMs);
            if (labResumePlaying) labVideo.start();
            else labVideo.pause();
            labNextStartMs = 0;
            labResumePlaying = true;
            labHandler.removeCallbacks(labPositionUpdate);
            labHandler.post(labPositionUpdate);
            updateCatalogControls();
            if (labDanmakuNeedsDuration && labCanonicalEpisode != null)
                loadLabDanmaku(labCanonicalEpisode);
        });
        labVideo.setOnErrorListener((player, what, extra) -> {
            labPrepared = false;
            labPlayer = null;
            labHandler.removeCallbacks(labPositionUpdate);
            CancellationSignal failedRequest = activeLabPlayback;
            labVideo.post(() -> {
                if (activeLabPlayback != failedRequest) return;
                stopLabPlayback();
                labPlaybackStatus.setText("独立播放器无法播放（" + what + ", " + extra + "）。");
            });
            return true;
        });
        labVideo.setOnCompletionListener(player -> {
            labPrepared = false;
            labPlayer = null;
            labHandler.removeCallbacks(labPositionUpdate);
            labPlaybackStatus.setText("播放结束：" + labSourceLabel);
            updateCatalogControls();
        });

        catalogSourceStatus = new TextView(this);
        catalogSourceStatus.setTextSize(14);
        catalogSourceStatus.setPadding(0, dp(8), 0, dp(16));
        catalogSourceStatus.setText("尚未搜索；不会访问 B 站账户或写入评论和弹幕。");
        page.addView(catalogSourceStatus, matchWrap());
        animekoMediaProbeButton = new Button(this);
        animekoMediaProbeButton.setText("检查内置播放源搜索/剧集（不请求播放地址）");
        page.addView(animekoMediaProbeButton, matchWrap());
        animekoMediaProbeStatus = new TextView(this);
        animekoMediaProbeStatus.setTextSize(14);
        page.addView(animekoMediaProbeStatus, matchWrap());
        subjectReviewsButton = new Button(this);
        subjectReviewsButton.setText("查看作品评价");
        page.addView(subjectReviewsButton, matchWrap());
        subjectReviewsStatus = new TextView(this);
        subjectReviewsStatus.setTextSize(14);
        subjectReviewsStatus.setText("选择作品或剧集后查看只读评论。");
        page.addView(subjectReviewsStatus, matchWrap());
        Button episodeComments = new Button(this);
        episodeComments.setText("查看单集评论");
        episodeComments.setOnClickListener(view -> {
            CatalogIdentity selected = selectedCatalogEpisodeIdentity;
            CatalogIdentity episode = selected != null && "animeko".equals(selected.provider)
                    ? selected : labCanonicalEpisode;
            if (episode == null) {
                subjectReviewsStatus.setText("请先选择一集 Animeko 剧集，或将站源剧集匹配到标准剧集。");
                return;
            }
            fetchComments(episode, 1, "", "");
        });
        page.addView(episodeComments, matchWrap());
        catalogSourceButton.setOnClickListener(v -> switchCatalogSource());
        catalogSearchButton.setOnClickListener(v -> searchCatalogFirstPage());
        catalogSearchPrevious.setOnClickListener(v -> {
            if (catalogPage != null && catalogPage.offset > 0)
                loadCatalogSearchPage(lastCatalogKeyword,
                        Math.max(0, catalogPage.offset - catalogPage.limit));
        });
        catalogSearchNext.setOnClickListener(v -> {
            if (catalogPage != null && catalogPage.hasMore)
                loadCatalogSearchPage(lastCatalogKeyword, catalogPage.nextOffset());
        });
        catalogSelectSubjectButton.setOnClickListener(v -> chooseCatalogSubject());
        catalogEpisodePrevious.setOnClickListener(v -> {
            if (catalogEpisodePage != null && catalogEpisodePage.offset > 0)
                loadCatalogEpisodePage(catalogEpisodePage.offset - catalogEpisodePage.limit);
        });
        catalogEpisodeNext.setOnClickListener(v -> {
            if (catalogEpisodePage != null && catalogEpisodePage.hasMore)
                loadCatalogEpisodePage(catalogEpisodePage.nextOffset());
        });
        catalogSelectEpisodeButton.setOnClickListener(v -> chooseCatalogEpisode());
        catalogMatchButton.setOnClickListener(v -> matchSelectedCanonicalEpisode());
        labChannelButton.setOnClickListener(v -> chooseLabChannel());
        labSourceSwitchButton.setOnClickListener(v -> chooseLabSource());
        labPlayButton.setOnClickListener(v -> playSelectedSourceInLab());
        labPreviewButton.setOnClickListener(v -> showPendingSourcePreview());
        labSpeedButton.setOnClickListener(v -> cycleLabSpeed());
        labAlignDanmakuButton.setOnClickListener(v -> calibrateLabDanmaku());
        animekoMediaProbeButton.setOnClickListener(v -> probeAnimekoMediaMetadata());
        subjectReviewsButton.setOnClickListener(v -> fetchSelectedSubjectReviews());
        updateCatalogControls();

        nativePlayerTest.setOnClickListener(view -> launchNativePlayerTest());
        nativeHlsTest.setOnClickListener(view -> launchNativeHlsTest());
        nativeHlsUnknownDurationTest.setOnClickListener(view -> launchNativePlayerTest(
                NativePlayerExperiment.ACTION_HLS_UNKNOWN_DURATION_TEST));
        nativeChronosRenderTest.setOnClickListener(view -> launchNativePlayerTest(
                NativePlayerExperiment.ACTION_DANMAKU_RENDER_TEST));
        nativeCatalogPlayerBridgeTest.setOnClickListener(view -> launchNativeCatalogPlayerBridgeTest());
        nativeCatalogPlayerHlsBridgeTest.setOnClickListener(
                view -> launchNativeCatalogPlayerHlsBridgeTest());
        animekoDanmakuButton.setOnClickListener(view -> fetchAnimekoSample(animekoDanmakuButton));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(page);
        page.requestFocus();
        return scroll;
    }

    private void refreshAnimekoDefaultMediaSources(boolean forceRefresh) {
        if (activeMediaSourceRequest != null) return;
        CancellationSignal signal = new CancellationSignal();
        activeMediaSourceRequest = signal;
        settingsView.showSourceCheck("正在获取 Animeko 官方订阅…", true);
        MEDIA_SOURCE_EXECUTOR.execute(() -> {
            String status;
            try {
                BuiltinMediaSourceRegistry registry =
                        CatalogProviderClient.animekoDefaultMediaSources(this, signal, forceRefresh);
                status = describeSourceCheck(registry, forceRefresh);
            } catch (IOException | RuntimeException error) {
                status = "检查失败，请稍后重试。";
            }
            String result = status;
            runOnUiThread(() -> {
                if (activeMediaSourceRequest != signal || isFinishing() || isDestroyed()) return;
                activeMediaSourceRequest = null;
                sourceCheckResult = result;
                settingsView.showSourceCheck(result, false);
                if (builtInMediaSourcesStatus != null) builtInMediaSourcesStatus.setText(result);
            });
        });
    }

    private String describeSourceCheck(BuiltinMediaSourceRegistry registry, boolean forceRefresh) {
        StringBuilder status = new StringBuilder();
        if (registry.failedSubscriptions.isEmpty()) {
            status.append(forceRefresh ? "官方订阅已检查" : "官方订阅诊断");
        } else {
            status.append("订阅获取失败 ").append(String.join("、", registry.failedSubscriptions))
                    .append("\n已沿用最近快照或内置配置");
        }
        status.append("\n内置 ").append(MediaPlaybackAuthorization.authorizedSourceCount())
                .append(" 个 CSS1 源适配，BT1 可在 Animeko 详情中按集选择");
        if (!registry.updates.isEmpty()) {
            int unchanged = 0, changed = 0, optionGaps = 0, unsupported = 0, removed = 0;
            List<String> newSources = new ArrayList<>();
            for (BuiltinMediaSourceRegistry.Update update : registry.updates) {
                switch (update.status) {
                    case "unchanged": unchanged++; break;
                    case "pending_validation":
                        changed++;
                        if (!update.protocolIssue.isEmpty()) optionGaps++;
                        break;
                    case "pending_authorization":
                        newSources.add(update.id.substring(update.id.lastIndexOf(':') + 1));
                        break;
                    case "unsupported_protocol":
                    case "invalid_configuration": unsupported++; break;
                    case "missing_from_subscription": removed++; break;
                }
            }
            status.append("\nCSS1 ").append(unchanged).append(" 个配置一致，")
                    .append(changed).append(" 个变更待验证");
            if (optionGaps > 0) {
                status.append("\n其中 ").append(optionGaps).append(" 个包含暂不支持的选项");
            }
            if (!newSources.isEmpty()) {
                status.append("\n").append(newSources.size()).append(" 个新源待审核");
                if (newSources.size() <= 4) status.append("（").append(String.join("、", newSources)).append("）");
            }
            if (unsupported > 0) status.append("\n").append(unsupported).append(" 个协议不兼容");
            if (removed > 0) status.append("\n").append(removed).append(" 个上游已移除");
        }
        return status.toString();
    }

    private void probeAnimekoMediaMetadata() {
        String keyword = catalogKeyword == null ? "" : catalogKeyword.getText().toString().trim();
        if (keyword.isEmpty() || keyword.length() > 120) {
            animekoMediaProbeStatus.setText("请输入 1–120 个字符的作品名。");
            return;
        }
        CancellationSignal signal = beginCatalogRequest();
        animekoMediaProbeButton.setEnabled(false);
        animekoMediaProbeStatus.setText("正在请求内置 JSON API 的搜索与详情元数据；不会调用播放解析。");
        SOURCE_EXECUTOR.execute(() -> {
            try {
                CatalogProviderClient.AnimekoSourceProbe probe =
                        CatalogProviderClient.probeAnimekoJsonApi(this, keyword, signal);
                StringBuilder result = new StringBuilder("内置 JSON API 元数据请求成功：搜索返回 ")
                        .append(probe.searchCount).append(" 条，严格同名 ")
                        .append(probe.exactCount).append(" 条");
                for (CatalogProviderClient.AnimekoSourceProbe.Subject subject : probe.subjects) {
                    result.append("\n").append(subject.title).append(" · ")
                            .append(subject.episodeCount).append(" 集 / ")
                            .append(subject.channelCount).append(" 线路");
                }
                if (!probe.failedSubscriptions.isEmpty())
                    result.append("\n订阅更新失败，当前使用 APK 内置快照。");
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed() && !signal.isCanceled())
                        animekoMediaProbeStatus.setText(result.toString());
                });
            } catch (IOException | RuntimeException error) {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed() && !signal.isCanceled())
                        animekoMediaProbeStatus.setText("内置 JSON API 元数据请求失败："
                                + describeAnimekoProbeError(error));
                });
            } finally {
                runOnUiThread(() -> {
                    if (activeCatalogRequest == signal) activeCatalogRequest = null;
                    if (!isFinishing() && !isDestroyed()) animekoMediaProbeButton.setEnabled(true);
                });
            }
        });
    }

    private void fetchSelectedSubjectReviews() {
        if (selectedCatalogSubject == null) {
            subjectReviewsStatus.setText("请先选择一部作品。");
            return;
        }
        CatalogIdentity subject = selectedCatalogSubject.identity;
        if (subject.provider.startsWith("animeko_src_")) {
            subjectReviewsStatus.setText("正在匹配 Animeko 作品…");
            CancellationSignal signal = new CancellationSignal();
            cancelCommentRequest();
            activeCommentRequest = signal;
            String query = lastCatalogKeyword;
            SOURCE_EXECUTOR.execute(() -> {
                CatalogIdentity mapped = null;
                try {
                    mapped = CatalogProviderClient.lookupStandardSubject(this, subject);
                    if (mapped == null && !query.isEmpty())
                        mapped = CatalogProviderClient.matchCanonicalSubject(this, subject, query, signal);
                } catch (IOException | RuntimeException ignored) {
                    // An ambiguous or unavailable match stays unmapped.
                }
                CatalogIdentity canonical = mapped;
                runOnUiThread(() -> {
                    if (activeCommentRequest != signal || isFinishing() || isDestroyed()) return;
                    activeCommentRequest = null;
                    if (canonical == null) {
                        subjectReviewsStatus.setText("没有匹配到唯一的 Animeko 作品。");
                    } else {
                        fetchComments(canonical, 1, "", "");
                    }
                });
            });
            return;
        }
        fetchComments(subject, 1, "", "");
    }

    private void fetchComments(CatalogIdentity identity, int page, String provider, String after) {
        fetchComments(identity, page, provider, after, "");
    }

    private void fetchComments(CatalogIdentity identity, int page, String provider, String after,
            String parent) {
        cancelCommentRequest();
        CancellationSignal signal = new CancellationSignal();
        activeCommentRequest = signal;
        subjectReviewsStatus.setText("正在读取评论…");
        SOURCE_EXECUTOR.execute(() -> {
            try {
                CatalogProviderClient.PublicReviewPage result = "episode".equals(identity.kind)
                        ? CatalogProviderClient.fetchAnimekoEpisodeComments(this, identity, after, parent, signal)
                        : CatalogProviderClient.fetchPublicReviews(this, identity, page, provider, signal);
                runOnUiThread(() -> {
                    if (activeCommentRequest != signal || isFinishing() || isDestroyed()) return;
                    activeCommentRequest = null;
                    subjectReviewsStatus.setText(result.bangumiUnavailable
                            ? "Bangumi 评论暂不可用" : "已读取 " + result.reviews.size() + " 条评论");
                    showComments(identity, result, parent);
                });
            } catch (IOException | RuntimeException error) {
                runOnUiThread(() -> {
                    if (activeCommentRequest != signal || isFinishing() || isDestroyed()) return;
                    activeCommentRequest = null;
                    subjectReviewsStatus.setText("评论暂不可用，请稍后重试。");
                });
            }
        });
    }

    private void showComments(CatalogIdentity identity, CatalogProviderClient.PublicReviewPage result,
            String parent) {
        String title = !parent.isEmpty() ? "评论回复"
                : "episode".equals(identity.kind) ? "单集评论" : "作品评价";
        AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle(title)
                .setNegativeButton("关闭", null);
        if (result.hasMore) {
            dialog.setPositiveButton("下一页", (view, action) -> fetchComments(identity,
                    "episode".equals(identity.kind) ? 1 : result.page + 1,
                    result.sourceProvider, result.nextCursor, parent));
        }
        if (result.reviews.isEmpty()) {
            dialog.setMessage(result.bangumiUnavailable ? "Bangumi 评论暂不可用" : "暂无评论");
        } else {
            String[] labels = new String[result.reviews.size()];
            for (int index = 0; index < labels.length; index++) {
                CatalogProviderClient.PublicReview review = result.reviews.get(index);
                String body = review.body.isEmpty() ? review.summary : review.body;
                labels[index] = review.sourceName + " · " + review.authorName + "\n"
                        + (body.length() > 120 ? body.substring(0, 120) + "…" : body);
            }
            dialog.setItems(labels, (view, index) -> {
                CatalogProviderClient.PublicReview review = result.reviews.get(index);
                AlertDialog.Builder detail = new AlertDialog.Builder(this)
                        .setTitle(review.sourceName + " · " + review.authorName)
                        .setMessage(review.body.isEmpty() ? review.summary : review.body)
                        .setPositiveButton("返回列表", (viewDialog, action) -> showComments(identity, result, parent));
                if (review.replyCount > 0) {
                    detail.setNeutralButton("查看回复", (viewDialog, action) ->
                            fetchComments(identity, 1, "animeko", "", review.id));
                }
                detail.show();
            });
        }
        dialog.show();
    }

    private void cancelCommentRequest() {
        CancellationSignal signal = activeCommentRequest;
        activeCommentRequest = null;
        if (signal != null) signal.cancel();
        if (subjectReviewsButton != null && !isFinishing() && !isDestroyed())
            subjectReviewsButton.setEnabled(true);
    }

    private String describeAnimekoProbeError(Throwable error) {
        if (error instanceof IOException) {
            String message = error.getMessage();
            // CatalogProvider returns only bounded exception class names and HTTP status here;
            // never show raw request URLs, headers, or response bodies in the UI.
            if (message != null && message.startsWith("catalog provider error:"))
                return message.length() > 180 ? message.substring(0, 180) : message;
        }
        return describeCatalogError(error);
    }

    private void cancelMediaSourceRequest() {
        CancellationSignal active = activeMediaSourceRequest;
        activeMediaSourceRequest = null;
        if (active != null) active.cancel();
    }

    private void launchNativePlayerTest() {
        launchNativePlayerTest(NativePlayerExperiment.ACTION_TEST);
    }

    private void launchNativeHlsTest() {
        launchNativePlayerTest(NativePlayerExperiment.ACTION_HLS_TEST);
    }

    private void launchNativeCatalogPlayerBridgeTest() {
        launchNativeCatalogPlayerBridgeTest(NativeCatalogDetail.ACTION_PLAYER_BRIDGE_TEST);
    }

    private void launchNativeCatalogPlayerHlsBridgeTest() {
        launchNativeCatalogPlayerBridgeTest(NativeCatalogDetail.ACTION_PLAYER_BRIDGE_HLS_TEST);
    }

    private void launchNativeCatalogPlayerBridgeTest(String action) {
        Intent intent = new Intent(action);
        intent.setComponent(new ComponentName(
                "tv.danmaku.bili", "tv.danmaku.bili.ui.intent.IntentHandlerActivity"));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(intent);
        } catch (Throwable error) {
            Toast.makeText(this, "无法启动官方番剧播放桥测试："
                    + error.getClass().getSimpleName(), Toast.LENGTH_LONG).show();
        }
    }

    private void launchNativePlayerTest(String action) {
        Intent intent = new Intent(action);
        intent.setComponent(new ComponentName(
                "tv.danmaku.bili",
                "tv.danmaku.bili.ui.intent.IntentHandlerActivity"));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(intent);
        } catch (Throwable error) {
            Toast.makeText(this,
                    "无法启动 B 站测试入口：" + error.getClass().getSimpleName(),
                    Toast.LENGTH_LONG).show();
        }
    }

    private void fetchAnimekoSample(Button button) {
        CatalogIdentity episode = selectedCatalogEpisodeIdentity;
        if (episode == null || !"animeko".equals(episode.provider)
                || !"episode".equals(episode.kind)) {
            danmakuSourceStatus.setText("请先切换到 Animeko，明确选择作品和剧集；不会使用固定样例 ID。");
            return;
        }
        cancelDanmakuRequest();
        CancellationSignal requestSignal = new CancellationSignal();
        activeDanmakuRequest = requestSignal;
        button.setEnabled(false);
        danmakuSourceStatus.setText("正在从 Animeko 读取 " + episode.key + " 的公开弹幕…");
        SOURCE_EXECUTOR.execute(() -> {
            try {
                java.util.ArrayList<ThirdPartyDanmaku> items = new java.util.ArrayList<>();
                String token = "";
                int offset = 0;
                int filtered = 0;
                boolean saturated = false;
                do {
                    CatalogProviderClient.DanmakuWindowPage page =
                            CatalogProviderClient.fetchDanmakuWindowPage(this, episode,
                                    0, -1, token, offset, requestSignal);
                    token = page.snapshotToken;
                    items.addAll(page.items);
                    filtered = page.filteredCount;
                    saturated = page.mayBeTruncated;
                    offset = page.nextOffset;
                } while (offset >= 0);
                long firstTime = items.isEmpty() ? -1L : items.get(0).playTimeMillis;
                long lastTime = items.isEmpty() ? -1L : items.get(items.size() - 1).playTimeMillis;
                final int filteredCount = filtered;
                final boolean possiblyTruncated = saturated;
                runOnUiThread(() -> {
                    if (activeDanmakuRequest != requestSignal || requestSignal.isCanceled()
                            || isFinishing() || isDestroyed()) return;
                    danmakuSourceStatus.setText(
                            "Animeko 接口读取成功：" + items.size() + " 条；时间范围 "
                                    + firstTime + "–" + lastTime + " ms；过滤 " + filteredCount
                                    + " 条。" + (possiblyTruncated ? "来源达到单次上限，可能尚有弹幕；需分时间段读取。" : "")
                                    + "弹幕文本未展示，也未注入播放器。");
                });
            } catch (IOException | RuntimeException error) {
                runOnUiThread(() -> {
                    if (activeDanmakuRequest != requestSignal || isFinishing() || isDestroyed()) return;
                    danmakuSourceStatus.setText("Animeko 接口读取失败：" + error.getClass().getSimpleName());
                });
            } finally {
                runOnUiThread(() -> {
                    if (activeDanmakuRequest != requestSignal) return;
                    activeDanmakuRequest = null;
                    if (!isFinishing() && !isDestroyed()) button.setEnabled(true);
                });
            }
        });
    }

    private void cancelDanmakuRequest() {
        CancellationSignal signal = activeDanmakuRequest;
        activeDanmakuRequest = null;
        if (signal != null) signal.cancel();
        if (animekoDanmakuButton != null && !isFinishing() && !isDestroyed())
            animekoDanmakuButton.setEnabled(true);
    }

    private void searchCatalogFirstPage() {
        stopLabPlayback();
        clearLabDanmaku();
        cancelDanmakuRequest();
        String keyword = catalogKeyword.getText().toString().trim();
        if (keyword.isEmpty() || keyword.length() > 100) {
            catalogSourceStatus.setText("请输入 1–100 个字符的作品名称。");
            return;
        }
        lastCatalogKeyword = keyword;
        catalogPage = null;
        catalogResults = java.util.Collections.emptyList();
        selectedCatalogSubject = null;
        catalogEpisodePage = null;
        selectedCatalogEpisodeIdentity = null;
        resetLabChannel();
        updateCatalogControls();
        loadCatalogSearchPage(keyword, 0);
    }

    private void loadCatalogSearchPage(String keyword, int offset) {
        String provider = selectedCatalogProvider;
        CancellationSignal requestSignal = beginCatalogRequest();
        catalogSearchButton.setEnabled(false);
        catalogSearchPrevious.setEnabled(false);
        catalogSearchNext.setEnabled(false);
        catalogSelectSubjectButton.setEnabled(false);
        catalogSourceStatus.setText("正在读取 " + provider + " 公开目录…");
        SOURCE_EXECUTOR.execute(() -> {
            try {
                CatalogModels.Page<CatalogModels.Subject> result =
                        CatalogProviderClient.search(this, provider, keyword,
                                offset, requestSignal);
                runOnUiThread(() -> {
                    if (!isCatalogRequestCurrent(requestSignal)) return;
                    catalogPage = result;
                    catalogResults = result.items;
                    selectedCatalogSubject = null;
                    catalogEpisodePage = null;
                    selectedCatalogEpisodeIdentity = null;
                    resetLabChannel();
                    catalogSourceStatus.setText(formatSearchPage(provider, result));
                    updateCatalogControls();
                });
            } catch (IOException | org.json.JSONException | RuntimeException error) {
                runOnUiThread(() -> {
                    if (!isCatalogRequestCurrent(requestSignal)) return;
                    catalogSourceStatus.setText("目录搜索失败：" + describeCatalogError(error));
                    updateCatalogControls();
                });
            } finally {
                runOnUiThread(() -> {
                    if (activeCatalogRequest != requestSignal) return;
                    activeCatalogRequest = null;
                    if (!isFinishing() && !isDestroyed()) {
                        catalogSearchButton.setEnabled(true);
                        updateCatalogControls();
                    }
                });
            }
        });
    }

    private String formatSearchPage(String provider,
                                    CatalogModels.Page<CatalogModels.Subject> result) {
        int first = result.items.isEmpty() ? 0 : result.offset + 1;
        int last = result.offset + result.items.size();
        StringBuilder text = new StringBuilder(provider).append(" 搜索：");
        if (result.totalKnown) text.append("共 ").append(result.total).append(" 项");
        else text.append("总数未知");
        text.append("；当前 ").append(first).append("–").append(last)
                .append("（offset=").append(result.offset).append("）");
        for (int i = 0; i < result.items.size(); i++) {
            CatalogModels.Subject item = result.items.get(i);
            text.append("\n").append(result.offset + i + 1).append(". ")
                    .append(item.title).append(" · ").append(subjectTypeName(item.type))
                    .append(" [").append(item.identity.key).append("]");
        }
        return text.toString();
    }

    private void chooseCatalogSubject() {
        List<CatalogModels.Subject> choices = catalogResults;
        if (choices.isEmpty()) {
            catalogSourceStatus.setText("请先执行一次成功的目录搜索。");
            return;
        }
        String[] labels = new String[choices.size()];
        for (int i = 0; i < choices.size(); i++) {
            CatalogModels.Subject item = choices.get(i);
            labels[i] = item.title + " · " + subjectTypeName(item.type)
                    + " (" + item.identity.key + ")";
        }
        new AlertDialog.Builder(this).setTitle("明确选择作品；季、特别篇与衍生作分别保留")
                .setItems(labels, (dialog, index) -> loadCatalogSubject(choices.get(index)))
                .setNegativeButton("取消", null).show();
    }

    private void loadCatalogSubject(CatalogModels.Subject subject) {
        stopLabPlayback();
        clearLabDanmaku();
        cancelDanmakuRequest();
        selectedCatalogSubject = null;
        catalogEpisodePage = null;
        selectedCatalogEpisodeIdentity = null;
        resetLabChannel();
        updateCatalogControls();
        catalogSelectSubjectButton.setEnabled(false);
        catalogSourceStatus.setText("正在读取 " + subject.identity.key + " 的详情和剧集目录…");
        String sourceQuery = lastCatalogKeyword;
        CancellationSignal requestSignal = beginCatalogRequest();
        SOURCE_EXECUTOR.execute(() -> {
            try {
                CatalogModels.Subject detail = CatalogProviderClient.detail(
                        this, subject.identity, sourceQuery, requestSignal);
                CatalogModels.Page<CatalogModels.Episode> episodes =
                        CatalogProviderClient.episodes(this, subject.identity, 0,
                                sourceQuery, requestSignal);
                runOnUiThread(() -> {
                    if (!isCatalogRequestCurrent(requestSignal)) return;
                    selectedCatalogSubject = detail;
                    catalogEpisodePage = episodes;
                    catalogSourceStatus.setText(formatSubjectAndEpisodes(detail, episodes));
                    updateCatalogControls();
                });
            } catch (IOException | org.json.JSONException | RuntimeException error) {
                runOnUiThread(() -> {
                    if (!isCatalogRequestCurrent(requestSignal)) return;
                    catalogSourceStatus.setText("读取作品/剧集失败：" + describeCatalogError(error));
                    updateCatalogControls();
                });
            } finally {
                runOnUiThread(() -> {
                    if (activeCatalogRequest != requestSignal) return;
                    activeCatalogRequest = null;
                    if (!isFinishing() && !isDestroyed()) {
                        catalogSelectSubjectButton.setEnabled(true);
                        updateCatalogControls();
                    }
                });
            }
        });
    }

    private void loadCatalogEpisodePage(int offset) {
        CatalogModels.Subject subject = selectedCatalogSubject;
        if (subject == null) return;
        String sourceQuery = lastCatalogKeyword;
        catalogEpisodeNext.setEnabled(false);
        catalogEpisodePrevious.setEnabled(false);
        catalogSelectEpisodeButton.setEnabled(false);
        catalogSourceStatus.setText("正在读取 " + subject.identity.key + " 的剧集 offset=" + offset + "…");
        CancellationSignal requestSignal = beginCatalogRequest();
        SOURCE_EXECUTOR.execute(() -> {
            try {
                CatalogModels.Page<CatalogModels.Episode> result =
                        CatalogProviderClient.episodes(this, subject.identity, offset,
                                sourceQuery, requestSignal);
                runOnUiThread(() -> {
                    if (!isCatalogRequestCurrent(requestSignal)) return;
                    catalogEpisodePage = result;
                    catalogSourceStatus.setText(formatSubjectAndEpisodes(subject, result));
                    updateCatalogControls();
                });
            } catch (IOException | org.json.JSONException | RuntimeException error) {
                runOnUiThread(() -> {
                    if (!isCatalogRequestCurrent(requestSignal)) return;
                    catalogSourceStatus.setText("读取剧集页失败：" + describeCatalogError(error));
                    updateCatalogControls();
                });
            } finally {
                runOnUiThread(() -> {
                    if (activeCatalogRequest != requestSignal) return;
                    activeCatalogRequest = null;
                    if (!isFinishing() && !isDestroyed()) updateCatalogControls();
                });
            }
        });
    }

    private CancellationSignal beginCatalogRequest() {
        cancelCatalogRequest();
        activeCatalogRequest = new CancellationSignal();
        return activeCatalogRequest;
    }

    private void cancelCatalogRequest() {
        CancellationSignal signal = activeCatalogRequest;
        activeCatalogRequest = null;
        if (signal != null) signal.cancel();
    }

    private boolean isCatalogRequestCurrent(CancellationSignal signal) {
        return activeCatalogRequest == signal && !signal.isCanceled()
                && !isFinishing() && !isDestroyed();
    }

    private String formatSubjectAndEpisodes(CatalogModels.Subject subject,
                                             CatalogModels.Page<CatalogModels.Episode> page) {
        StringBuilder text = new StringBuilder(subject.title).append(" [")
                .append(subject.identity.key).append("]\n")
                .append("类型：").append(subjectTypeName(subject.type));
        if (!subject.airDate.isEmpty()) text.append(" · 日期：").append(subject.airDate);
        if (!subject.platform.isEmpty()) text.append(" · 平台：").append(subject.platform);
        if (subject.episodeCount >= 0) text.append(" · 作品集数：").append(subject.episodeCount);
        text.append("\n").append(subject.identity.provider).append(" 剧集：");
        if (page.totalKnown) text.append(page.total).append(" 项");
        else text.append("共 ").append(page.items.size()).append(" 项（完整详情已载入）");
        text.append("；当前页 offset=")
                .append(page.offset).append("，返回 ").append(page.items.size()).append(" 项");
        for (CatalogModels.Episode episode : page.items) {
            text.append("\n").append(episode.sort).append(" ")
                    .append(episode.title.isEmpty() ? episode.originalTitle : episode.title)
                    .append(" · ").append(episodeTypeName(episode.type))
                    .append(" [").append(episode.identity.key).append("]");
        }
        text.append("\n来源命名空间 ID 尚未自动跨源匹配；也不是播放地址或 B 站稿件 ID。");
        return text.toString();
    }

    private void chooseCatalogEpisode() {
        CatalogModels.Page<CatalogModels.Episode> page = catalogEpisodePage;
        if (page == null || page.items.isEmpty()) {
            catalogSourceStatus.setText("请先选择作品并成功读取剧集目录。");
            return;
        }
        String[] labels = new String[page.items.size()];
        for (int i = 0; i < page.items.size(); i++) {
            CatalogModels.Episode episode = page.items.get(i);
            labels[i] = episode.sort + " · "
                    + (episode.title.isEmpty() ? episode.originalTitle : episode.title)
                    + " · " + episodeTypeName(episode.type)
                    + " (" + episode.identity.key + ")";
        }
        new AlertDialog.Builder(this).setTitle("选择目录剧集（不代表可播放）")
                .setItems(labels, (dialog, index) -> selectCatalogEpisode(page.items.get(index)))
                .setNegativeButton("取消", null).show();
    }

    /** Select one catalog episode; the dialog and the intent-driven driver share this body. */
    private void selectCatalogEpisode(CatalogModels.Episode episode) {
        stopLabPlayback();
        clearLabDanmaku();
        cancelDanmakuRequest();
        selectedCatalogEpisodeIdentity = episode.identity;
        selectedCatalogEpisodeSort = episode.sort;
        resetLabChannel();
        catalogSourceStatus.setText("已选择 " + episode.identity.key + "，所属作品 "
                + episode.subjectIdentity.key + "；只允许用此来源 ID 读取同源数据，不会转成 aid/cid。");
        updateCatalogControls();
    }

    private void chooseLabSource() {
        CatalogModels.Subject subject = selectedCatalogSubject;
        CatalogIdentity episode = selectedCatalogEpisodeIdentity;
        CatalogIdentity standard = labCanonicalEpisode;
        if (subject == null || episode == null || standard == null || !labPrepared
                || labCurrentSourceProvider.isEmpty()) {
            labPlaybackStatus.setText("请先播放站源剧集并确认标准剧集身份。");
            return;
        }
        String currentProvider = labCurrentSourceProvider;
        CancellationSignal currentPlayback = activeLabPlayback;
        CancellationSignal signal = beginCatalogRequest();
        catalogSourceStatus.setText("正在读取已授权来源…");
        SOURCE_EXECUTOR.execute(() -> {
            try {
                List<CatalogProviderClient.LabSource> all = CatalogProviderClient.labSources(this, signal);
                ArrayList<CatalogProviderClient.LabSource> choices = new ArrayList<>();
                for (CatalogProviderClient.LabSource source : all)
                    if (!source.provider.equals(currentProvider)) choices.add(source);
                runOnUiThread(() -> {
                    if (!isCatalogRequestCurrent(signal) || !episode.equals(selectedCatalogEpisodeIdentity)
                            || !standard.equals(labCanonicalEpisode) || currentPlayback != activeLabPlayback
                            || !currentProvider.equals(labCurrentSourceProvider)) return;
                    String[] labels = new String[choices.size()];
                    for (int i = 0; i < choices.size(); i++) {
                        CatalogProviderClient.LabSource item = choices.get(i);
                        labels[i] = (item.name.isEmpty() ? item.provider : item.name)
                                + (item.provider.equals(subject.identity.provider) ? "（原始来源）" : "");
                    }
                    new AlertDialog.Builder(this).setTitle("选择同一集的来源")
                            .setItems(labels, (dialog, index) -> {
                                if (!episode.equals(selectedCatalogEpisodeIdentity)
                                        || !standard.equals(labCanonicalEpisode)
                                        || currentPlayback != activeLabPlayback) return;
                                CatalogProviderClient.LabSource selected = choices.get(index);
                                if (selected.provider.equals(subject.identity.provider)) {
                                    if (labPrepared) {
                                        labNextStartMs = Math.max(0, labVideo.getCurrentPosition());
                                        labResumePlaying = labVideo.isPlaying();
                                    }
                                    labTimelineNeedsCalibration = true;
                                    labTimelineOffsetMs = 0;
                                    labTimeline = new DanmakuTimeline();
                                    labDanmakuStatus.setText(labDanmakuSummary
                                            + " 媒体时间轴待确认，弹幕暂停，需校准。");
                                    playSelectedSourceInLab();
                                } else switchLabSource(subject, episode, standard, selected);
                            }).setNegativeButton("取消", null).show();
                });
            } catch (IOException | RuntimeException failure) {
                runOnUiThread(() -> {
                    if (isCatalogRequestCurrent(signal))
                        catalogSourceStatus.setText("读取来源失败：" + describeCatalogError(failure));
                });
            } finally {
                runOnUiThread(() -> {
                    if (activeCatalogRequest != signal) return;
                    activeCatalogRequest = null;
                    if (!isFinishing() && !isDestroyed()) updateCatalogControls();
                });
            }
        });
    }

    /**
     * Pick another source for the same standard episode without the chooser dialog.
     *
     * <p>The chooser is a dialog, which the intent driver cannot press, so this path resolves the same
     * candidate list and takes one entry - {@code lab_index} when given, otherwise the first source that
     * is not the one currently playing. Switching is what experiment 264 measured by hand; this makes it
     * repeatable.
     */
    private String requestLabSourceSwitch(int index, String name) {
        CatalogModels.Subject subject = selectedCatalogSubject;
        CatalogIdentity episode = selectedCatalogEpisodeIdentity;
        CatalogIdentity standard = labCanonicalEpisode;
        if (subject == null || episode == null || standard == null || !labPrepared
                || labCurrentSourceProvider.isEmpty())
            return "not ready: play the site episode first";
        String currentProvider = labCurrentSourceProvider;
        CancellationSignal currentPlayback = activeLabPlayback;
        CancellationSignal signal = beginCatalogRequest();
        SOURCE_EXECUTOR.execute(() -> {
            try {
                List<CatalogProviderClient.LabSource> all = CatalogProviderClient.labSources(this, signal);
                ArrayList<CatalogProviderClient.LabSource> choices = new ArrayList<>();
                for (CatalogProviderClient.LabSource source : all)
                    if (!source.provider.equals(currentProvider)) choices.add(source);
                if (choices.isEmpty()) {
                    android.util.Log.i(LAB_TAG, "switch outcome=no_other_source");
                    return;
                }
                StringBuilder names = new StringBuilder();
                for (CatalogProviderClient.LabSource item : choices)
                    names.append(names.length() == 0 ? "" : ", ").append(item.name)
                            .append("|").append(item.provider);
                android.util.Log.i(LAB_TAG, "switchCandidates " + names);
                int pick = index < 0 ? 0 : Math.min(index, choices.size() - 1);
                if (name != null && !name.isEmpty()) {
                    pick = -1;
                    for (int i = 0; i < choices.size(); i++) {
                        CatalogProviderClient.LabSource item = choices.get(i);
                        if (item.name.contains(name) || item.provider.contains(name)) {
                            pick = i;
                            break;
                        }
                    }
                    if (pick < 0) {
                        android.util.Log.i(LAB_TAG, "switch outcome=no_candidate_named " + name);
                        return;
                    }
                }
                CatalogProviderClient.LabSource selected = choices.get(pick);
                final int chosen = pick;
                runOnUiThread(() -> {
                    if (!isCatalogRequestCurrent(signal)
                            || !episode.equals(selectedCatalogEpisodeIdentity)
                            || !standard.equals(labCanonicalEpisode)
                            || currentPlayback != activeLabPlayback) return;
                    android.util.Log.i(LAB_TAG, "switch from=" + currentProvider
                            + " to=" + selected.provider + " index=" + chosen
                            + " candidates=" + choices.size());
                    switchLabSource(subject, episode, standard, selected);
                });
            } catch (IOException | RuntimeException failure) {
                android.util.Log.i(LAB_TAG, "switch outcome=error_"
                        + failure.getClass().getSimpleName());
            } finally {
                runOnUiThread(() -> {
                    if (activeCatalogRequest == signal) activeCatalogRequest = null;
                });
            }
        });
        return "requested source switch index=" + index;
    }

    private void switchLabSource(CatalogModels.Subject subject, CatalogIdentity episode,
            CatalogIdentity standard, CatalogProviderClient.LabSource selected) {
        if (activeLabPlayback == null || !episode.equals(selectedCatalogEpisodeIdentity)
                || !standard.equals(labCanonicalEpisode)) return;
        if (activeLabSwitch != null) activeLabSwitch.cancel();
        CancellationSignal signal = new CancellationSignal();
        CancellationSignal previousPlayback = activeLabPlayback;
        activeLabSwitch = signal;
        IBinder client = new android.os.Binder();
        String query = lastCatalogKeyword;
        labSourceSwitchButton.setEnabled(false);
        catalogSourceStatus.setText("正在验证所选来源的同一标准剧集；当前视频继续播放…");
        SOURCE_EXECUTOR.execute(() -> {
            try {
                Bundle result = CatalogProviderClient.resolveLabCandidate(this, subject.identity,
                        episode, standard, query, selected.provider, client, signal);
                String route = result.getString("playback_url", "");
                runOnUiThread(() -> {
                    if (activeLabSwitch != signal || signal.isCanceled()
                            || activeLabPlayback != previousPlayback || !episode.equals(selectedCatalogEpisodeIdentity)
                            || !standard.equals(labCanonicalEpisode) || isFinishing() || isDestroyed()) {
                        releaseLabRoute(route);
                        return;
                    }
                    int position = labPrepared ? Math.max(0, labVideo.getCurrentPosition()) : 0;
                    boolean playing = labPrepared && labVideo.isPlaying();
                    activeLabSwitch = null;
                    stopLabPlayback();
                    try {
                        labLeaseBound = bindService(new Intent(this, CatalogProxyLeaseService.class),
                                labLease, Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
                    } catch (RuntimeException failure) { labLeaseBound = false; }
                    if (!labLeaseBound) {
                        releaseLabRoute(route);
                        labPlaybackStatus.setText("无法保持独立媒体服务运行。");
                        return;
                    }
                    activeLabPlayback = signal;
                    labPreviewClient = client;
                    labCurrentSourceProvider = selected.provider;
                    labSourceLabel = result.getString("source_name", selected.name) + " · "
                            + result.getString("channel_name", "") + " · "
                            + result.getString("format", "").toUpperCase(java.util.Locale.ROOT);
                    labPlaybackUrl = route;
                    labNextStartMs = position;
                    labResumePlaying = playing;
                    labTimelineNeedsCalibration = true;
                    labTimelineOffsetMs = 0;
                    labTimeline = new DanmakuTimeline();
                    labDanmakuStatus.setText(labDanmakuSummary + " 媒体时间轴待确认，弹幕暂停，需校准。");
                    catalogSourceStatus.setText("已选择 " + selected.name + "；保持标准剧集，尝试恢复播放位置。");
                    labPlaybackStatus.setText("已选择 " + labSourceLabel + "；正在准备播放器…");
                    labVideo.setVisibility(android.view.View.VISIBLE);
                    labVideo.setVideoURI(Uri.parse(route));
                    updateCatalogControls();
                });
            } catch (IOException | RuntimeException failure) {
                runOnUiThread(() -> {
                    if (activeLabSwitch != signal || signal.isCanceled() || isFinishing() || isDestroyed()) return;
                    activeLabSwitch = null;
                    catalogSourceStatus.setText("所选来源不可用，继续当前视频：" + describeCatalogError(failure));
                    updateCatalogControls();
                });
            }
        });
    }

    private void chooseLabChannel() {
        CatalogModels.Subject subject = selectedCatalogSubject;
        CatalogIdentity episode = selectedCatalogEpisodeIdentity;
        if (subject == null || episode == null) return;
        CancellationSignal signal = beginCatalogRequest();
        labChannelButton.setEnabled(false);
        catalogSourceStatus.setText("正在读取该集可用线路…");
        SOURCE_EXECUTOR.execute(() -> {
            try {
                List<CatalogProviderClient.EpisodeChannel> channels =
                        CatalogProviderClient.sourceEpisodeChannels(this, subject.identity,
                                episode, lastCatalogKeyword, signal);
                runOnUiThread(() -> {
                    if (!isCatalogRequestCurrent(signal)) return;
                    String[] labels = new String[channels.size() + 1];
                    labels[0] = "自动（默认线路）";
                    for (int i = 0; i < channels.size(); i++) {
                        String name = channels.get(i).name;
                        labels[i + 1] = name.isEmpty() ? "默认线路" : name;
                    }
                    new AlertDialog.Builder(this).setTitle("选择同一集的来源线路")
                            .setItems(labels, (dialog, index) -> {
                                if (selectedCatalogEpisodeIdentity == null
                                        || !selectedCatalogEpisodeIdentity.equals(episode)) return;
                                boolean wasActive = activeLabPlayback != null;
                                if (wasActive && labPrepared) {
                                    labNextStartMs = Math.max(0, labVideo.getCurrentPosition());
                                    labResumePlaying = labVideo.isPlaying();
                                } else {
                                    labNextStartMs = 0;
                                    labResumePlaying = true;
                                }
                                CatalogIdentity before = labChannelEpisodeIdentity == null
                                        ? episode : labChannelEpisodeIdentity;
                                CatalogIdentity next = index == 0 ? episode
                                        : channels.get(index - 1).episode;
                                labChannelEpisodeIdentity = index == 0 ? null : next;
                                if (!before.equals(next)) {
                                    labTimelineNeedsCalibration = true;
                                    labTimelineOffsetMs = 0;
                                    labTimeline = new DanmakuTimeline();
                                    labDanmakuStatus.setText(labDanmakuSummary
                                            + " 媒体时间轴待确认，弹幕暂停，需校准。");
                                }
                                catalogSourceStatus.setText("已选择 " + labels[index]
                                        + "；标准剧集身份不变，不同线路时间轴尚未校准。");
                                if (wasActive) playSelectedSourceInLab();
                            }).setNegativeButton("取消", null).show();
                });
            } catch (IOException | RuntimeException error) {
                runOnUiThread(() -> {
                    if (isCatalogRequestCurrent(signal))
                        catalogSourceStatus.setText("读取线路失败：" + describeCatalogError(error));
                });
            } finally {
                runOnUiThread(() -> {
                    if (activeCatalogRequest != signal) return;
                    activeCatalogRequest = null;
                    if (!isFinishing() && !isDestroyed()) updateCatalogControls();
                });
            }
        });
    }

    private void matchSelectedCanonicalEpisode() {
        CatalogModels.Subject subject = selectedCatalogSubject;
        CatalogIdentity episode = selectedCatalogEpisodeIdentity;
        if (subject == null || episode == null
                || !AnimekoMediaSourceCatalog.isSourceProvider(subject.identity.provider)) {
            catalogSourceStatus.setText("请先切换到站源目录，选择作品和剧集。");
            return;
        }
        // Only the exact episode or another record of the same site work can answer without a new match.
        CatalogIdentity persisted = standardMappings == null ? null
                : standardMappings.standardFor(episode);
        if (persisted == null && standardMappings != null && !Double.isNaN(selectedCatalogEpisodeSort))
            persisted = standardMappings.standardEpisodeAtSort(subject.identity, selectedCatalogEpisodeSort, "", 0L);
        if (persisted != null) {
            clearLabDanmaku();
            labCanonicalEpisode = persisted;
            catalogSourceStatus.setText("标准剧集来自本机记录（未联网）：" + persisted.key
                    + "；来源身份保持独立，不会借用其他作品弹幕。");
            android.util.Log.i(LAB_TAG, "identityFromStore standardEpisode=" + persisted.key
                    + " siteEpisode=" + episode.key);
            // Remember an answer that was derived rather than read directly for this site episode, so the next
            // lookup - including the native player's - hits it without another ordinal comparison.
            if (standardMappings != null) {
                try {
                    boolean written = standardMappings.put(episode, subject.identity,
                            selectedCatalogEpisodeSort, persisted, System.currentTimeMillis());
                    android.util.Log.i(LAB_TAG, "identityShortCircuitPersisted=" + written
                            + " mappings=" + standardMappings.size());
                } catch (IOException persistFailed) {
                    android.util.Log.i(LAB_TAG, "identityShortCircuitPersistFailed type="
                            + persistFailed.getClass().getSimpleName());
                }
            }
            loadLabDanmaku(persisted);
            return;
        }
        String query = lastCatalogKeyword;
        clearLabDanmaku();
        CancellationSignal signal = beginCatalogRequest();
        catalogMatchButton.setEnabled(false);
        catalogSourceStatus.setText("正在核对来源作品年份与标准剧集；无法确认时保留独立身份…");
        SOURCE_EXECUTOR.execute(() -> {
            try {
                CatalogProviderClient.CanonicalEpisodeMatch match =
                        CatalogProviderClient.matchCanonicalEpisode(this, subject.identity,
                                episode, query, signal);
                runOnUiThread(() -> {
                    if (!isCatalogRequestCurrent(signal)) return;
                    if (match.subject == null) {
                        catalogSourceStatus.setText("未建立标准映射：" + match.status
                                + "。站源身份保持独立，不会使用其他作品的弹幕。");
                    } else {
                        catalogSourceStatus.setText("标准映射候选：" + match.subject.key
                                + " / " + match.episode.key + "；仅用于独立验证，尚未接入 B 站弹幕。");
                        labCanonicalEpisode = match.episode;
                        if (standardMappings != null) {
                            try {
                                boolean written = standardMappings.put(episode, subject.identity,
                                        selectedCatalogEpisodeSort, match.episode,
                                        System.currentTimeMillis());
                                android.util.Log.i(LAB_TAG, "identityPersisted=" + written
                                        + " mappings=" + standardMappings.size()
                                        + " standardEpisode=" + match.episode.key);
                            } catch (IOException persistFailed) {
                                android.util.Log.i(LAB_TAG, "identityPersistFailed type="
                                        + persistFailed.getClass().getSimpleName());
                            }
                        }
                        loadLabDanmaku(match.episode);
                    }
                });
            } catch (IOException | RuntimeException error) {
                runOnUiThread(() -> {
                    if (isCatalogRequestCurrent(signal))
                        catalogSourceStatus.setText("标准映射检查失败：" + describeCatalogError(error));
                });
            } finally {
                runOnUiThread(() -> {
                    if (activeCatalogRequest != signal) return;
                    activeCatalogRequest = null;
                    if (!isFinishing() && !isDestroyed()) updateCatalogControls();
                });
            }
        });
    }

    private void loadLabDanmaku(CatalogIdentity episode) {
        if (activeLabDanmaku != null) activeLabDanmaku.cancel();
        CancellationSignal signal = new CancellationSignal();
        activeLabDanmaku = signal;
        long duration = labPrepared ? labVideo.getDuration() : -1;
        labDanmakuStatus.setText("正在读取标准剧集弹幕…");
        SOURCE_EXECUTOR.execute(() -> {
            try {
                DanmakuWindowLoader.Result loaded = DanmakuWindowLoader.load((from, to) -> {
                    ArrayList<ThirdPartyDanmaku> items = new ArrayList<>();
                    String token = "";
                    int offset = 0, filtered = 0;
                    boolean saturated = false;
                    do {
                        CatalogProviderClient.DanmakuWindowPage page =
                                CatalogProviderClient.fetchDanmakuWindowPage(this, episode,
                                        from, to, token, offset, signal);
                        token = page.snapshotToken;
                        items.addAll(page.items);
                        filtered = page.filteredCount;
                        saturated = page.mayBeTruncated;
                        offset = page.nextOffset;
                    } while (offset >= 0);
                    return new DanmakuWindowLoader.Window(items, saturated, filtered);
                }, duration);
                runOnUiThread(() -> {
                    if (activeLabDanmaku != signal || signal.isCanceled()
                            || !episode.equals(labCanonicalEpisode) || isFinishing() || isDestroyed()) return;
                    labDanmaku = loaded.items;
                    labTimeline = new DanmakuTimeline();
                    labDanmakuNeedsDuration = loaded.mayBeIncomplete && duration <= 0;
                    labDanmakuSummary = "已加载 " + loaded.items.size() + " 条，读取 "
                            + loaded.windowsFetched + " 个时间窗口。"
                            + (loaded.hadFilteredRows ? "部分无效或过长内容已过滤。" : "")
                            + (loaded.mayBeIncomplete ? "数据可能不完整。" : "");
                    labDanmakuStatus.setText(labDanmakuSummary + (labTimelineNeedsCalibration
                            ? " 媒体时间轴待确认，弹幕暂停，需校准。"
                            : " 播放时按实际位置显示同步样本。"));
                    if (labDanmakuNeedsDuration && labPrepared && labVideo.getDuration() > 0)
                        loadLabDanmaku(episode);
                });
            } catch (IOException | RuntimeException error) {
                runOnUiThread(() -> {
                    if (activeLabDanmaku == signal && !isFinishing() && !isDestroyed())
                        labDanmakuStatus.setText("弹幕读取失败：" + describeCatalogError(error));
                });
            }
        });
    }

    private void clearLabDanmaku() {
        CancellationSignal signal = activeLabDanmaku;
        activeLabDanmaku = null;
        if (signal != null) signal.cancel();
        labCanonicalEpisode = null;
        labDanmaku = java.util.Collections.emptyList();
        labTimeline = new DanmakuTimeline();
        labDanmakuSummary = "";
        labDanmakuNeedsDuration = false;
        if (labDanmakuStatus != null) labDanmakuStatus.setText("标准剧集身份尚未确认，未加载弹幕。");
    }

    private void playSelectedSourceInLab() {
        CatalogModels.Subject subject = selectedCatalogSubject;
        CatalogIdentity episode = labChannelEpisodeIdentity == null
                ? selectedCatalogEpisodeIdentity : labChannelEpisodeIdentity;
        if (subject == null || selectedCatalogEpisodeIdentity == null || episode == null
                || !AnimekoMediaSourceCatalog.isSourceProvider(subject.identity.provider)) {
            labPlaybackStatus.setText("请先选择站源作品和剧集。");
            return;
        }
        stopLabPlayback();
        String query = lastCatalogKeyword;
        CancellationSignal signal = new CancellationSignal();
        activeLabPlayback = signal;
        try {
            labLeaseBound = bindService(new Intent(this, CatalogProxyLeaseService.class), labLease,
                    Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
        } catch (RuntimeException failure) {
            labLeaseBound = false;
        }
        if (!labLeaseBound) {
            activeLabPlayback = null;
            labPlaybackStatus.setText("无法保持独立媒体服务运行。");
            return;
        }
        labPlayButton.setEnabled(false);
        labPlaybackStatus.setText("正在解析所选源和剧集；不会自动切换到其他源…");
        SOURCE_EXECUTOR.execute(() -> {
            try {
                CatalogProviderClient.ResolvedPlayback playback =
                        CatalogProviderClient.resolveAnimekoSourceExactPlayback(this,
                                subject.identity, episode, query, signal);
                String label = playback.variants.isEmpty() ? playback.format
                        : playback.variants.get(0).displayLabel;
                runOnUiThread(() -> {
                    if (activeLabPlayback != signal || signal.isCanceled()
                            || isFinishing() || isDestroyed()) {
                        releaseLabRoute(playback.playbackUrl);
                        return;
                    }
                    labSourceLabel = label;
                    labCurrentSourceProvider = subject.identity.provider;
                    labPlaybackUrl = playback.playbackUrl;
                    labPlaybackStatus.setText("已解析 " + label + "；正在准备播放器…");
                    labVideo.setVisibility(android.view.View.VISIBLE);
                    labVideo.setVideoURI(Uri.parse(playback.playbackUrl));
                    labPlayButton.setEnabled(true);
                });
            } catch (IOException | RuntimeException error) {
                runOnUiThread(() -> {
                    if (activeLabPlayback != signal || isFinishing() || isDestroyed()) return;
                    stopLabPlayback();
                    labPlaybackStatus.setText("所选源解析失败：" + describeCatalogError(error));
                    updateCatalogControls();
                });
            }
        });
    }

    /** Diagnostic preview of a staged authorized rule; does not activate or save it. */
    private void showPendingSourcePreview() {
        String query = catalogKeyword.getText().toString().trim();
        if (query.isEmpty()) {
            labPlaybackStatus.setText("请先输入要验证的作品名称。");
            return;
        }
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(20);
        form.setPadding(padding, 0, padding, 0);
        EditText sourceId = new EditText(this);
        sourceId.setHint("已授权来源 ID，例如 girigiri-ai-dongman");
        EditText year = new EditText(this);
        year.setHint("作品放送年份，例如 2023");
        year.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        EditText episode = new EditText(this);
        episode.setHint("正片集数，例如 1");
        episode.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        form.addView(sourceId);
        form.addView(year);
        form.addView(episode);
        new AlertDialog.Builder(this).setTitle("试听待验证源规则：" + query)
                .setView(form).setNegativeButton("取消", null)
                .setPositiveButton("开始验证", (dialog, which) -> {
                    String id = sourceId.getText().toString().trim();
                    String expectedYear = year.getText().toString().trim();
                    double sort;
                    try { sort = Double.parseDouble(episode.getText().toString().trim()); }
                    catch (NumberFormatException invalid) { sort = -1; }
                    if (!id.matches("[a-zA-Z0-9_-]{1,100}")
                            || !expectedYear.matches("(?:19|20|21)[0-9]{2}")
                            || !Double.isFinite(sort) || sort <= 0) {
                        labPlaybackStatus.setText("来源 ID、年份或正片集数无效。");
                        return;
                    }
                    previewPendingSource("animeko-source:css1:" + id, query, expectedYear, sort);
                }).show();
    }

    private void previewPendingSource(String sourceKey, String query, String year, double sort) {
        stopLabPlayback();
        clearLabDanmaku();
        CancellationSignal signal = new CancellationSignal();
        activeLabPlayback = signal;
        IBinder client = new android.os.Binder();
        labPreviewClient = client;
        try {
            labLeaseBound = bindService(new Intent(this, CatalogProxyLeaseService.class), labLease,
                    Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
        } catch (RuntimeException failure) { labLeaseBound = false; }
        if (!labLeaseBound) {
            activeLabPlayback = null;
            labPreviewClient = null;
            labPlaybackStatus.setText("无法保持独立媒体服务运行。");
            return;
        }
        labPlaybackStatus.setText("正在隔离验证待审核规则；此操作不会启用新配置…");
        SOURCE_EXECUTOR.execute(() -> {
            try {
                Bundle result = CatalogProviderClient.previewPendingSource(this, sourceKey, query,
                        year, sort, 0, client, signal);
                String route = result.getString("playback_url", "");
                String label = sourceKey.replace("animeko-source:css1:", "") + " · "
                        + result.getString("channel_name", "") + " · "
                        + result.getString("media_format", "").toUpperCase(java.util.Locale.ROOT);
                runOnUiThread(() -> {
                    if (activeLabPlayback != signal || signal.isCanceled()
                            || isFinishing() || isDestroyed()) {
                        releaseLabRoute(route);
                        return;
                    }
                    if (!result.getBoolean("media_probe_passed", false) || route.isEmpty()) {
                        String stage = result.getString("stage", "unknown");
                        String reason = result.getString("failure_reason",
                                result.getString("failure_category", "unknown"));
                        stopLabPlayback();
                        labPlaybackStatus.setText("待验证规则未通过：" + stage + " / " + reason);
                        return;
                    }
                    labSourceLabel = "待验证规则 " + label;
                    labPlaybackUrl = route;
                    labPlaybackStatus.setText("探测已通过，正在准备独立播放器；规则尚未启用。");
                    labVideo.setVisibility(android.view.View.VISIBLE);
                    labVideo.setVideoURI(Uri.parse(route));
                    labDanmakuStatus.setText("正在独立核对标准剧集；视频可以先播放。");
                    matchPendingPreview(route, client, signal);
                });
            } catch (IOException | RuntimeException error) {
                runOnUiThread(() -> {
                    if (activeLabPlayback != signal || isFinishing() || isDestroyed()) return;
                    stopLabPlayback();
                    labPlaybackStatus.setText("待验证规则试听失败：" + describeCatalogError(error));
                });
            }
        });
    }

    private void matchPendingPreview(String route, IBinder client, CancellationSignal signal) {
        SOURCE_EXECUTOR.execute(() -> {
            try {
                CatalogProviderClient.CanonicalEpisodeMatch match =
                        CatalogProviderClient.matchPendingPreview(this, route, client, signal);
                runOnUiThread(() -> {
                    if (activeLabPlayback != signal || signal.isCanceled()
                            || !route.equals(labPlaybackUrl) || isFinishing() || isDestroyed()) return;
                    if (match.episode == null) {
                        labDanmakuStatus.setText("标准剧集未可靠匹配：" + match.status + "；未加载弹幕。");
                        return;
                    }
                    labCanonicalEpisode = match.episode;
                    labTimelineNeedsCalibration = true;
                    labTimelineOffsetMs = 0;
                    loadLabDanmaku(match.episode);
                });
            } catch (IOException | RuntimeException error) {
                runOnUiThread(() -> {
                    if (activeLabPlayback == signal && !signal.isCanceled()
                            && route.equals(labPlaybackUrl) && !isFinishing() && !isDestroyed())
                        labDanmakuStatus.setText("标准剧集匹配失败，未加载弹幕："
                                + describeCatalogError(error));
                });
            }
        });
    }

    private void stopLabPlayback() {
        CancellationSignal sourceSwitch = activeLabSwitch;
        activeLabSwitch = null;
        if (sourceSwitch != null) sourceSwitch.cancel();
        labPrepared = false;
        labBuffering = false;
        labObservation.reset();
        labLastPosition = -1;
        labPlayer = null;
        labHandler.removeCallbacks(labPositionUpdate);
        CancellationSignal signal = activeLabPlayback;
        activeLabPlayback = null;
        if (signal != null) signal.cancel();
        if (labVideo != null) {
            labVideo.stopPlayback();
            labVideo.setVisibility(android.view.View.GONE);
        }
        String route = labPlaybackUrl;
        labPlaybackUrl = "";
        labCurrentSourceProvider = "";
        labSourceLabel = "";
        if (labPlaybackStatus != null) labPlaybackStatus.setText("独立播放器已停止。");
        labPreviewClient = null;
        releaseLabRoute(route);
        if (labLeaseBound) {
            labLeaseBound = false;
            try { unbindService(labLease); } catch (IllegalArgumentException ignored) { }
        }
        if (labPlayButton != null) labPlayButton.setEnabled(true);
    }

    private void resetLabChannel() {
        labChannelEpisodeIdentity = null;
        labNextStartMs = 0;
        labResumePlaying = true;
        labTimelineNeedsCalibration = false;
        labTimelineOffsetMs = 0;
        labTimeline = new DanmakuTimeline();
    }

    private void calibrateLabDanmaku() {
        if (labCanonicalEpisode == null) {
            labDanmakuStatus.setText("请先匹配标准剧集并加载弹幕。");
            return;
        }
        EditText offset = new EditText(this);
        offset.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_FLAG_SIGNED);
        offset.setText(Long.toString(labTimelineOffsetMs / 1000L));
        new AlertDialog.Builder(this).setTitle("弹幕时间偏移（秒）")
                .setMessage("核对视频与弹幕版本后输入偏移：正数提前显示弹幕，负数延后；范围 ±600 秒。")
                .setView(offset).setPositiveButton("确认校准", (dialog, which) -> {
                    try {
                        applyLabTimelineOffset(Long.parseLong(
                                offset.getText().toString().trim()));
                    } catch (NumberFormatException invalid) {
                        labDanmakuStatus.setText("偏移必须是 -600 至 600 之间的整数秒。");
                    }
                }).setNegativeButton("取消", null).show();
    }

    /**
     * Apply a timeline offset in seconds and clear the "needs calibration" gate.
     *
     * <p>The dialog and the intent driver share this: after a source switch the new route may carry a
     * different timeline, so drawing stays paused until an offset is confirmed. Only the dialog could
     * confirm it, which left the lab's own calibration action unable to move the gate it was named for.
     */
    /**
     * Paint a fixed set of rows through the overlay without any source, network or playback.
     *
     * <p>Pixel evidence used to depend on a live third-party route, which is unavailable exactly when it is
     * needed. This drives the overlay's own clock with synthetic rows so "does the overlay paint" can be
     * answered deterministically; it says nothing about whether a real route delivers danmaku.
     */
    private String seedLabOverlayFixture() {
        if (labDanmakuOverlay == null || labVideo == null) return "no_overlay";
        java.util.ArrayList<ThirdPartyDanmaku> rows = new java.util.ArrayList<>();
        String[] texts = {"FIXTURE-1", "FIXTURE-2", "FIXTURE-3", "FIXTURE-4"};
        for (int i = 0; i < texts.length; i++)
            rows.add(new ThirdPartyDanmaku("fixture", "fixture", i * 900L, 0xFFFFFF, texts[i],
                    ThirdPartyDanmaku.Location.NORMAL));
        rows.add(new ThirdPartyDanmaku("fixture", "fixture", 0L, 0xFFFFFF, "FIXTURE-TOP",
                ThirdPartyDanmaku.Location.TOP));
        long base = android.os.SystemClock.elapsedRealtime();
        labDanmakuOverlay.submit(rows);
        labVideo.requestRectangleOnScreen(new android.graphics.Rect(0, 0,
                labVideo.getWidth(), labVideo.getHeight()), false);
        for (int step = 0; step <= 24; step++) {
            final int at = step;
            labHandler.postDelayed(() -> labDanmakuOverlay.setPosition(at * 250L),
                    step * 250L);
        }
        android.util.Log.i(LAB_TAG, "overlayFixtureSeeded rows=" + rows.size()
                + " probe=" + true + " elapsedBase=" + base);
        return "overlay_fixture_rows=" + rows.size();
    }

    private String applyLabTimelineOffset(long seconds) {
        if (seconds < -600 || seconds > 600)
            return "offset_out_of_range " + seconds;
        if (labCanonicalEpisode == null)
            return "no_standard_episode";
        labTimelineOffsetMs = seconds * 1000L;
        labTimelineNeedsCalibration = false;
        labTimeline = new DanmakuTimeline();
        labDanmakuStatus.setText(labDanmakuSummary + " 已手动校准偏移 "
                + seconds + " 秒，等待当前位置弹幕。");
        return "offset_s=" + seconds + " needsCalibration=false";
    }

    private void cycleLabSpeed() {
        float[] speeds = {0.5f, 1.0f, 1.25f, 1.5f, 2.0f};
        int index = 0;
        for (int i = 0; i < speeds.length; i++)
            if (Math.abs(speeds[i] - labSpeed) < 0.01f) { index = i; break; }
        float next = speeds[(index + 1) % speeds.length];
        if (labPrepared && labPlayer != null) {
            boolean wasPlaying = labVideo.isPlaying();
            try {
                labPlayer.setPlaybackParams(labPlayer.getPlaybackParams().setSpeed(next));
                if (!wasPlaying) labVideo.pause();
            } catch (RuntimeException failure) {
                labPlaybackStatus.setText("当前媒体不支持所选倍速。");
                return;
            }
        }
        labSpeed = next;
        labSpeedButton.setText("独立播放器倍速：" + labSpeed + "×");
    }

    private void releaseLabRoute(String route) {
        if (route == null || route.isEmpty()) return;
        Context context = getApplicationContext();
        MEDIA_SOURCE_EXECUTOR.execute(() -> {
            try { CatalogProviderClient.releaseLabRoute(context, route); }
            catch (IOException ignored) { }
        });
    }

    /** Intent extras that drive the lab page without touch; the page ignores injected input. */
    static final String EXTRA_LAB_ACTION = "lab_action";
    /** The site's own label for an episode: its title, or the original title when the title is empty. */
    private static String episodeLabel(io.github.luckylca.bilienhance.data.catalog.CatalogModels.Episode episode) {
        if (episode == null) return "";
        String title = episode.title == null ? "" : episode.title.trim();
        if (!title.isEmpty()) return title;
        return episode.originalTitle == null ? "" : episode.originalTitle.trim();
    }

    /** Duration comes from the source as free text; the parsing rule lives in a pure, tested policy. */
    private static long episodeDurationMs(io.github.luckylca.bilienhance.data.catalog.CatalogModels.Episode episode) {
        return episode == null ? 0L
                : io.github.luckylca.bilienhance.data.catalog.EpisodeDurationPolicy.millis(episode.duration);
    }

    static final String EXTRA_LAB_INDEX = "lab_index";
    static final String EXTRA_LAB_NAME = "lab_name";
    private static final String LAB_TAG = "BCFLabAction";

    @Override protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        dispatchLabAction(intent);
    }

    /**
     * Run one lab step named by the launching intent.
     *
     * <p>The activity cannot be driven by injected touch or key events on the test device, so each
     * step of the standalone chain is reachable as {@code am start -n …/.MainActivity --es
     * lab_action search}. The step calls exactly the method its button calls and logs the resulting
     * status line, so a driver outside the app can follow the chain from logcat.
     */
    private void dispatchLabAction(android.content.Intent intent) {
        if (intent == null) return;
        String action = intent.getStringExtra(EXTRA_LAB_ACTION);
        if (action == null || action.isEmpty()) return;
        int index = intent.getIntExtra(EXTRA_LAB_INDEX, -1);
        String name = intent.getStringExtra(EXTRA_LAB_NAME);
        intent.removeExtra(EXTRA_LAB_ACTION);
        showLaboratory();
        runOnUiThread(() -> runLabAction(action, index, name));
    }

    private void runLabAction(String action, int index) {
        runLabAction(action, index, null);
    }

    private void runLabAction(String action, int index, String name) {
        String outcome;
        try {
            switch (action) {
                case "source":
                    switchCatalogSource();
                    outcome = catalogSourceButton.getText().toString();
                    break;
                case "search":
                    searchCatalogFirstPage();
                    outcome = "requested keyword=" + lastCatalogKeyword;
                    break;
                case "rows":
                    if (catalogResults.isEmpty()) { outcome = "no search results"; break; }
                    {
                        StringBuilder dump = new StringBuilder("rows=")
                                .append(catalogResults.size());
                        int from = index < 0 ? 0 : Math.min(index, catalogResults.size());
                        int to = Math.min(catalogResults.size(), from + 8);
                        for (int i = from; i < to; i++)
                            dump.append(' ').append(i).append('=')
                                    .append(catalogResults.get(i).identity.key);
                        outcome = dump.toString();
                    }
                    break;
                case "subject": {
                    java.util.List<CatalogModels.Subject> results = catalogResults;
                    if (results.isEmpty()) { outcome = "no search results"; break; }
                    int pick = index < 0 ? 0 : Math.min(index, results.size() - 1);
                    loadCatalogSubject(results.get(pick));
                    outcome = "picked " + pick + " of " + results.size()
                            + " " + results.get(pick).identity.key;
                    break;
                }
                case "episodes":
                    loadCatalogEpisodePage(0);
                    outcome = "requested first episode page";
                    break;
                case "episode": {
                    CatalogModels.Page<CatalogModels.Episode> page = catalogEpisodePage;
                    if (page == null || page.items.isEmpty()) { outcome = "no episode page"; break; }
                    int pick = index < 0 ? 0 : Math.min(index, page.items.size() - 1);
                    selectCatalogEpisode(page.items.get(pick));
                    outcome = "picked " + pick + " of " + page.items.size()
                            + " " + page.items.get(pick).identity.key;
                    break;
                }
                case "identity":
                    matchSelectedCanonicalEpisode();
                    outcome = "requested canonical identity";
                    break;
                case "channel":
                    chooseLabChannel();
                    outcome = "requested channel list";
                    break;
                case "play":
                    playSelectedSourceInLab();
                    outcome = "requested lab playback";
                    break;
                case "danmaku":
                    calibrateLabDanmaku();
                    outcome = "requested danmaku calibration";
                    break;
                case "switch":
                    outcome = requestLabSourceSwitch(index, name);
                    break;
                case "overlay_fixture":
                    outcome = seedLabOverlayFixture();
                    break;
                case "probe":
                    if (labDanmakuOverlay == null) {
                        outcome = "no_overlay";
                        break;
                    }
                    labDanmakuOverlay.setProbeColorMode(index != 0);
                    outcome = "overlayProbe=" + (index != 0);
                    break;
                case "scroll":
                    // Bring the video surface on screen: the page does not respond to injected touch, so
                    // nothing outside the intent driver can scroll to it.
                    if (labVideo != null) {
                        labVideo.requestRectangleOnScreen(new android.graphics.Rect(0, 0,
                                labVideo.getWidth(), labVideo.getHeight()), false);
                        outcome = "scrolled_to_video";
                    } else {
                        outcome = "no_video_view";
                    }
                    break;
                case "mapping_drop": {
                    // Drop one site episode's mapping by key so the ordinal-only path can be exercised.
                    String key = name == null ? "" : name.trim();
                    int colon = key.lastIndexOf(':');
                    if (standardMappings == null || colon <= 0) { outcome = "bad_mapping_key"; break; }
                    String provider = key.substring(0, colon);
                    String remoteKey = key.substring(colon + 1);
                    try {
                        boolean dropped = standardMappings.remove(
                                io.github.luckylca.bilienhance.data.catalog.CatalogIdentity.fromSource(
                                        provider, "episode", remoteKey));
                        outcome = "mapping_dropped=" + dropped + " mappings=" + standardMappings.size();
                    } catch (java.io.IOException failed) {
                        outcome = "mapping_drop_failed=" + failed.getClass().getSimpleName();
                    }
                    break;
                }
                case "proxy_throttle": {
                    // Lab: delay proxy media responses so the buffering badge can be observed on purpose.
                    try {
                        long applied = io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient
                                .proxyThrottle(this, index);
                        outcome = "proxy_throttle_ms=" + applied;
                    } catch (Exception failed) {
                        outcome = "proxy_throttle_failed:" + failed.getClass().getSimpleName();
                    }
                    break;
                }
                case "mapping_stats":
                    outcome = standardMappings == null ? "no_store"
                            : "mappings=" + standardMappings.size();
                    break;
                case "mapping_seed":
                    if (standardMappings == null || labCanonicalEpisode == null
                            || selectedCatalogEpisodeIdentity == null)
                        outcome = "nothing_to_seed";
                    else {
                        try {
                            boolean written = standardMappings.put(selectedCatalogEpisodeIdentity,
                                    selectedCatalogSubject == null ? null
                                            : selectedCatalogSubject.identity,
                                    selectedCatalogEpisodeSort, labCanonicalEpisode,
                                    System.currentTimeMillis());
                            outcome = "seeded=" + written + " mappings=" + standardMappings.size();
                        } catch (IOException seedFailed) {
                            outcome = "seed_failed type="
                                    + seedFailed.getClass().getSimpleName();
                        }
                    }
                    break;
                case "ready":
                    // One machine-readable line so a driver can poll instead of parsing status prose.
                    outcome = "ready catalogSource=" + catalogSourceButton.getText()
                            + " subject=" + (selectedCatalogSubject == null ? "none"
                                    : selectedCatalogSubject.identity.key)
                            + " episode=" + (selectedCatalogEpisodeIdentity == null ? "none"
                                    : selectedCatalogEpisodeIdentity.key)
                            + " standard=" + (labCanonicalEpisode == null ? "none"
                                    : labCanonicalEpisode.key)
                            + " danmakuRows=" + (labDanmaku == null ? 0 : labDanmaku.size())
                            + " prepared=" + labPrepared
                            + " playing=" + (labVideo != null && labVideo.isPlaying())
                            + " positionMs=" + (labVideo == null ? -1 : labVideo.getCurrentPosition())
                            + " needsCalibration=" + labTimelineNeedsCalibration
                            + " overlayPainted=" + (labDanmakuOverlay == null ? -1
                                    : labDanmakuOverlay.lastPainted());
                    break;
                case "overlay_state":
                    outcome = labDanmakuOverlay == null ? "no_overlay"
                            : "overlayPainted=" + labDanmakuOverlay.lastPainted()
                            + " overlayActive=" + labDanmakuOverlay.activeCount();
                    break;
                case "status":
                    // Read-only: log the three status lines without touching timeline or playback, so an
                    // observer cannot destroy the very sample it came to look at.
                    outcome = "status_read";
                    break;
                case "calibrate":
                    outcome = applyLabTimelineOffset(index == -1 ? 0 : index);
                    break;
                default:
                    outcome = "unknown action";
                    break;
            }
        } catch (RuntimeException failure) {
            outcome = "threw " + failure.getClass().getSimpleName();
        }
        android.util.Log.i(LAB_TAG, "action=" + action + " index=" + index + " outcome=" + outcome);
        android.util.Log.i(LAB_TAG, "catalogStatus=" + catalogSourceStatus.getText()
                + " | labStatus=" + labPlaybackStatus.getText()
                + " | danmakuStatus=" + labDanmakuStatus.getText());
    }

    private void updateCatalogControls() {
        if (catalogSearchPrevious == null) return;
        catalogSearchPrevious.setEnabled(catalogPage != null && catalogPage.offset > 0);
        catalogSearchNext.setEnabled(catalogPage != null && catalogPage.hasMore);
        catalogSelectSubjectButton.setEnabled(!catalogResults.isEmpty());
        catalogEpisodePrevious.setEnabled(catalogEpisodePage != null && catalogEpisodePage.offset > 0);
        catalogEpisodeNext.setEnabled(catalogEpisodePage != null && catalogEpisodePage.hasMore);
        catalogSelectEpisodeButton.setEnabled(catalogEpisodePage != null
                && !catalogEpisodePage.items.isEmpty());
        catalogMatchButton.setEnabled(activeCatalogRequest == null && selectedCatalogSubject != null
                && selectedCatalogEpisodeIdentity != null
                && AnimekoMediaSourceCatalog.isSourceProvider(selectedCatalogSubject.identity.provider));
        labChannelButton.setEnabled(activeCatalogRequest == null && selectedCatalogSubject != null
                && selectedCatalogEpisodeIdentity != null
                && AnimekoMediaSourceCatalog.isSourceProvider(selectedCatalogSubject.identity.provider)
                && (labCurrentSourceProvider.isEmpty()
                        || labCurrentSourceProvider.equals(selectedCatalogSubject.identity.provider)));
        labSourceSwitchButton.setEnabled(activeCatalogRequest == null && activeLabSwitch == null
                && selectedCatalogSubject != null && selectedCatalogEpisodeIdentity != null
                && labCanonicalEpisode != null && labPrepared && !labCurrentSourceProvider.isEmpty());
    }

    private void switchCatalogSource() {
        stopLabPlayback();
        clearLabDanmaku();
        cancelCatalogRequest();
        cancelDanmakuRequest();
        selectedCatalogProvider = "bangumi".equals(selectedCatalogProvider) ? "animeko"
                : "animeko".equals(selectedCatalogProvider)
                ? AnimekoMediaSourceCatalog.SEARCH_PROVIDER : "bangumi";
        catalogSourceButton.setText("目录来源：" + selectedCatalogProvider + "（点击切换）");
        catalogPage = null;
        catalogResults = java.util.Collections.emptyList();
        selectedCatalogSubject = null;
        catalogEpisodePage = null;
        selectedCatalogEpisodeIdentity = null;
        resetLabChannel();
        catalogSourceStatus.setText("已切换到 " + selectedCatalogProvider
                + "；需要重新搜索，两个来源的 ID 保持隔离。");
        catalogSearchButton.setEnabled(true);
        updateCatalogControls();
    }

    private String subjectTypeName(int type) {
        if (type == 2) return "动画";
        if (type == 6) return "真人/电影";
        return "类型 " + type;
    }

    private String episodeTypeName(int type) {
        if (type == 0) return "正片";
        if (type == 1) return "SP";
        if (type == 2) return "OP";
        if (type == 3) return "ED";
        if (type == 4) return "预告";
        if (type == 5) return "MAD";
        if (type == 6) return "其他";
        return "剧集类型 " + type;
    }

    private String describeCatalogError(Throwable error) {
        if (error instanceof OperationCanceledException) return "已取消";
        if (error instanceof CatalogProviderClient.IncompleteSourceSearchException)
            return "部分数据源连接失败或超时，请重试；无法确认是否收录。";
        if (error instanceof BangumiCatalogSource.CatalogHttpException) {
            BangumiCatalogSource.CatalogHttpException http =
                    (BangumiCatalogSource.CatalogHttpException) error;
            return "HTTP " + http.statusCode + (http.retryAfterSeconds >= 0
                    ? "，请在 " + http.retryAfterSeconds + " 秒后重试" : "");
        }
        if (error instanceof AnimekoCatalogSource.CatalogHttpException) {
            return "Animeko HTTP "
                    + ((AnimekoCatalogSource.CatalogHttpException) error).statusCode;
        }
        if (error instanceof IOException) {
            String detail = safeCatalogFailureTypes((IOException) error);
            if (!detail.isEmpty()) return "目录请求失败：" + detail;
        }
        return error.getClass().getSimpleName();
    }

    private String safeCatalogFailureTypes(IOException error) {
        String message = error.getMessage();
        if (message != null && message.length() <= 180
                && message.matches("[A-Za-z0-9 _.:()\\->=,;-]+")) return message;
        if (message == null) message = "";
        String prefix = "catalog provider error: IOException (";
        if (message.startsWith(prefix) && message.endsWith(")")) {
            String detail = message.substring(prefix.length(), message.length() - 1);
            if (detail.length() <= 160
                    && detail.matches("[A-Za-z0-9_.$>=(),;>-]+")) return detail;
        }
        StringBuilder chain = new StringBuilder();
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 4 && chain.length() < 120) {
            if (chain.length() > 0) chain.append("->");
            chain.append(current.getClass().getSimpleName());
            current = current.getCause();
        }
        return chain.length() > 120 ? chain.substring(0, 120) : chain.toString();
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
