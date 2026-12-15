package io.github.luckylca.bilienhance.data.catalog;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;

import java.io.File;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;

import io.github.luckylca.bilienhance.data.comments.AniListReviewsSource;
import io.github.luckylca.bilienhance.data.comments.AnimekoCommentsSource;
import io.github.luckylca.bilienhance.data.comments.KitsuMediaReactionsSource;
import io.github.luckylca.bilienhance.data.comments.AniListAvatarProxy;
import io.github.luckylca.bilienhance.data.danmaku.AnimekoDanmakuSource;
import io.github.luckylca.bilienhance.data.danmaku.ThirdPartyDanmaku;
import io.github.luckylca.bilienhance.data.danmaku.DandanplaySource;
import io.github.luckylca.bilienhance.data.danmaku.DandanplaySettings;
import io.github.luckylca.bilienhance.data.danmaku.DandanplayHttp;
import io.github.luckylca.bilienhance.data.media.AnimekoDefaultMediaSources;
import io.github.luckylca.bilienhance.data.media.AnimekoJsonApiAdapter;
import io.github.luckylca.bilienhance.data.media.AnimekoMediaFormatPreference;
import io.github.luckylca.bilienhance.data.media.AnimekoWebSelectorAdapter;
import io.github.luckylca.bilienhance.data.media.CatalogPlaybackCapabilities;
import io.github.luckylca.bilienhance.data.media.AnimekoWebSelectorBatchResolver;
import io.github.luckylca.bilienhance.data.media.AuthorizedMediaProxy;
import io.github.luckylca.bilienhance.data.media.HlsSegmentAcceptancePolicy;
import io.github.luckylca.bilienhance.data.media.MediaPlaybackAuthorization;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Anonymous catalog backend hosted in the module's :catalog process, outside Bilibili. */
public final class CatalogProvider extends ContentProvider {
    /** Wall-clock budget shared by the whole concurrent cross-source fan-out. */
    private static final long CROSS_SOURCE_FANOUT_BUDGET_MS = 40_000L;
    /** How many pinned sources are asked about the same episode at the same time. */
    private static final int CROSS_SOURCE_FANOUT_WIDTH = 10;
    private static final String TAG = "BiliCacheFixCatalogProvider";
    public static final String AUTHORITY = "io.github.luckylca.bilienhance.catalog";
    public static final Uri CONTENT_URI = Uri.parse("content://" + AUTHORITY);

    public static final String METHOD_SEARCH = "catalogSearch";
    public static final String METHOD_DETAIL = "catalogDetail";
    public static final String METHOD_ANIMEKO_PROFILE = "animekoSubjectProfile";
    public static final String METHOD_EPISODES = "catalogEpisodes";
    public static final String METHOD_ANIMEKO_DEFAULT_SOURCES = "animekoDefaultMediaSources";
    public static final String METHOD_PROBE_ANIMEKO_JSON_API = "probeAnimekoJsonApi";
    public static final String METHOD_PROBE_ANIMEKO_WEB_SELECTORS =
            "probeAnimekoWebSelectors";
    public static final String METHOD_RESOLVE_ANIMEKO_MEDIA = "resolveAnimekoMedia";
    public static final String METHOD_RESOLVE_ANIMEKO_NATIVE_PLAYBACK =
            "resolveAnimekoNativePlayback";
    public static final String METHOD_RESOLVE_ANIMEKO_SOURCE_NATIVE_PLAYBACK =
            "resolveAnimekoSourceNativePlayback";
    public static final String METHOD_SEARCH_ANIMEKO_BT = "searchAnimekoBt";
    public static final String METHOD_OPEN_ANIMEKO_BT = "openAnimekoBt";
    public static final String METHOD_RELEASE_ANIMEKO_BT = "releaseAnimekoBt";
    public static final String METHOD_ANIMEKO_SOURCE_SCAN = "animekoSourceScan";
    public static final String METHOD_CATALOG_HAS_PROGRESS = "catalogHasProgress";
    public static final String METHOD_CATALOG_PROGRESS = "catalogProgress";
    public static final String METHOD_CREATE_MEDIA_PROXY = "createAuthorizedMediaProxy";
    /** Read-only: delivered media duration of an HLS proxy route. */
    public static final String METHOD_MEDIA_PROXY_BUFFERED_MS = "mediaProxyBufferedMs";
    /** Read-only: how many bytes per second the proxy is currently handing to the player. */
    public static final String METHOD_MEDIA_PROXY_BYTES_PER_SECOND = "mediaProxyBytesPerSecond";
    /** Community score for a catalog title, resolved exactly and attributed to the provider that has it. */
    /** Lab-only: delay media responses so a stall can be produced on demand. */
    public static final String METHOD_PROXY_THROTTLE = "proxyThrottle";
    public static final String METHOD_COMPARE_CURRENT_HLS_RANGE = "compareCurrentHlsRange";
    public static final String METHOD_COMPARE_MEDIA_TRANSFER = "compareMediaTransfer";
    public static final String METHOD_SUSPEND_MEDIA_PROXY = "suspendMediaProxy";
    public static final String METHOD_FETCH_ANILIST_SCORE = "fetchAniListScore";
    /** Read-only recommendations from AniList for an exactly matched entry. */
    public static final String METHOD_FETCH_ANILIST_RECOMMENDATIONS = "fetchAniListRecommendations";
    public static final String METHOD_RELEASE_LAB_ROUTE = "releaseLabRoute";
    public static final String METHOD_COVER_DIAGNOSTICS = "coverDiagnostics";
    public static final String METHOD_CREATE_LICENSED_TEST_HLS_PROXY =
            "createLicensedTestHlsProxy";
    public static final String METHOD_FETCH_ANIMEKO_DANMAKU = "fetchAnimekoDanmaku";
    public static final String METHOD_FETCH_DANMAKU_WINDOW = "fetchDanmakuWindow";
    public static final String METHOD_MATCH_CANONICAL_EPISODE = "matchCanonicalEpisode";
    /**
     * Subject-level match for callers that hold no episode key - the comment route is the first one. It picks
     * the site work's own first episode and runs the same matching, so the mapping it records is usable by the
     * episode path too.
     */
    public static final String METHOD_MATCH_CANONICAL_SUBJECT = "matchCanonicalSubject";
    /** The target process asks this (module-UID) process to write a mapping into the store both sides share. */
    public static final String METHOD_PUT_STANDARD_EPISODE_MAPPING = "putStandardEpisodeMapping";
    /**
     * Read side of the same store. The hook cannot read the module's private directory at all - it runs under
     * the target app's UID - so every lookup it does locally sees an empty store.
     */
    public static final String METHOD_STANDARD_EPISODE_FOR = "standardEpisodeFor";
    public static final String METHOD_SOURCE_EPISODE_CHANNELS = "sourceEpisodeChannels";
    public static final String METHOD_PROBE_PENDING_SOURCE = "probePendingSource";
    public static final String METHOD_CLAIM_PENDING_PREVIEW = "claimPendingPreview";
    public static final String METHOD_MATCH_PENDING_PREVIEW = "matchPendingPreview";
    public static final String METHOD_PROBE_CROSS_SOURCE_FALLBACK = "probeCrossSourceFallback";
    public static final String METHOD_RESOLVE_LAB_CANDIDATE = "resolveLabCandidate";
    public static final String METHOD_LAB_SOURCE_LIST = "labSourceList";
    public static final String METHOD_FETCH_ANILIST_REVIEWS = "fetchAniListReviews";
    public static final String METHOD_FETCH_ANIMEKO_EPISODE_COMMENTS = "fetchAnimekoEpisodeComments";
    public static final String METHOD_FETCH_PUBLIC_REVIEWS = "fetchPublicReviews";
    public static final String METHOD_FETCH_KITSU_REVIEWS = "fetchKitsuMediaReactions";
    public static final String METHOD_BEGIN = "beginCatalogRequest";
    public static final String METHOD_CANCEL = "cancelCatalogRequest";
    public static final String KEY_REQUEST_ID = "request_id";

    public static final String KEY_OK = "ok";
    public static final String KEY_ERROR = "error";
    public static final String KEY_OFFSET = "offset";
    public static final String KEY_LIMIT = "limit";
    public static final String KEY_TOTAL = "total";
    public static final String KEY_TOTAL_KNOWN = "total_known";
    public static final String KEY_HAS_MORE = "has_more";
    public static final String KEY_ITEMS = "items";
    public static final String KEY_SUBJECT = "subject";
    public static final String KEY_HTTP_STATUS = "http_status";
    public static final String KEY_RETRY_AFTER = "retry_after_seconds";
    public static final String KEY_MEDIA_SOURCES = "media_sources";
    public static final String KEY_FAILED_SUBSCRIPTIONS = "failed_subscriptions";
    public static final String KEY_ERROR_DETAIL = "error_detail";

    private static final String ARG_KEYWORD = "keyword";
    private static final String ARG_OFFSET = "offset";
    private static final String ARG_PROVIDER = "provider";
    private static final String ARG_KIND = "kind";
    private static final String ARG_REMOTE_KEY = "remote_key";
    private static final String ARG_SUBJECT_REMOTE_KEY = "subject_remote_key";
    private static final long REQUEST_MAX_AGE_MS = 60_000L;
    private static final int MAX_ACTIVE_REQUESTS = 64;
    private static final Map<String, RequestState> ACTIVE_REQUESTS = new ConcurrentHashMap<>();
    private static final Map<CatalogIdentity, AniListMatchState> ANILIST_MATCHES =
            new ConcurrentHashMap<>();
    private static final Map<CatalogIdentity, KitsuMatchState> KITSU_MATCHES =
            new ConcurrentHashMap<>();
    static final java.util.LinkedHashMap<String, DanmakuWindowSnapshot> DANMAKU_WINDOWS =
            new java.util.LinkedHashMap<>(8, .75f, true);
    private static final long DANMAKU_WINDOW_TTL_MS = 5L * 60L * 1000L;
    private static final long ANILIST_MATCH_TTL_MS = 30L * 60L * 1000L;

    @Override public boolean onCreate() { return true; }

    /**
     * The hook runs inside the target app, so it writes into that app's private storage and the module page -
     * a different UID - never sees the row. Such a write has to land in this process, which shares the module's
     * storage. The caller is checked by UID (the kernel supplies it, so it cannot be claimed) and by shape.
     */
    private Bundle putStandardEpisodeMapping(Bundle extras) {
        Bundle result = new Bundle();
        int caller = Binder.getCallingUid();
        if (caller != Process.myUid() && caller != targetPackageUid()) {
            Log.i(TAG, "standardMappingWriteRejected reason=caller_uid");
            result.putBoolean(KEY_OK, false);
            result.putString(KEY_ERROR, "caller_not_permitted");
            return result;
        }
        String siteProvider = extras == null ? null : extras.getString("site_provider");
        String siteKind = extras == null ? null : extras.getString("site_kind");
        String siteKey = extras == null ? null : extras.getString("site_key");
        String standardProvider = extras == null ? null : extras.getString("standard_provider");
        String standardKind = extras == null ? null : extras.getString("standard_kind");
        String standardKey = extras == null ? null : extras.getString("standard_key");
        if (!StandardMappingWritePolicy.accepts(siteProvider, siteKind, siteKey,
                standardProvider, standardKind, standardKey)) {
            Log.i(TAG, "standardMappingWriteRejected reason=shape");
            result.putBoolean(KEY_OK, false);
            result.putString(KEY_ERROR, "shape_rejected");
            return result;
        }
        double sort = extras.getDouble("site_sort", Double.NaN);
        String subjectProvider = extras.getString("site_subject_provider", "");
        String subjectKey = extras.getString("site_subject_key", "");
        try {
            StandardEpisodeMappingStore store = new StandardEpisodeMappingStore(
                    new java.io.File(getContext().getFilesDir(), "catalog-mappings"));
            store.load();
            CatalogIdentity site = CatalogIdentity.fromSource(siteProvider, "episode", siteKey);
            CatalogIdentity standard = CatalogIdentity.fromSource(standardProvider, "episode",
                    standardKey);
            CatalogIdentity siteSubject = subjectProvider == null || subjectProvider.isEmpty()
                    || subjectKey == null || subjectKey.isEmpty() ? null
                    : CatalogIdentity.fromSource(subjectProvider, "subject", subjectKey);
            boolean written = store.put(site, siteSubject, sort, standard,
                    extras.getLong("matched_at_ms", System.currentTimeMillis()),
                    extras.getString("site_label", ""),
                    extras.getLong("site_duration_ms", 0L));
            Log.i(TAG, "standardMappingWritten written=" + written + " mappings=" + store.size());
            result.putBoolean(KEY_OK, true);
            result.putBoolean("written", written);
            result.putInt("mappings", store.size());
        } catch (IOException | RuntimeException failed) {
            Log.i(TAG, "standardMappingWriteFailed type=" + failed.getClass().getSimpleName());
            result.putBoolean(KEY_OK, false);
            result.putString(KEY_ERROR, "write_failed");
        }
        return result;
    }

    /** Exact site-episode lookup first, then reuse within the exact same site subject. Read-only. */
    private Bundle standardEpisodeFor(Bundle extras) {
        Bundle result = new Bundle();
        try {
            StandardEpisodeMappingStore store = new StandardEpisodeMappingStore(
                    new java.io.File(getContext().getFilesDir(), "catalog-mappings"));
            store.load();
            CatalogIdentity found = null;
            // Subject mode: a site subject has no title an anonymous review source could match on, so the
            // standard subject recorded from any of its episodes is the only identity worth asking about.
            String subjectProvider = extras == null ? "" : extras.getString("site_subject_provider", "");
            String subjectKey = extras == null ? "" : extras.getString("site_subject_key", "");
            if (!subjectProvider.isEmpty() && !subjectKey.isEmpty()) {
                CatalogIdentity siteSubject = CatalogIdentity.fromSource(subjectProvider, "subject",
                        subjectKey);
                CatalogIdentity standardSubject = store.standardSubjectFor(siteSubject);
                result.putBoolean(KEY_OK, true);
                result.putInt("mappings", store.size());
                if (standardSubject == null) {
                    result.putString("lookup", "miss");
                    return result;
                }
                result.putString("lookup", "subject");
                result.putString("standard_provider", standardSubject.provider);
                result.putString("standard_remote_key", standardSubject.remoteKey);
                Log.i(TAG, "standardSubjectRead lookup=subject mappings=" + store.size());
                return result;
            }
            String siteProvider = extras == null ? "" : extras.getString("site_provider", "");
            String siteKey = extras == null ? "" : extras.getString("site_key", "");
            if (!siteProvider.isEmpty() && !siteKey.isEmpty())
                found = store.standardFor(CatalogIdentity.fromSource(siteProvider, "episode", siteKey));
            String lookup = "exact";
            if (found == null) {
                double sort = extras == null ? Double.NaN : extras.getDouble("site_sort", Double.NaN);
                String workProvider = extras == null ? "" : extras.getString("episode_subject_provider", "");
                String workKey = extras == null ? "" : extras.getString("episode_subject_key", "");
                if (!Double.isNaN(sort) && sort > 0 && siteProvider.equals(workProvider) && !workKey.isEmpty()) {
                    found = store.standardEpisodeAtSort(CatalogIdentity.fromSource(workProvider, "subject", workKey), sort,
                            extras.getString("site_label", ""),
                            extras.getLong("site_duration_ms", 0L));
                    lookup = "subject_ordinal";
                }
            }
            result.putBoolean(KEY_OK, true);
            result.putInt("mappings", store.size());
            if (found == null) {
                result.putString("lookup", "miss");
                return result;
            }
            result.putString("lookup", lookup);
            result.putString("standard_provider", found.provider);
            result.putString("standard_remote_key", found.remoteKey);
            Log.i(TAG, "standardMappingRead lookup=" + lookup + " mappings=" + store.size());
        } catch (RuntimeException failed) {
            result.putBoolean(KEY_OK, false);
            result.putString(KEY_ERROR, "read_failed");
        }
        return result;
    }

