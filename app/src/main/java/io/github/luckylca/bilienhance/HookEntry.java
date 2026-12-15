package io.github.luckylca.bilienhance;

import android.app.Application;
import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Process;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public final class HookEntry implements IXposedHookLoadPackage {
    private static final String TARGET_PACKAGE = "tv.danmaku.bili";
    private static final String DOWNLOAD_SERVICE =
            "com.bilibili.ship.theseus.ogv.intro.download.service.OgvDownloadService";
    private static final String GEMINI_RESOLVER =
            "com.bilibili.app.gemini.base.resolver.GeminiCommonResolver";
    private static final String GEMINI_RESOLVER_COMPANION =
            "com.bilibili.app.gemini.base.resolver.GeminiCommonResolver$a";
    private static final String PLAYER_FRAGMENT = "com.bapis.bilibili.playershared.Fragment";
    private static final String K_VIDEO_VOD = "com.bapis.bilibili.playershared.KVideoVod";
    private static final String NATIVE_CONCURRENCY_CONFIG =
            "video.biz.offline.base.infra.utils.a$a";
    private static final String NATIVE_DOWNLOAD_SERVICE_V2 =
            "video.biz.offline.base.facade.service.VideoDownloadServiceV2";
    private static final String NATIVE_DOWNLOAD_SERVICE_STUB =
            "video.biz.offline.base.facade.service.VideoDownloadServiceV2$a";
    private static final String RESOLVER_PARAMS =
            "com.bilibili.app.gemini.base.player.GeminiCommonResolverParams";
    private static final String DOWNLOAD_FLOAT_LAYER =
            "com.bilibili.ship.theseus.ogv.intro.download.ui.DownloadFloatLayerService";
    private static final String DOWNLOAD_FLOAT_MODEL =
            "com.bilibili.ship.theseus.ogv.intro.download.ui.V";
    private static final String EPISODE_SECTION =
            "com.bilibili.ship.theseus.ogv.intro.section.bean.EpisodeSection";
    private static final AtomicBoolean ELIGIBILITY_RECORDED = new AtomicBoolean(false);
    private static final AtomicBoolean NATIVE_ENTRY_RECORDED = new AtomicBoolean(false);
    private static final AtomicBoolean DOWNLOAD_LAYER_RECORDED = new AtomicBoolean(false);
    private static final AtomicBoolean PLAYER_RESOURCE_RECORDED = new AtomicBoolean(false);
    private static final AtomicBoolean PLAYER_RESOURCE_FAILURE_RECORDED = new AtomicBoolean(false);
    private static final AtomicBoolean CONCURRENCY_HOOK_RECORDED = new AtomicBoolean(false);
    private static final AtomicBoolean CONCURRENCY_RECEIVER_REGISTERED = new AtomicBoolean(false);
    private static final Set<Long> OBSERVED_EPISODES = ConcurrentHashMap.newKeySet();
    private static final Set<Long> ENTITLEMENT_FIX_SEASONS = ConcurrentHashMap.newKeySet();
    private static final Set<String> NATIVE_TASK_CONFIG_RECORDED = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<String, Long> PLAYBACK_QN_BY_PAIR = new ConcurrentHashMap<>();
    private static final ThreadLocal<Boolean> PLAYBACK_FALLBACK_ACTIVE =
            ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final ThreadLocal<Boolean> CONCURRENCY_APPLYING_FROM_MODULE =
            ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final Uri CONCURRENCY_SETTINGS_URI = SettingsProvider.CONTENT_URI;
    private static volatile Object nativeDownloadService;
    private static volatile Context concurrencyReceiverContext;
    private static volatile BroadcastReceiver concurrencySettingsReceiver;
    private static final Object ENTITLEMENT_FILE_LOCK = new Object();
    private static final String ENTITLEMENT_FILE_NAME = "bili_cache_fix_entitlements.properties";
    private static final long ENTITLEMENT_TTL_MS = 2L * 60L * 60L * 1000L;
    private static volatile boolean accountSeasonEntitlementActive;
    private static volatile boolean vipEntitlementActive;
    private static volatile boolean paidEntitlementActive;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PACKAGE.equals(lpparam.packageName)) return;
        if ((TARGET_PACKAGE + ":ijkservice").equals(lpparam.processName)) {
            NativeCatalogIJKServiceHook.install(lpparam.classLoader);
            return;
        }
        if ((TARGET_PACKAGE + ":download").equals(lpparam.processName)) {
            NativeCatalogDownloadBridge.install(lpparam.classLoader, true);
            installCacheHooksOnAttach(lpparam.classLoader, lpparam.processName, true);
            return;
        }
        if (!TARGET_PACKAGE.equals(lpparam.processName)) return;
        NativeCatalogDownloadBridge.install(lpparam.classLoader, false);
        NativeCatalogLibraryBridge.install(lpparam.classLoader);

        try {
            NativePlayerExperiment.install(lpparam);
        } catch (Throwable t) {
            log("nativePlayerExperimentHookFailed error=" + t.getClass().getSimpleName());
        }

        try {
            // Chronos RPC hooks must exist for both the isolated native-player fixture and
            // catalog playback; the latter must not be the only path that installs them.
            NativeCatalogDanmakuBridge.install(lpparam.classLoader);
            // Nothing ever handed the bridge a Context, so standardEpisodes() always returned null inside the
            // target process: the identity-mapping store was neither read nor written from this side, and a
            // matched identity lived only in memory until the process died. Hand it the host application now.
            NativeCatalogDanmakuBridge.setApplicationContext(currentApplication());
        } catch (Throwable t) {
            log("nativeCatalogDanmakuHookFailed error=" + t.getClass().getSimpleName());
        }

        try {
            NativeSearchProbe.install(lpparam.classLoader);
        } catch (Throwable t) {
            log("nativeSearchProbeHookFailed error=" + t.getClass().getSimpleName());
        }

        try {
            NativeCatalogSearch.install(lpparam);
        } catch (Throwable t) {
            log("nativeCatalogSearchHookFailed error=" + t.getClass().getSimpleName());
        }

        installCacheHooksOnAttach(lpparam.classLoader, lpparam.processName, false);
    }

    private static void installCacheHooksOnAttach(ClassLoader classLoader, String processName,
                                                   boolean downloadProcess) {
        try {
            XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class,
                    new XC_MethodHook() {
                        private boolean handled;

                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Context context = (Context) param.args[0];
                            if (handled || context == null
                                    || !TARGET_PACKAGE.equals(context.getPackageName())) return;
                            handled = true;
                            if (!isCacheEnhancementEnabled(context, processName)) return;
                            if (downloadProcess) {
                                installDownloadProcessCacheHooks(classLoader);
                            } else {
                                installMainProcessCacheHooks(classLoader);
                            }
                        }
                    });
        } catch (Throwable error) {
            log("cacheSettingsAttachFailed process=" + processName
                    + " error=" + error.getClass().getSimpleName());
        }
    }

    private static boolean isCacheEnhancementEnabled(Context context, String processName) {
        try {
            Bundle values = context.getContentResolver().call(SettingsProvider.CONTENT_URI,
                    SettingsProvider.METHOD_GET, null, null);
            if (values == null || !values.containsKey(SettingsProvider.KEY_CACHE_ENHANCEMENT_ENABLED)) {
                log("cacheHooksSkipped process=" + processName + " reason=settingsUnavailable");
                return false;
            }
            boolean enabled = values.getBoolean(SettingsProvider.KEY_CACHE_ENHANCEMENT_ENABLED);
            log("cacheEnhancementSetting process=" + processName + " enabled=" + enabled);
            return enabled;
        } catch (RuntimeException error) {
            log("cacheHooksSkipped process=" + processName + " error="
                    + error.getClass().getSimpleName());
            return false;
        }
    }

    private static void installDownloadProcessCacheHooks(ClassLoader classLoader) {
        try {
            installPlaybackFallback(classLoader);
            installQualityReplyFallback(classLoader);
            installNativeDownloadModeOverride(classLoader);
            installNativeConcurrencySetting(classLoader);
            log("downloadProcessHooksInstalled");
        } catch (Throwable t) {
            log("downloadProcessHookFailed error=" + t.getClass().getSimpleName());
        }
    }

    private static void installMainProcessCacheHooks(ClassLoader classLoader) {
        try {
            Class<?> service = XposedHelpers.findClass(DOWNLOAD_SERVICE, classLoader);
            XposedBridge.hookAllMethods(service, "b", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Snapshot snapshot = snapshot(param.thisObject);
                    if (snapshot == null) return;
                    boolean activeVip = invokeBoolean(readFieldQuietly(param.thisObject, "a"), "isEffectiveVip");
                    boolean loggedIn = invokeBoolean(readFieldQuietly(param.thisObject, "f"), "isLogin");
                    if (snapshot.episodeId != 0L
                            && OBSERVED_EPISODES.add(snapshot.episodeId)) {
                        log("seasonEpisodeObserved id=" + snapshot.episodeId
                                + " allowDownload=" + snapshot.allowDownload
                                + " vip=" + snapshot.vip
                                + " paid=" + snapshot.paid
                                + " activeVip=" + activeVip
                                + " loggedIn=" + loggedIn);
                    }
                    boolean vipEntitlement = activeVip && loggedIn && snapshot.vip;
                    boolean paidEntitlement = loggedIn && snapshot.paid;
                    boolean targetEntitlement = snapshot.seasonId > 0L
                            && (vipEntitlement || paidEntitlement);
                    accountSeasonEntitlementActive = targetEntitlement;
                    vipEntitlementActive = vipEntitlement;
                    paidEntitlementActive = paidEntitlement;
                    if (targetEntitlement) {
                        Object episode = currentEpisode(param.thisObject, "g");
                        rememberAuthorizedMediaPair(
                                numberOrZero(callQuietly(episode, "a")),
                                numberOrZero(readFieldQuietly(episode, "g")));
                    }
                    if (targetEntitlement && !Boolean.TRUE.equals(param.getResult())) {
                        param.setResult(true);
                        if (ENTITLEMENT_FIX_SEASONS.add(snapshot.seasonId)) {
                            log("localEligibilityFix season=" + snapshot.seasonId
                                    + " reason=accountSeasonEntitlement allowDownloadField=" + snapshot.allowDownload
                                    + " vip=" + snapshot.vip + " paid=" + snapshot.paid
                                    + " activeVip=" + activeVip + " loggedIn=" + loggedIn);
                        }
                    }
                    if (snapshot.seasonId > 0L && OBSERVED_EPISODES.add(snapshot.episodeId)
                            && ELIGIBILITY_RECORDED.compareAndSet(false, true)) {
                        log("eligibility season=" + snapshot.seasonId
                                + " currentEpisode=" + snapshot.episodeId
                                + " allowDownload=" + snapshot.allowDownload
                                + " onlyVipDownload=" + snapshot.onlyVipDownload
                                + " vip=" + snapshot.vip
                                + " paid=" + snapshot.paid
                                + " payStatus=" + snapshot.payStatus
                                + " result=" + param.getResult());
                    }
                }
            });

            installPlaybackFallback(classLoader);
            installQualityReplyFallback(classLoader);
            installNativeConcurrencyConfigReader(classLoader);

            XposedHelpers.findAndHookMethod(service, "c", Context.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Snapshot snapshot = snapshot(param.thisObject);
                    if (snapshot != null && snapshot.episodeId != 0L
                            && NATIVE_ENTRY_RECORDED.compareAndSet(false, true)) {
                        boolean internalBlock = invokeBoolean(readFieldQuietly(param.thisObject, "e"), "m");
                        boolean loggedIn = invokeBoolean(readFieldQuietly(param.thisObject, "f"), "isLogin");
                        log("nativeCacheEntry episode=" + snapshot.episodeId
                                + " season=" + snapshot.seasonId
                                + " allowDownload=" + snapshot.allowDownload
                                + " resultOfEligibility=" + invokeBoolean(param.thisObject, "b")
                                + " internalBlock=" + internalBlock
                                + " loggedIn=" + loggedIn);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Snapshot snapshot = snapshot(param.thisObject);
                    if (snapshot != null) log("nativeCacheEntryReturned ep=" + snapshot.episodeId);
                }
            });

            XposedHelpers.findAndHookMethod(DOWNLOAD_FLOAT_LAYER, classLoader, "n",
                    "kotlin.coroutines.Continuation", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            long episodeId = currentEpisodeId(param.thisObject, "c");
                            if (episodeId != 0L && DOWNLOAD_LAYER_RECORDED.compareAndSet(false, true)) {
                                Object downloadMode = readFieldQuietly(param.thisObject, "b");
                                Object sectionsObject = callLong(downloadMode, "a", episodeId);
                                Object rawSections = readFieldQuietly(downloadMode, "a");
                                Object eligibleSections = readFieldQuietly(downloadMode, "e");
                                ScanResult rawScan = scanSections(rawSections, episodeId);
                                ScanResult eligibleScan = scanSections(eligibleSections, episodeId);
                                ScanResult selectedScan = scanSections(sectionsObject, episodeId);
                                ScanResult featureScan = scanSections(
                                        java.util.Collections.singletonList(readFieldQuietly(downloadMode, "c")),
                                        episodeId);
                                Object currentEpisode = currentEpisode(param.thisObject, "c");
                                Object currentRights = callQuietly(currentEpisode, "e");
                                Object currentSeason = readFieldQuietly(param.thisObject, "d");
                                long seasonId = numberOrZero(callQuietly(currentSeason, "getSeasonId"));
                                Object account = readFieldQuietly(param.thisObject, "j");
                                boolean activeVip = invokeBoolean(account, "isEffectiveVip");
                                log("downloadLayerPrepared episode=" + episodeId
                                        + " season=" + seasonId
                                        + " activeVip=" + activeVip
                                        + " currentEpisodeAllowDownload=" + invokeBoolean(currentRights, "a")
                                        + " currentEpisodeCacheAuth=" + invokeBoolean(currentRights, "c")
                                        + " rawSectionCount=" + rawScan.sectionCount
                                        + " rawEpisodeCount=" + rawScan.episodeCount
                                        + " currentEpisodeInRaw=" + rawScan.targetFound
                                        + " currentRawAllowDownload=" + rawScan.targetAllowDownload
                                        + " currentRawCacheAuth=" + rawScan.targetCacheAuth
                                        + " currentRawSectionType=" + rawScan.targetSectionType
                                        + " eligibleSectionCount=" + eligibleScan.sectionCount
                                        + " eligibleEpisodeCount=" + eligibleScan.episodeCount
                                        + " currentEpisodeInEligible=" + eligibleScan.targetFound
                                        + " selectedSectionCount=" + selectedScan.sectionCount
                                        + " selectedEpisodeCount=" + selectedScan.episodeCount
                                        + " selectedAllowedCount=" + selectedScan.allowedEpisodeCount
                                        + " currentEpisodeInSelected=" + selectedScan.targetFound
                                        + " currentSelectedAllowDownload=" + selectedScan.targetAllowDownload
                                        + " featureEpisodeCount=" + featureScan.episodeCount
                                        + " featureAllowedCount=" + featureScan.allowedEpisodeCount
                                        + " currentEpisodeInFeature=" + featureScan.targetFound
                                        + " currentFeatureAllowDownload=" + featureScan.targetAllowDownload
                                        + " internalBlock=" + invokeBoolean(downloadMode, "m")
                                        + " result=" + resultKind(param.getResult()));
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(DOWNLOAD_FLOAT_LAYER, classLoader, "o",
                    DOWNLOAD_FLOAT_MODEL, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            long episodeId = currentEpisodeId(param.thisObject, "c");
                            if (episodeId != 0L) {
                                log("nativeDownloadSelectorRequested episode=" + episodeId);
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            long episodeId = currentEpisodeId(param.thisObject, "c");
                            if (episodeId != 0L) {
                                log("nativeDownloadSelectorReturned episode=" + episodeId);
                            }
                        }
                    });

            Class<?> episodeSection = XposedHelpers.findClass(EPISODE_SECTION, classLoader);
            XposedHelpers.findAndHookMethod(DOWNLOAD_FLOAT_LAYER, classLoader, "l",
                    episodeSection, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (!accountSeasonEntitlementActive) return;
                            Object section = param.args[0];
                            if (!"FEATURE".equals(String.valueOf(readFieldQuietly(section, "j")))) return;
                            Object episodeRows = readFieldQuietly(section, "h");
                            if (!(episodeRows instanceof java.util.List)
                                    || !(param.getResult() instanceof java.util.List)) return;

                            java.util.List<?> original = (java.util.List<?>) param.getResult();
                            java.util.ArrayList<Object> compatibleRows = new java.util.ArrayList<>(original);
                            java.util.Set<Long> alreadyIncluded = new java.util.HashSet<>();
                            java.util.Set<String> authorizedMediaPairs = new java.util.HashSet<>();
                            for (Object episode : original) {
                                alreadyIncluded.add(numberOrZero(readFieldQuietly(episode, "a")));
                            }
                            long selectedEpisodeId = currentEpisodeId(param.thisObject, "c");
                            int added = 0;
                            int alreadyAllowed = 0;
                            for (Object episode : (java.util.List<?>) episodeRows) {
                                if (episode == null || "PREVIEW".equals(
                                        String.valueOf(readFieldQuietly(episode, "s")))) continue;
                                long episodeId = numberOrZero(readFieldQuietly(episode, "a"));
                                long avid = numberOrZero(callQuietly(episode, "a"));
                                long cid = numberOrZero(readFieldQuietly(episode, "g"));
                                if (episodeId == 0L || avid <= 0L || cid <= 0L) continue;
                                Object rights = callQuietly(episode, "e");
                                if (rights == null) continue;
                                boolean serverAllowsDownload = invokeBoolean(rights, "a");
                                boolean matchesAccountEntitlement = episodeMatchesEntitlement(episode);
                                if (!serverAllowsDownload && !matchesAccountEntitlement) continue;

                                // The selector's returned rows are the authority for which episodes
                                // belong to this season. Persist every visible, entitlement-matched
                                // media pair so a later tap on any row can create a native task.
                                authorizedMediaPairs.add(mediaPairKey(avid, cid));
                                if (alreadyIncluded.contains(episodeId)) {
                                    alreadyAllowed++;
                                    continue;
                                }
                                if (!serverAllowsDownload) {
                                    compatibleRows.add(episode);
                                    alreadyIncluded.add(episodeId);
                                    added++;
                                }
                            }
                            rememberAuthorizedMediaPairs(authorizedMediaPairs);
                            if (added == 0) return;
                            param.setResult(compatibleRows);
                            long seasonId = numberOrZero(callQuietly(
                                    readFieldQuietly(param.thisObject, "d"), "getSeasonId"));
                            log("episodeDownloadModelFix season=" + seasonId
                                    + " section=FEATURE added=" + added
                                    + " selectedEpisode=" + selectedEpisodeId
                                    + " vipEntitlement=" + vipEntitlementActive
                                    + " paidEntitlement=" + paidEntitlementActive
                                    + " originalAllowedCount=" + original.size()
                                    + " alreadyAllowedCount=" + alreadyAllowed
                                    + " adaptedAllowedCount=" + compatibleRows.size());
                        }
                    });

            log("hooksInstalled package=" + TARGET_PACKAGE
                    + " selection=recentAuthorizedEpisode");
        } catch (Throwable t) {
            log("hookInstallFailed class=" + DOWNLOAD_SERVICE + " error=" + t.getClass().getSimpleName());
        }
    }

    private static void installPlaybackFallback(ClassLoader classLoader) {
        Class<?> resolver = XposedHelpers.findClass(GEMINI_RESOLVER, classLoader);
        XposedHelpers.findAndHookMethod(resolver, "getPlayViewUniteRpc", RESOLVER_PARAMS,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Object request = param.args[0];
                        long avid = numberOrZero(callQuietly(request, "getAvid"));
                        long cid = numberOrZero(callQuietly(request, "getCid"));
                        long requestMode = numberOrZero(
                                callQuietly(request, "getRequestFromDownloader"));
                        boolean authorizedEpisode = isAuthorizedMediaPair(avid, cid);

                        if (requestMode == 2L && param.hasThrowable()
                                && !PLAYBACK_FALLBACK_ACTIVE.get()
                                && hasErrorCode(param.getThrowable(), 6002003)
                                && authorizedEpisode) {
                            Throwable downloadError = param.getThrowable();
                            boolean modeChanged = false;
                            PLAYBACK_FALLBACK_ACTIVE.set(true);
                            try {
                                modeChanged = setRequestMode(request, 0);
                                if (!modeChanged) throw new IllegalStateException("request mode setter unavailable");
                                Object playbackResource = XposedHelpers.callMethod(
                                        param.thisObject, "getPlayViewUniteRpc", request);
                                if (playbackResource != null) {
                                    param.setResult(playbackResource);
                                    log("playbackResolveFallbackSucceeded requestMode=2 fallbackMode=0"
                                            + " drm=" + invokeBoolean(playbackResource, "isDrm")
                                            + " drmType=" + safeEnumName(
                                                    callQuietly(playbackResource, "getDrmType")));
                                } else {
                                    log("playbackResolveFallbackFailed requestMode=2 fallbackMode=0 error=emptyResource");
                                }
                            } catch (Throwable fallbackError) {
                                log("playbackResolveFallbackFailed requestMode=2 fallbackMode=0"
                                        + " error=" + fallbackError.getClass().getSimpleName());
                            } finally {
                                if (modeChanged) setRequestMode(request, (int) requestMode);
                                PLAYBACK_FALLBACK_ACTIVE.set(false);
                            }
                            if (param.hasThrowable()
                                    && PLAYER_RESOURCE_FAILURE_RECORDED.compareAndSet(false, true)) {
                                log("playbackResolveFailed authorizedEpisode=true requestMode=" + requestMode
                                        + " error=" + downloadError.getClass().getSimpleName());
                            }
                        }

                        if (!authorizedEpisode || param.hasThrowable()) return;
                        Object resource = param.getResult();
                        if (resource == null
                                || !PLAYER_RESOURCE_RECORDED.compareAndSet(false, true)) return;
                        Object dash = callQuietly(resource, "getDashResource");
                        int videoStreams = listSize(readFieldQuietly(dash, "a"));
                        int audioStreams = listSize(readFieldQuietly(dash, "b"));
                        log("authorizedPlayResource requestMode=" + requestMode
                                + " drm=" + invokeBoolean(resource, "isDrm")
                                + " drmType=" + safeEnumName(callQuietly(resource, "getDrmType"))
                                + " videoStreams=" + videoStreams
                                + " audioStreams=" + audioStreams);
                    }
                });
    }

    private static void installQualityReplyFallback(ClassLoader classLoader) {
        try {
            Class<?> resolverCompanion = XposedHelpers.findClass(
                    GEMINI_RESOLVER_COMPANION, classLoader);
            XposedHelpers.findAndHookMethod(resolverCompanion, "i", RESOLVER_PARAMS,
                    PLAYER_FRAGMENT, boolean.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Object request = param.args[0];
                            long avid = numberOrZero(callQuietly(request, "getAvid"));
                            long cid = numberOrZero(callQuietly(request, "getCid"));
                            long requestMode = numberOrZero(
                                    callQuietly(request, "getRequestFromDownloader"));
                            long playbackQn = numberOrZero(callQuietly(request, "getRealQuality"));
                            if (requestMode == 0L && playbackQn > 0L
                                    && !PLAYBACK_FALLBACK_ACTIVE.get()) {
                                Long previousQn = PLAYBACK_QN_BY_PAIR.put(mediaPairKey(avid, cid), playbackQn);
                                if (isAuthorizedMediaPair(avid, cid)
                                        && (previousQn == null || previousQn.longValue() != playbackQn)) {
                                    log("playbackQualityObserved qn=" + playbackQn
                                            + " authorizedPair=true");
                                }
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object request = param.args[0];
                            long avid = numberOrZero(callQuietly(request, "getAvid"));
                            long cid = numberOrZero(callQuietly(request, "getCid"));
                            long requestMode = numberOrZero(
                                    callQuietly(request, "getRequestFromDownloader"));
                            if (requestMode != 2L || !param.hasThrowable()
                                    || PLAYBACK_FALLBACK_ACTIVE.get()
                                    || !hasErrorCode(param.getThrowable(), 6002003)
                                    || !isAuthorizedMediaPair(avid, cid)) return;

                            boolean modeChanged = false;
                            boolean qualityChanged = false;
                            boolean fourkChanged = false;
                            long originalQuality = numberOrZero(
                                    callQuietly(request, "getRealQuality"));
                            boolean originalFourk = booleanValue(callQuietly(request, "getFourk"));
                            long playbackQn = numberOrZero(
                                    PLAYBACK_QN_BY_PAIR.get(mediaPairKey(avid, cid)));
                            PLAYBACK_FALLBACK_ACTIVE.set(true);
                            try {
                                if (playbackQn > 0L) {
                                    qualityChanged = setRequestRealQuality(request, playbackQn);
                                    if (playbackQn >= 120L && !originalFourk) {
                                        fourkChanged = setRequestFourk(request, true);
                                    }
                                }
                                modeChanged = setRequestMode(request, 0);
                                if (!modeChanged) {
                                    throw new IllegalStateException("request mode setter unavailable");
                                }
                                Object reply = XposedHelpers.callStaticMethod(
                                        resolverCompanion, "i", request, param.args[1], param.args[2]);
                                if (reply == null) {
                                    log("qualityReplyPlaybackFallbackFailed requestMode=2 playbackMode=0"
                                            + " error=emptyReply");
                                    return;
                                }
                                param.setResult(reply);
                                log("qualityReplyPlaybackFallbackSucceeded requestMode=2 playbackMode=0"
                                        + " playbackQn=" + (playbackQn > 0L ? playbackQn : "unobserved")
                                        + " fourk=" + booleanValue(callQuietly(request, "getFourk"))
                                        + " authorizedPair=true");
                            } catch (Throwable fallbackError) {
                                log("qualityReplyPlaybackFallbackFailed requestMode=2 playbackMode=0"
                                        + " error=" + fallbackError.getClass().getSimpleName());
                            } finally {
                                if (modeChanged) setRequestMode(request, (int) requestMode);
                                if (fourkChanged) setRequestFourk(request, originalFourk);
                                if (qualityChanged) setRequestRealQuality(request, originalQuality);
                                PLAYBACK_FALLBACK_ACTIVE.set(false);
                            }
                        }
                    });
            log("qualityReplyPlaybackFallbackHookInstalled");
        } catch (Throwable t) {
            log("qualityReplyPlaybackFallbackHookFailed error=" + t.getClass().getSimpleName());
        }
    }

    private static void installNativeDownloadModeOverride(ClassLoader classLoader) {
        Class<?> videoVod = XposedHelpers.findClass(K_VIDEO_VOD, classLoader);
        int hookedConstructors = XposedBridge.hookAllConstructors(videoVod, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Object[] arguments = param.args;
                if (arguments.length < 8 || numberOrZero(arguments[0]) <= 0L
                        || numberOrZero(arguments[1]) <= 0L
                        || numberOrZero(arguments[5]) != 2L) return;
                if (!calledFromNativeTaskRequestBuilder()) return;
                if (!isAuthorizedMediaPair(numberOrZero(arguments[0]), numberOrZero(arguments[1]))) return;
                long selectedQuality = numberOrZero(arguments[2]);
                arguments[5] = 0;
                boolean fourkBefore = booleanValue(arguments[7]);
                boolean fourkForced = selectedQuality >= 120L && !fourkBefore;
                if (fourkForced) arguments[7] = true;
                long fnval = numberOrZero(arguments[4]);
                boolean fourkAfter = booleanValue(arguments[7]);
                String configKey = selectedQuality + ":" + fnval + ":" + fourkAfter;
                if (NATIVE_TASK_CONFIG_RECORDED.add(configKey)) {
                    log("nativeTaskPlaybackModeSelected downloadMode=2 playbackMode=0"
                            + " selectedQn=" + selectedQuality
                            + " fnval=" + fnval
                            + " fourk=" + fourkAfter
                            + " fourkForced=" + fourkForced
                            + " authorizedPair=true");
                }
            }
        }).size();
        log("nativeDownloadModeHookInstalled constructors=" + hookedConstructors);
    }

    private static void installNativeConcurrencySetting(ClassLoader classLoader) {
        installNativeConcurrencyConfigReader(classLoader);
        try {
            Class<?> serviceStub = XposedHelpers.findClass(
                    NATIVE_DOWNLOAD_SERVICE_STUB, classLoader);
            XposedHelpers.findAndHookMethod(serviceStub, "setMaxConcurrent",
                    int.class, java.util.List.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            int requested = (int) numberOrZero(param.args[0]);
                            SettingsSnapshot settings = readConcurrencySettings(currentApplication());
                            if (settings == null) return;
                            if (!Boolean.TRUE.equals(CONCURRENCY_APPLYING_FROM_MODULE.get())
                                    && requested > 0) {
                                recordNativeConcurrency(currentApplication(), requested);
                            }
                            if (settings.customCount > 0
                                    && !Boolean.TRUE.equals(CONCURRENCY_APPLYING_FROM_MODULE.get())) {
                                param.args[0] = settings.customCount;
                                log("nativeMaxConcurrentOverride requested=" + requested
                                        + " applied=" + settings.customCount);
                            }
                        }
                    });

            Class<?> service = XposedHelpers.findClass(NATIVE_DOWNLOAD_SERVICE_V2, classLoader);
            XposedHelpers.findAndHookMethod(service, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!(param.thisObject instanceof Context)) return;
                    Context context = (Context) param.thisObject;
                    nativeDownloadService = param.thisObject;
                    if (CONCURRENCY_RECEIVER_REGISTERED.compareAndSet(false, true)) {
                        try {
                            BroadcastReceiver receiver = new BroadcastReceiver() {
                                @Override
                                public void onReceive(Context receiverContext, Intent intent) {
                                    Object activeService = nativeDownloadService;
                                    if (activeService instanceof Context) {
                                        applyConfiguredConcurrency((Context) activeService,
                                                activeService, "settingChanged");
                                    }
                                }
                            };
                            IntentFilter filter = new IntentFilter(
                                    SettingsProvider.ACTION_APPLY_CONCURRENCY);
                            Context applicationContext = context.getApplicationContext();
                            if (Build.VERSION.SDK_INT >= 33) {
                                applicationContext.registerReceiver(
                                        receiver, filter, Context.RECEIVER_EXPORTED);
                            } else {
                                applicationContext.registerReceiver(receiver, filter);
                            }
                            concurrencyReceiverContext = applicationContext;
                            concurrencySettingsReceiver = receiver;
                        } catch (Throwable receiverError) {
                            CONCURRENCY_RECEIVER_REGISTERED.set(false);
                            log("nativeConcurrentSettingsReceiverFailed error="
                                    + receiverError.getClass().getSimpleName());
                        }
                    }
                    applyConfiguredConcurrency(context, param.thisObject, "serviceCreated");
                    log("nativeConcurrentTaskPoolHookInstalled");
                }
            });
            XposedHelpers.findAndHookMethod(service, "onDestroy", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (nativeDownloadService == param.thisObject) nativeDownloadService = null;
                }
            });
        } catch (Throwable t) {
            log("nativeConcurrentTaskPoolHookFailed error=" + t.getClass().getSimpleName());
        }
    }

    private static void installNativeConcurrencyConfigReader(ClassLoader classLoader) {
        try {
            Class<?> config = XposedHelpers.findClass(NATIVE_CONCURRENCY_CONFIG, classLoader);
            XposedHelpers.findAndHookMethod(config, "f", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Context context = currentApplication();
                    SettingsSnapshot settings = readConcurrencySettings(context);
                    if (settings == null) return;
                    int nativeValue = (int) numberOrZero(param.getResult());
                    if (settings.customCount > 0) {
                        if (settings.nativeCount <= 0 && nativeValue > 0) {
                            recordNativeConcurrency(context, nativeValue);
                        }
                        param.setResult(settings.customCount);
                        if (CONCURRENCY_HOOK_RECORDED.compareAndSet(false, true)) {
                            log("nativeConcurrentTaskPoolConfigured custom=" + settings.customCount
                                    + " nativeFallback=" + (settings.nativeCount > 0
                                    ? settings.nativeCount : nativeValue));
                        }
                    } else if (settings.nativeCount > 0 && nativeValue != settings.nativeCount) {
                        param.setResult(settings.nativeCount);
                    }
                }
            });
            log("nativeConcurrencyConfigHookInstalled");
        } catch (Throwable t) {
            log("nativeConcurrencyConfigHookFailed error=" + t.getClass().getSimpleName());
        }
    }

    private static SettingsSnapshot readConcurrencySettings(Context context) {
        if (context == null) return null;
        try {
            Bundle values = context.getContentResolver().call(
                    CONCURRENCY_SETTINGS_URI,
                    SettingsProvider.METHOD_GET,
                    null,
                    null);
            if (values == null) return null;
            int custom = values.getInt(SettingsProvider.KEY_CUSTOM, 0);
            int nativeCount = values.getInt(SettingsProvider.KEY_NATIVE, 0);
            return new SettingsSnapshot(
                    custom >= 1 && custom <= 10 ? custom : 0,
                    nativeCount >= 1 && nativeCount <= 10 ? nativeCount : 0);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void recordNativeConcurrency(Context context, int count) {
        if (context == null || count < 1 || count > 10) return;
        try {
            Bundle value = new Bundle();
            value.putInt(SettingsProvider.KEY_VALUE, count);
            context.getContentResolver().call(
                    CONCURRENCY_SETTINGS_URI,
                    SettingsProvider.METHOD_RECORD_NATIVE,
                    null,
                    value);
        } catch (Throwable ignored) {
        }
    }

    private static void applyConfiguredConcurrency(Context context, Object service, String reason) {
        SettingsSnapshot settings = readConcurrencySettings(context);
        if (settings == null) return;
        int count = settings.customCount > 0 ? settings.customCount : settings.nativeCount;
        if (count <= 0) return;
        Object binder = readFieldQuietly(service, "d");
        if (binder == null) return;
        try {
            Method method = binder.getClass().getMethod(
                    "setMaxConcurrent", int.class, java.util.List.class);
            boolean previous = Boolean.TRUE.equals(CONCURRENCY_APPLYING_FROM_MODULE.get());
            CONCURRENCY_APPLYING_FROM_MODULE.set(true);
            try {
                method.invoke(binder, count, java.util.Collections.emptyList());
            } finally {
                CONCURRENCY_APPLYING_FROM_MODULE.set(previous);
            }
            log("nativeMaxConcurrentApplied count=" + count + " reason=" + reason);
        } catch (Throwable t) {
            log("nativeMaxConcurrentApplyFailed error=" + t.getClass().getSimpleName());
        }
    }

    private static boolean calledFromNativeTaskRequestBuilder() {
        for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
            if ("video.biz.offline.base.infra.download.TaskGroup".equals(frame.getClassName())
                    && "m".equals(frame.getMethodName())) return true;
        }
        return false;
    }

    private static boolean setRequestMode(Object request, int mode) {
        if (request == null) return false;
        try {
            Method method = request.getClass().getMethod("setRequestFromDownloader", int.class);
            method.invoke(request, mode);
            return numberOrZero(callQuietly(request, "getRequestFromDownloader")) == mode;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean setRequestRealQuality(Object request, long quality) {
        if (request == null) return false;
        try {
            Method method = request.getClass().getMethod("setRealQuality", long.class);
            method.invoke(request, quality);
            return numberOrZero(callQuietly(request, "getRealQuality")) == quality;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean setRequestFourk(Object request, boolean fourk) {
        if (request == null) return false;
        try {
            Method method = request.getClass().getMethod("setFourk", boolean.class);
            method.invoke(request, fourk);
            return booleanValue(callQuietly(request, "getFourk")) == fourk;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String mediaPairKey(long avid, long cid) {
        return avid + ":" + cid;
    }

    private static boolean booleanValue(Object value) {
        return Boolean.TRUE.equals(value);
    }

    private static void rememberAuthorizedMediaPair(long avid, long cid) {
        if (avid <= 0L || cid <= 0L) return;
        java.util.Set<String> pairs = new java.util.HashSet<>();
        pairs.add(mediaPairKey(avid, cid));
        rememberAuthorizedMediaPairs(pairs);
    }

    private static void rememberAuthorizedMediaPairs(java.util.Set<String> mediaPairs) {
        if (mediaPairs == null || mediaPairs.isEmpty()) return;
        Context context = currentApplication();
        if (context == null) return;
        synchronized (ENTITLEMENT_FILE_LOCK) {
            File target = new File(context.getFilesDir(), ENTITLEMENT_FILE_NAME);
            Properties entries = readEntitlementEntries(target);
            long now = System.currentTimeMillis();
            pruneEntitlementEntries(entries, now);
            for (String mediaPair : mediaPairs) {
                entries.setProperty(mediaPair, Long.toString(now));
            }
            File temporary = new File(context.getFilesDir(), ENTITLEMENT_FILE_NAME
                    + "." + Process.myPid() + ".tmp");
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                entries.store(output, "recently selected entitled media pairs");
                output.getFD().sync();
            } catch (Throwable ignored) {
                temporary.delete();
                return;
            }
            if (!temporary.renameTo(target)) temporary.delete();
        }
    }

    private static boolean isAuthorizedMediaPair(long avid, long cid) {
        if (avid <= 0L || cid <= 0L) return false;
        Context context = currentApplication();
        if (context == null) return false;
        File target = new File(context.getFilesDir(), ENTITLEMENT_FILE_NAME);
        Properties entries = readEntitlementEntries(target);
        String value = entries.getProperty(avid + ":" + cid);
        if (value == null) return false;
        try {
            long timestamp = Long.parseLong(value);
            long age = System.currentTimeMillis() - timestamp;
            return age >= 0L && age <= ENTITLEMENT_TTL_MS;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static boolean isMostRecentlyAuthorizedMediaPair(long avid, long cid) {
        if (avid <= 0L || cid <= 0L) return false;
        Context context = currentApplication();
        if (context == null) return false;
        File target = new File(context.getFilesDir(), ENTITLEMENT_FILE_NAME);
        Properties entries = readEntitlementEntries(target);
        long now = System.currentTimeMillis();
        String newestPair = null;
        long newestTimestamp = 0L;
        for (String key : entries.stringPropertyNames()) {
            try {
                long timestamp = Long.parseLong(entries.getProperty(key));
                long age = now - timestamp;
                if (age >= 0L && age <= ENTITLEMENT_TTL_MS && timestamp > newestTimestamp) {
                    newestTimestamp = timestamp;
                    newestPair = key;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return (avid + ":" + cid).equals(newestPair);
    }

    private static Properties readEntitlementEntries(File file) {
        Properties entries = new Properties();
        if (!file.isFile()) return entries;
        try (FileInputStream input = new FileInputStream(file)) {
            entries.load(input);
        } catch (Throwable ignored) {
        }
        return entries;
    }

    private static Context currentApplication() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method method = activityThread.getDeclaredMethod("currentApplication");
            method.setAccessible(true);
            Object application = method.invoke(null);
            return application instanceof Context ? (Context) application : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void pruneEntitlementEntries(Properties entries, long now) {
        java.util.ArrayList<Object> remove = new java.util.ArrayList<>();
        for (String key : entries.stringPropertyNames()) {
            try {
                long age = now - Long.parseLong(entries.getProperty(key));
                if (age < 0L || age > ENTITLEMENT_TTL_MS) remove.add(key);
            } catch (NumberFormatException ignored) {
                remove.add(key);
            }
        }
        for (Object key : remove) entries.remove(key);
    }

    private static boolean hasErrorCode(Throwable error, int expected) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message != null && containsNumericCode(message, expected)) return true;
            for (Class<?> type = current.getClass(); type != null; type = type.getSuperclass()) {
                for (Method method : type.getDeclaredMethods()) {
                    String name = method.getName().toLowerCase(java.util.Locale.ROOT);
                    if (method.getParameterTypes().length != 0
                            || !(name.equals("getcode") || name.equals("geterrorcode")
                            || name.equals("getbizcode") || name.equals("code"))) continue;
                    try {
                        method.setAccessible(true);
                        if (expectedCode(method.invoke(current), expected)) return true;
                    } catch (Throwable ignored) {
                    }
                }
                for (Field field : type.getDeclaredFields()) {
                    String name = field.getName().toLowerCase(java.util.Locale.ROOT);
                    if (!(name.equals("code") || name.equals("errorcode") || name.equals("bizcode"))) continue;
                    try {
                        field.setAccessible(true);
                        if (expectedCode(field.get(current), expected)) return true;
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return false;
    }

    private static boolean containsNumericCode(String message, int expected) {
        String code = String.valueOf(expected);
        int start = 0;
        while ((start = message.indexOf(code, start)) >= 0) {
            int end = start + code.length();
            boolean leftBoundary = start == 0 || !Character.isDigit(message.charAt(start - 1));
            boolean rightBoundary = end == message.length() || !Character.isDigit(message.charAt(end));
            if (leftBoundary && rightBoundary) return true;
            start++;
        }
        return false;
    }

    private static boolean expectedCode(Object value, int expected) {
        if (value instanceof Number) return ((Number) value).intValue() == expected;
        if (value instanceof String) {
            try {
                return Integer.parseInt((String) value) == expected;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        return false;
    }

    private static boolean episodeMatchesEntitlement(Object episode) {
        String payStatus = safeEnumName(readFieldQuietly(episode, "e"));
        if ("STATUS_ALL_FREE".equals(payStatus) || "STATUS_NONE_FIRST".equals(payStatus)) return true;
        if (payStatus.contains("VIP")) return vipEntitlementActive;
        if (payStatus.contains("PAY") || "STATUS_NONE_FREE".equals(payStatus)) {
            return paidEntitlementActive;
        }
        return false;
    }

    private static int listSize(Object value) {
        return value instanceof java.util.List ? ((java.util.List<?>) value).size() : -1;
    }

    private static String safeEnumName(Object value) {
        if (!(value instanceof Enum)) return "unknown";
        return ((Enum<?>) value).name();
    }

    private static Snapshot snapshot(Object service) {
        try {
            Object repo = readField(service, "g");
            Object episode = call(repo, "c");
            long episodeId = episode == null ? 0L : ((Number) readField(episode, "a")).longValue();

            Object season = readField(service, "c");
            long seasonId = ((Number) call(season, "getSeasonId")).longValue();
            Object rights = call(season, "getRights");
            Object userStatus = readField(season, "h");
            Object payStatus = readField(season, "d");

            Snapshot s = new Snapshot();
            s.episodeId = episodeId;
            s.seasonId = seasonId;
            s.allowDownload = invokeBoolean(rights, "b");
            s.onlyVipDownload = invokeBoolean(rights, "f");
            s.vip = invokeBoolean(userStatus, "c");
            s.paid = invokeBoolean(userStatus, "a");
            s.payStatus = String.valueOf(payStatus);
            return s;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object readField(Object instance, String name) throws Exception {
        Field field = instance.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }

    private static Object call(Object instance, String name) throws Exception {
        Method method = instance.getClass().getMethod(name);
        return method.invoke(instance);
    }

    private static Object callLong(Object instance, String name, long value) {
        if (instance == null) return null;
        try {
            Method method = instance.getClass().getMethod(name, long.class);
            return method.invoke(instance, value);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object callQuietly(Object instance, String name) {
        if (instance == null) return null;
        try {
            return call(instance, name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long numberOrZero(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    private static boolean nonEmptyString(Object value) {
        return value instanceof String && !((String) value).isEmpty();
    }

    private static Object currentEpisode(Object service, String repositoryField) {
        Object repository = readFieldQuietly(service, repositoryField);
        return callQuietly(repository, "c");
    }

    private static ScanResult scanSections(Object value, long selectedEpisodeId) {
        ScanResult scan = new ScanResult();
        if (!(value instanceof java.util.List)) return scan;
        java.util.List<?> sections = (java.util.List<?>) value;
        scan.sectionCount = sections.size();
        for (Object section : sections) {
            Object episodes = readFieldQuietly(section, "h");
            if (!(episodes instanceof java.util.List)) continue;
            for (Object episode : (java.util.List<?>) episodes) {
                scan.episodeCount++;
                Object rights = callQuietly(episode, "e");
                boolean allowDownload = invokeBoolean(rights, "a");
                if (allowDownload) scan.allowedEpisodeCount++;
                if (numberOrZero(readFieldQuietly(episode, "a")) == selectedEpisodeId) {
                    scan.targetFound = true;
                    scan.targetAllowDownload = allowDownload;
                    scan.targetCacheAuth = invokeBoolean(rights, "c");
                    scan.targetSectionType = String.valueOf(readFieldQuietly(section, "j"));
                }
            }
        }
        return scan;
    }

    private static boolean invokeBoolean(Object instance, String name) {
        try {
            return Boolean.TRUE.equals(call(instance, name));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object readFieldQuietly(Object instance, String name) {
        if (instance == null) return null;
        try {
            return readField(instance, name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long currentEpisodeId(Object service, String repositoryField) {
        try {
            Object repository = readField(service, repositoryField);
            Object episode = call(repository, "c");
            return episode == null ? 0L : ((Number) readField(episode, "a")).longValue();
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static String resultKind(Object result) {
        if (result == null) return "null";
        String name = result.getClass().getName();
        return name.startsWith("kotlin.") ? name.substring(name.lastIndexOf('.') + 1) : "other";
    }

    private static void log(String message) {
        if (!BuildConfig.DEBUG) return;
        XposedBridge.log("[BiliCacheFix] " + message);
    }

    private static final class Snapshot {
        long episodeId;
        long seasonId;
        boolean allowDownload;
        boolean onlyVipDownload;
        boolean vip;
        boolean paid;
        String payStatus;
    }

    private static final class SettingsSnapshot {
        final int customCount;
        final int nativeCount;

        SettingsSnapshot(int customCount, int nativeCount) {
            this.customCount = customCount;
            this.nativeCount = nativeCount;
        }
    }

    private static final class ScanResult {
        int sectionCount;
        int episodeCount;
        int allowedEpisodeCount;
        boolean targetFound;
        boolean targetAllowDownload;
        boolean targetCacheAuth;
        String targetSectionType = "unknown";
    }
}