    /** UID of the host app this module is scoped to, or -1 when it is not installed. */
    private int targetPackageUid() {
        try {
            return getContext().getPackageManager().getApplicationInfo("tv.danmaku.bili", 0).uid;
        } catch (android.content.pm.PackageManager.NameNotFoundException absent) {
            return -1;
        }
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        requireAllowedCaller();
        if ("danmakuSettings".equals(method)) {
            if (Binder.getCallingUid() != Process.myUid()) throw new SecurityException("module settings only");
            try {
                if (extras != null && extras.getBoolean("save")) {
                    DandanplaySettings.save(getContext(), extras.getBoolean("enabled"), extras.getString("app_id", ""),
                            extras.getString("secret", ""), extras.getBoolean("clear"));
                    synchronized (dandanCache) { dandanCache.clear(); }
                }
                DandanplaySettings settings = DandanplaySettings.read(getContext());
                Bundle result = new Bundle(); result.putBoolean(KEY_OK, true);
                result.putBoolean("enabled", settings.enabled); result.putBoolean("configured", settings.configured());
                result.putString("app_id", settings.appId); return result;
            } catch (IOException failed) { return error("danmaku_settings_invalid"); }
        }
        if (METHOD_BEGIN.equals(method)) return beginRequest(extras);
        if (METHOD_CANCEL.equals(method)) return cancelRequest(extras);

        String requestId = requestId(extras);
        if (requestId == null) return error("invalid_request_id");
        RequestState request = ACTIVE_REQUESTS.get(requestId);
        if (request == null || isExpired(request)) {
            if (request != null && ACTIVE_REQUESTS.remove(requestId, request))
                request.signal.cancel();
            return error("request_not_active");
        }
        try {
            if ("catalogLibraryArtwork".equals(method)) {
                CatalogIdentity id = CatalogLibraryStore.subject(extras.getString("identity", ""));
                CatalogModels.Subject detail = source(id.provider).detail(id, request.signal);
                if (!id.equals(detail.identity)) throw new IOException("library artwork identity mismatch");
                Bundle result = new Bundle(); result.putBoolean(KEY_OK, true);
                String cover = detail.coverUrl;
                if (!cover.isEmpty() && !io.github.luckylca.bilienhance.data.media.CatalogCoverProxy.isCoverLoopbackUrl(cover))
                    cover = io.github.luckylca.bilienhance.data.media.CatalogCoverProxy.createCoverLoopbackUrl(cover, detail.pageUrl, detail.platform);
                result.putString("cover_url", cover); result.putString("air_date", detail.airDate);
                io.github.luckylca.bilienhance.data.media.CatalogWatchProgress history = new io.github.luckylca.bilienhance.data.media.CatalogWatchProgress(getContext());
                String last = history.lastEpisode(id);
                if (!last.isEmpty()) result.putLong("position_ms", history.position(id, CatalogIdentity.fromSource(id.provider, "episode", last)));
                result.putInt("episode_count", detail.episodeCount); return result;
            }
            if ("catalogLibrary".equals(method)) return CatalogLibrary.handle(getContext(), extras);
            if ("offlineForgetPlan".equals(method)) {
                new io.github.luckylca.bilienhance.data.media.OfflineDownloadStore(getContext()).forget(extras.getString("offline_key", ""));
                Bundle result = new Bundle(); result.putBoolean(KEY_OK, true); return result;
            }
            if ("offlinePlaybackRoute".equals(method)) {
                Bundle result = new Bundle(); result.putBoolean(KEY_OK, true);
                result.putString("playback_url", AuthorizedMediaProxy.createOfflinePlaybackRoute(
                        extras.getString("local_url", ""), extras.getString("format", "")));
                return result;
            }
            if ("offlineDownloadPlan".equals(method)) {
                request.source = "offline-download";
                io.github.luckylca.bilienhance.data.media.OfflineDownloadStore store =
                        new io.github.luckylca.bilienhance.data.media.OfflineDownloadStore(getContext());
                String key = extras.getString("offline_key", "");
                if (!key.isEmpty()) {
                    Bundle saved = store.existing(key);
                    if (saved == null) throw new IOException("offline plan unavailable");
                    return saved;
                }
                CatalogIdentity episode = identity(extras);
                CatalogIdentity subject = CatalogIdentity.fromSource(episode.provider, "subject",
                        extras.getString("subject_remote_key", ""));
                key = io.github.luckylca.bilienhance.data.media.OfflineCacheIdentity.key(subject, episode);
                Bundle saved = store.existing(key); if (saved != null) return saved;
                request.source = "offline-download-resolve";
                Bundle resolved;
                if (io.github.luckylca.bilienhance.BuildConfig.DEBUG && "testmedia".equals(subject.provider)) {
                    String route = AuthorizedMediaProxy.createLicensedTestHlsRoute(subject, episode);
                    return store.create(subject, episode, route, "m3u8", 30000L, 0L);
                } else if ("animeko".equals(subject.provider)) {
                    extras.putInt("media_index", -1);
                    extras.putString("scan_route", key.substring(key.length() - 32));
                    resolved = resolveAnimekoNativePlayback(extras, request.signal);
                } else resolved = resolveAnimekoSourceNativePlayback(extras, request.signal);
                request.signal.throwIfCanceled();
                request.source = "offline-download-plan";
                return store.create(subject, episode, resolved.getString("playback_url", ""),
                        resolved.getString("format", ""), resolved.getLong("duration_ms"),
                        resolved.getLong("media_bytes"));
            }
            if (METHOD_CATALOG_PROGRESS.equals(method)) {
                CatalogIdentity episode = identity(extras);
                CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject",
                        extras.getString(ARG_SUBJECT_REMOTE_KEY, ""));
                if (!"animeko".equals(episode.provider) || !"episode".equals(episode.kind)
                        || subject.remoteId <= 0 || episode.remoteId <= 0)
                    throw new IOException("invalid playback identity");
                io.github.luckylca.bilienhance.data.media.CatalogWatchProgress history =
                        new io.github.luckylca.bilienhance.data.media.CatalogWatchProgress(getContext());
                if (extras.getBoolean("save")) {
                    long position = extras.getLong("position_ms", -1);
                    if (position < 0 || position > 31L * 24 * 60 * 60 * 1000)
                        throw new IOException("invalid playback position");
                    history.save(subject, episode, position);
                }
                Bundle result = new Bundle();
                result.putBoolean(KEY_OK, true);
                result.putLong("position_ms", history.position(subject, episode));
                return result;
            }
            if (METHOD_CATALOG_HAS_PROGRESS.equals(method)) {
                CatalogIdentity subject = identity(extras);
                if (!"animeko".equals(subject.provider) || !"subject".equals(subject.kind)
                        || subject.remoteId <= 0) throw new IOException("invalid playback subject");
                Bundle result = new Bundle();
                result.putBoolean(KEY_OK, true);
                String lastEpisode = new io.github.luckylca.bilienhance.data.media
                        .CatalogWatchProgress(getContext()).lastEpisode(subject);
                result.putBoolean("has_progress", !lastEpisode.isEmpty());
                result.putString("last_episode", lastEpisode);
                return result;
            }
            if ((METHOD_RESOLVE_ANIMEKO_MEDIA.equals(method)
                    || METHOD_CREATE_MEDIA_PROXY.equals(method))
                    && Binder.getCallingUid() != Process.myUid()) {
                request.source = "animeko-media-diagnostic";
                throw new IOException("raw Animeko media diagnostics are module-process only");
            }
            if (METHOD_ANIMEKO_DEFAULT_SOURCES.equals(method)) {
                request.source = "animeko-default-sources";
                boolean forceRefresh = extras != null && extras.getBoolean("force_refresh");
                if (forceRefresh && Binder.getCallingUid() != Process.myUid()) {
                    throw new IOException("manual source refresh is module-process only");
                }
                AnimekoDefaultMediaSources.Snapshot snapshot =
                        AnimekoDefaultMediaSources.load(getContext(), request.signal, forceRefresh);
                Bundle result = new Bundle();
                result.putBoolean(KEY_OK, true);
                ArrayList<Bundle> sources = new ArrayList<>(snapshot.sources.size());
                for (AnimekoDefaultMediaSources.SourceConfig source : snapshot.sources) {
                    Bundle item = new Bundle();
                    item.putString("id", source.stableKey());
                    item.putString("subscription_id", source.subscriptionId);
                    item.putString("factory_id", source.factoryId);
                    item.putInt("version", source.version);
                    item.putString("name", source.name);
                    item.putString("description", source.description);
                    sources.add(item);
                }
                result.putParcelableArrayList(KEY_MEDIA_SOURCES, sources);
                result.putStringArrayList(KEY_FAILED_SUBSCRIPTIONS,
                        new ArrayList<>(snapshot.failedSubscriptions));
                ArrayList<Bundle> updates = new ArrayList<>(snapshot.updates.size());
                for (AnimekoDefaultMediaSources.SourceUpdate update : snapshot.updates) {
                    Bundle row = new Bundle();
                    row.putString("id", update.sourceKey);
                    row.putString("factory_id", update.factoryId);
                    row.putInt("version", update.version);
                    row.putString("status", update.status);
                    row.putString("protocol_issue", update.protocolIssue);
                    row.putLong("fetched_at_ms", update.fetchedAtMs);
                    updates.add(row);
                }
                result.putParcelableArrayList("source_updates", updates);
                return result;
            }
            if (METHOD_PROBE_ANIMEKO_JSON_API.equals(method)) {
                request.source = "animeko-json-api-probe";
                return probeAnimekoJsonApi(extras, request.signal);
            }
            if (METHOD_PROBE_ANIMEKO_WEB_SELECTORS.equals(method)) {
                if (Binder.getCallingUid() != Process.myUid())
                    throw new SecurityException("selector probe is module-process only");
                request.source = "animeko-web-selector-probe";
                return probeAnimekoWebSelectors(extras, request.signal);
            }
            if (METHOD_RESOLVE_ANIMEKO_MEDIA.equals(method)) {
                request.source = "animeko-json-api";
                return resolveAnimekoMedia(extras, request.signal);
            }
            if (METHOD_RESOLVE_ANIMEKO_NATIVE_PLAYBACK.equals(method)) {
                request.source = "animeko-native-playback";
                return resolveAnimekoNativePlayback(extras, request.signal);
            }
            if (METHOD_RESOLVE_ANIMEKO_SOURCE_NATIVE_PLAYBACK.equals(method)) {
                request.source = "animeko-source-native-playback";
                return resolveAnimekoSourceNativePlayback(extras, request.signal);
            }
            if (METHOD_SEARCH_ANIMEKO_BT.equals(method))
                return searchAnimekoBt(extras, request.signal);
            if (METHOD_OPEN_ANIMEKO_BT.equals(method))
                return openAnimekoBt(extras, request.signal);
            if (METHOD_ANIMEKO_SOURCE_SCAN.equals(method)) return animekoSourceScan(extras, request.signal);
            if (METHOD_RELEASE_ANIMEKO_BT.equals(method)) {
                Bundle result = new Bundle();
                result.putBoolean(KEY_OK, true);
                result.putBoolean("released", AuthorizedMediaProxy.releaseTorrentRoute(
                        extras.getString("playback_url", "")));
                return result;
            }
            if (METHOD_CREATE_MEDIA_PROXY.equals(method)) {
                request.source = "animeko-media-proxy";
                return createAnimekoMediaProxy(extras, request.signal);
            }
            if (METHOD_PROXY_THROTTLE.equals(method)) {
                long millis = extras == null ? 0L : extras.getInt("ms", 0);
                AuthorizedMediaProxy.setThrottleMillis(millis);
                Bundle throttled = new Bundle();
                throttled.putBoolean(KEY_OK, true);
                throttled.putLong("ms", millis);
                return throttled;
            }
            if (METHOD_COMPARE_CURRENT_HLS_RANGE.equals(method)) {
                if (!io.github.luckylca.bilienhance.BuildConfig.DEBUG || Binder.getCallingUid() != Process.myUid())
                    throw new SecurityException("transport diagnostic is debug module-process only");
                return AuthorizedMediaProxy.compareCurrentHlsRange(
                        Math.max(1, Math.min(4096, extras.getInt("minimum_asset_index", 1))), request.signal);
            }
            if (METHOD_COMPARE_MEDIA_TRANSFER.equals(method)) {
                if (!io.github.luckylca.bilienhance.BuildConfig.DEBUG || Binder.getCallingUid() != Process.myUid())
                    throw new SecurityException("transport diagnostic is debug module-process only");
                try {
                    return io.github.luckylca.bilienhance.data.media.MediaTransferAudit.compare(
                            extras.getString("playback_url", ""), extras.getString("format", ""),
                            extras.getBoolean("media3_first"), Math.max(0, Math.min(86_400_000,
                                    extras.getLong("position_ms"))), request.signal);
                } catch (IOException failed) { throw failed; }
                catch (Exception failed) { throw new IOException("media transfer audit unavailable", failed); }
            }
            if (METHOD_SUSPEND_MEDIA_PROXY.equals(method)) {
                AuthorizedMediaProxy.suspendPlayback(extras.getString("playback_url", ""));
                Bundle result = new Bundle(); result.putBoolean(KEY_OK, true); return result;
            }
            if (METHOD_FETCH_ANILIST_SCORE.equals(method)) return fetchAniListScore(extras);
            if (METHOD_FETCH_ANILIST_RECOMMENDATIONS.equals(method))
                return fetchAniListRecommendations(extras);
            if (METHOD_MEDIA_PROXY_BYTES_PER_SECOND.equals(method)) {
                String playbackUrl = extras == null ? "" : extras.getString("playback_url", "");
                if (!playbackUrl.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/[0-9a-f]{32}/index\\.m3u8"))
                    throw new IllegalArgumentException("invalid media proxy route");
                Bundle speed = new Bundle();
                speed.putBoolean(KEY_OK, true);
                speed.putLong("bytes_per_second", AuthorizedMediaProxy.bytesPerSecond(playbackUrl));
                return speed;
            }
            if (METHOD_MEDIA_PROXY_BUFFERED_MS.equals(method)) {
                request.source = "media-proxy-buffered";
                return mediaProxyBufferedMs(extras);
            }
            if (METHOD_RELEASE_LAB_ROUTE.equals(method)) {
                if (Binder.getCallingUid() != Process.myUid())
                    throw new IOException("route release is module-process only");
                Bundle result = new Bundle();
                result.putBoolean(KEY_OK, true);
                result.putBoolean("released", PendingPlaybackLeases.release(
                        extras == null ? "" : extras.getString("playback_url", "")));
                return result;
            }
            if (METHOD_COVER_DIAGNOSTICS.equals(method)) {
                request.source = "cover-diagnostics";
                return coverDiagnostics();
            }
            if (METHOD_CREATE_LICENSED_TEST_HLS_PROXY.equals(method)) {
                request.source = "licensed-test-hls-proxy";
                return createLicensedTestHlsProxy(extras, request.signal);
            }
            if (METHOD_FETCH_ANIMEKO_DANMAKU.equals(method)) {
                request.source = "animeko-danmaku";
                return fetchAnimekoDanmaku(extras, request.signal);
            }
            if (METHOD_FETCH_DANMAKU_WINDOW.equals(method)) {
                request.source = "animeko-danmaku-window";
                return fetchDanmakuWindow(extras, request.signal);
            }
            if (METHOD_STANDARD_EPISODE_FOR.equals(method)) {
                request.source = "standard-mapping-read";
                return standardEpisodeFor(extras);
            }
            if (METHOD_PUT_STANDARD_EPISODE_MAPPING.equals(method)) {
                request.source = "standard-mapping-write";
                return putStandardEpisodeMapping(extras);
            }
            if (METHOD_MATCH_CANONICAL_SUBJECT.equals(method)) {
                request.source = "canonical-subject";
                return matchCanonicalSubject(extras, request.signal);
            }
            if (METHOD_MATCH_CANONICAL_EPISODE.equals(method)) {
                request.source = "canonical-identity-diagnostic";
                return matchCanonicalEpisode(extras, request.signal);
            }
            if (METHOD_PROBE_CROSS_SOURCE_FALLBACK.equals(method)) {
                if (!io.github.luckylca.bilienhance.BuildConfig.DEBUG || Binder.getCallingUid() != Process.myUid())
                    throw new SecurityException("cross-source probe is module-debug only");
                request.source = "cross-source-fallback-diagnostic";
                return resolveLabCandidate(extras, request.signal, false);
            }
            if (METHOD_RESOLVE_LAB_CANDIDATE.equals(method)) {
                if (Binder.getCallingUid() != Process.myUid())
                    throw new SecurityException("lab source switch is module-process only");
                request.source = "lab-source-switch";
                return resolveLabCandidate(extras, request.signal, true);
            }
            if (METHOD_LAB_SOURCE_LIST.equals(method)) {
                if (Binder.getCallingUid() != Process.myUid())
                    throw new SecurityException("lab source list is module-process only");
                Bundle result = new Bundle();
                result.putBoolean(KEY_OK, true);
                ArrayList<Bundle> rows = new ArrayList<>();
                for (AnimekoDefaultMediaSources.SourceConfig item :
                        AnimekoDefaultMediaSources.loadExecutable(getContext()).sources) {
                    String provider = AnimekoMediaSourceCatalog.providerId(item);
                    if (provider.isEmpty()) continue;
                    Bundle row = new Bundle();
                    row.putString("provider", provider);
                    row.putString("name", item.name);
                    rows.add(row);
                }
                result.putParcelableArrayList(KEY_ITEMS, rows);
                return result;
            }
            if (METHOD_SOURCE_EPISODE_CHANNELS.equals(method)) {
                request.source = "source-episode-channels";
                CatalogIdentity episode = identity(extras);
                CatalogIdentity subject = CatalogIdentity.fromSource(episode.provider, "subject",
                        extras.getString(ARG_SUBJECT_REMOTE_KEY, ""));
                CatalogSource catalog = source(episode.provider,
                        extras.getString("source_query", ""));
                if (!(catalog instanceof AnimekoMediaSourceCatalog))
                    throw new IOException("source episode channels require a source provider");
                java.util.List<AnimekoMediaSourceCatalog.EpisodeChannel> channels =
                        ((AnimekoMediaSourceCatalog) catalog).episodeChannels(subject, episode,
                                request.signal);
                ArrayList<Bundle> rows = new ArrayList<>();
                for (AnimekoMediaSourceCatalog.EpisodeChannel channel : channels) {
                    Bundle row = new Bundle();
                    row.putString("episode_key", channel.episode.remoteKey);
                    row.putString("name", channel.name);
                    rows.add(row);
                }
                Bundle result = new Bundle();
                result.putBoolean(KEY_OK, true);
                result.putParcelableArrayList("channels", rows);
                return result;
            }
            if (METHOD_MATCH_PENDING_PREVIEW.equals(method)) {
                if (Binder.getCallingUid() != Process.myUid())
                    throw new SecurityException("pending preview is module-process only");
                request.source = "pending-preview-match";
                PendingPlaybackLeases.PreviewIdentity identity = extras == null ? null
                        : PendingPlaybackLeases.identity(extras.getString("playback_url", ""),
                                extras.getBinder("preview_client"));
                if (identity == null) throw new IOException("pending_preview_identity_unavailable");
                return matchAgainstStandard(identity.subject, identity.episode, request.signal);
            }
            if (METHOD_CLAIM_PENDING_PREVIEW.equals(method)) {
                if (Binder.getCallingUid() != Process.myUid())
                    throw new SecurityException("pending preview is module-process only");
                Bundle result = new Bundle();
                result.putBoolean(KEY_OK, true);
                result.putBoolean("claimed", extras != null && PendingPlaybackLeases.claim(
                        extras.getString("playback_url", ""), extras.getBinder("preview_client")));
                return result;
            }
            if (METHOD_PROBE_PENDING_SOURCE.equals(method)) {
                if (Binder.getCallingUid() != Process.myUid())
                    throw new SecurityException("pending source probe is module-process only");
                request.source = "pending-source-probe";
                return probePendingSource(extras, request.signal);
            }
            if (METHOD_FETCH_ANILIST_REVIEWS.equals(method)) {
                request.source = "anilist-reviews";
                return fetchAniListReviews(extras, request.signal);
            }
            if (METHOD_FETCH_PUBLIC_REVIEWS.equals(method)) {
                request.source = "public-reviews";
                return fetchPublicReviews(extras, request.signal);
            }
            if (METHOD_FETCH_ANIMEKO_EPISODE_COMMENTS.equals(method)) {
                if (Binder.getCallingUid() != Process.myUid())
                    throw new SecurityException("episode comments are module-process only");
                request.source = "animeko";
                return fetchAnimekoComments(extras, request.signal, true);
            }
            if (METHOD_FETCH_KITSU_REVIEWS.equals(method)) {
                request.source = "kitsu-media-reactions";
                return fetchKitsuReviews(extras, request.signal);
            }
            request.source = arg;
            request.signal.throwIfCanceled();
            if (METHOD_SEARCH.equals(method)) {
                String keyword = extras == null ? null : extras.getString(ARG_KEYWORD);
                int offset = extras == null ? 0 : extras.getInt(ARG_OFFSET, 0);
                if (keyword == null || keyword.trim().isEmpty() || keyword.length() > 100
                        || offset < 0 || offset > 10_000) {
                    throw new IllegalArgumentException("invalid catalog search bounds");
                }
                CatalogModels.Page<CatalogModels.Subject> page;
                if (AnimekoMediaSourceCatalog.SEARCH_PROVIDER.equals(arg)) {
                    AnimekoDefaultMediaSources.Snapshot defaults =
                            AnimekoDefaultMediaSources.loadExecutable(getContext());
                    page = AnimekoMediaSourceCatalog.searchAll(getContext(), defaults.sources,
                            keyword.trim(), offset, request.signal);
                } else {
                    page = source(arg, keyword.trim()).search(
                            keyword.trim(), offset, request.signal);
                }
                return encodeSubjects(page);
            }
            CatalogIdentity identity = identity(extras);
            if (METHOD_ANIMEKO_PROFILE.equals(method)) {
                if (!"animeko".equals(arg) || !"animeko".equals(identity.provider)
                        || !"subject".equals(identity.kind))
                    throw new IllegalArgumentException("Animeko subject required");
                return AnimekoSubjectProfile.load(identity, extras.getString("section", ""),
                        extras.getInt(ARG_OFFSET, 0), request.signal);
            }
            String sourceQuery = extras == null ? "" : extras.getString("source_query", "");
            CatalogSource source = source(arg, sourceQuery);
            if (METHOD_DETAIL.equals(method)) {
                CatalogModels.Subject subject = source.detail(identity, request.signal);
                Bundle result = new Bundle();
                result.putBoolean(KEY_OK, true);
                result.putBundle(KEY_SUBJECT, encodeSubject(subject));
                return result;
            }
            if (METHOD_EPISODES.equals(method)) {
                int offset = extras == null ? 0 : extras.getInt(ARG_OFFSET, 0);
                if (offset < 0 || offset > 100_000)
                    throw new IllegalArgumentException("invalid episode offset");
                return encodeEpisodes(source.episodes(identity, offset, request.signal));
            }
            return error("unsupported_operation");
        } catch (IOException e) {
            Bundle result = error(e.getClass().getSimpleName());
            if (e instanceof CatalogSearchPagePolicy.IncompleteSearchException)
                result.putString(KEY_ERROR_DETAIL, "source_search_incomplete");
            String diagnosticTypes = safeFailureTypes(e);
            if ("offlineDownloadPlan".equals(method)) {
                String message = e.getMessage();
                String reason = message != null && message.matches("offline [A-Za-z0-9 -]{1,80}")
                        ? message.replace(' ', '_') : "source_unavailable";
                result.putString(KEY_ERROR_DETAIL, request.source + ":" + reason);
                Log.w(TAG, "offlinePlanFailed stage=" + request.source + " reason=" + reason);
            }
            Log.w(TAG, "catalogRequestFailed source=" + safeSourceName(request.source)
                    + " operation=" + safeOperationName(method) + " types=" + diagnosticTypes);
            if (METHOD_SEARCH.equals(method) && "animeko".equals(request.source))
                result.putString(KEY_ERROR_DETAIL, diagnosticTypes);
            if ("anilist-reviews".equals(request.source)) {
                String reason = AniListReviewsSource.safeFailureReason(e);
                result.putString(KEY_ERROR_DETAIL, reason);
                Log.w(TAG, "aniListReviewRequestFailed reason=" + reason);
            }
            if ("public-reviews".equals(request.source)
                    || "kitsu-media-reactions".equals(request.source)) {
                String reason = KitsuMediaReactionsSource.safeFailureReason(e);
                result.putString(KEY_ERROR_DETAIL, reason);
                Log.w(TAG, "publicReviewRequestFailed source="
                        + ("public-reviews".equals(request.source) ? "fallback" : "kitsu")
                        + " reason=" + reason);
            }
            if ("bangumi".equals(request.source)) {
                result.putString(KEY_ERROR_DETAIL, diagnosticTypes);
            }
            if ("animeko-default-sources".equals(request.source)) {
                result.putString(KEY_ERROR_DETAIL, diagnosticTypes);
                Log.w(TAG, "defaultSourceSubscriptionFailed types=" + diagnosticTypes);
            }
            if ("animeko-json-api-probe".equals(request.source)) {
                result.putString(KEY_ERROR_DETAIL, diagnosticTypes);
                Log.w(TAG, "defaultJsonApiMetadataProbeFailed types=" + diagnosticTypes);
            }
            if (e instanceof AnimekoJsonApiAdapter.PlaybackAuthorizationRequiredException) {
                result.putString(KEY_ERROR_DETAIL, "playback_authorization_required");
            }
            if ("no authorized Animeko web-selector stream selected".equals(e.getMessage())) {
                result.putString(KEY_ERROR_DETAIL, "no_range_capable_selector");
            }
            if (AnimekoMediaSourceCatalog.isSourceProvider(request.source))
                AnimekoDefaultMediaSources.recordSourceOutcome(getContext(), request.source, false,
                        e.getClass().getSimpleName());
            String resolveReason = animekoResolveFailureReason(e.getMessage());
            if (resolveReason != null) result.putString(KEY_ERROR_DETAIL, resolveReason);
            if (e instanceof BangumiCatalogSource.CatalogHttpException) {
                BangumiCatalogSource.CatalogHttpException http =
                        (BangumiCatalogSource.CatalogHttpException) e;
                result.putInt(KEY_HTTP_STATUS, http.statusCode);
                result.putLong(KEY_RETRY_AFTER, http.retryAfterSeconds);
            } else if (e instanceof AnimekoCatalogSource.CatalogHttpException) {
                result.putInt(KEY_HTTP_STATUS,
                        ((AnimekoCatalogSource.CatalogHttpException) e).statusCode);
            }
            return result;
        } catch (JSONException | IllegalArgumentException e) {
            return error(e.getClass().getSimpleName());
        } catch (Throwable t) {
            return error(t.getClass().getSimpleName());
        } finally {
            ACTIVE_REQUESTS.remove(requestId, request);
        }
    }

    /** Metadata-only probe for the bundled default JSON API; never calls the play stage. */
    private Bundle probeAnimekoJsonApi(Bundle extras, CancellationSignal signal)
            throws IOException, JSONException {
        String keyword = extras == null ? "" : extras.getString(ARG_KEYWORD, "").trim();
        if (keyword.isEmpty() || keyword.length() > 120)
            throw new IllegalArgumentException("invalid JSON API probe keyword");
        AnimekoDefaultMediaSources.Snapshot defaults =
                AnimekoDefaultMediaSources.load(getContext(), signal);
        AnimekoDefaultMediaSources.SourceConfig selected = null;
        for (AnimekoDefaultMediaSources.SourceConfig candidate : defaults.sources) {
            if ("json-api".equals(candidate.factoryId)
                    && "xifan-dongman-next".equals(candidate.id)) {
                selected = candidate;
                break;
            }
        }
        if (selected == null) throw new IOException("bundled JSON API source unavailable");

        AnimekoJsonApiAdapter adapter = new AnimekoJsonApiAdapter(selected, getContext());
        java.util.List<AnimekoJsonApiAdapter.SourceSubject> subjects =
                adapter.searchSubjects(keyword, signal);
        ArrayList<Bundle> matches = new ArrayList<>();
        int exactCount = 0;
        for (AnimekoJsonApiAdapter.SourceSubject subject : subjects) {
            if (!subject.name.equalsIgnoreCase(keyword)) continue;
            exactCount++;
            if (matches.size() >= 4) continue;
            java.util.List<AnimekoJsonApiAdapter.SourceEpisode> episodes =
                    adapter.listEpisodes(subject, signal);
            java.util.HashSet<String> episodeIds = new java.util.HashSet<>();
            java.util.HashSet<String> channels = new java.util.HashSet<>();
            for (AnimekoJsonApiAdapter.SourceEpisode episode : episodes) {
                episodeIds.add(episode.remoteId);
                if (!episode.channelName.isEmpty()) channels.add(episode.channelName);
            }
            Bundle row = new Bundle();
            row.putString("title", subject.name);
            row.putInt("episodes", episodeIds.size());
            row.putInt("channels", channels.size());
            matches.add(row);
        }

        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putInt("search_count", subjects.size());
        result.putInt("exact_count", exactCount);
        result.putParcelableArrayList("exact_subjects", matches);
        result.putStringArrayList(KEY_FAILED_SUBSCRIPTIONS,
                new ArrayList<>(defaults.failedSubscriptions));
        return result;
    }

    private final java.util.LinkedHashMap<String, BtCandidate> btCandidates =
            new java.util.LinkedHashMap<>();
    private final java.util.LinkedHashMap<String, AnimekoAutoPlayback.Scan> episodeScans =
            new java.util.LinkedHashMap<>(8, 0.75f, true);

    private Bundle animekoSourceScan(Bundle extras, CancellationSignal signal) throws IOException {
        CatalogIdentity episode = identity(extras);
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject",
                extras.getString(ARG_SUBJECT_REMOTE_KEY, ""));
        if (!"animeko".equals(episode.provider) || !"episode".equals(episode.kind))
            throw new IOException("Animeko source scan identity mismatch");
        int uid = Binder.getCallingUid();
        String route = extras.getString("scan_route", "");
        String operation = extras.getString("operation", "");
        boolean watch = extras.getBoolean("catalog_watch") && uid == Process.myUid();
        if (watch) route = "watch/" + route;
        String key = sourceScanKey(uid, route, subject, episode);
        if ("close".equals(operation) || "refresh".equals(operation)) {
            AnimekoAutoPlayback.Scan old;
            synchronized (episodeScans) { old = episodeScans.remove(key); }
            if (old != null) old.close();
            if ("close".equals(operation)) {
                Bundle result = new Bundle();
                result.putBoolean(KEY_OK, true);
                return result;
            }
        }
        if ("choose".equals(operation) || "open".equals(operation)) {
            if ("open".equals(operation) && !watch)
                throw new SecurityException("automatic opening requires module player");
            Bundle selected = sourceScan(uid, route, subject, episode)
                    .choose(extras.getString("playback_url", ""), signal, "choose".equals(operation));
            selected.putBoolean(KEY_OK, true);
            return selected;
        }
        if ("next".equals(operation)) {
            AnimekoAutoPlayback.Scan existing;
            synchronized (episodeScans) { existing = episodeScans.get(key); }
            Bundle selected = existing == null ? new Bundle()
                    : existing.resolveNativePlayback(extras.getString("playback_url", ""), signal);
            selected.putBoolean(KEY_OK, true);
            return selected;
        }
        return sourceScan(uid, route, subject, episode).snapshot();
    }

    private static String sourceScanKey(int uid, String route, CatalogIdentity subject,
            CatalogIdentity episode) throws IOException {
        if (!route.isEmpty() && !route.matches(uid == Process.myUid()
                ? "(?:watch/)?[0-9a-f]{32}" : "[0-9a-f]{32}"))
            throw new IOException("invalid source scan route");
        return uid + "/" + route + "/" + subject.key + "/" + episode.key;
    }

    private AnimekoAutoPlayback.Scan sourceScan(int uid, String route, CatalogIdentity subject,
            CatalogIdentity episode) throws IOException {
        String key = sourceScanKey(uid, route, subject, episode);
        synchronized (episodeScans) {
            AnimekoAutoPlayback.Scan existing = episodeScans.get(key);
            if (existing != null) return existing;
            java.util.Iterator<AnimekoAutoPlayback.Scan> old = episodeScans.values().iterator();
            if (episodeScans.size() >= 6 && old.hasNext()) {
                AnimekoAutoPlayback.Scan evicted = old.next();
                old.remove();
                evicted.close();
            }
            AnimekoAutoPlayback.Scan created = new AnimekoAutoPlayback.Scan(getContext(),
                    AnimekoDefaultMediaSources.loadExecutable(getContext()).sources, subject, episode,
                    route.startsWith("watch/"), !route.startsWith("watch/"));
            episodeScans.put(key, created);
            CatalogSource catalog = source("animeko");
            created.start(getContext(), () -> {
                CatalogModels.Subject detail = catalog.detail(subject, created.identitySignal);
                if (!subject.equals(detail.identity)) throw new IOException("catalog subject identity mismatch");
                java.util.List<CatalogModels.Episode> episodes =
                        CatalogEpisodePages.readComplete(catalog, subject, created.identitySignal);
                if (episodes == null) throw new IOException("Animeko episode list incomplete");
                CatalogModels.Episode target = null;
                for (CatalogModels.Episode row : episodes) {
                    if (!episode.equals(row.identity) || !subject.equals(row.subjectIdentity)) continue;
                    if (target != null) throw new IOException("Animeko episode identity ambiguous");
                    target = row;
                }
                if (target == null) throw new IOException("Animeko episode not found");
                return AnimekoCatalogSource.sourceRequest(detail, target, episodes, created.identitySignal);
            }, (scan, entry, request) -> scanTorrentSource(uid, scan, entry, request));
            return created;
        }
    }

    private void scanTorrentSource(int uid, AnimekoAutoPlayback.Scan scan,
            AnimekoAutoPlayback.Entry entry, io.github.luckylca.bilienhance.data.media.SourceEpisodeRequest request)
            throws Exception {
        CatalogModels.Subject subject = request.subject;
        CatalogModels.Episode episode = request.episode;
        if (episode.type != 0 || episode.sort < 1 || episode.sort > 9999
                || episode.sort != Math.rint(episode.sort)) {
            scan.finish(entry, "empty", "bt_episode");
            return;
        }
        long duration = AnimekoJsonApiAdapter.parseDurationMs(episode.duration);
        java.util.List<io.github.luckylca.bilienhance.data.media.AnimekoBtSource.Release> releases =
                io.github.luckylca.bilienhance.data.media.AnimekoBtSource.search(entry.config, request, entry.signal);
        if (releases.isEmpty()) return;
        for (io.github.luckylca.bilienhance.data.media.AnimekoBtSource.Release release : releases) {
            Bundle row = new Bundle();
            row.putString("token", rememberBtCandidate(new BtCandidate(uid, subject.identity,
                    episode.identity, release, duration)));
            row.putString("source", release.sourceName);
            row.putString("title", release.title);
            if (scan.modulePlayer()) {
                Bundle variant = new Bundle();
                variant.putString("token", row.getString("token"));
                variant.putString("playback_url", "torrent:" + row.getString("token"));
                variant.putString("source_key", entry.config.stableKey());
                variant.putString("source_kind", "rss");
                variant.putString("source_name", release.sourceName);
                variant.putString("release_title", release.title);
                variant.putLong("duration_ms", duration);
                variant.putBoolean("needs_resolution", true);
                scan.publish(entry, variant);
            } else scan.addRelease(entry, row);
        }
        if (scan.modulePlayer()) return;
        if (!scan.stage(entry, "testing", "")) return;
        String failure = "bt_metadata";
        for (int index = 0; index < Math.min(2, releases.size()); index++) {
            io.github.luckylca.bilienhance.data.media.AnimekoBtSource.Release release = releases.get(index);
            long started = android.os.SystemClock.elapsedRealtime();
            try {
                io.github.luckylca.bilienhance.data.media.AnimekoTorrentPlayback.Route opened =
                        io.github.luckylca.bilienhance.data.media.AnimekoTorrentPlayback.open(
                                getContext().getCacheDir(), release, release.episodeNumber, entry.signal);
                if (!scan.routes.register(opened.url)) {
                    AuthorizedMediaProxy.releaseTorrentRoute(opened.url);
                    return;
                }
                Bundle variant = new Bundle();
                variant.putString("playback_url", opened.url);
                variant.putString("format", "mp4");
                variant.putString("source_key", entry.config.stableKey());
                variant.putString("source_kind", "rss");
                variant.putString("source_name", release.sourceName);
                variant.putString("release_title", release.title);
                variant.putLong("duration_ms", duration);
                variant.putLong("media_bytes", opened.bytes);
                variant.putLong("probe_ms", android.os.SystemClock.elapsedRealtime() - started);
                if (!scan.publish(entry, variant)) scan.routes.discard(opened.url);
                scan.finish(entry, "ready", "");
                return;
            } catch (IOException unavailable) {
                failure = AnimekoAutoPlayback.failureCode(unavailable);
            }
        }
        scan.finish(entry, "error", failure);
    }

    private Bundle searchAnimekoBt(Bundle extras, CancellationSignal signal)
            throws IOException, JSONException {
        CatalogIdentity episode = identity(extras);
        if (!"animeko".equals(episode.provider) || !"episode".equals(episode.kind))
            throw new IOException("BT needs an Animeko episode");
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject",
                extras.getString(ARG_SUBJECT_REMOTE_KEY, ""));
        CatalogSource catalog = source("animeko");
        CatalogModels.Subject detail = catalog.detail(subject, signal);
        CatalogModels.Episode target = findCatalogEpisode(catalog, subject, episode, signal);
        if (!subject.equals(detail.identity) || target.type != 0 || target.sort < 1
                || target.sort > 9999 || target.sort != Math.rint(target.sort))
            throw new IOException("BT needs an exact numbered main episode");
        java.util.List<CatalogModels.Episode> episodes =
                CatalogEpisodePages.readComplete(catalog, subject, signal);
        if (episodes == null) throw new IOException("Animeko episode list incomplete");
        io.github.luckylca.bilienhance.data.media.SourceEpisodeRequest request =
                AnimekoCatalogSource.sourceRequest(detail, target, episodes, signal);
        java.util.List<String> aliases = request.aliases;
        if (aliases.isEmpty()) throw new IOException("BT subject title unavailable");
        long duration = AnimekoJsonApiAdapter.parseDurationMs(target.duration);
        ArrayList<Bundle> rows = new ArrayList<>();
        ArrayList<String> failed = new ArrayList<>();
        int uid = Binder.getCallingUid();
        for (AnimekoDefaultMediaSources.SourceConfig config :
                AnimekoDefaultMediaSources.loadExecutable(getContext()).sources) {
            if (!io.github.luckylca.bilienhance.data.media.AnimekoBtSource.supports(config)) continue;
            int previous = rows.size();
            boolean responded = false;
            for (String keyword : aliases.subList(0, Math.min(3, aliases.size()))) {
                signal.throwIfCanceled();
                try {
                    for (io.github.luckylca.bilienhance.data.media.AnimekoBtSource.Release release :
                            io.github.luckylca.bilienhance.data.media.AnimekoBtSource.search(
                                    config, keyword, request, signal)) {
                        Bundle row = new Bundle();
                        row.putString("token", rememberBtCandidate(new BtCandidate(uid,
                                subject, episode, release, duration)));
                        row.putString("source", release.sourceName);
                        row.putString("title", release.title);
                        rows.add(row);
                    }
                    responded = true;
                    if (rows.size() > previous) break;
                } catch (IOException unavailable) {
                    String message = unavailable.getMessage();
                    boolean http = message != null && message.matches("BT1 HTTP [0-9]{3}");
                    Log.i(TAG, "btFeedUnavailable source=" + config.id + " reason="
                            + (http ? message : unavailable.getClass().getSimpleName()));
                    if (http) break;
                }
            }
            if (!responded) failed.add(config.name);
            Log.i(TAG, "btFeedCandidates source=" + config.id + " count=" + (rows.size() - previous));
        }
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putParcelableArrayList("releases", rows);
        result.putStringArrayList("failed_sources", failed);
        return result;
    }

    private synchronized String rememberBtCandidate(BtCandidate candidate) {
        btCandidates.values().removeIf(BtCandidate::expired);
        if (btCandidates.size() >= 96) btCandidates.remove(btCandidates.keySet().iterator().next());
        String token = java.util.UUID.randomUUID().toString().replace("-", "");
        btCandidates.put(token, candidate);
        return token;
    }

    private Bundle openAnimekoBt(Bundle extras, CancellationSignal signal) throws IOException {
        CatalogIdentity episode = identity(extras);
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject",
                extras.getString(ARG_SUBJECT_REMOTE_KEY, ""));
        BtCandidate candidate;
        synchronized (this) { candidate = btCandidates.get(extras.getString("token", "")); }
        if (candidate == null || candidate.expired() || candidate.uid != Binder.getCallingUid()
                || !candidate.subject.equals(subject) || !candidate.episode.equals(episode))
            throw new IOException("BT release selection expired");
        io.github.luckylca.bilienhance.data.media.AnimekoTorrentPlayback.Route route;
        try {
            route = io.github.luckylca.bilienhance.data.media.AnimekoTorrentPlayback.open(
                    getContext().getCacheDir(), candidate.release, candidate.release.episodeNumber, signal);
        } catch (IOException unavailable) {
            String reason = unavailable.getMessage();
            if (reason == null || !reason.matches("BT [A-Za-z ]{1,58}"))
                reason = unavailable.getClass().getSimpleName();
            Log.i(TAG, "btPlaybackUnavailable source=" + candidate.release.sourceId + " reason=" + reason);
            throw unavailable;
        }
        if (signal.isCanceled()) {
            AuthorizedMediaProxy.releaseTorrentRoute(route.url);
            signal.throwIfCanceled();
        }
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putString("playback_url", route.url);
        result.putLong("duration_ms", candidate.duration);
        result.putLong("media_bytes", route.bytes);
        result.putString("source", candidate.release.sourceName);
        Log.i(TAG, "btPlaybackRouteReady source=" + candidate.release.sourceId);
        return result;
    }

    private static final class BtCandidate {
        final int uid;
        final CatalogIdentity subject, episode;
        final io.github.luckylca.bilienhance.data.media.AnimekoBtSource.Release release;
        final long duration;
        final long expires = android.os.SystemClock.elapsedRealtime() + 300_000L;

        BtCandidate(int uid, CatalogIdentity subject, CatalogIdentity episode,
                io.github.luckylca.bilienhance.data.media.AnimekoBtSource.Release release,
                long duration) {
            this.uid = uid;
            this.subject = subject;
            this.episode = episode;
            this.release = release;
            this.duration = duration;
        }

        boolean expired() { return android.os.SystemClock.elapsedRealtime() >= expires; }
    }

    /** Resolves one catalog episode through Animeko's built-in declarative API sources. */
    private Bundle resolveAnimekoMedia(Bundle extras, CancellationSignal signal)
            throws IOException, JSONException {
        return resolveAnimekoMedia(extras, signal, true);
    }

    private Bundle resolveAnimekoMedia(Bundle extras, CancellationSignal signal,
            boolean includeWebSelectors)
            throws IOException, JSONException {
        if (extras == null) throw new IllegalArgumentException("episode identity required");
        CatalogIdentity episodeIdentity = identity(extras);
        if (!"episode".equals(episodeIdentity.kind))
            throw new IllegalArgumentException("episode identity required");
        String subjectRemoteKey = extras.getString(ARG_SUBJECT_REMOTE_KEY, "");
        CatalogIdentity subjectIdentity = CatalogIdentity.fromSource(
                episodeIdentity.provider, "subject", subjectRemoteKey);
        CatalogSource catalog = source(episodeIdentity.provider);
        CatalogModels.Subject subject = catalog.detail(subjectIdentity, signal);
        if (!subjectIdentity.equals(subject.identity))
            throw new IOException("catalog subject identity mismatch");

        CatalogModels.Episode target = findCatalogEpisode(catalog, subjectIdentity, episodeIdentity, signal);

        return resolveAnimekoMediaForEpisode(subject, target, includeWebSelectors, signal);
    }

    private static CatalogModels.Episode findCatalogEpisode(CatalogSource catalog,
            CatalogIdentity subjectIdentity, CatalogIdentity episodeIdentity,
            CancellationSignal signal) throws IOException, JSONException {
        int offset = 0;
        for (int pageNumber = 0; pageNumber < 10; pageNumber++) {
            signal.throwIfCanceled();
            CatalogModels.Page<CatalogModels.Episode> page = catalog.episodes(
                    subjectIdentity, offset, signal);
            for (CatalogModels.Episode episode : page.items) {
                if (episodeIdentity.equals(episode.identity)
                        && subjectIdentity.equals(episode.subjectIdentity)) {
                    return episode;
                }
            }
            if (!page.hasMore) break;
            offset = page.nextOffset();
            if (offset < 0) break;
        }
        throw new IOException("catalog episode mapping not found");
    }

    private Bundle resolveAnimekoMediaForEpisode(CatalogModels.Subject subject,
            CatalogModels.Episode target, boolean includeWebSelectors,
            CancellationSignal signal) throws IOException, JSONException {
        CatalogIdentity subjectIdentity = subject.identity;
        CatalogIdentity episodeIdentity = target.identity;
        AnimekoDefaultMediaSources.Snapshot defaults =
                AnimekoDefaultMediaSources.load(getContext(), signal);
        ArrayList<Bundle> streams = new ArrayList<>();
        int jsonApiStreams = 0;
        int webSelectorStreams = 0;
        ArrayList<String> subjectNames = new ArrayList<>();
        addUnique(subjectNames, subject.title);
        addUnique(subjectNames, subject.originalTitle);
        if (subjectNames.isEmpty()) throw new IOException("catalog subject title missing");
        int sourceAttempts = 0;
        int webSelectorAttempts = 0;
        int webSelectorCompleted = 0;
        int webSelectorFailures = 0;
        int webSelectorTimedOut = 0;
        java.util.HashSet<String> resolvedUrls = new java.util.HashSet<>();
        for (AnimekoDefaultMediaSources.SourceConfig config : defaults.sources)
            if ("json-api".equals(config.factoryId)
                    && "css1".equals(config.subscriptionId)
                    && MediaPlaybackAuthorization.isAuthorized(config.stableKey(),
                            subjectIdentity.remoteKey, episodeIdentity.remoteKey)) {
            signal.throwIfCanceled();
            sourceAttempts++;
            try {
                AnimekoJsonApiAdapter adapter = new AnimekoJsonApiAdapter(config, getContext());
                for (AnimekoJsonApiAdapter.ResolvedStream stream : adapter.resolveExactEpisode(
                        subjectNames, target.sort, target.type,
                        target.title.isEmpty() ? target.originalTitle : target.title,
                        target.duration, signal)) {
                    if (stream.durationMs <= 0 || !resolvedUrls.add(stream.url)) continue;
                    Bundle row = new Bundle();
                    row.putString("source_kind", "json-api");
                    row.putString("source_key", stream.sourceKey);
                    row.putString("source_name", stream.sourceName);
                    row.putString("channel_name", stream.channelName);
                    row.putString("url", stream.url);
                    row.putString("user_agent", stream.userAgent);
                    row.putString("referer", stream.referer);
                    row.putString("cookie", stream.cookie);
                    row.putLong("duration_ms", stream.durationMs);
                    streams.add(row);
                    jsonApiStreams++;
                    if (streams.size() >= 4) break;
                }
            } catch (IOException | RuntimeException sourceFailure) {
                Log.w(TAG, "animekoSourceResolveFailed factory=json-api"
                        + " error=" + sourceFailure.getClass().getSimpleName());
            }
            if (streams.size() >= 4) break;
        }
        // Keep the verified JSON API first, then fill remaining official source-picker slots
        // from exact-matched pinned CSS1 web selectors. Parsing and WebView resolution remain
        // inside :catalog; only normalized stream metadata crosses IPC.
        boolean selectorBatchSkipped = !includeWebSelectors && !streams.isEmpty();
        if (includeWebSelectors && streams.size() < 4) {
            AnimekoWebSelectorBatchResolver.BatchResult webResult =
                    resolveAnimekoWebSelectors(defaults, subjectNames, subjectIdentity,
                            episodeIdentity, target, Math.max(1, 4 - streams.size()), signal);
            webSelectorAttempts = webResult.attempted;
            webSelectorCompleted = webResult.completed;
            webSelectorFailures = webResult.failed;
            webSelectorTimedOut = webResult.timedOut;
            sourceAttempts += webSelectorAttempts;
            for (AnimekoWebSelectorAdapter.ResolvedStream stream : webResult.streams) {
                long durationMs = AnimekoJsonApiAdapter.parseDurationMs(target.duration);
                if (durationMs <= 0 || stream == null || !resolvedUrls.add(stream.url)
                        || !MediaPlaybackAuthorization.isAuthorizedNativeStream(
                                stream.sourceKey, subjectIdentity.remoteKey,
                                episodeIdentity.remoteKey, stream.format, stream.url)) continue;
                Bundle row = new Bundle();
                row.putString("source_kind", "web-selector");
                row.putString("source_key", stream.sourceKey);
                row.putString("source_name", stream.sourceName);
                row.putString("channel_name", stream.channelName);
                row.putString("url", stream.url);
                row.putString("user_agent", stream.userAgent);
                row.putString("referer", stream.referer);
                row.putString("cookie", stream.cookie);
                row.putLong("duration_ms", durationMs);
                streams.add(row);
                webSelectorStreams++;
                if (streams.size() >= 4) break;
            }
            Log.i(TAG, "animekoWebSelectorBatch attempted=" + webSelectorAttempts
                    + " completed=" + webSelectorCompleted + " failed="
                    + webSelectorFailures + " timedOut=" + webSelectorTimedOut
                    + " failureCategories=" + webResult.failureCategories
                    + " cancelled=" + webResult.cancelled
                    + " webViewAttempts=" + webResult.webViewAttempts
                    + " webViewMatches=" + webResult.webViewMatches
                    + " webViewTimeouts=" + webResult.webViewTimeouts
                    + " webViewErrors=" + webResult.webViewErrors
                    + " webViewPages=" + webResult.webViewPageLoads
                    + " webViewRequests=" + webResult.webViewRequests
                    + " webViewBlocked=" + webResult.webViewBlockedRequests
                    + " webViewNested=" + webResult.webViewNestedLoads
                    + " searchCalls=" + webResult.searchCalls
                    + " searchRows=" + webResult.searchRows
                    + " exactSubjects=" + webResult.exactSubjects
                    + " episodeCalls=" + webResult.episodeCalls
                    + " episodeRows=" + webResult.episodeRows
                    + " episodeBytes=" + webResult.episodeResponseBytes
                    + " episodeHttpResponses=" + webResult.episodeHttpResponses
                    + " episodeChannelNodes=" + webResult.episodeChannelNodes
                    + " episodeListNodes=" + webResult.episodeListNodes
                    + " episodeCandidateNodes=" + webResult.episodeCandidateNodes
                    + " exactEpisodes=" + webResult.exactEpisodes
                    + " staticMediaAttempts=" + webResult.staticMediaAttempts
                    + " staticMediaMatches=" + webResult.staticMediaMatches
                    + " staticMediaErrors=" + webResult.staticMediaErrors
                    + " episodeWebViewAttempts=" + webResult.webViewEpisodeAttempts
                    + " episodeWebViewRows=" + webResult.webViewEpisodeRows
                    + " episodeWebViewTimeouts=" + webResult.webViewEpisodeTimeouts
                    + " episodeWebViewErrors=" + webResult.webViewEpisodeErrors
                    + " playableStreams=" + streams.size());
        } else if (selectorBatchSkipped) {
            Log.i(TAG, "animekoWebSelectorBatch skipped=true reason=fastNativePlayback"
                    + " jsonApiStreams=" + jsonApiStreams);
        }
        Log.i(TAG, "animekoSourceResolutionComplete adapterAttempts=" + sourceAttempts
                + " webSelectorAttempts=" + webSelectorAttempts
                + " playableStreams=" + streams.size());
        if (streams.isEmpty())
            throw new IOException(includeWebSelectors
                    ? "no exact default Animeko media match"
                    : "no fast Animeko JSON API media match");
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putParcelableArrayList("streams", streams);
        result.putInt("json_api_stream_count", jsonApiStreams);
        result.putInt("web_selector_stream_count", webSelectorStreams);
        result.putBoolean("selector_scan_skipped", selectorBatchSkipped);
        return result;
    }

    /** Runs the live selector probe only in :catalog and returns counts, never source URLs. */
    private Bundle probeAnimekoWebSelectors(Bundle extras, CancellationSignal signal)
            throws IOException, JSONException {
        if (extras == null) throw new IllegalArgumentException("episode identity required");
        CatalogIdentity episodeIdentity = identity(extras);
        CatalogIdentity subjectIdentity = CatalogIdentity.fromSource("animeko", "subject",
                extras.getString(ARG_SUBJECT_REMOTE_KEY, ""));
        if (!"animeko".equals(episodeIdentity.provider)
                || !"episode".equals(episodeIdentity.kind)
                || !"subject".equals(subjectIdentity.kind))
            throw new IOException("Animeko selector probe identity mismatch");

        CatalogSource catalog = source("animeko");
        CatalogModels.Subject subject = catalog.detail(subjectIdentity, signal);
        if (!subjectIdentity.equals(subject.identity))
            throw new IOException("Animeko selector probe subject mismatch");
        CatalogModels.Episode target = null;
        int offset = 0;
        for (int pageNumber = 0; pageNumber < 10; pageNumber++) {
            signal.throwIfCanceled();
            CatalogModels.Page<CatalogModels.Episode> page = catalog.episodes(
                    subjectIdentity, offset, signal);
            for (CatalogModels.Episode candidate : page.items) {
                if (episodeIdentity.equals(candidate.identity)
                        && subjectIdentity.equals(candidate.subjectIdentity)) {
                    target = candidate;
                    break;
                }
            }
            if (target != null || !page.hasMore) break;
            offset = page.nextOffset();
            if (offset < 0) break;
        }
        if (target == null) throw new IOException("Animeko selector probe episode mismatch");

        AnimekoDefaultMediaSources.Snapshot defaults =
                AnimekoDefaultMediaSources.load(getContext(), signal);
        ArrayList<String> subjectNames = new ArrayList<>();
        addUnique(subjectNames, subject.title);
        addUnique(subjectNames, subject.originalTitle);
        if (subjectNames.isEmpty()) throw new IOException("Animeko subject title missing");
        long startedAt = SystemClock.uptimeMillis();
        AnimekoWebSelectorBatchResolver.BatchResult batch = resolveAnimekoWebSelectors(
                defaults, subjectNames, subjectIdentity, episodeIdentity, target, 0, signal);
        long activeElapsedMs = SystemClock.uptimeMillis() - startedAt;

        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putInt("attempted", batch.attempted);
        result.putInt("completed", batch.completed);
        result.putInt("failed", batch.failed);
        result.putInt("timed_out", batch.timedOut);
        result.putInt("cancelled", batch.cancelled);
        Bundle failureCategories = new Bundle();
        for (Map.Entry<String, Integer> entry : batch.failureCategories.entrySet())
            failureCategories.putInt(entry.getKey(), entry.getValue());
        result.putBundle("failure_categories", failureCategories);
        result.putInt("streams", batch.streams.size());
        result.putInt("episode_rows", batch.episodeRows);
        result.putInt("exact_episodes", batch.exactEpisodes);
        result.putInt("web_view_attempts", batch.webViewAttempts);
        result.putInt("web_view_matches", batch.webViewMatches);
        result.putInt("episode_web_view_attempts", batch.webViewEpisodeAttempts);
        result.putInt("episode_web_view_rows", batch.webViewEpisodeRows);
        result.putInt("episode_web_view_errors", batch.webViewEpisodeErrors);
        result.putLong("active_elapsed_ms", activeElapsedMs);
        Log.i(TAG, "animekoSelectorProbe attempted=" + batch.attempted
                + " completed=" + batch.completed + " failed=" + batch.failed
                + " timedOut=" + batch.timedOut + " failureCategories="
                + batch.failureCategories + " cancelled=" + batch.cancelled
                + " streams=" + batch.streams.size()
                + " episodeRows=" + batch.episodeRows + " exactEpisodes="
                + batch.exactEpisodes + " episodeWebViewAttempts="
                + batch.webViewEpisodeAttempts + " episodeWebViewRows="
                + batch.webViewEpisodeRows + " episodeWebViewErrors="
                + batch.webViewEpisodeErrors + " activeElapsedMs=" + activeElapsedMs);
        return result;
    }

    private AnimekoWebSelectorBatchResolver.BatchResult resolveAnimekoWebSelectors(
            AnimekoDefaultMediaSources.Snapshot defaults, ArrayList<String> subjectNames,
            CatalogIdentity subjectIdentity, CatalogIdentity episodeIdentity,
            CatalogModels.Episode episode, int streamLimit, CancellationSignal signal)
            throws IOException {
        return AnimekoWebSelectorBatchResolver.resolve(getContext(), defaults.sources,
                subjectNames, subjectIdentity.remoteKey, episodeIdentity.remoteKey,
                episode.sort, episode.type,
                episode.title.isEmpty() ? episode.originalTitle : episode.title, streamLimit, signal);
    }

    /** Resolve and proxy one exact Animeko episode without returning its signed URL or headers. */
    private Bundle resolveAnimekoNativePlayback(Bundle extras, CancellationSignal signal)
            throws IOException, JSONException {
        if (extras == null) throw new IllegalArgumentException("episode identity required");
        CatalogIdentity episode = identity(extras);
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject",
                extras.getString("subject_remote_key", ""));
        if (!"animeko".equals(episode.provider) || !"episode".equals(episode.kind)
                || !"subject".equals(subject.kind))
            throw new IOException("Animeko playback identity mismatch");

        int requestedIndex = extras.getInt("media_index", -1);
        if (requestedIndex == -1 || requestedIndex == CatalogProviderClient.MEDIA_INDEX_FIRST_WEB_SELECTOR) {
            AnimekoAutoPlayback.Scan scan = sourceScan(Binder.getCallingUid(),
                    extras.getString("scan_route", ""), subject, episode);
            ArrayList<Bundle> ranked = new ArrayList<>();
            ranked.add(scan.resolveNativePlayback("", signal,
                    requestedIndex == CatalogProviderClient.MEDIA_INDEX_FIRST_WEB_SELECTOR));
            return encodeNativePlayback(ranked, 0, false);
        }
        Bundle resolved;
        // Non-negative indices are explicit diagnostic/legacy variant selections.
        // Ordinary startup and remembered online-source routes above share one Scan.
        try {
            // Compatibility for explicit diagnostic stream indices. Automatic routes
            // have already returned through the shared selector above.
            resolved = resolveAnimekoMedia(extras, signal, false);
        } catch (IOException fastPathFailure) {
            if (!"no fast Animeko JSON API media match".equals(
                    fastPathFailure.getMessage())) throw fastPathFailure;
            Log.i(TAG, "animekoNativePlaybackFastPathFallback reason=no_json_api_streams");
            resolved = resolveAnimekoMedia(extras, signal, true);
        }
        ArrayList<Bundle> streams = resolved.getParcelableArrayList("streams");
        if (streams == null || streams.isEmpty())
            throw new IOException("Animeko returned no playable streams");
        boolean selectorScanSkipped = resolved.getBoolean("selector_scan_skipped", false);
        ArrayList<Bundle> variants = buildAuthorizedNativeVariants(
                streams, subject, episode, signal);
        selectorScanSkipped = selectorScanSkipped && variants.size() < 4;
        int selectedVariantIndex = preferredNativeVariantIndex(variants, requestedIndex);
        if (selectedVariantIndex < 0 && selectorScanSkipped) {
            Log.i(TAG, "animekoNativePlaybackFastPathFallback reason=no_native_fast_variant");
            resolved = resolveAnimekoMedia(extras, signal, true);
            streams = resolved.getParcelableArrayList("streams");
            selectorScanSkipped = resolved.getBoolean("selector_scan_skipped", false);
            variants = buildAuthorizedNativeVariants(streams, subject, episode, signal);
            selectedVariantIndex = preferredNativeVariantIndex(variants, requestedIndex);
        }
        if (variants.isEmpty() || selectedVariantIndex < 0) {
            throw new IOException("no range-capable authorized Animeko media stream selected");
        }

        return encodeNativePlayback(variants, selectedVariantIndex, selectorScanSkipped);
    }

    static Bundle encodeNativePlayback(ArrayList<Bundle> variants, int selectedVariantIndex,
            boolean selectorScanSkipped) {
        for (int index = 0; index < variants.size(); index++) {
            Bundle variant = variants.get(index);
            if (!variant.containsKey("source_index")) variant.putInt("source_index", index);
        }
        Bundle selected = variants.get(selectedVariantIndex);
        String selectedFormat = selected.getString("format", "");
        // Do not add a serial network probe to the player request. IJK probes the actual
        // selected stream while opening it; codec metadata here is only an optional hint used
        // to populate MediaResource.videoType. Keeping it unknown lets the native demuxer
        // select the decoder and avoids a second round-trip before the first frame.
        String videoCodec = "unknown";
        selected.putString("video_codec", videoCodec);
        Log.i(TAG, "nativeMediaCodecProbe skipped=true format=" + selectedFormat
                + " reason=nativeDemuxerAutodetect"
                + " byteLengthKnown=" + (selected.getLong("media_bytes", 0L) > 0L));

        int jsonApiStreams = 0;
        int webSelectorStreams = 0;
        int btStreams = 0;
        for (Bundle variant : variants) {
            String kind = variant.getString("source_kind", "");
            if ("json-api".equals(kind)) jsonApiStreams++;
            else if ("web-selector".equals(kind)) webSelectorStreams++;
            else if ("rss".equals(kind)) btStreams++;
        }
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putString("playback_url", selected.getString("playback_url"));
        result.putString("format", selected.getString("format"));
        result.putString("video_codec", selected.getString("video_codec"));
        result.putLong("duration_ms", selected.getLong("duration_ms"));
        result.putLong("media_bytes", selected.getLong("media_bytes", 0L));
        result.putInt("source_index", selected.getInt("source_index"));
        result.putInt("source_count", variants.size());
        result.putInt("json_api_stream_count", jsonApiStreams);
        result.putInt("web_selector_stream_count", webSelectorStreams);
        result.putInt("bt_stream_count", btStreams);
        result.putBoolean("selector_scan_skipped", selectorScanSkipped);
        result.putParcelableArrayList("variants", variants);
        Log.i(TAG, "nativeMediaProxyCreated format=" + selected.getString("format")
                + " sourceIndex=" + selected.getInt("source_index")
                + " sourceCount=" + variants.size() + " videoCodec="
                + selected.getString("video_codec"));
        return result;
    }

    /**
     * Delivered media duration of an HLS proxy route. The official seekbar otherwise only sees
     * IJK's own IO buffer, which is a few hundred milliseconds for a segment-based stream.
     */
    /**
     * Per-image cover states, so a broken cover can be attributed to a concrete state instead of
     * being reported as "the cover is missing". Content-free: kind, short token, state, HTTP status,
     * MIME, byte count, elapsed time and the source label - never a URL.
     */
    private Bundle coverDiagnostics() {
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putStringArrayList("lines",
                new ArrayList<>(io.github.luckylca.bilienhance.data.media.CatalogCoverProxy.diagnostics()));
        return result;
    }

    /**
     * The site that serves an episode does not score its work; AniList does. Resolution is the same exact
     * title/year match the reviews already require, and an entry without a score reports none rather than zero.
     */
    private Bundle fetchAniListScore(Bundle extras) {
        Bundle result = new Bundle();
        ArrayList<String> titles = new ArrayList<>();
        String title = extras == null ? "" : extras.getString("title", "");
        String originalTitle = extras == null ? "" : extras.getString("original_title", "");
        if (!title.trim().isEmpty()) titles.add(title.trim());
        if (!originalTitle.trim().isEmpty()) titles.add(originalTitle.trim());
        int year = extras == null ? 0 : extras.getInt("year", 0);
        if (titles.isEmpty()) {
            result.putBoolean(KEY_OK, false);
            return result;
        }
        try {
            io.github.luckylca.bilienhance.data.comments.AniListReviewsSource.MediaMatch match =
                    io.github.luckylca.bilienhance.data.comments.AniListReviewsSource
                            .findExactAnime(titles, year, null);
            result.putBoolean(KEY_OK, true);
            result.putInt("average_score", match.averageScore);
            result.putString("site_url", match.url);
            result.putString("provider_label", "AniList");
        } catch (RuntimeException | java.io.IOException unavailable) {
            result.putBoolean(KEY_OK, false);
        }
        return result;
    }

    private Bundle fetchAniListRecommendations(Bundle extras) {
        Bundle result = new Bundle();
        ArrayList<String> titles = new ArrayList<>();
        String title = extras == null ? "" : extras.getString("title", "");
        String originalTitle = extras == null ? "" : extras.getString("original_title", "");
        if (!title.trim().isEmpty()) titles.add(title.trim());
        if (!originalTitle.trim().isEmpty()) titles.add(originalTitle.trim());
        int year = extras == null ? 0 : extras.getInt("year", 0);
        if (titles.isEmpty()) {
            result.putBoolean(KEY_OK, false);
            return result;
        }
        try {
            io.github.luckylca.bilienhance.data.comments.AniListReviewsSource.MediaMatch match =
                    io.github.luckylca.bilienhance.data.comments.AniListReviewsSource
                            .findExactAnime(titles, year, null);
            java.util.List<io.github.luckylca.bilienhance.data.comments.AniListReviewsSource.Recommendation>
                    recommendations = io.github.luckylca.bilienhance.data.comments.AniListReviewsSource
                    .recommendations(match, null);
            ArrayList<Bundle> rows = new ArrayList<>();
            for (io.github.luckylca.bilienhance.data.comments.AniListReviewsSource.Recommendation item
                    : recommendations) {
                Bundle row = new Bundle();
                row.putString("title", item.title);
                row.putInt("average_score", item.averageScore);
                row.putString("site_url", item.url);
                rows.add(row);
            }
            result.putBoolean(KEY_OK, true);
            result.putParcelableArrayList("items", rows);
            result.putString("provider_label", "AniList");
        } catch (RuntimeException | java.io.IOException unavailable) {
            result.putBoolean(KEY_OK, false);
        }
        return result;
    }

    private Bundle mediaProxyBufferedMs(Bundle extras) {
        String playbackUrl = extras == null ? "" : extras.getString("playback_url", "");
        if (!playbackUrl.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/[0-9a-f]{32}/index\\.m3u8"))
            throw new IllegalArgumentException("invalid media proxy route");
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putLong("buffered_ms", AuthorizedMediaProxy.bufferedMediaMs(playbackUrl));
        return result;
    }

    /** Resolve only the exact source subject and episode opened from a source search result. */
    private Bundle resolveAnimekoSourceNativePlayback(Bundle extras, CancellationSignal signal)
            throws IOException {
        if (extras == null) throw new IllegalArgumentException("source episode required");
        CatalogIdentity episode = identity(extras);
        CatalogIdentity subject = CatalogIdentity.fromSource(episode.provider, "subject",
                extras.getString(ARG_SUBJECT_REMOTE_KEY, ""));
        CatalogIdentity originCatalogSubject = null;
        String originRemoteKey = extras.getString("origin_subject_remote_key", "");
        if (!originRemoteKey.isEmpty()) {
            try {
                originCatalogSubject = CatalogIdentity.fromSource(
                        "animeko", "subject", originRemoteKey);
            } catch (IllegalArgumentException invalidOrigin) {
                throw new IOException("Animeko source origin identity mismatch", invalidOrigin);
            }
        }
        String query = extras.getString("source_query", "");
        if (!AnimekoMediaSourceCatalog.isSourceProvider(episode.provider)
                || !"episode".equals(episode.kind) || !"subject".equals(subject.kind))
            throw new IOException("Animeko source playback identity mismatch");
        CatalogSource catalog = source(episode.provider, query);
        if (!(catalog instanceof AnimekoMediaSourceCatalog))
            throw new IOException("Animeko source playback adapter unavailable");
        AnimekoMediaSourceCatalog sourceCatalog = (AnimekoMediaSourceCatalog) catalog;
        // Resolve, build the loopback route, and verify the media before it is offered. A pinned
        // source can be dead for one title while another pinned source still serves the exact same
        // episode, so a failed route gets exactly one bounded cross-source retry instead of
        // leaving the official player on a dead line.
        AnimekoMediaSourceCatalog.SourcePlayback resolved = null;
        String playbackUrl = null;
        long durationMs = 0L;
        long mediaBytes = 0L;
        String videoCodec = "unknown";
        IOException lastFailure = null;
        java.util.Set<String> excludedProviders = new java.util.HashSet<>();
        excludedProviders.add(episode.provider);
        String sourceName = episode.provider;
        try {
            // Fast path: the source the user actually tapped is tried first and alone, so a
            // healthy source never pays for the fan-out below.
            resolved = sourceCatalog.resolvePlayback(subject, episode, signal);
            if (resolved == null) throw new IOException("requested source served no media route");
            playbackUrl = "mp4".equals(resolved.format)
                    ? AuthorizedMediaProxy.createMp4Route(resolved.sourceKey,
                            resolved.subjectRemoteId, resolved.episodeRemoteId,
                            resolved.url, resolved.userAgent, resolved.referer,
                            resolved.cookie)
                    : AuthorizedMediaProxy.createHlsRoute(resolved.sourceKey,
                            resolved.subjectRemoteId, resolved.episodeRemoteId,
                            resolved.url, resolved.userAgent, resolved.referer,
                            resolved.cookie);
            // Content-free shape of the resolved upstream URL, so a failure can be attributed
            // to a wrong extraction (shape mismatch) or to the network (shape matches, fetch
            // still fails).
            Log.i(TAG, "sourceSpecificMediaUrl host=" + hostOf(resolved.url)
                    + " shape=" + mediaUrlShape(resolved.url));
            durationMs = 0L;
            mediaBytes = 0L;
            videoCodec = "unknown";
            if ("mp4".equals(resolved.format)) {
                AuthorizedMediaProxy.Mp4ProbeResult probe =
                        AuthorizedMediaProxy.probeMp4Metadata(playbackUrl);
                durationMs = probe.durationMs;
                mediaBytes = probe.totalBytes;
                videoCodec = probe.videoCodec;
                if (mediaBytes <= 0L)
                    throw new IOException("source MP4 does not provide verified byte ranges");
            } else {
                // Verify the manifest before handing the route to the official player. An
                // encrypted or dead HLS route produces an empty error response and an endless
                // buffering state, so fail here with a reason the caller can surface.
                AuthorizedMediaProxy.HlsPlayability playability =
                        AuthorizedMediaProxy.probeHlsPlayability(playbackUrl);
                if (playability.encrypted) {
                    Log.i(TAG, "sourceSpecificPlaybackRejected source=" + resolved.sourceName
                            + " host=" + hostOf(resolved.url)
                            + " format=m3u8 reason=encrypted_hls");
                    throw new IOException("source HLS stream is encrypted");
                }
                if (!playability.playlistValid) {
                    Log.i(TAG, "sourceSpecificPlaybackRejected source=" + resolved.sourceName
                            + " host=" + hostOf(resolved.url)
                            + " format=m3u8 reason=" + playability.detail);
                    throw new IOException("source HLS playlist unavailable: "
                            + playability.detail);
                }
                // A source can answer the manifest and still serve an error page or an
                // undecodable payload; never hand that to the official player. The probe runs
                // first because it is what records whether the playlist declared a key, and an
                // AES-128 segment is legitimately unrecognisable ciphertext.
                String container = AuthorizedMediaProxy.probeHlsFirstSegmentContainer(
                        playbackUrl);
                boolean declaresKey = AuthorizedMediaProxy.hlsRouteDeclaresKey(playbackUrl);
                if (!HlsSegmentAcceptancePolicy.accepts(container, declaresKey)) {
                    Log.i(TAG, "sourceSpecificPlaybackRejected source=" + resolved.sourceName
                            + " host=" + hostOf(resolved.url)
                            + " key=" + declaresKey
                            + " format=m3u8 reason=first_segment_" + container);
                    throw new IOException("source HLS first segment is not media");
                }
                durationMs = playability.durationMs;
            }
        } catch (IOException | RuntimeException failure) {
            lastFailure = failure instanceof IOException ? (IOException) failure
                    : new IOException("source media verification failed", failure);
            if (playbackUrl != null) {
                AuthorizedMediaProxy.releaseRoute(playbackUrl);
                playbackUrl = null;
            }
            if (extras.getBoolean("source_only", false)) throw lastFailure;
            String failed = resolved == null ? ""
                    : AnimekoMediaSourceCatalog.providerIdFromSourceKey(resolved.sourceKey);
            if (!failed.isEmpty()) excludedProviders.add(failed);
            Log.i(TAG, "sourceRouteRejectedTryingAnotherSource source=" + sourceName
                    + " host=" + (resolved == null ? "none" : hostOf(resolved.url))
                    + " reason=" + failure.getClass().getSimpleName()
                    + " bucket=" + failureBucket(lastFailure));
            // One concurrent fan-out over every remaining pinned source, each verified end to end
            // inside its own task. Running it once is the point: a second sequential pass would
            // re-walk the candidates this pass already proved unusable.
            VerifiedPlayback verified = resolveVerifiedPlaybackAcrossSources(
                    subject, episode, query, signal, excludedProviders, "");
            if (verified == null) throw lastFailure;
            resolved = verified.playback;
            playbackUrl = verified.playbackUrl;
            durationMs = verified.durationMs;
            mediaBytes = verified.mediaBytes;
            videoCodec = verified.videoCodec;
            lastFailure = null;
            Log.i(TAG, "sourceCrossSourceFallbackResolved format=" + resolved.format);
        }
        if (lastFailure != null) throw lastFailure;
        if (durationMs <= 0L && originCatalogSubject != null) {
            durationMs = animekoCatalogEpisodeDuration(originCatalogSubject, resolved, signal);
            Log.i(TAG, "sourceSpecificDurationFallback used=" + (durationMs > 0L));
        }
        Bundle variant = new Bundle();
        variant.putString("playback_url", playbackUrl);
        variant.putString("format", resolved.format);
        variant.putLong("duration_ms", durationMs);
        variant.putLong("media_bytes", mediaBytes);
        variant.putInt("source_index", 0);
        variant.putString("source_key", resolved.sourceKey);
        variant.putString("source_kind", sourceCatalog.sourceFactoryId());
        variant.putString("video_codec", videoCodec);
        variant.putString("source_name", resolved.sourceName);
        variant.putString("channel_name", resolved.channelName);
        ArrayList<Bundle> variants = new ArrayList<>();
        variants.add(variant);

        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putString("playback_url", playbackUrl);
        result.putString("format", resolved.format);
        result.putString("video_codec", videoCodec);
        result.putLong("duration_ms", durationMs);
        result.putLong("media_bytes", mediaBytes);
        result.putInt("source_index", 0);
        result.putInt("source_count", 1);
        result.putString("source_key", resolved.sourceKey);
        result.putString("source_kind", sourceCatalog.sourceFactoryId());
        result.putString("source_name", resolved.sourceName);
        result.putString("channel_name", resolved.channelName);
        result.putInt("json_api_stream_count",
                "json-api".equals(sourceCatalog.sourceFactoryId()) ? 1 : 0);
        result.putInt("web_selector_stream_count",
                "web-selector".equals(sourceCatalog.sourceFactoryId()) ? 1 : 0);
        result.putBoolean("selector_scan_skipped", false);
        result.putParcelableArrayList("variants", variants);
        Log.i(TAG, "sourceSpecificPlaybackResolved factory="
                + sourceCatalog.sourceFactoryId() + " format=" + resolved.format
                + " durationKnown=" + (durationMs > 0));
        return result;
    }

    /**
     * Describe a media URL without disclosing it: a truncated digest plus structural facts.
     * The digest can only be matched by someone who already holds the URL.
     */
    /**
     * Host only, never the path or query: enough to tell "this CDN rejected us" apart from "we
     * extracted the wrong URL", without recording a signed media URL. The pinned source hosts are
     * already public in the bundled asset, so a host name is not sensitive here.
     */
    /**
     * Coarse failure attribution for a rejected source route. Buckets the provider's own messages
     * (which never contain a URL) so "the site returned no streams" is not confused with "the CDN
     * refused the manifest" or "the segment was not decodable".
     */
    private static String failureBucket(IOException failure) {
        String message = failure.getMessage() == null ? "" : failure.getMessage();
        if (message.contains("no playable streams")) return "no_streams";
        if (message.contains("no authorized Animeko web-selector stream selected"))
            return "no_selector_stream";
        if (message.contains("no range-capable authorized Animeko media stream selected"))
            return "no_range_stream";
        if (message.contains("playback adapter unavailable")) return "no_adapter";
        if (message.contains("playback identity mismatch")) return "identity";
        if (message.contains("bundled JSON API source unavailable")) return "json_api";
        if (message.contains("catalog episode mapping not found")) return "no_mapping";
        if (message.contains("subject title missing")) return "no_title";
        if (message.contains("no fallback source served it")) return "no_fallback";
        if (message.contains("media proxy authorization or format rejected")) return "proxy";
        if (message.contains("first segment is not media")) return "bad_segment";
        if (message.contains("playlist unavailable")) return "no_playlist";
        if (message.contains("encrypted")) return "encrypted";
        if (message.contains("byte ranges")) return "no_ranges";
        if (message.contains("connection closed")) return "connection_closed";
        if (failure instanceof AnimekoWebSelectorAdapter.SourceHttpException)
            return "selector_http_" + ((AnimekoWebSelectorAdapter.SourceHttpException) failure)
                    .statusCode;
        if (failure instanceof AnimekoJsonApiAdapter.SourceHttpException)
            return "jsonapi_http_" + ((AnimekoJsonApiAdapter.SourceHttpException) failure)
                    .statusCode;
        if (message.contains("HTTP status")) return "http_status";
        // Messages the source catalog raises before any media URL exists.
        if (message.contains("source returned no media")) return "source_no_media";
        if (message.contains("source episode not found")) return "source_episode_missing";
        if (message.contains("ambiguous source episode identity")) return "source_episode_ambiguous";
        if (message.contains("source subject not found in search")) return "source_subject_missing";
        if (message.contains("ambiguous source subject identity")) return "source_subject_ambiguous";
        if (message.contains("all pinned Animeko source searches failed")) return "source_search_failed";
        if (message.contains("source detail search query missing")) return "source_query_missing";
        if (message.contains("not in the pinned CSS1 allowlist")) return "source_not_allowlisted";
        if (message.contains("factory is not executable")) return "source_not_executable";
        if (message.contains("stream is not authorized")) return "source_unauthorized_stream";
        if (message.contains("source search cancelled")) return "source_cancelled";
        if (message.contains("source search interrupted")) return "source_interrupted";
        if (message.contains("no pinned Animeko CSS1 sources available")) return "source_none_pinned";
        if (message.contains("source catalog identity mismatch")) return "source_identity";
        if (message.contains("source episode provider mismatch")) return "source_provider_mismatch";
        return "unclassified";
    }

    private static String hostOf(String url) {
        if (url == null || url.isEmpty()) return "none";
        try {
            String host = new java.net.URI(url).getHost();
            return host == null || host.isEmpty() ? "none" : host;
        } catch (Exception unparsable) {
            return "unparsable";
        }
    }

    private static String mediaUrlShape(String url) {
        if (url == null || url.isEmpty()) return "empty";
        String digest;
        try {
            java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = sha.digest(url.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 6; i++) hex.append(String.format("%02x", hash[i]));
            digest = hex.toString();
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            digest = "unknown";
        }
        boolean asciiOnly = true;
        for (int i = 0; i < url.length(); i++) {
            if (url.charAt(i) > 0x7f) { asciiOnly = false; break; }
        }
        int pathDepth = 0;
        try {
            String path = new java.net.URI(url).getPath();
            if (path != null) for (int i = 0; i < path.length(); i++) if (path.charAt(i) == '/') pathDepth++;
        } catch (Exception ignored) {
            pathDepth = -1;
        }
        return digest + " asciiOnly=" + asciiOnly + " pathDepth=" + pathDepth
                + " hasQuery=" + url.contains("?") + " hasEscape=" + url.contains("\\u");
    }

    /**
     * Resolve the exact same episode from another pinned CSS1 source after the requested one
     * failed. The episode number and type come from the requested source's own episode list, so
     * the fallback can never land on a different episode, and the search must produce exactly one
     * exact-title match before it is used.
     */
    /** A cross-source candidate whose route passed its initial media probe. */
    private static final class VerifiedPlayback {
        final AnimekoMediaSourceCatalog.SourcePlayback playback;
        final String playbackUrl;
        final long durationMs;
        final long mediaBytes;
        final String videoCodec;

        VerifiedPlayback(AnimekoMediaSourceCatalog.SourcePlayback playback, String playbackUrl,
                         long durationMs, long mediaBytes, String videoCodec) {
            this.playback = playback;
            this.playbackUrl = playbackUrl;
            this.durationMs = durationMs;
            this.mediaBytes = mediaBytes;
            this.videoCodec = videoCodec;
        }
    }

    /**
     * Ask every remaining pinned CSS1 source about the exact same episode <em>at the same time</em>
     * and return the first candidate whose media route is both built and proved playable.
     *
     * <p>This replaces a sequential walk that shared one 25-second deadline across every candidate,
     * so a slow failure on the first candidate consumed the whole budget and the rest were never
     * reached. Measured over every recorded session the fallback rescued the user exactly once
     * (`sourceCrossSourceFallbackResolved` x1 against `Miss` x6 and `Exhausted` x1) even though 12
     * of the 20 pinned sources can resolve a playable route - the sources mostly work, the tap just
     * never reached them. Animeko keeps every source in flight at once and takes the first usable
     * answer, which is the real reason its source coverage feels better; this is that shape.
     *
     * <p>Each candidate is verified end to end inside its own task (resolve -> loopback route ->
     * manifest and first-segment probe), because a candidate that merely resolves is worthless: the
     * old design paid for the resolution, then discarded it in the caller's probe, then spent the
     * next candidate's share of the budget repeating the same work.
     */
    /** Exercises the production fallback with one explicit candidate, without exposing its URL. */
    private Bundle resolveLabCandidate(Bundle extras, CancellationSignal signal, boolean retain)
            throws IOException {
        CatalogIdentity episode = identity(extras);
        CatalogIdentity subject = CatalogIdentity.fromSource(episode.provider, "subject",
                extras.getString(ARG_SUBJECT_REMOTE_KEY, ""));
        String candidateProvider = extras.getString("candidate_provider", "");
        String query = extras.getString("source_query", "").trim();
        String expectedEpisode = retain ? extras.getString("canonical_episode_id", "") : "";
        android.os.IBinder client = retain ? extras.getBinder("preview_client") : null;
        if (!"episode".equals(episode.kind)
                || !AnimekoMediaSourceCatalog.isSourceProvider(episode.provider)
                || !AnimekoMediaSourceCatalog.isSourceProvider(candidateProvider)
                || candidateProvider.equals(episode.provider) || query.isEmpty() || query.length() > 100
                || retain && (client == null || !expectedEpisode.matches("[1-9][0-9]{0,18}")))
            throw new IOException("invalid_cross_source_probe");
        java.util.Set<String> excluded = new java.util.HashSet<>();
        boolean candidateFound = false;
        for (AnimekoDefaultMediaSources.SourceConfig item :
                AnimekoDefaultMediaSources.loadExecutable(getContext()).sources) {
            String provider = AnimekoMediaSourceCatalog.providerId(item);
            if (provider.equals(candidateProvider)) candidateFound = true;
            else if (!provider.isEmpty()) excluded.add(provider);
        }
        if (!candidateFound) throw new IOException("cross_source_candidate_unavailable");
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        VerifiedPlayback playback = resolveVerifiedPlaybackAcrossSources(
                subject, episode, query, signal, excluded, expectedEpisode);
        result.putBoolean("media_probe_passed", playback != null);
        if (playback != null) {
            boolean leaseRegistered = false;
            try {
                result.putString("source_key", playback.playback.sourceKey);
                result.putString("format", playback.playback.format);
                result.putString("source_name", playback.playback.sourceName);
                result.putString("channel_name", playback.playback.channelName);
                if (retain) {
                    if (signal != null && signal.isCanceled()) throw new IOException("source request cancelled");
                    PendingPlaybackLeases.register(playback.playbackUrl, client);
                    leaseRegistered = true;
                    result.putString("playback_url", playback.playbackUrl);
                }
            } catch (IOException | RuntimeException failure) {
                if (leaseRegistered) PendingPlaybackLeases.release(playback.playbackUrl);
                else AuthorizedMediaProxy.releaseRoute(playback.playbackUrl);
                throw failure;
            } finally {
                if (!retain) AuthorizedMediaProxy.releaseRoute(playback.playbackUrl);
            }
        }
        return result;
    }

    private VerifiedPlayback resolveVerifiedPlaybackAcrossSources(
            CatalogIdentity subject, CatalogIdentity episode, String query,
            CancellationSignal signal, java.util.Set<String> excludedProviders,
            String expectedStandardEpisode) {
        String keyword = query == null ? "" : query.trim();
        if (keyword.isEmpty()) {
            Log.i(TAG, "sourceCrossSourceFallbackSkipped reason=no_query");
            return null;
        }
        AnimekoDefaultMediaSources.Snapshot snapshot;
        try {
            snapshot = AnimekoDefaultMediaSources.loadExecutable(getContext());
        } catch (IOException | RuntimeException unavailable) {
            Log.i(TAG, "sourceCrossSourceFallbackSkipped reason=no_snapshot");
            return null;
        }
        double episodeSort;
        int episodeType;
        String standardSubjectId;
        String standardEpisodeId;
        String stage = "source";
        try {
            CatalogSource requested = source(subject.provider, keyword);
            if (!(requested instanceof AnimekoMediaSourceCatalog)) {
                Log.i(TAG, "sourceCrossSourceFallbackSkipped reason=not_a_source_provider");
                return null;
            }
            java.util.List<CatalogModels.Episode> episodes = CatalogEpisodePages.readComplete(requested, subject, signal);
            if (episodes == null) {
                Log.i(TAG, "sourceCrossSourceFallbackSkipped reason=source_episodes_incomplete");
                return null;
            }
            CatalogModels.Episode selected = null;
            stage = "episodes";
            for (CatalogModels.Episode candidate : episodes) {
                if (!episode.equals(candidate.identity)) continue;
                if (selected != null) {
                    Log.i(TAG, "sourceCrossSourceFallbackSkipped reason=ambiguous_episode");
                    return null;
                }
                selected = candidate;
            }
            if (selected == null) {
                Log.i(TAG, "sourceCrossSourceFallbackSkipped reason=episode_not_listed");
                return null;
            }
            stage = "match";
            episodeSort = selected.sort;
            episodeType = selected.type;
            Bundle canonical = matchAgainstStandard(requested.detail(subject, signal), selected, signal);
            standardSubjectId = canonical.getString("canonical_subject_id", "");
            standardEpisodeId = canonical.getString("canonical_episode_id", "");
            if (!CanonicalMatchPolicy.sameStandardEpisode(canonical.getString("match_status"),
                    standardSubjectId, standardEpisodeId, canonical.getString("match_status"),
                    standardSubjectId, standardEpisodeId)) {
                Log.i(TAG, "sourceCrossSourceFallbackSkipped reason=canonical_identity_unavailable");
                return null;
            }
            if (!CanonicalMatchPolicy.matchesExpectedEpisode(expectedStandardEpisode, standardEpisodeId)) {
                Log.i(TAG, "sourceCrossSourceFallbackSkipped reason=canonical_episode_changed");
                return null;
            }
        } catch (IOException | JSONException | RuntimeException unknown) {
            Log.i(TAG, "sourceCrossSourceFallbackSkipped reason=episode_lookup_failed stage="
                    + stage + " bucket=" + FallbackLookupFailure.bucketOf(unknown)
                    + " type=" + unknown.getClass().getSimpleName());
            return null;
        }
        String expectedTitle = normalizePlaybackTitle(keyword);
        ArrayList<AnimekoDefaultMediaSources.SourceConfig> candidates = new ArrayList<>();
        for (AnimekoDefaultMediaSources.SourceConfig candidate : snapshot.sources) {
            if (!candidate.isSiteSource()) continue;
            String providerId = AnimekoMediaSourceCatalog.providerId(candidate);
            if (providerId.isEmpty() || excludedProviders.contains(providerId)) continue;
            candidates.add(candidate);
        }
        if (candidates.isEmpty()) {
            Log.i(TAG, "sourceCrossSourceFallbackSkipped reason=no_candidates");
            return null;
        }
        int width = Math.min(CROSS_SOURCE_FANOUT_WIDTH, candidates.size());
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(width, runnable -> {
                    Thread thread = new Thread(runnable, "bcf-source-fanout");
                    thread.setDaemon(true);
                    return thread;
                });
        java.util.concurrent.ExecutorCompletionService<VerifiedPlayback> completion =
                new java.util.concurrent.ExecutorCompletionService<>(pool);
        CandidateRoutePool routes = new CandidateRoutePool(AuthorizedMediaProxy::releaseRoute);
        for (AnimekoDefaultMediaSources.SourceConfig candidate : candidates) {
            completion.submit(() -> resolveOneCandidateForPlayback(
                    candidate, keyword, expectedTitle, episodeType, episodeSort,
                    standardSubjectId, standardEpisodeId, signal, routes));
        }
        long deadline = android.os.SystemClock.elapsedRealtime()
                + CROSS_SOURCE_FANOUT_BUDGET_MS;
        int completed = 0;
        String selectedRoute = null;
        try {
            while (completed < candidates.size()) {
                if (signal != null && signal.isCanceled()) break;
                long remaining = deadline - android.os.SystemClock.elapsedRealtime();
                if (remaining <= 0L) {
                    Log.i(TAG, "sourceCrossSourceFanoutDeadline completed=" + completed
                            + " candidates=" + candidates.size());
                    break;
                }
                java.util.concurrent.Future<VerifiedPlayback> finished;
                try {
                    finished = completion.poll(remaining, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (finished == null) break;
                completed++;
                VerifiedPlayback verified;
                try {
                    verified = finished.get();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (java.util.concurrent.ExecutionException
                        | java.util.concurrent.CancellationException failed) {
                    continue;
                }
                if (signal != null && signal.isCanceled()) break;
                if (verified != null) {
                    Log.i(TAG, "sourceCrossSourceFanoutWon completed=" + completed
                            + " candidates=" + candidates.size() + " width=" + width);
                    selectedRoute = verified.playbackUrl;
                    return verified;
                }
            }
        } finally {
            pool.shutdownNow();
            routes.close(selectedRoute);
        }
        Log.i(TAG, "sourceCrossSourceFallbackExhausted attempted=" + completed);
        return null;
    }

    /**
     * One fan-out task: exact-title search, exact-episode match, media resolve, and the same
     * manifest/first-segment verification the primary route gets. Returns null for every reason a
     * candidate fails its media probe; actual playback must still be verified by the player.
     */
    private VerifiedPlayback resolveOneCandidateForPlayback(
            AnimekoDefaultMediaSources.SourceConfig candidate, String keyword, String expectedTitle,
            int episodeType, double episodeSort, String standardSubjectId, String standardEpisodeId,
            CancellationSignal signal, CandidateRoutePool routes) {
        String playbackUrl = null;
        boolean registered = false;
        boolean accepted = false;
        String stage = "search";
        try {
            if (signal != null && signal.isCanceled()) return null;
            AnimekoMediaSourceCatalog catalog =
                    new AnimekoMediaSourceCatalog(getContext(), candidate, keyword);
            CatalogModels.Subject match = null;
            int searchOffset = 0;
            boolean searchComplete = false;
            for (int page = 0; page < 10; page++) {
                CatalogModels.Page<CatalogModels.Subject> results =
                        catalog.search(keyword, searchOffset, signal);
                if (AnimekoMediaSourceCatalog.identitySearchMayBeTruncated(results.items.size())) {
                    Log.i(TAG, "sourceCrossSourceFallbackMiss source=" + candidate.id
                            + " reason=search_capped");
                    return null;
                }
                for (CatalogModels.Subject item : results.items) {
                    if (!expectedTitle.equals(normalizePlaybackTitle(item.title))) continue;
                    if (match != null && !match.identity.equals(item.identity)) return null;
                    match = item;
                }
                if (!results.hasMore) { searchComplete = true; break; }
                searchOffset = results.nextOffset();
            }
            if (!searchComplete || match == null) {
                Log.i(TAG, "sourceCrossSourceFallbackMiss source=" + candidate.id
                        + " reason=" + (!searchComplete ? "search_incomplete" : "no_exact_title"));
                return null;
            }
            CatalogModels.Episode target = null;
            stage = "episodes";
            java.util.List<CatalogModels.Episode> episodes = CatalogEpisodePages.readComplete(catalog, match.identity, signal);
            if (episodes == null) return null;
            for (CatalogModels.Episode item : episodes) {
                if (item.type != episodeType
                        || Math.abs(item.sort - episodeSort) > 0.0001) continue;
                if (target != null) {
                    target = null;
                    break;
                }
                target = item;
            }
            if (target == null) {
                Log.i(TAG, "sourceCrossSourceFallbackMiss source=" + candidate.id
                        + " reason=episode_not_offered");
                return null;
            }
            stage = "canonical_detail";
            CatalogModels.Subject candidateDetail = catalog.detail(match.identity, signal);
            stage = "canonical_match";
            Bundle canonical = matchAgainstStandard(candidateDetail, target, signal);
            if (!CanonicalMatchPolicy.sameStandardEpisode("matched", standardSubjectId, standardEpisodeId,
                            canonical.getString("match_status"),
                            canonical.getString("canonical_subject_id", ""),
                            canonical.getString("canonical_episode_id", ""))) {
                Log.i(TAG, "sourceCrossSourceFallbackMiss source=" + candidate.id
                        + " reason=canonical_episode_mismatch_or_unknown");
                return null;
            }
            stage = "media_resolve";
            AnimekoMediaSourceCatalog.SourcePlayback resolved =
                    catalog.resolvePlayback(match.identity, target.identity, signal);
            if (resolved == null) {
                Log.i(TAG, "sourceCrossSourceFallbackMiss source=" + candidate.id
                        + " reason=no_media_route");
                return null;
            }
            playbackUrl = "mp4".equals(resolved.format)
                    ? AuthorizedMediaProxy.createMp4Route(resolved.sourceKey,
                            resolved.subjectRemoteId, resolved.episodeRemoteId,
                            resolved.url, resolved.userAgent, resolved.referer,
                            resolved.cookie)
                    : AuthorizedMediaProxy.createHlsRoute(resolved.sourceKey,
                            resolved.subjectRemoteId, resolved.episodeRemoteId,
                            resolved.url, resolved.userAgent, resolved.referer,
                            resolved.cookie);
            // The probe itself can block on upstream IO. Register as soon as the route exists so
            // the fan-out deadline owns it even before the probe has returned.
            registered = routes.register(playbackUrl);
            if (!registered) return null;
            Log.i(TAG, "sourceSpecificMediaUrl host=" + hostOf(resolved.url)
                    + " shape=" + mediaUrlShape(resolved.url));
            VerifiedPlayback verified;
            stage = "media_probe";
            if ("mp4".equals(resolved.format)) {
                AuthorizedMediaProxy.Mp4ProbeResult probe =
                        AuthorizedMediaProxy.probeMp4Metadata(playbackUrl);
                if (probe.totalBytes <= 0L) {
                    Log.i(TAG, "sourceCrossSourceFallbackMiss source=" + candidate.id
                            + " reason=mp4_without_ranges");
                    return null;
                }
                verified = new VerifiedPlayback(resolved, playbackUrl, probe.durationMs,
                        probe.totalBytes, probe.videoCodec);
            } else {
                AuthorizedMediaProxy.HlsPlayability playability =
                        AuthorizedMediaProxy.probeHlsPlayability(playbackUrl);
                if (playability.encrypted || !playability.playlistValid) {
                    Log.i(TAG, "sourceCrossSourceFallbackMiss source=" + candidate.id
                            + " reason=" + (playability.encrypted
                                    ? "encrypted_hls" : playability.detail));
                    return null;
                }
                String container = AuthorizedMediaProxy.probeHlsFirstSegmentContainer(playbackUrl);
                boolean declaresKey = AuthorizedMediaProxy.hlsRouteDeclaresKey(playbackUrl);
                if (!HlsSegmentAcceptancePolicy.accepts(container, declaresKey)) {
                    Log.i(TAG, "sourceCrossSourceFallbackMiss source=" + candidate.id
                            + " reason=first_segment_" + container);
                    return null;
                }
                verified = new VerifiedPlayback(resolved, playbackUrl, playability.durationMs, 0L,
                        "unknown");
            }
            if (Thread.currentThread().isInterrupted() || signal != null && signal.isCanceled())
                return null;
            accepted = true;
            return verified;
        } catch (IOException | JSONException | RuntimeException failed) {
            Log.i(TAG, "sourceCrossSourceFallbackMiss source=" + candidate.id
                    + " stage=" + stage + " category="
                    + io.github.luckylca.bilienhance.data.media.AnimekoSourceFailureCategory.classify(failed)
                    + " reason=" + failed.getClass().getSimpleName());
            return null;
        } finally {
            if (!accepted && playbackUrl != null) {
                if (registered) routes.discard(playbackUrl);
                else AuthorizedMediaProxy.releaseRoute(playbackUrl);
            }
        }
    }

    /** Use duration only when a user-selected source result belongs to the chosen Animeko work. */
    private long animekoCatalogEpisodeDuration(CatalogIdentity originSubject,
            AnimekoMediaSourceCatalog.SourcePlayback sourceEpisode, CancellationSignal signal) {
        try {
            CatalogModels.Subject catalogSubject = AnimekoCatalogSource.detail(originSubject, signal);
            String sourceTitle = normalizePlaybackTitle(sourceEpisode.subjectName);
            if (sourceTitle.isEmpty()
                    || (!sourceTitle.equals(normalizePlaybackTitle(catalogSubject.title))
                    && !sourceTitle.equals(normalizePlaybackTitle(catalogSubject.originalTitle))))
                return 0L;
            CatalogModels.Page<CatalogModels.Episode> page = AnimekoCatalogSource.episodePage(
                    originSubject, 0, signal);
            CatalogModels.Episode match = null;
            for (CatalogModels.Episode candidate : page.items) {
                if (candidate.type != sourceEpisode.episodeType
                        || Math.abs(candidate.sort - sourceEpisode.episodeSort) > 0.0001) continue;
                if (match != null) return 0L;
                match = candidate;
            }
            return match == null ? 0L
                    : AnimekoJsonApiAdapter.parseDurationMs(match.duration);
        } catch (IOException | JSONException | RuntimeException ignored) {
            return 0L;
        }
    }

    private static String normalizePlaybackTitle(String value) {
        String normalized = java.text.Normalizer.normalize(value == null ? "" : value,
                java.text.Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT);
        StringBuilder result = new StringBuilder(normalized.length());
        for (int index = 0; index < normalized.length(); index++) {
            char character = normalized.charAt(index);
            if (Character.isLetterOrDigit(character)) result.append(character);
        }
        return result.toString();
    }

    private static ArrayList<Bundle> buildAuthorizedNativeVariants(ArrayList<Bundle> streams,
            CatalogIdentity subject, CatalogIdentity episode, CancellationSignal signal)
            throws IOException {
        ArrayList<Bundle> variants = new ArrayList<>();
        if (streams == null) return variants;
        for (int index = 0; index < streams.size() && index < 4; index++) {
            Bundle stream = streams.get(index);
            if (stream == null) continue;
            String sourceKey = stream.getString("source_key", "");
            String mediaUrl = stream.getString("url", "");
            String format = mediaFormat(mediaUrl);
            long durationMs = stream.getLong("duration_ms", 0L);
            if (durationMs <= 0 || !MediaPlaybackAuthorization.isAuthorizedNativeStream(
                    sourceKey, subject.remoteKey, episode.remoteKey, format, mediaUrl)) continue;
            if (signal != null) signal.throwIfCanceled();

            String playbackUrl = "mp4".equals(format)
                    ? AuthorizedMediaProxy.createMp4Route(sourceKey, subject.remoteKey,
                            episode.remoteKey, mediaUrl, stream.getString("user_agent", ""),
                            stream.getString("referer", ""), stream.getString("cookie", ""))
                    : AuthorizedMediaProxy.createHlsRoute(sourceKey, subject.remoteKey,
                            episode.remoteKey, mediaUrl, stream.getString("user_agent", ""),
                            stream.getString("referer", ""), stream.getString("cookie", ""));
            // Bilibili's native MP4 Segment model needs a real Content-Range total for seek and
            // source switching. Reject an MP4 candidate that cannot preserve random access.
            long mediaBytes = 0L;
            if ("mp4".equals(format)) {
                mediaBytes = AuthorizedMediaProxy.probeMp4TotalBytes(playbackUrl);
                if (mediaBytes <= 0L) {
                    Log.i(TAG, "nativeMediaCandidateRejected format=mp4"
                            + " reason=range_length_unavailable");
                    continue;
                }
            } else {
                // Inspect the manifest now. Offering an encrypted HLS variant to the official
                // player only produces an empty 415 and an endless buffering state; dropping it
                // here lets the resolver pick a playable variant or fail with a clear reason.
                AuthorizedMediaProxy.HlsPlayability playability =
                        AuthorizedMediaProxy.probeHlsPlayability(playbackUrl);
                if (playability.encrypted) {
                    Log.i(TAG, "nativeMediaCandidateRejected format=m3u8 reason=encrypted_hls");
                    continue;
                }
                if (!playability.playlistValid) {
                    // The manifest could not be fetched or parsed. Offering it would only make the
                    // official player retry a dead route with zero bytes moved, so drop it and let
                    // the resolver fall back or fail with a reason.
                    Log.i(TAG, "nativeMediaCandidateRejected format=m3u8 reason="
                            + playability.detail);
                    continue;
                }
                if (playability.durationMs > 0L && durationMs <= 0L)
                    durationMs = playability.durationMs;
            }
            Bundle variant = new Bundle();
            variant.putString("playback_url", playbackUrl);
            variant.putString("source_key", sourceKey);
            variant.putString("format", format);
            variant.putString("video_codec", "unknown");
            variant.putLong("duration_ms", durationMs);
            variant.putLong("media_bytes", mediaBytes);
            variant.putInt("source_index", index);
            variant.putString("source_kind", stream.getString("source_kind", ""));
            variant.putString("source_name", stream.getString("source_name", ""));
            variant.putString("channel_name", stream.getString("channel_name", ""));
            variants.add(variant);
        }
        return variants;
    }

    /** Choose only variants that passed native format/range checks in this resolver response. */
    private static int preferredNativeVariantIndex(ArrayList<Bundle> variants,
                                                    int requestedIndex) {
        if (requestedIndex >= 0) {
            for (int index = 0; index < variants.size(); index++)
                if (variants.get(index).getInt("source_index", -1) == requestedIndex)
                    return index;
            return -1;
        }
        boolean webSelectorOnly = requestedIndex
                == CatalogProviderClient.MEDIA_INDEX_FIRST_WEB_SELECTOR;
        ArrayList<String> eligibleFormats = new ArrayList<>();
        ArrayList<Integer> eligibleIndices = new ArrayList<>();
        for (int index = 0; index < variants.size(); index++) {
            Bundle variant = variants.get(index);
            if (webSelectorOnly
                    && !"web-selector".equals(variant.getString("source_kind", "")))
                continue;
            eligibleFormats.add(variant.getString("format", ""));
            eligibleIndices.add(index);
        }
        int preferredEligible = AnimekoMediaFormatPreference.preferredVariantIndex(
                eligibleFormats);
        return preferredEligible < 0 ? -1 : eligibleIndices.get(preferredEligible);
    }

    static String mediaFormat(String mediaUrl) {
        try {
            String path = java.net.URI.create(mediaUrl).getPath();
            if (path == null) return null;
            String lower = path.toLowerCase(java.util.Locale.ROOT);
            if (lower.endsWith(".m3u8")) return "m3u8";
            if (lower.endsWith(".mp4") || lower.endsWith(".m4v")) return "mp4";
            return null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /** Keep Animeko source URLs and request headers in :catalog; expose a bounded loopback URL. */
    private Bundle createAnimekoMediaProxy(Bundle extras, CancellationSignal signal)
            throws IOException {
        if (extras == null) throw new IllegalArgumentException("proxy media metadata required");
        CatalogIdentity episode = identity(extras);
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject",
                extras.getString("subject_remote_key", ""));
        String sourceKey = extras.getString("source_key", "");
        String format = extras.getString("format", "");
        if (!"animeko".equals(episode.provider) || !"episode".equals(episode.kind)
                || !("mp4".equals(format) || "m3u8".equals(format))
                || !MediaPlaybackAuthorization.isAuthorized(
                        sourceKey, subject.remoteKey, episode.remoteKey))
            throw new IOException("media proxy authorization or format rejected");
        if (signal != null) signal.throwIfCanceled();
        String mediaUrl = extras.getString("url", "");
        String userAgent = extras.getString("user_agent", "");
        String referer = extras.getString("referer", "");
        String cookie = extras.getString("cookie", "");
        String localUrl = "mp4".equals(format)
                ? AuthorizedMediaProxy.createMp4Route(sourceKey, subject.remoteKey,
                        episode.remoteKey, mediaUrl, userAgent, referer, cookie)
                : AuthorizedMediaProxy.createHlsRoute(sourceKey, subject.remoteKey,
                        episode.remoteKey, mediaUrl, userAgent, referer, cookie);
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putString("playback_url", localUrl);
        Log.i(TAG, "mediaProxyCreated format=" + format + " process=catalog");
        return result;
    }

    /** Debug-only, exact-identity entry for the explicitly licensed local player fixture. */
    private Bundle createLicensedTestHlsProxy(Bundle extras, CancellationSignal signal)
            throws IOException {
        if (!io.github.luckylca.bilienhance.BuildConfig.DEBUG)
            throw new SecurityException("licensed test media route is debug only");
        CatalogIdentity episode = identity(extras);
        CatalogIdentity subject = CatalogIdentity.fromSource(episode.provider, "subject",
                extras.getString(ARG_SUBJECT_REMOTE_KEY, ""));
        if (signal != null) signal.throwIfCanceled();
        String playbackUrl = AuthorizedMediaProxy.createLicensedTestHlsRoute(subject, episode);
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putString("playback_url", playbackUrl);
        Log.i(TAG, "licensedTestMediaProxyCreated format=m3u8 process=catalog");
        return result;
    }

    private static void addUnique(ArrayList<String> values, String value) {
        if (value == null || value.trim().isEmpty()) return;
        if (!values.contains(value.trim())) values.add(value.trim());
    }

    /** Fetches only the selected Animeko episode's anonymous danmaku in the isolated process. */
    Bundle fetchDanmakuWindow(Bundle extras, CancellationSignal signal)
            throws IOException, JSONException {
        CatalogIdentity episode = identity(extras);
        if (!"animeko".equals(episode.provider) || !"episode".equals(episode.kind)
                || episode.remoteId <= 0) throw new IllegalArgumentException("Animeko episode required");
        String danmakuSource = extras.getString("danmaku_source", "animeko");
        if (!"animeko".equals(danmakuSource) && !"dandanplay".equals(danmakuSource))
            throw new IllegalArgumentException("invalid danmaku source");
        long from = extras.getLong("from_ms", 0);
        long to = extras.getLong("to_ms", -1);
        int offset = extras.getInt("offset", 0);
        String token = extras.getString("snapshot_token", "");
        if (from < 0 || from > 86_400_000L || (to != -1 && (to < from || to > 86_400_000L))
                || offset < 0 || offset > 2000) throw new IllegalArgumentException("invalid danmaku window");
        DanmakuWindowSnapshot snapshot;
        if (token.isEmpty()) {
            if (offset != 0) throw new IllegalArgumentException("danmaku snapshot required");
            ArrayList<ThirdPartyDanmaku> valid = new ArrayList<>();
            int filtered = 0; boolean truncated; String sourceStatus = "ready";
            if ("dandanplay".equals(danmakuSource)) {
                DandanplaySource.Result full = dandanplayFor(extras, episode, signal);
                sourceStatus = full.incomplete ? "limited" : full.status;
                int matching = 0;
                for (ThirdPartyDanmaku item : full.items) if (item.playTimeMillis >= from && (to < 0 || item.playTimeMillis <= to)) {
                    matching++; if (valid.size() < 2000) valid.add(item);
                }
                truncated = matching >= 2000;
            } else {
                AnimekoDanmakuSource.Window window = AnimekoDanmakuSource.fetchWindow(episode.remoteId, from, to, signal);
                for (ThirdPartyDanmaku item : window.items)
                    if (item.text.length() <= 512 && item.playTimeMillis <= 86_400_000L) valid.add(item);
                filtered = window.receivedCount - valid.size(); truncated = window.mayBeTruncated;
            }
            token = UUID.randomUUID().toString().replace("-", "");
            snapshot = new DanmakuWindowSnapshot(episode, from, to, valid, filtered, truncated, danmakuSource, sourceStatus);
            synchronized (DANMAKU_WINDOWS) {
                DANMAKU_WINDOWS.put(token, snapshot);
                while (DANMAKU_WINDOWS.size() > 8)
                    DANMAKU_WINDOWS.remove(DANMAKU_WINDOWS.keySet().iterator().next());
            }
        } else {
            if (!token.matches("[0-9a-f]{32}")) throw new IllegalArgumentException("invalid snapshot token");
            synchronized (DANMAKU_WINDOWS) { snapshot = DANMAKU_WINDOWS.get(token); }
            if (snapshot == null || android.os.SystemClock.elapsedRealtime() - snapshot.createdAt
                    > DANMAKU_WINDOW_TTL_MS || !snapshot.episode.equals(episode)
                    || snapshot.from != from || snapshot.to != to || !snapshot.source.equals(danmakuSource)) return error("danmaku_snapshot_expired");
        }
        if (offset > snapshot.items.size()) throw new IllegalArgumentException("invalid page offset");
        CatalogSearchPagePolicy.Slice slice = CatalogSearchPagePolicy.slice(
                snapshot.items.size(), offset, 150, false);
        int end = slice.to;
        ArrayList<Bundle> rows = new ArrayList<>();
        for (int index = offset; index < end; index++) {
            signal.throwIfCanceled();
            ThirdPartyDanmaku item = snapshot.items.get(index);
            Bundle row = new Bundle();
            row.putString("source_id", item.sourceId);
            row.putLong("play_time_ms", item.playTimeMillis);
            row.putInt("color", item.nativeRgbColor());
            row.putString("text", item.text);
            row.putString("location", item.location.name());
            rows.add(row);
        }
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putParcelableArrayList("danmaku", rows);
        result.putString("snapshot_token", token);
        result.putInt("next_offset", slice.hasMore ? end : -1);
        result.putInt("total_items", snapshot.items.size());
        result.putInt("filtered_count", snapshot.filteredCount);
        result.putBoolean("may_be_truncated", snapshot.mayBeTruncated);
        result.putString("source_status", snapshot.status);
        return result;
    }

    static final class DanmakuWindowSnapshot {
        final CatalogIdentity episode;
        final long from, to, createdAt = android.os.SystemClock.elapsedRealtime();
        final java.util.List<ThirdPartyDanmaku> items;
        final int filteredCount;
        final boolean mayBeTruncated;
        final String source, status;
        DanmakuWindowSnapshot(CatalogIdentity episode, long from, long to,
                java.util.List<ThirdPartyDanmaku> items, int filteredCount, boolean mayBeTruncated) {
            this(episode, from, to, items, filteredCount, mayBeTruncated, "animeko", "ready");
        }
        DanmakuWindowSnapshot(CatalogIdentity episode, long from, long to,
                java.util.List<ThirdPartyDanmaku> items, int filteredCount, boolean mayBeTruncated, String source, String status) {
            this.episode=episode; this.from=from; this.to=to; this.items=items;
            this.filteredCount=filteredCount; this.mayBeTruncated=mayBeTruncated; this.source=source; this.status=status;
        }
    }

    private final java.util.LinkedHashMap<String, DandanCacheEntry> dandanCache = new java.util.LinkedHashMap<>();
    private static final class DandanCacheEntry {
        final long created = SystemClock.elapsedRealtime(); final DandanplaySource.Result result;
        DandanCacheEntry(DandanplaySource.Result result) { this.result=result; }
    }
    private DandanplaySource.Result dandanplayFor(Bundle extras, CatalogIdentity episode, CancellationSignal signal)
            throws IOException, JSONException {
        DandanplaySettings settings = DandanplaySettings.read(getContext());
        if (!settings.enabled || !settings.configured()) return new DandanplaySource.Result(new ArrayList<>(),
                settings.configured() ? "disabled" : "unconfigured", 0, false);
        String subjectKey=extras.getString(ARG_SUBJECT_REMOTE_KEY, "");
        if(subjectKey.isEmpty())return new DandanplaySource.Result(new ArrayList<>(),"missing_identity",0,false);
        CatalogIdentity subject=CatalogIdentity.fromSource("animeko","subject",subjectKey);
        String key=subject.key+"/"+episode.key+"/"+settings.revision;
        synchronized(dandanCache){
            DandanCacheEntry cached=dandanCache.get(key);
            if(cached!=null&&SystemClock.elapsedRealtime()-cached.created<10*60*1000)return cached.result;
        }
        CatalogSource catalog=source("animeko");
        CatalogModels.Subject detail=catalog.detail(subject,signal);
        if(!subject.equals(detail.identity))throw new IOException("danmaku subject mismatch");
        java.util.List<CatalogModels.Episode> episodes=CatalogEpisodePages.readComplete(catalog,subject,signal);
        CatalogModels.Episode selected=null;
        if(episodes!=null)for(CatalogModels.Episode candidate:episodes)
            if(episode.equals(candidate.identity)&&subject.equals(candidate.subjectIdentity)){
                if(selected!=null)throw new IOException("danmaku episode ambiguous");selected=candidate;
            }
        if(selected==null||selected.type!=0) return new DandanplaySource.Result(new ArrayList<>(),"no_match",0,false);
        java.util.LinkedHashSet<String> titles=new java.util.LinkedHashSet<>();
        titles.add(detail.title);titles.add(detail.originalTitle);AnimekoCatalogSource.addBtAliases(subject,titles,signal);
        DandanplaySource.Request input=new DandanplaySource.Request(titles,parseYear(detail.airDate),selected.sort,
                AnimekoCatalogSource.localEpisodeNumber(selected,signal),selected.title.isEmpty()?selected.originalTitle:selected.title,selected.airDate);
        DandanplaySource.Result result=DandanplaySource.fetch(input,new DandanplayHttp(settings,signal));
        synchronized(dandanCache){
            if(dandanCache.size()>=4)dandanCache.remove(dandanCache.keySet().iterator().next());
            dandanCache.put(key,new DandanCacheEntry(result));
        }
        Log.i(TAG,"externalDanmakuRead source=dandanplay count="+result.items.size()+" status="+result.status+" incomplete="+result.incomplete);
        return result;
    }

    /** Fetches only the selected Animeko episode's anonymous danmaku in the isolated process. */
    private Bundle fetchAnimekoDanmaku(Bundle extras, CancellationSignal signal)
            throws IOException, JSONException {
        CatalogIdentity episodeIdentity = identity(extras);
        if (!"animeko".equals(episodeIdentity.provider)
                || !"episode".equals(episodeIdentity.kind))
            throw new IllegalArgumentException("Animeko episode identity required");
        ArrayList<Bundle> rows = new ArrayList<>();
        java.util.List<ThirdPartyDanmaku> items = AnimekoDanmakuSource.fetch(
                episodeIdentity, signal);
        int limit = Math.min(items.size(), 600);
        for (int index = 0; index < limit; index++) {
            signal.throwIfCanceled();
            ThirdPartyDanmaku item = items.get(index);
            if (item.text.length() > 512) continue;
            Bundle row = new Bundle();
            row.putString("source_id", item.sourceId);
            row.putLong("play_time_ms", item.playTimeMillis);
            row.putInt("color", item.nativeRgbColor());
            row.putString("text", item.text);
            row.putString("location", item.location.name());
            rows.add(row);
        }
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putParcelableArrayList("danmaku", rows);
        result.putBoolean("truncated", items.size() > limit);
        return result;
    }

    /** Reads public AniList reviews for an exactly title/year-matched catalog anime. */
    private Bundle fetchAniListReviews(Bundle extras, CancellationSignal signal)
            throws IOException, JSONException {
        CatalogIdentity identity = identity(extras);
        if (!"subject".equals(identity.kind))
            throw new IllegalArgumentException("catalog subject identity required");
        int page = extras == null ? 1 : extras.getInt("page", 1);
        if (page < 1 || page > 100)
            throw new IllegalArgumentException("review page out of range");

        long now = System.currentTimeMillis();
        AniListMatchState cached = ANILIST_MATCHES.get(identity);
        if (cached != null && now - cached.createdAt > ANILIST_MATCH_TTL_MS) {
            ANILIST_MATCHES.remove(identity, cached);
            cached = null;
        }
        if (cached == null) {
            CatalogModels.Subject subject = source(identity.provider).detail(identity, signal);
            if (!identity.equals(subject.identity))
                throw new IOException("catalog subject identity mismatch");
            ArrayList<String> titles = new ArrayList<>();
            addUnique(titles, subject.title);
            addUnique(titles, subject.originalTitle);
            if (titles.isEmpty()) throw new IOException("catalog subject title missing");
            int year = parseYear(subject.airDate);
            AniListReviewsSource.MediaMatch match = AniListReviewsSource.findExactAnime(
                    titles, year, signal);
            cached = new AniListMatchState(match, now);
            if (ANILIST_MATCHES.size() >= 128) ANILIST_MATCHES.clear();
            ANILIST_MATCHES.put(identity, cached);
        }

        AniListReviewsSource.ReviewPage reviews = AniListReviewsSource.reviews(
                cached.match, page, signal);
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putInt("media_id", reviews.media.id);
        result.putString("media_url", reviews.media.url);
        result.putInt("page", reviews.page);
        result.putBoolean(KEY_HAS_MORE, reviews.hasMore);
        ArrayList<Bundle> rows = new ArrayList<>(reviews.reviews.size());
        for (AniListReviewsSource.Review review : reviews.reviews) {
            signal.throwIfCanceled();
            Bundle row = new Bundle();
            row.putInt("id", review.id);
            row.putString("author_name", review.authorName);
            String avatarUrl = "";
            if (AniListReviewsSource.isAllowedAvatarUrl(review.authorAvatarUrl)) {
                try {
                    avatarUrl = AniListAvatarProxy.createLoopbackUrl(review.authorAvatarUrl);
                } catch (IOException error) {
                    Log.w(TAG, "anilistAvatarRouteFailed error="
                            + error.getClass().getSimpleName());
                }
            }
            row.putString("avatar_url", avatarUrl);
            row.putString("summary", review.summary);
            row.putString("body", review.body);
            row.putInt("rating", review.rating);
            row.putInt("score", review.score);
            row.putLong("created_at", review.createdAt);
            row.putString("source_url", review.sourceUrl);
            rows.add(row);
        }
        result.putParcelableArrayList(KEY_ITEMS, rows);
        return result;
    }

    /** Choose a provider on page one and retain it for the remainder of the session. */
    private Bundle fetchPublicReviews(Bundle extras, CancellationSignal signal)
            throws IOException, JSONException {
        int page = extras == null ? 1 : extras.getInt("page", 1);
        String preferred = extras == null ? "" : extras.getString("review_provider", "");
        if ("animeko".equals(preferred))
            return fetchAnimekoComments(extras, signal, false);
        if ("anilist".equals(preferred))
            return identifyPublicReviewSource(fetchAniListReviews(extras, signal), "anilist",
                    "AniList", "anilist:anime:");
        if ("kitsu".equals(preferred))
            return fetchKitsuReviews(extras, signal);
        if (!preferred.isEmpty() || page != 1)
            throw new IOException("public review source must be selected on page one");

        if ("animeko".equals(identity(extras).provider)) {
            try {
                return fetchAnimekoComments(extras, signal, false);
            } catch (IOException unavailable) {
                signal.throwIfCanceled();
                Log.i(TAG, "publicReviewFallback selected=anilist primary=animeko");
            }
        }
        try {
            return identifyPublicReviewSource(fetchAniListReviews(extras, signal), "anilist",
                    "AniList", "anilist:anime:");
        } catch (IOException aniListError) {
            if ("cancelled".equals(AniListReviewsSource.safeFailureReason(aniListError))
                    || "interrupted".equals(
                            AniListReviewsSource.safeFailureReason(aniListError)))
                throw aniListError;
            Log.i(TAG, "publicReviewFallback selected=kitsu primaryReason="
                    + AniListReviewsSource.safeFailureReason(aniListError));
            return fetchKitsuReviews(extras, signal);
        }
    }

    private Bundle fetchAnimekoComments(Bundle extras, CancellationSignal signal, boolean episode)
            throws IOException {
        CatalogIdentity identity = identity(extras);
        int page = extras.getInt("page", 1);
        if (!"animeko".equals(identity.provider) || !(episode ? "episode" : "subject").equals(identity.kind)
                || !identity.remoteKey.matches("[1-9][0-9]{0,17}") || page < 1 || page > 100)
            throw new IOException("canonical Animeko comment identity or page invalid");
        long id = Long.parseLong(identity.remoteKey);
        String after = extras.getString("after", "");
        String parent = extras.getString("parent_comment", "");
        AnimekoCommentsSource.Page comments;
        if (!episode) {
            comments = AnimekoCommentsSource.reviews(id, page, signal);
        } else if (parent.isEmpty()) {
            comments = AnimekoCommentsSource.episodeComments(id, after, signal);
        } else {
            comments = AnimekoCommentsSource.episodeReplies(id, parent, after, signal);
        }
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putString("review_provider", "animeko");
        result.putString("source_name", "Animeko");
        result.putString("media_identity", identity.key);
        result.putInt("page", page);
        result.putBoolean(KEY_HAS_MORE, comments.hasMore);
        result.putString("next_cursor", comments.nextCursor);
        result.putBoolean("bangumi_unavailable", comments.bangumiUnavailable);
        ArrayList<Bundle> rows = new ArrayList<>(comments.rows.size());
        for (AnimekoCommentsSource.Row comment : comments.rows) {
            signal.throwIfCanceled();
            Bundle row = new Bundle();
            row.putString("id", comment.id);
            row.putString("source_name", comment.sourceName);
            row.putString("author_name", comment.author);
            row.putString("body", comment.body);
            row.putInt("rating", comment.rating);
            row.putInt("score", comment.likes);
            row.putInt("reply_count", comment.replyCount);
            row.putLong("created_at", comment.timestamp);
            if (!comment.avatar.isEmpty()) {
                try {
                    row.putString("avatar_url", AniListAvatarProxy.createLoopbackUrl(comment.avatar));
                } catch (IOException ignored) {
                    // A missing avatar does not discard the comment.
                }
            }
            rows.add(row);
        }
        result.putParcelableArrayList(KEY_ITEMS, rows);
        return result;
    }

    private Bundle identifyPublicReviewSource(Bundle result, String provider,
            String sourceName, String identityPrefix) {
        Object rawMediaId = result.get("media_id");
        String mediaId = rawMediaId == null ? "" : String.valueOf(rawMediaId);
        result.putString("media_id", mediaId);
        result.putString("review_provider", provider);
        result.putString("source_name", sourceName);
        result.putString("media_identity", identityPrefix + mediaId);
        return result;
    }

    /** Reads anonymous, read-only Kitsu media reactions matched by exact title and year. */
    private Bundle fetchKitsuReviews(Bundle extras, CancellationSignal signal)
            throws IOException, JSONException {
        CatalogIdentity identity = identity(extras);
        if (!"subject".equals(identity.kind))
            throw new IllegalArgumentException("catalog subject identity required");
        int page = extras == null ? 1 : extras.getInt("page", 1);
        if (page < 1 || page > 100) throw new IOException("Kitsu review page out of range");

        long now = System.currentTimeMillis();
        KitsuMatchState cached = KITSU_MATCHES.get(identity);
        if (cached != null && now - cached.createdAt > ANILIST_MATCH_TTL_MS) {
            KITSU_MATCHES.remove(identity, cached);
            cached = null;
        }
        if (cached == null) {
            CatalogModels.Subject subject = source(identity.provider).detail(identity, signal);
            if (!identity.equals(subject.identity))
                throw new IOException("catalog subject identity mismatch");
            ArrayList<String> titles = new ArrayList<>();
            addUnique(titles, subject.title);
            addUnique(titles, subject.originalTitle);
            if (titles.isEmpty()) throw new IOException("catalog subject title missing");
            KitsuMediaReactionsSource.MediaMatch match =
                    KitsuMediaReactionsSource.findExactAnime(
                            titles, parseYear(subject.airDate), signal);
            cached = new KitsuMatchState(match, now);
            if (KITSU_MATCHES.size() >= 128) KITSU_MATCHES.clear();
            KITSU_MATCHES.put(identity, cached);
        }

        KitsuMediaReactionsSource.ReviewPage reviews =
                KitsuMediaReactionsSource.mediaReactions(cached.match, page, signal);
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putString("media_id", cached.match.id);
        result.putString("media_url", cached.match.url);
        result.putString("review_provider", "kitsu");
        result.putString("source_name", "Kitsu");
        result.putString("media_identity", "kitsu:anime:" + cached.match.id);
        result.putInt("page", reviews.page);
        result.putBoolean(KEY_HAS_MORE, reviews.hasMore);
        ArrayList<Bundle> rows = new ArrayList<>(reviews.reviews.size());
        for (KitsuMediaReactionsSource.Review review : reviews.reviews) {
            signal.throwIfCanceled();
            Bundle row = new Bundle();
            row.putString("id", review.id);
            row.putString("author_name", review.authorName);
            String avatarUrl = "";
            if (KitsuMediaReactionsSource.isAllowedAvatarUrl(review.avatarUrl)) {
                try {
                    avatarUrl = AniListAvatarProxy.createLoopbackUrl(review.avatarUrl);
                } catch (IOException error) {
                    Log.w(TAG, "publicReviewAvatarRouteFailed error="
                            + error.getClass().getSimpleName());
                }
            }
            row.putString("avatar_url", avatarUrl);
            row.putString("summary", "");
            row.putString("body", review.body);
            row.putInt("rating", 0);
            row.putInt("score", review.likes);
            row.putLong("created_at", review.createdAt);
            row.putString("source_url", "");
            rows.add(row);
        }
        result.putParcelableArrayList(KEY_ITEMS, rows);
        return result;
    }

    private static int parseYear(String airDate) {
        if (airDate == null || airDate.length() < 4) return 0;
        int year = 0;
        for (int i = 0; i < 4; i++) {
            char digit = airDate.charAt(i);
            if (digit < '0' || digit > '9') return 0;
            year = year * 10 + digit - '0';
        }
        return year >= 1900 && year <= 2200 ? year : 0;
    }

    private static final class AniListMatchState {
        final AniListReviewsSource.MediaMatch match;
        final long createdAt;

        AniListMatchState(AniListReviewsSource.MediaMatch match, long createdAt) {
            this.match = match;
            this.createdAt = createdAt;
        }
    }

    private static final class KitsuMatchState {
        final KitsuMediaReactionsSource.MediaMatch match;
        final long createdAt;

        KitsuMatchState(KitsuMediaReactionsSource.MediaMatch match, long createdAt) {
            this.match = match;
            this.createdAt = createdAt;
        }
    }

    private Bundle beginRequest(Bundle extras) {
        String requestId = requestId(extras);
        if (requestId == null) return error("invalid_request_id");
        pruneExpiredRequests();
        if (ACTIVE_REQUESTS.size() >= MAX_ACTIVE_REQUESTS)
            return error("too_many_active_requests");
        RequestState state = new RequestState();
        if (ACTIVE_REQUESTS.putIfAbsent(requestId, state) != null)
            return error("duplicate_request_id");
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        return result;
    }

    private Bundle cancelRequest(Bundle extras) {
        String requestId = requestId(extras);
        if (requestId != null) {
            RequestState state = ACTIVE_REQUESTS.remove(requestId);
            if (state != null) {
                state.signal.cancel();
                Log.i(TAG, "requestCancelled source="
                        + (state.source == null ? "unknown" : state.source));
            }
        }
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        return result;
    }

    private static String requestId(Bundle extras) {
        if (extras == null) return null;
        String requestId = extras.getString(KEY_REQUEST_ID);
        if (requestId == null || requestId.length() != 36) return null;
        try {
            return UUID.fromString(requestId).toString().equals(requestId) ? requestId : null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static boolean isExpired(RequestState state) {
        return System.currentTimeMillis() - state.createdAt > REQUEST_MAX_AGE_MS;
    }

    private static void pruneExpiredRequests() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, RequestState> entry : ACTIVE_REQUESTS.entrySet()) {
            RequestState state = entry.getValue();
            if (now - state.createdAt > REQUEST_MAX_AGE_MS
                    && ACTIVE_REQUESTS.remove(entry.getKey(), state)) {
                state.signal.cancel();
            }
        }
    }

    private static final class RequestState {
        final long createdAt = System.currentTimeMillis();
        final CancellationSignal signal = new CancellationSignal();
        volatile String source;
    }

    private CatalogSource source(String providerId) throws IOException {
        return source(providerId, "");
    }

    /** Explicit source-level diagnostics; never promotes a configuration or reports playback. */
    private Bundle probePendingSource(Bundle extras, CancellationSignal signal) throws IOException {
        if (extras == null) throw new IOException("pending_source_arguments_missing");
        String key = extras.getString("source_key", "");
        String query = extras.getString("keyword", "").trim();
        String year = extras.getString("year", "");
        double sort = extras.getDouble("episode_sort", 0);
        int type = extras.getInt("episode_type", -1);
        if (query.isEmpty() || query.length() > 100 || !year.matches("(?:19|20|21)[0-9]{2}")
                || !Double.isFinite(sort) || sort <= 0 || type < 0)
            throw new IOException("pending_source_arguments_invalid");
        Bundle out = new Bundle();
        out.putBoolean(KEY_OK, true);
        String stage = "configuration";
        String route = null;
        try {
            AnimekoDefaultMediaSources.SourceConfig candidate =
                    AnimekoDefaultMediaSources.pendingCandidate(getContext(), key, signal);
            AnimekoMediaSourceCatalog catalog = new AnimekoMediaSourceCatalog(getContext(), candidate, query);
            stage = "search";
            CatalogModels.Page<CatalogModels.Subject> search = catalog.search(query, 0, signal);
            out.putInt("search_count", search.items.size());
            if (search.hasMore) throw new IOException("source_search_incomplete");
            CatalogModels.Subject match = null;
            for (CatalogModels.Subject row : search.items) {
                if (!normalizePlaybackTitle(query).equals(normalizePlaybackTitle(row.title))) continue;
                if (match != null) throw new IOException("subject_match_ambiguous");
                match = row;
            }
            if (match == null) throw new IOException("subject_match_not_found");
            stage = "subject_match";
            CatalogModels.Subject detail = catalog.detail(match.identity, signal);
            if (!year.equals(CanonicalMatchPolicy.year(detail.airDate)))
                throw new IOException("subject_year_missing_or_mismatched");
            stage = "episode_match";
            CatalogModels.Episode selected = null;
            int offset = 0;
            boolean complete = false;
            for (int i = 0; i < 10; i++) {
                CatalogModels.Page<CatalogModels.Episode> page = catalog.episodes(match.identity, offset, signal);
                for (CatalogModels.Episode episode : page.items) {
                    if (episode.type != type || Math.abs(episode.sort - sort) > 0.0001) continue;
                    if (selected != null) throw new IOException("episode_match_ambiguous");
                    selected = episode;
                }
                if (!page.hasMore) { complete = true; break; }
                offset = page.nextOffset();
            }
            if (!complete) throw new IOException("episode_list_incomplete");
            if (selected == null) throw new IOException("episode_match_not_found");
            stage = "media_resolve";
            AnimekoMediaSourceCatalog.SourcePlayback media =
                    catalog.resolvePlayback(match.identity, selected.identity, signal);
            out.putString("media_format", media.format);
            out.putString("channel_name", media.channelName);
            stage = "media_probe";
            if ("mp4".equals(media.format)) {
                route = AuthorizedMediaProxy.createMp4Route(media.sourceKey, media.subjectRemoteId,
                        media.episodeRemoteId, media.url, media.userAgent, media.referer, media.cookie);
                AuthorizedMediaProxy.Mp4ProbeResult probe = AuthorizedMediaProxy.probeMp4Metadata(route);
                if (probe.totalBytes <= 0) throw new IOException("media_probe_no_range");
            } else if ("m3u8".equals(media.format)) {
                route = AuthorizedMediaProxy.createHlsRoute(media.sourceKey, media.subjectRemoteId,
                        media.episodeRemoteId, media.url, media.userAgent, media.referer, media.cookie);
                AuthorizedMediaProxy.HlsPlayability probe = AuthorizedMediaProxy.probeHlsPlayability(route);
                if (probe.encrypted || !probe.playlistValid) throw new IOException("media_probe_playlist");
                String container = AuthorizedMediaProxy.probeHlsFirstSegmentContainer(route);
                if (!HlsSegmentAcceptancePolicy.accepts(container,
                        AuthorizedMediaProxy.hlsRouteDeclaresKey(route)))
                    throw new IOException("media_probe_first_segment");
            } else throw new IOException("media_format_unsupported");
            if (signal != null && signal.isCanceled()) throw new IOException("source request cancelled");
            AnimekoDefaultMediaSources.promoteValidatedRevision(getContext(), candidate);
            if (extras.getBoolean("retain_preview", false)) {
                PendingPlaybackLeases.register(route, extras.getBinder("preview_client"), detail, selected);
                out.putString("playback_url", route);
                route = null; // The preview lease owns it until release or client death.
            }
            out.putBoolean("media_probe_passed", true);
        } catch (IOException | RuntimeException failure) {
            if (signal != null && signal.isCanceled()) throw new IOException("source request cancelled", failure);
            out.putString("failure_category",
                    io.github.luckylca.bilienhance.data.media.AnimekoSourceFailureCategory.classify(failure));
            String message = failure.getMessage();
            if (message != null && message.matches("[a-z_]{1,80}")) out.putString("failure_reason", message);
        } finally {
            if (route != null) AuthorizedMediaProxy.releaseRoute(route);
        }
        out.putString("stage", stage);
        return out;
    }

    /** Diagnostic mapping only; does not enable third-party writes or alter playback routing. */
    /** One store per provider process; the file lives in this module's own data dir. */
    private static volatile CanonicalMappingStore canonicalMappings;

    private CanonicalMappingStore canonicalMappings() {
        CanonicalMappingStore local = canonicalMappings;
        if (local != null) return local;
        synchronized (CatalogProvider.class) {
            if (canonicalMappings == null) {
                File dir = getContext() == null ? null : getContext().getFilesDir();
                File target = dir == null ? null : new File(dir, "canonical-mapping.json");
                canonicalMappings = new CanonicalMappingStore(target);
            }
            return canonicalMappings;
        }
    }

    private Bundle matchCanonicalEpisode(Bundle extras, CancellationSignal signal)
            throws IOException, JSONException {
        CatalogIdentity siteSubject = identity(extras);
        String query = extras.getString("source_query", "").trim();
        String siteEpisodeKey = extras.getString("episode_remote_key", "");
        if (!AnimekoMediaSourceCatalog.isSourceProvider(siteSubject.provider)
                || !"subject".equals(siteSubject.kind) || query.isEmpty() || query.length() > 100
                || siteEpisodeKey.isEmpty() || siteEpisodeKey.length() > 256)
            throw new IllegalArgumentException("valid source subject and episode required");
        // A site episode keeps its standard identity: replay the stored mapping before spending
        // three network round trips on sources that already answered once, and so a playback
        // resumed after a process restart still knows which standard episode it belongs to.
        CatalogIdentity siteEpisode = CatalogIdentity.fromSource(
                siteSubject.provider, "episode", siteEpisodeKey);
        CanonicalMappingStore.Entry stored =
                canonicalMappings().lookup(siteEpisode, System.currentTimeMillis());
        if (stored != null) {
            Bundle hit = matchStatus("matched");
            hit.putString("canonical_subject_id", stored.standardSubjectKey);
            hit.putString("canonical_episode_id", stored.standardEpisodeKey);
            hit.putString("match_source", "stored");
            return hit;
        }
        CatalogSource site = source(siteSubject.provider, query);
        CatalogModels.Subject detail = site.detail(siteSubject, signal);
        if (CanonicalMatchPolicy.year(detail.airDate).isEmpty()) return matchStatus("source_year_missing");

        int offset = 0;
        boolean complete = false;
        CatalogModels.Episode selected = null;
        offset = 0;
        complete = false;
        for (int page = 0; page < 10; page++) {
            CatalogModels.Page<CatalogModels.Episode> result = site.episodes(siteSubject, offset, signal);
            for (CatalogModels.Episode episode : result.items) {
                if (!siteEpisodeKey.equals(episode.identity.remoteKey)) continue;
                if (selected != null) return matchStatus("source_episode_ambiguous");
                selected = episode;
            }
            if (!result.hasMore) { complete = true; break; }
            offset = result.nextOffset();
        }
        if (!complete) return matchStatus("source_episodes_incomplete");
        if (selected == null) return matchStatus("source_episode_not_found");
        Bundle matched = matchAgainstStandard(detail, selected, signal);
        if ("matched".equals(matched.getString("match_status"))) {
            canonicalMappings().record(siteSubject, siteEpisode, query,
                    CatalogIdentity.fromSource("animeko", "subject",
                            matched.getString("canonical_subject_id")),
                    CatalogIdentity.fromSource("animeko", "episode",
                            matched.getString("canonical_episode_id")),
                    System.currentTimeMillis());
            matched.putString("match_source", "network");
        }
        return matched;
    }

    /**
     * Resolve a site subject to its standard subject without being told an episode.
     *
     * <p>The site's own detail page supplies the title, year and episode list, and the episode chosen here is the
     * one the matching already knows how to compare - the first main episode by ordinal. A stored mapping wins
     * before any network work, exactly as the episode path does it.
     */
    private Bundle matchCanonicalSubject(Bundle extras, CancellationSignal signal)
            throws IOException, JSONException {
        CatalogIdentity siteSubject = identity(extras);
        String query = extras.getString("source_query", "").trim();
        if (!AnimekoMediaSourceCatalog.isSourceProvider(siteSubject.provider)
                || !"subject".equals(siteSubject.kind) || query.isEmpty() || query.length() > 100)
            throw new IllegalArgumentException("valid source subject and query required");
        StandardEpisodeMappingStore store = new StandardEpisodeMappingStore(
                new java.io.File(getContext().getFilesDir(), "catalog-mappings"));
        store.load();
        CatalogIdentity stored = store.standardSubjectFor(siteSubject);
        if (stored != null) {
            Bundle hit = matchStatus("matched");
            hit.putString("canonical_subject_id", stored.remoteKey);
            hit.putString("canonical_episode_id", "");
            hit.putString("match_source", "stored");
            return hit;
        }
        CatalogSource site = source(siteSubject.provider, query);
        CatalogModels.Subject detail = site.detail(siteSubject, signal);
        CatalogModels.Episode first = null;
        int offset = 0;
        for (int page = 0; page < 10; page++) {
            CatalogModels.Page<CatalogModels.Episode> result = site.episodes(siteSubject, offset, signal);
            for (CatalogModels.Episode episode : result.items) {
                if (episode == null) continue;
                if (first == null || episode.sort < first.sort) first = episode;
            }
            if (!result.hasMore) break;
            offset = result.nextOffset();
        }
        if (first == null) {
            Log.i(TAG, "canonicalSubjectMatch status=source_episode_not_found");
            return matchStatus("source_episode_not_found");
        }
        Bundle matched = matchAgainstStandard(detail, first, signal);
        Log.i(TAG, "canonicalSubjectMatch status=" + matched.getString("match_status", "")
                + " episodes=" + detail.title.length());
        if ("matched".equals(matched.getString("match_status"))) {
            canonicalMappings().record(siteSubject, first.identity, query,
                    CatalogIdentity.fromSource("animeko", "subject",
                            matched.getString("canonical_subject_id")),
                    CatalogIdentity.fromSource("animeko", "episode",
                            matched.getString("canonical_episode_id")),
                    System.currentTimeMillis());
            matched.putString("match_source", "network");
        }
        return matched;
    }

    /** Shared by active and staged source sessions; source identity is never rewritten. */
    private Bundle matchAgainstStandard(CatalogModels.Subject detail, CatalogModels.Episode selected,
            CancellationSignal signal) throws IOException, JSONException {
        CatalogSource animeko = new AnimekoCatalogAdapter();
        ArrayList<CatalogModels.Subject> candidates = new ArrayList<>();
        int offset = 0;
        boolean complete = false;
        for (int page = 0; page < 6; page++) {
            CatalogModels.Page<CatalogModels.Subject> result =
                    AnimekoCatalogSource.searchForIdentity(detail.title, offset, signal);
            candidates.addAll(result.items);
            if (!result.hasMore) { complete = true; break; }
            offset = result.nextOffset();
        }
        if (!complete) return matchStatus("standard_search_incomplete");
        // Content-free counts only: what a failed match is missing (year, type agreement, title agreement).
        int sameYearAndType = 0;
        int sameTitle = 0;
        String year = CanonicalMatchPolicy.year(detail.airDate);
        for (CatalogModels.Subject candidate : candidates) {
            if (!year.equals(CanonicalMatchPolicy.year(candidate.airDate))
                    || candidate.type != detail.type) continue;
            sameYearAndType++;
            if (CanonicalMatchPolicy.titleAgrees(detail, candidate)) sameTitle++;
        }
        int substringHits = 0;
        String siteTitle = CanonicalMatchPolicy.diagnosticKey(detail.title);
        for (CatalogModels.Subject candidate : candidates) {
            if (candidate == null) continue;
            String key = CanonicalMatchPolicy.diagnosticKey(candidate.title);
            if (!siteTitle.isEmpty() && (key.contains(siteTitle) || siteTitle.contains(key)))
                substringHits++;
        }
        Log.i(TAG, "canonicalMatchDiagnostics yearPresent=" + !year.isEmpty()
                + " sourceType=" + detail.type + " candidates=" + candidates.size()
                + " sameYearAndType=" + sameYearAndType + " sameTitle=" + sameTitle
                + " substringHits=" + substringHits + " siteTitleLen=" + siteTitle.length());
        // No year on the site's side means the title has to decide on its own, under a uniqueness rule.
        CatalogModels.Subject standard = year.isEmpty()
                ? CanonicalMatchPolicy.uniqueSubjectWithoutYear(detail, candidates, true)
                : CanonicalMatchPolicy.uniqueSubject(detail, candidates, true);
        if (standard == null) return matchStatus("subject_not_unique_or_not_found");
        ArrayList<CatalogModels.Episode> episodes = new ArrayList<>();
        offset = 0;
        complete = false;
        for (int page = 0; page < 10; page++) {
            CatalogModels.Page<CatalogModels.Episode> result = animeko.episodes(standard.identity, offset, signal);
            episodes.addAll(result.items);
            if (!result.hasMore) { complete = true; break; }
            offset = result.nextOffset();
        }
        if (!complete) return matchStatus("standard_episodes_incomplete");
        CatalogModels.Episode target = CanonicalMatchPolicy.uniqueEpisode(
                selected, standard.identity, episodes, true);
        if (target == null) return matchStatus("standard_episode_not_unique_or_not_found");
        Bundle result = matchStatus("matched");
        result.putString("canonical_subject_id", standard.identity.remoteKey);
        result.putString("canonical_episode_id", target.identity.remoteKey);
        return result;
    }

    private static Bundle matchStatus(String status) {
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putString("match_status", status);
        return result;
    }

    private CatalogSource source(String providerId, String searchQuery) throws IOException {
        if ("bangumi".equals(providerId)) return new BangumiCatalogAdapter();
        if ("animeko".equals(providerId)) return new AnimekoCatalogAdapter();
        if (AnimekoMediaSourceCatalog.isSourceProvider(providerId)) {
            AnimekoDefaultMediaSources.Snapshot snapshot =
                    AnimekoDefaultMediaSources.loadExecutable(getContext());
            for (AnimekoDefaultMediaSources.SourceConfig source : snapshot.sources) {
                if (providerId.equals(AnimekoMediaSourceCatalog.providerId(source)))
                    return new AnimekoMediaSourceCatalog(getContext(), source, searchQuery);
            }
            throw new IOException("validated Animeko source is unavailable");
        }
        throw new IllegalArgumentException("unsupported catalog provider");
    }

    private CatalogIdentity identity(Bundle extras) {
        if (extras == null) throw new IllegalArgumentException("identity required");
        String provider = extras.getString(ARG_PROVIDER);
        String kind = extras.getString(ARG_KIND);
        String remoteKey = extras.getString(ARG_REMOTE_KEY);
        CatalogIdentity identity = CatalogIdentity.fromSource(provider, kind, remoteKey);
        if (!identity.provider.equals(extras.getString(ARG_PROVIDER)))
            throw new IllegalArgumentException("identity provider mismatch");
        return identity;
    }

    private Bundle encodeSubjects(CatalogModels.Page<CatalogModels.Subject> page) {
        Bundle result = pageHeader(page.offset, page.limit, page.total,
                page.totalKnown, page.hasMore);
        ArrayList<Bundle> rows = new ArrayList<>(page.items.size());
        for (CatalogModels.Subject item : page.items) rows.add(encodeSubject(item));
        result.putParcelableArrayList(KEY_ITEMS, rows);
        return result;
    }

    private Bundle encodeEpisodes(CatalogModels.Page<CatalogModels.Episode> page) {
        Bundle result = pageHeader(page.offset, page.limit, page.total,
                page.totalKnown, page.hasMore);
        ArrayList<Bundle> rows = new ArrayList<>(page.items.size());
        for (CatalogModels.Episode item : page.items) {
            Bundle row = identityBundle(item.identity);
            row.putString("subject_provider", item.subjectIdentity.provider);
            row.putString("subject_kind", item.subjectIdentity.kind);
            row.putString("subject_remote_key", item.subjectIdentity.remoteKey);
            row.putInt("type", item.type);
            row.putDouble("sort", item.sort);
            row.putString("title", item.title);
            row.putString("original_title", item.originalTitle);
            row.putString("duration", item.duration);
            row.putString("air_date", item.airDate);
            row.putString("comment", item.comment);
            row.putInt("disc", item.disc);
            rows.add(row);
        }
        result.putParcelableArrayList(KEY_ITEMS, rows);
        return result;
    }

    private Bundle encodeSubject(CatalogModels.Subject item) {
        Bundle row = identityBundle(item.identity);
        row.putString("title", item.title);
        row.putString("original_title", item.originalTitle);
        row.putString("summary", item.summary);
        String coverUrl = item.coverUrl;
        if (AnimekoMediaSourceCatalog.isSourceProvider(item.identity.provider)
                && !coverUrl.isEmpty()
                && !io.github.luckylca.bilienhance.data.media.CatalogCoverProxy
                        .isCoverLoopbackUrl(coverUrl)) {
            try {
                // Route the cover through the isolated loopback proxy so the Bilibili process
                // never talks to a source host directly and the source page is sent as Referer.
                coverUrl = io.github.luckylca.bilienhance.data.media.CatalogCoverProxy
                        .createCoverLoopbackUrl(coverUrl, item.pageUrl, item.platform);
                Log.i(TAG, "coverRoute result=loopback label=" + item.platform
                        + " referer=" + (!item.pageUrl.isEmpty()));
            } catch (IOException unavailable) {
                // Keep the raw URL so the native loader can still try; the proxy already recorded
                // ROUTE_CREATE_FAILED for diagnostics.
                Log.i(TAG, "coverRoute result=direct label=" + item.platform
                        + " reason=" + unavailable.getClass().getSimpleName());
            }
        }
        row.putString("cover_url", coverUrl);
        row.putString("page_url", item.pageUrl);
        row.putString("air_date", item.airDate);
        row.putString("platform", item.platform);
        row.putInt("type", item.type);
        row.putInt("episode_count", item.episodeCount);
        row.putInt("volume_count", item.volumeCount);
        return row;
    }

    private Bundle identityBundle(CatalogIdentity identity) {
        Bundle row = new Bundle();
        row.putString(ARG_PROVIDER, identity.provider);
        row.putString(ARG_KIND, identity.kind);
        row.putString(ARG_REMOTE_KEY, identity.remoteKey);
        return row;
    }

    private Bundle pageHeader(int offset, int limit, long total,
                              boolean totalKnown, boolean hasMore) {
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, true);
        result.putInt(KEY_OFFSET, offset);
        result.putInt(KEY_LIMIT, limit);
        result.putLong(KEY_TOTAL, totalKnown ? total : -1);
        result.putBoolean(KEY_TOTAL_KNOWN, totalKnown);
        result.putBoolean(KEY_HAS_MORE, hasMore);
        return result;
    }

    private Bundle error(String error) {
        Bundle result = new Bundle();
        result.putBoolean(KEY_OK, false);
        result.putString(KEY_ERROR, error);
        return result;
    }

    /** Bounded class-name diagnostics only; exception messages can contain URLs or response data. */
    private static String safeFailureTypes(Throwable error) {
        StringBuilder result = failureCauseChain(error);
        for (Throwable suppressed : error.getSuppressed()) {
            if (result.length() >= 160) break;
            result.append(";suppressed=").append(failureCauseChain(suppressed));
        }
        return result.length() > 160 ? result.substring(0, 160) : result.toString();
    }

    /**
     * Maps the constant Animeko resolve failure messages to bounded reason codes so the
     * Bilibili-side bridge can tell "no source for this episode" apart from transport or
     * cancellation failures without ever seeing a URL, source key, or response body.
     */
    private static String animekoResolveFailureReason(String message) {
        if (message == null) return null;
        switch (message) {
            case "no exact default Animeko media match": return "no_exact_media_match";
            case "catalog episode mapping not found": return "episode_mapping_not_found";
            case "Animeko returned no playable streams": return "no_playable_streams";
            case "no range-capable authorized Animeko media stream selected":
                return "no_range_capable_stream";
            case "catalog subject title missing": return "subject_title_missing";
            case "catalog subject identity mismatch": return "subject_identity_mismatch";
            case "Animeko source batch cancelled": return "batch_cancelled";
            default: return null;
        }
    }

    private static String safeSourceName(String source) {
        return source != null && source.matches("[A-Za-z0-9_-]{1,64}")
                ? source : "unknown";
    }

    private static String safeOperationName(String operation) {
        if (METHOD_DETAIL.equals(operation)) return "detail";
        if (METHOD_EPISODES.equals(operation)) return "episodes";
        if (METHOD_SEARCH.equals(operation)) return "search";
        if (METHOD_RESOLVE_ANIMEKO_MEDIA.equals(operation)) return "resolveMedia";
        if (METHOD_FETCH_ANIMEKO_DANMAKU.equals(operation)) return "fetchDanmaku";
        if (METHOD_FETCH_ANILIST_REVIEWS.equals(operation)) return "fetchReviews";
        if (METHOD_FETCH_PUBLIC_REVIEWS.equals(operation)) return "fetchPublicReviews";
        if (METHOD_FETCH_KITSU_REVIEWS.equals(operation)) return "fetchKitsuMediaReactions";
        if (METHOD_PROBE_ANIMEKO_WEB_SELECTORS.equals(operation)) return "probeSelectorSources";
        return "other";
    }

    private static StringBuilder failureCauseChain(Throwable error) {
        StringBuilder result = new StringBuilder();
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 4 && result.length() < 160) {
            if (result.length() > 0) result.append("->");
            result.append(current.getClass().getSimpleName());
            if (current instanceof AnimekoDefaultMediaSources.SourceHttpException) {
                result.append('(')
                        .append(((AnimekoDefaultMediaSources.SourceHttpException) current).statusCode)
                        .append(')');
            } else if (current instanceof AnimekoJsonApiAdapter.SourceHttpException) {
                result.append('(')
                        .append(((AnimekoJsonApiAdapter.SourceHttpException) current).statusCode)
                        .append(')');
            }
            current = current.getCause();
        }
        return result;
    }

    private void requireAllowedCaller() {
        int uid = Binder.getCallingUid();
        if (uid == Process.myUid()) return;
        String[] packages = getContext().getPackageManager().getPackagesForUid(uid);
        if (packages != null) {
            for (String packageName : packages) {
                if ("tv.danmaku.bili".equals(packageName)) return;
            }
        }
        throw new SecurityException("catalog provider only accepts module/Bilibili callers");
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) { return null; }
    @Override public String getType(Uri uri) { return "vnd.android.cursor.item/vnd.bilicachefix.catalog"; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
}
