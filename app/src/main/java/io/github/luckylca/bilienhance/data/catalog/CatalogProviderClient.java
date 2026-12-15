package io.github.luckylca.bilienhance.data.catalog;

import android.content.ContentResolver;
import android.content.Context;
import android.os.Bundle;
import android.os.CancellationSignal;

import org.json.JSONException;

import io.github.luckylca.bilienhance.data.danmaku.ThirdPartyDanmaku;
import io.github.luckylca.bilienhance.data.danmaku.DanmakuSources;
import io.github.luckylca.bilienhance.data.comments.AniListAvatarProxy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import io.github.luckylca.bilienhance.data.media.BuiltinMediaSourceRegistry;
import io.github.luckylca.bilienhance.data.media.BuiltinMediaSourceSummary;
import io.github.luckylca.bilienhance.data.media.AnimekoSourceFailureCategory;
import io.github.luckylca.bilienhance.data.media.MediaPlaybackAuthorization;

/** Client for anonymous catalog IPC. Calls must run on a worker thread. */
public final class CatalogProviderClient {
    public static Bundle library(Context context, Bundle args) throws IOException {
        return call(context, "catalogLibrary", "library", args, null);
    }
    public static Bundle libraryArtwork(Context context, String identity) throws IOException {
        Bundle args = new Bundle(); args.putString("identity", identity);
        return call(context, "catalogLibraryArtwork", "library", args, null);
    }
    public static void offlineForgetPlan(Context context, String key) throws IOException {
        Bundle args = new Bundle(); args.putString("offline_key", key);
        call(context, "offlineForgetPlan", "offline", args, null);
    }
    public static String offlinePlaybackRoute(Context context, String localUrl, String format) throws IOException {
        Bundle args = new Bundle(); args.putString("local_url", localUrl); args.putString("format", format);
        return call(context, "offlinePlaybackRoute", "offline", args, null).getString("playback_url", "");
    }
    public static String offlineDownloadPlan(Context context, CatalogIdentity subject,
            CatalogIdentity episode, String query, String key, CancellationSignal signal) throws IOException {
        Bundle args = episode == null ? new Bundle() : identityArgs(episode);
        if (subject != null) args.putString("subject_remote_key", subject.remoteKey);
        args.putString("source_query", query == null ? "" : query);
        args.putString("offline_key", key == null ? "" : key);
        return io.github.luckylca.bilienhance.data.media.OfflinePlanCodec.unpack(call(context, "offlineDownloadPlan",
                episode == null ? "offline" : episode.provider, args, signal).getString("offline_plan", ""));
    }
    /** Some sources failed or timed out, so an empty aggregate does not mean no matches. */
    public static final class IncompleteSourceSearchException extends IOException {
        IncompleteSourceSearchException() { super("source_search_incomplete"); }
    }
    public static final class EpisodeChannel {
        public final CatalogIdentity episode;
        public final String name;
        EpisodeChannel(CatalogIdentity episode, String name) {
            this.episode = episode;
            this.name = name == null ? "" : name;
        }
    }

    public static List<EpisodeChannel> sourceEpisodeChannels(Context context,
            CatalogIdentity subject, CatalogIdentity episode, String query,
            CancellationSignal cancellationSignal) throws IOException {
        if (subject == null || episode == null || !"subject".equals(subject.kind)
                || !"episode".equals(episode.kind) || !subject.provider.equals(episode.provider))
            throw new IOException("source episode identity mismatch");
        Bundle args = identityArgs(episode);
        args.putString("subject_remote_key", subject.remoteKey);
        args.putString("source_query", query == null ? "" : query);
        Bundle response = call(context, CatalogProvider.METHOD_SOURCE_EPISODE_CHANNELS,
                episode.provider, args, cancellationSignal);
        ArrayList<Bundle> rows = response.getParcelableArrayList("channels");
        ArrayList<EpisodeChannel> channels = new ArrayList<>();
        if (rows != null) for (Bundle row : rows) {
            if (row == null) continue;
            String remoteKey = row.getString("episode_key", "");
            try {
                CatalogIdentity id = CatalogIdentity.fromSource(episode.provider, "episode", remoteKey);
                channels.add(new EpisodeChannel(id, row.getString("name", "")));
            } catch (IllegalArgumentException invalid) {
                throw new IOException("invalid source channel identity", invalid);
            }
        }
        if (channels.isEmpty()) throw new IOException("source episode channels unavailable");
        return Collections.unmodifiableList(channels);
    }
    /** Run a staged source diagnostic inside :catalog; this never activates the candidate. */
    public static Bundle probePendingSource(Context context, String sourceKey, String keyword,
            String year, double episodeSort, int episodeType, CancellationSignal signal)
            throws IOException {
        Bundle args = new Bundle();
        args.putString("source_key", sourceKey);
        args.putString("keyword", keyword);
        args.putString("year", year);
        args.putDouble("episode_sort", episodeSort);
        args.putInt("episode_type", episodeType);
        return call(context, CatalogProvider.METHOD_PROBE_PENDING_SOURCE, "", args, signal);
    }

    public static Bundle previewPendingSource(Context context, String sourceKey, String keyword,
            String year, double episodeSort, int episodeType, android.os.IBinder client,
            CancellationSignal signal) throws IOException {
        if (client == null) throw new IOException("preview client lease missing");
        Bundle args = new Bundle();
        args.putString("source_key", sourceKey);
        args.putString("keyword", keyword);
        args.putString("year", year);
        args.putDouble("episode_sort", episodeSort);
        args.putInt("episode_type", episodeType);
        args.putBoolean("retain_preview", true);
        args.putBinder("preview_client", client);
        Bundle result = call(context, CatalogProvider.METHOD_PROBE_PENDING_SOURCE, "", args, signal);
        String route = result.getString("playback_url", "");
        if (!route.isEmpty()) {
            Bundle claim = new Bundle();
            claim.putString("playback_url", route);
            claim.putBinder("preview_client", client);
            try {
                Bundle claimed = call(context, CatalogProvider.METHOD_CLAIM_PENDING_PREVIEW,
                        "", claim, signal);
                if (!claimed.getBoolean("claimed", false)) throw new IOException("preview lease expired");
            } catch (IOException failed) {
                try { releaseLabRoute(context, route); } catch (IOException ignored) { }
                throw failed;
            }
        }
        return result;
    }

    public static CanonicalEpisodeMatch matchPendingPreview(Context context, String route,
            android.os.IBinder client, CancellationSignal signal) throws IOException {
        Bundle args = new Bundle();
        args.putString("playback_url", route);
        args.putBinder("preview_client", client);
        return decodeCanonicalMatch(call(context, CatalogProvider.METHOD_MATCH_PENDING_PREVIEW,
                "", args, signal));
    }

    /** Compatibility sentinel for online automatic selection, including remembered WEB sources. */
    public static final int MEDIA_INDEX_FIRST_WEB_SELECTOR = -2;

    private static final ThreadPoolExecutor CANCELLER = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(16), runnable -> {
                Thread thread = new Thread(runnable, "BiliCacheFix-CatalogCancel");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    private CatalogProviderClient() {}

    public static final class LabSource {
        public final String provider;
        public final String name;
        LabSource(String provider, String name) { this.provider = provider; this.name = name; }
    }

    public static List<LabSource> labSources(Context context, CancellationSignal signal)
            throws IOException {
        Bundle result = call(context, CatalogProvider.METHOD_LAB_SOURCE_LIST, "", new Bundle(), signal);
        ArrayList<Bundle> rows = result.getParcelableArrayList(CatalogProvider.KEY_ITEMS);
        ArrayList<LabSource> sources = new ArrayList<>();
        if (rows != null) for (Bundle row : rows) {
            if (row == null) continue;
            String provider = row.getString("provider", "");
            if (!AnimekoMediaSourceCatalog.isSourceProvider(provider))
                throw new IOException("invalid lab source provider");
            sources.add(new LabSource(provider, row.getString("name", "")));
        }
        return Collections.unmodifiableList(sources);
    }

    public static Bundle resolveLabCandidate(Context context, CatalogIdentity subject,
            CatalogIdentity episode, CatalogIdentity canonicalEpisode, String query,
            String candidateProvider, android.os.IBinder client, CancellationSignal signal)
            throws IOException {
        if (subject == null || episode == null || canonicalEpisode == null || client == null
                || !"animeko".equals(canonicalEpisode.provider)
                || !"episode".equals(canonicalEpisode.kind) || canonicalEpisode.remoteId <= 0
                || !subject.provider.equals(episode.provider)
                || !"subject".equals(subject.kind) || !"episode".equals(episode.kind)
                || !AnimekoMediaSourceCatalog.isSourceProvider(candidateProvider))
            throw new IOException("invalid lab candidate identity");
        Bundle args = identityArgs(episode);
        args.putString("subject_remote_key", subject.remoteKey);
        args.putString("source_query", query == null ? "" : query);
        args.putString("candidate_provider", candidateProvider);
        args.putString("canonical_episode_id", canonicalEpisode.remoteKey);
        args.putBinder("preview_client", client);
        Bundle result = call(context, CatalogProvider.METHOD_RESOLVE_LAB_CANDIDATE,
                episode.provider, args, signal);
        String route = result.getString("playback_url", "");
        if (!result.getBoolean("media_probe_passed", false) || route.isEmpty())
            throw new IOException("selected_candidate_unavailable");
        try {
            String format = result.getString("format", "");
            String suffix = "mp4".equals(format) ? "media\\.mp4"
                    : "m3u8".equals(format) ? "index\\.m3u8" : "unsupported";
            if (!route.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/[0-9a-f]{32}/" + suffix)
                    || !AnimekoMediaSourceCatalog.sourceKeyFromProvider(candidateProvider)
                            .equals(result.getString("source_key", "")))
                throw new IOException("invalid lab candidate route");
            Bundle claim = new Bundle();
            claim.putString("playback_url", route);
            claim.putBinder("preview_client", client);
            if (!call(context, CatalogProvider.METHOD_CLAIM_PENDING_PREVIEW, "", claim, signal)
                    .getBoolean("claimed", false)) throw new IOException("candidate lease expired");
            return result;
        } catch (IOException | RuntimeException failed) {
            try { releaseLabRoute(context, route); } catch (IOException ignored) { }
            throw failed;
        }
    }

    /** Module-only debug probe; the candidate's local media route is released inside :catalog. */
    public static Bundle probeCrossSourceFallback(Context context, CatalogIdentity subject,
            CatalogIdentity episode, String query, String candidateProvider,
            CancellationSignal signal) throws IOException {
        if (subject == null || episode == null || !subject.provider.equals(episode.provider)
                || !"subject".equals(subject.kind) || !"episode".equals(episode.kind))
            throw new IllegalArgumentException("source subject and episode required");
        Bundle args = identityArgs(episode);
        args.putString("subject_remote_key", subject.remoteKey);
        args.putString("source_query", query == null ? "" : query);
        args.putString("candidate_provider", candidateProvider == null ? "" : candidateProvider);
        return call(context, CatalogProvider.METHOD_PROBE_CROSS_SOURCE_FALLBACK,
                episode.provider, args, signal);
    }

    /** Releases an independent-player route; run off the UI thread. */
    public static boolean releaseLabRoute(Context context, String playbackUrl) throws IOException {
        Bundle args = new Bundle();
        args.putString("playback_url", playbackUrl == null ? "" : playbackUrl);
        return call(context, CatalogProvider.METHOD_RELEASE_LAB_ROUTE, "lab", args, null)
                .getBoolean("released", false);
    }

    /** Read-only diagnostic; an unmatched source keeps its original identity. */
    public static CanonicalEpisodeMatch matchCanonicalEpisode(Context context,
            CatalogIdentity sourceSubject, CatalogIdentity sourceEpisode, String sourceQuery,
            CancellationSignal signal) throws IOException {
        if (sourceSubject == null || sourceEpisode == null
                || !"subject".equals(sourceSubject.kind) || !"episode".equals(sourceEpisode.kind)
                || !sourceSubject.provider.equals(sourceEpisode.provider)
                || !AnimekoMediaSourceCatalog.isSourceProvider(sourceSubject.provider))
            throw new IllegalArgumentException("source subject and episode required");
        Bundle args = identityArgs(sourceSubject);
        args.putString("episode_remote_key", sourceEpisode.remoteKey);
        args.putString("source_query", sourceQuery == null ? "" : sourceQuery);
        Bundle result = call(context, CatalogProvider.METHOD_MATCH_CANONICAL_EPISODE,
                sourceSubject.provider, args, signal);
        return decodeCanonicalMatch(result);
    }

    /**
     * Resolve a site subject to its standard subject when no episode key is at hand. Returns {@code null} for any
     * status other than {@code matched}, so a caller cannot mistake "not unique" for a match.
     */
    public static CatalogIdentity matchCanonicalSubject(Context context, CatalogIdentity siteSubject,
                                                       String query, CancellationSignal signal)
            throws IOException {
        if (siteSubject == null || !"subject".equals(siteSubject.kind)
                || !AnimekoMediaSourceCatalog.isSourceProvider(siteSubject.provider))
            throw new IllegalArgumentException("source subject required");
        Bundle args = identityArgs(siteSubject);
        args.putString("source_query", query == null ? "" : query);
        Bundle result = call(context, CatalogProvider.METHOD_MATCH_CANONICAL_SUBJECT,
                siteSubject.provider, args, signal);
        if (!result.getBoolean(CatalogProvider.KEY_OK, false)) return null;
        if (!"matched".equals(result.getString("match_status", ""))) return null;
        String subjectKey = result.getString("canonical_subject_id", "");
        if (subjectKey == null || subjectKey.isEmpty()) return null;
        return CatalogIdentity.fromSource("animeko", "subject", subjectKey);
    }

    /**
     * Ask the provider process to record a site-to-standard episode mapping. The hook cannot do it itself: it
     * runs inside the target app and would write into that app's private storage, which the module page - a
     * different UID - can never read.
     */
    public static int putStandardEpisodeMapping(Context context, CatalogIdentity site,
                                                CatalogIdentity siteSubject, double sort,
                                                CatalogIdentity standard) throws IOException {
        return putStandardEpisodeMapping(context, site, siteSubject, sort, standard, "", 0L);
    }

    /** As above, also recording the site's label and duration for the ordinal-reuse check. */
    public static int putStandardEpisodeMapping(Context context, CatalogIdentity site,
                                                CatalogIdentity siteSubject, double sort,
                                                CatalogIdentity standard, String siteLabel,
                                                long siteDurationMs) throws IOException {
        Bundle args = new Bundle();
        args.putString("site_provider", site.provider);
        args.putString("site_kind", site.kind);
        args.putString("site_key", site.remoteKey);
        args.putString("standard_provider", standard.provider);
        args.putString("standard_kind", standard.kind);
        args.putString("standard_key", standard.remoteKey);
        args.putString("site_subject_provider", siteSubject == null ? "" : siteSubject.provider);
        args.putString("site_subject_key", siteSubject == null ? "" : siteSubject.remoteKey);
        args.putDouble("site_sort", sort);
        args.putString("site_label", siteLabel == null ? "" : siteLabel);
        args.putLong("site_duration_ms", siteDurationMs);
        args.putLong("matched_at_ms", System.currentTimeMillis());
        Bundle result = call(context, CatalogProvider.METHOD_PUT_STANDARD_EPISODE_MAPPING,
                site.provider, args, null);
        if (!result.getBoolean(CatalogProvider.KEY_OK, false)) {
            String reason = result.getString(CatalogProvider.KEY_ERROR, "provider_error");
            throw new IOException("mapping write refused: "
                    + (reason != null && reason.matches("[a-z_]{1,64}") ? reason : "provider_error"));
        }
        return result.getInt("mappings", -1);
    }

    /**
     * The standard episode recorded for a site episode, or {@code null}. The hook cannot read the module's
     * private store itself, so this is its only way to see what earlier sessions (and the lab) recorded.
     */
    public static CatalogIdentity lookupStandardEpisode(Context context, CatalogIdentity site,
                                                        double sort) throws IOException {
        return lookupStandardEpisode(context, site, sort, "", 0L);
    }

    /** As above, telling the provider what this episode claims to be so a shifted ordinal is refused. */
    public static CatalogIdentity lookupStandardEpisode(Context context, CatalogIdentity site,
                                                        double sort, String siteLabel,
                                                        long siteDurationMs) throws IOException {
        return lookupStandardEpisode(context, site, null, sort, siteLabel, siteDurationMs);
    }

    public static CatalogIdentity lookupStandardEpisode(Context context, CatalogIdentity site,
                                                        CatalogIdentity siteSubject, double sort, String siteLabel,
                                                        long siteDurationMs) throws IOException {
        Bundle args = new Bundle();
        args.putString("site_provider", site == null ? "" : site.provider);
        args.putString("site_key", site == null ? "" : site.remoteKey);
        args.putDouble("site_sort", sort);
        args.putString("site_label", siteLabel == null ? "" : siteLabel);
        args.putLong("site_duration_ms", siteDurationMs);
        if (siteSubject != null && "subject".equals(siteSubject.kind) && site != null
                && site.provider.equals(siteSubject.provider)) {
            args.putString("episode_subject_provider", siteSubject.provider);
            args.putString("episode_subject_key", siteSubject.remoteKey);
        }
        Bundle result = call(context, CatalogProvider.METHOD_STANDARD_EPISODE_FOR,
                site == null ? "" : site.provider, args, null);
        if (!result.getBoolean(CatalogProvider.KEY_OK, false)) return null;
        String provider = result.getString("standard_provider", "");
        String key = result.getString("standard_remote_key", "");
        if (provider == null || provider.isEmpty() || key == null || key.isEmpty()) return null;
        return CatalogIdentity.fromSource(provider, "episode", key);
    }

    /** The standard subject recorded for a site subject, or {@code null} when none of its episodes matched. */
    public static CatalogIdentity lookupStandardSubject(Context context, CatalogIdentity siteSubject)
            throws IOException {
        if (siteSubject == null) return null;
        Bundle args = new Bundle();
        args.putString("site_subject_provider", siteSubject.provider);
        args.putString("site_subject_key", siteSubject.remoteKey);
        Bundle result = call(context, CatalogProvider.METHOD_STANDARD_EPISODE_FOR,
                siteSubject.provider, args, null);
        if (!result.getBoolean(CatalogProvider.KEY_OK, false)) return null;
        String provider = result.getString("standard_provider", "");
        String key = result.getString("standard_remote_key", "");
        if (provider == null || provider.isEmpty() || key == null || key.isEmpty()) return null;
        return CatalogIdentity.fromSource(provider, "subject", key);
    }

    private static CanonicalEpisodeMatch decodeCanonicalMatch(Bundle result) throws IOException {
        String status = result.getString("match_status", "");
        if (!status.matches("[a-z_]{1,64}")) throw new IOException("invalid match status");
        String source = result.getString("match_source", "");
        if (!"matched".equals(status)) return new CanonicalEpisodeMatch(status, null, null, source);
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject",
                result.getString("canonical_subject_id", ""));
        CatalogIdentity episode = CatalogIdentity.fromSource("animeko", "episode",
                result.getString("canonical_episode_id", ""));
        if (subject.remoteId <= 0 || episode.remoteId <= 0)
            throw new IOException("invalid canonical identity");
        return new CanonicalEpisodeMatch(status, subject, episode, source);
    }

    public static final class CanonicalEpisodeMatch {
        public final String status;
        public final CatalogIdentity subject;
        public final CatalogIdentity episode;
        /** {@code network}, {@code stored}, or empty when the provider did not report it. */
        public final String matchSource;
        private CanonicalEpisodeMatch(String status, CatalogIdentity subject,
                                     CatalogIdentity episode, String matchSource) {
            this.status = status;
            this.subject = subject;
            this.episode = episode;
            this.matchSource = matchSource == null ? "" : matchSource;
        }
    }

    public static CatalogModels.Page<CatalogModels.Subject> search(
            Context context, String provider, String keyword, int offset,
            CancellationSignal cancellationSignal) throws IOException, JSONException {
        Bundle args = new Bundle();
        args.putString("keyword", keyword);
        args.putInt("offset", offset);
        Bundle response = call(context, CatalogProvider.METHOD_SEARCH, provider,
                args, cancellationSignal);
        ArrayList<Bundle> rows = response.getParcelableArrayList(CatalogProvider.KEY_ITEMS);
        ArrayList<CatalogModels.Subject> items = new ArrayList<>();
        if (rows != null) {
            for (Bundle row : rows) {
                CatalogIdentity identity = readIdentity(row);
                items.add(new CatalogModels.Subject(identity,
                        row.getString("title"), row.getString("original_title"),
                        row.getString("summary"), row.getString("cover_url"),
                        row.getString("page_url"), row.getString("air_date"),
                        row.getString("platform"), row.getInt("type"),
                        row.getInt("episode_count", -1), row.getInt("volume_count", -1)));
            }
        }
        return new CatalogModels.Page<>(items,
                response.getInt(CatalogProvider.KEY_OFFSET),
                response.getInt(CatalogProvider.KEY_LIMIT),
                response.getLong(CatalogProvider.KEY_TOTAL, -1),
                response.getBoolean(CatalogProvider.KEY_HAS_MORE));
    }

    public static CatalogModels.Subject detail(
            Context context, CatalogIdentity identity, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        return detail(context, identity, "", cancellationSignal);
    }

    public static Bundle animekoProfile(Context context, CatalogIdentity subject, String section,
            int offset, CancellationSignal signal) throws IOException {
        Bundle args = identityArgs(subject);
        args.putString("section", section);
        args.putInt("offset", offset);
        return call(context, CatalogProvider.METHOD_ANIMEKO_PROFILE, "animeko", args, signal);
    }

    public static CatalogModels.Subject detail(Context context, CatalogIdentity identity,
            String sourceQuery, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        Bundle args = identityArgs(identity);
        if (AnimekoMediaSourceCatalog.isSourceProvider(identity.provider))
            args.putString("source_query", sourceQuery == null ? "" : sourceQuery);
        Bundle response = call(context, CatalogProvider.METHOD_DETAIL,
                identity.provider, args, cancellationSignal);
        Bundle row = response.getBundle(CatalogProvider.KEY_SUBJECT);
        if (row == null) throw new IOException("catalog provider omitted subject");
        return new CatalogModels.Subject(readIdentity(row), row.getString("title"),
                row.getString("original_title"), row.getString("summary"),
                row.getString("cover_url"), row.getString("page_url"),
                row.getString("air_date"), row.getString("platform"), row.getInt("type"),
                row.getInt("episode_count", -1), row.getInt("volume_count", -1));
    }

    public static CatalogModels.Page<CatalogModels.Episode> episodes(
            Context context, CatalogIdentity identity, int offset,
            CancellationSignal cancellationSignal) throws IOException, JSONException {
        return episodes(context, identity, offset, "", cancellationSignal);
    }

    public static CatalogModels.Page<CatalogModels.Episode> episodes(Context context,
            CatalogIdentity identity, int offset, String sourceQuery,
            CancellationSignal cancellationSignal) throws IOException, JSONException {
        Bundle args = identityArgs(identity);
        args.putInt("offset", offset);
        if (AnimekoMediaSourceCatalog.isSourceProvider(identity.provider))
            args.putString("source_query", sourceQuery == null ? "" : sourceQuery);
        Bundle response = call(context, CatalogProvider.METHOD_EPISODES,
                identity.provider, args, cancellationSignal);
        ArrayList<Bundle> rows = response.getParcelableArrayList(CatalogProvider.KEY_ITEMS);
        ArrayList<CatalogModels.Episode> items = new ArrayList<>();
        if (rows != null) {
            for (Bundle row : rows) {
                CatalogIdentity episodeIdentity = readIdentity(row);
                CatalogIdentity subjectIdentity = CatalogIdentity.fromSource(
                        row.getString("subject_provider"), row.getString("subject_kind"),
                        row.getString("subject_remote_key"));
                items.add(new CatalogModels.Episode(episodeIdentity, subjectIdentity,
                        row.getInt("type"), row.getDouble("sort"), row.getString("title"),
                        row.getString("original_title"), row.getString("duration"),
                        row.getString("air_date"), row.getString("comment"),
                        row.getInt("disc")));
            }
        }
        return new CatalogModels.Page<>(items,
                response.getInt(CatalogProvider.KEY_OFFSET),
                response.getInt(CatalogProvider.KEY_LIMIT),
                response.getLong(CatalogProvider.KEY_TOTAL, -1),
                response.getBoolean(CatalogProvider.KEY_HAS_MORE));
    }

    /** Resolves a selected source's own episode without scanning or switching to other sources. */
    public static ResolvedPlayback resolveAnimekoSourceNativePlayback(Context context,
            CatalogIdentity subject, CatalogIdentity episode, String sourceQuery,
            CancellationSignal cancellationSignal) throws IOException {
        return resolveAnimekoSourceNativePlayback(context, subject, episode, sourceQuery,
                null, cancellationSignal);
    }

    public static ResolvedPlayback resolveAnimekoSourceNativePlayback(Context context,
            CatalogIdentity subject, CatalogIdentity episode, String sourceQuery,
            CatalogIdentity originCatalogSubject, CancellationSignal cancellationSignal)
            throws IOException {
        return resolveAnimekoSourcePlayback(context, subject, episode, sourceQuery,
                originCatalogSubject, false, cancellationSignal);
    }

    /** Explicit source selection for independent diagnostics: no silent cross-source fallback. */
    public static ResolvedPlayback resolveAnimekoSourceExactPlayback(Context context,
            CatalogIdentity subject, CatalogIdentity episode, String sourceQuery,
            CancellationSignal cancellationSignal) throws IOException {
        return resolveAnimekoSourcePlayback(context, subject, episode, sourceQuery,
                null, true, cancellationSignal);
    }

    private static ResolvedPlayback resolveAnimekoSourcePlayback(Context context,
            CatalogIdentity subject, CatalogIdentity episode, String sourceQuery,
            CatalogIdentity originCatalogSubject, boolean sourceOnly,
            CancellationSignal cancellationSignal) throws IOException {
        if (subject == null || episode == null
                || !AnimekoMediaSourceCatalog.isSourceProvider(subject.provider)
                || !subject.provider.equals(episode.provider)
                || !"subject".equals(subject.kind) || !"episode".equals(episode.kind))
            throw new IOException("Animeko source playback identity mismatch");
        Bundle args = identityArgs(episode);
        args.putString("subject_remote_key", subject.remoteKey);
        args.putString("source_query", sourceQuery == null ? "" : sourceQuery);
        args.putBoolean("source_only", sourceOnly);
        if (originCatalogSubject != null
                && "animeko".equals(originCatalogSubject.provider)
                && "subject".equals(originCatalogSubject.kind)) {
            args.putString("origin_subject_remote_key", originCatalogSubject.remoteKey);
        }
        Bundle response = call(context,
                CatalogProvider.METHOD_RESOLVE_ANIMEKO_SOURCE_NATIVE_PLAYBACK,
                episode.provider, args, cancellationSignal);
        String format = response.getString("format", "");
        String playbackUrl = response.getString("playback_url", "");
        String expectedPath = "mp4".equals(format) ? "media\\.mp4"
                : "m3u8".equals(format) ? "index\\.m3u8" : "unsupported";
        if (!playbackUrl.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/[0-9a-f]{32}/"
                + expectedPath))
            throw new IOException("catalog returned an invalid source playback route");
        long durationMs = response.getLong("duration_ms", 0L);
        long bytes = safeMediaBytes(response.getLong("media_bytes", 0L));
        String sourceKey = response.getString("source_key", "");
        String sourceKind = response.getString("source_kind", "");
        String expectedSourceKey = AnimekoMediaSourceCatalog.sourceKeyFromProvider(
                subject.provider);
        int jsonCount = response.getInt("json_api_stream_count", -1);
        int selectorCount = response.getInt("web_selector_stream_count", -1);
        if (durationMs < 0 || response.getInt("source_count", 0) != 1
                || response.getInt("source_index", -1) != 0
                || !(expectedSourceKey.equals(sourceKey)
                        || (!sourceOnly && MediaPlaybackAuthorization.isKnownSourceKey(sourceKey)))
                || !("json-api".equals(sourceKind) || "web-selector".equals(sourceKind))
                || jsonCount < 0 || selectorCount < 0 || jsonCount + selectorCount != 1
                || ("json-api".equals(sourceKind) && (jsonCount != 1 || selectorCount != 0))
                || ("web-selector".equals(sourceKind) && (selectorCount != 1 || jsonCount != 0)))
            throw new IOException("catalog returned invalid source playback metadata");
        String codec = response.getString("video_codec", "unknown");
        if (!("h264".equals(codec) || "h265".equals(codec) || "av1".equals(codec)))
            codec = "unknown";
        ArrayList<PlaybackVariant> variants = new ArrayList<>();
        variants.add(new PlaybackVariant(playbackUrl, format, durationMs, bytes, 0,
                sourceKey, sourceKind, codec, playbackLabel(
                response.getString("source_name", ""),
                response.getString("channel_name", ""), format, 0)));
        return new ResolvedPlayback(playbackUrl, format, durationMs, bytes, 0, 1,
                jsonCount, selectorCount, false, codec, variants);
    }

    /**
     * Delivered media duration of an authorized HLS route, in milliseconds. Returns 0 when the
     * route is unknown or the provider cannot answer; callers must treat 0 as "no information".
     */
    /** Read-only per-image cover states; never carries a cover URL. */
    public static java.util.List<String> coverDiagnostics(Context context) {
        try {
            Bundle response = call(context, CatalogProvider.METHOD_COVER_DIAGNOSTICS, "cover",
                    new Bundle(), null);
            if (!response.getBoolean(CatalogProvider.KEY_OK, false))
                return java.util.Collections.emptyList();
            java.util.ArrayList<String> lines =
                    response.getStringArrayList("lines");
            return lines == null ? java.util.Collections.emptyList() : lines;
        } catch (Exception unavailable) {
            return java.util.Collections.emptyList();
        }
    }

    /** Lab-only: ask the proxy to delay its media responses, so a stall can be produced on demand. */
    public static long proxyThrottle(Context context, int millis) throws IOException {
        Bundle args = new Bundle();
        args.putInt("ms", Math.max(0, Math.min(millis, 30_000)));
        Bundle result = call(context, CatalogProvider.METHOD_PROXY_THROTTLE, "throttle", args, null);
        if (result == null || !result.getBoolean(CatalogProvider.KEY_OK, false)) return -1L;
        return result.getLong("ms", 0L);
    }

    /** Community score for a title, already resolved exactly and attributed; {@code null} when unavailable. */
    public static Score fetchAniListScore(Context context, String title, String originalTitle,
            int year) throws IOException {
        Bundle args = new Bundle();
        args.putString("title", title == null ? "" : title);
        args.putString("original_title", originalTitle == null ? "" : originalTitle);
        args.putInt("year", year);
        Bundle result = call(context, CatalogProvider.METHOD_FETCH_ANILIST_SCORE, "score", args, null);
        if (result == null || !result.getBoolean(CatalogProvider.KEY_OK, false)) return null;
        int score = result.getInt("average_score", 0);
        if (score <= 0) return null;
        return new Score(score, result.getString("site_url", ""),
                result.getString("provider_label", "AniList"));
    }

    /** One read-only recommendation together with the provider that produced it. */
    public static final class Recommendation {
        public final String title;
        public final int averageScore;
        public final String siteUrl;

        Recommendation(String title, int averageScore, String siteUrl) {
            this.title = title == null ? "" : title;
            this.averageScore = averageScore;
            this.siteUrl = siteUrl == null ? "" : siteUrl;
        }
    }

    /** Recommendations for a title, already resolved exactly by the provider; empty when unavailable. */
    public static java.util.List<Recommendation> fetchAniListRecommendations(Context context,
            String title, String originalTitle, int year) throws IOException {
        Bundle args = new Bundle();
        args.putString("title", title == null ? "" : title);
        args.putString("original_title", originalTitle == null ? "" : originalTitle);
        args.putInt("year", year);
        Bundle result = call(context, CatalogProvider.METHOD_FETCH_ANILIST_RECOMMENDATIONS,
                "recommendations", args, null);
        java.util.ArrayList<Recommendation> items = new java.util.ArrayList<>();
        if (result == null || !result.getBoolean(CatalogProvider.KEY_OK, false)) return items;
        java.util.ArrayList<Bundle> rows = result.getParcelableArrayList("items");
        if (rows == null) return items;
        for (Bundle row : rows) {
            if (row == null) continue;
            String text = row.getString("title", "");
            if (text.trim().isEmpty()) continue;
            items.add(new Recommendation(text, row.getInt("average_score", 0),
                    row.getString("site_url", "")));
        }
        return items;
    }

    /** A community score together with the provider it belongs to and where it can be checked. */
    public static final class Score {
        public final int averageScore;
        public final String siteUrl;
        public final String providerLabel;

        Score(int averageScore, String siteUrl, String providerLabel) {
            this.averageScore = averageScore;
            this.siteUrl = siteUrl == null ? "" : siteUrl;
            this.providerLabel = providerLabel == null ? "" : providerLabel;
        }
    }

    /** Stop an obsolete opaque media route's clients, while retaining its reusable address. */
    public static void suspendMediaProxy(Context context, String playbackUrl) throws IOException {
        Bundle args = new Bundle(); args.putString("playback_url", playbackUrl);
        call(context, CatalogProvider.METHOD_SUSPEND_MEDIA_PROXY, "proxy", args, null);
    }

    public static Bundle compareCurrentHlsRange(Context context, int minimumAsset) throws IOException {
        Bundle args = new Bundle(); args.putInt("minimum_asset_index", minimumAsset);
        return call(context, CatalogProvider.METHOD_COMPARE_CURRENT_HLS_RANGE, "proxy", args, null);
    }

    public static Bundle compareMediaTransfer(Context context, String route, String format) throws IOException {
        return compareMediaTransfer(context, route, format, false);
    }

    public static Bundle compareMediaTransfer(Context context, String route, String format, boolean media3First) throws IOException {
        return compareMediaTransfer(context, route, format, media3First, 0);
    }

    public static Bundle compareMediaTransfer(Context context, String route, String format, boolean media3First, long positionMs) throws IOException {
        Bundle args = new Bundle(); args.putString("playback_url", route); args.putString("format", format);
        args.putBoolean("media3_first", media3First);
        args.putLong("position_ms", positionMs);
        return call(context, CatalogProvider.METHOD_COMPARE_MEDIA_TRANSFER, "proxy", args, null);
    }

    /** Throughput the proxy is currently handing to the player, in bytes per second; 0 when unknown. */
    public static long mediaProxyBytesPerSecond(Context context, String playbackUrl)
            throws IOException {
        Bundle args = new Bundle();
        args.putString("playback_url", playbackUrl == null ? "" : playbackUrl);
        Bundle result = call(context, CatalogProvider.METHOD_MEDIA_PROXY_BYTES_PER_SECOND,
                "proxy", args, null);
        if (!result.getBoolean(CatalogProvider.KEY_OK, false)) return 0L;
        return result.getLong("bytes_per_second", 0L);
    }

    public static long mediaProxyBufferedMs(Context context, String playbackUrl) {
        if (playbackUrl == null
                || !playbackUrl.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/[0-9a-f]{32}/index\\.m3u8"))
            return 0L;
        try {
            Bundle args = new Bundle();
            args.putString("playback_url", playbackUrl);
            Bundle response = call(context,
                    CatalogProvider.METHOD_MEDIA_PROXY_BUFFERED_MS, "media", args, null);
            if (!response.getBoolean(CatalogProvider.KEY_OK, false)) return 0L;
            long buffered = response.getLong("buffered_ms", 0L);
            return buffered > 0L && buffered < 24L * 60L * 60L * 1000L ? buffered : 0L;
        } catch (Throwable unavailable) {
            return 0L;
        }
    }

    /** Returns the isolated proxy route for the exact debug-only CC BY HLS fixture. */
    public static String createLicensedTestHlsProxyRoute(Context context,
            CatalogIdentity subject, CatalogIdentity episode) throws IOException {
        if (subject == null || episode == null
                || !"testmedia".equals(subject.provider)
                || !"testmedia".equals(episode.provider)
                || !"subject".equals(subject.kind) || !"episode".equals(episode.kind)
                || !"big-buck-bunny-cc-by".equals(subject.remoteKey)
                || !"big-buck-bunny-30s-hls".equals(episode.remoteKey))
            throw new IOException("licensed test media identity mismatch");
        Bundle args = identityArgs(episode);
        args.putString("subject_remote_key", subject.remoteKey);
        Bundle response = call(context,
                CatalogProvider.METHOD_CREATE_LICENSED_TEST_HLS_PROXY,
                "testmedia", args, null);
        String playbackUrl = response.getString("playback_url", "");
        if (!playbackUrl.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/[0-9a-f]{32}/index\\.m3u8"))
            throw new IOException("catalog returned an invalid licensed test route");
        return playbackUrl;
    }

    /** Loads Animeko's default source registry; no source URL or user setup is required. */
    public static BuiltinMediaSourceRegistry animekoDefaultMediaSources(
            Context context, CancellationSignal cancellationSignal) throws IOException {
        return animekoDefaultMediaSources(context, cancellationSignal, false);
    }

    public static BuiltinMediaSourceRegistry animekoDefaultMediaSources(Context context,
            CancellationSignal cancellationSignal, boolean forceRefresh) throws IOException {
        Bundle args = new Bundle();
        args.putBoolean("force_refresh", forceRefresh);
        Bundle response = call(context, CatalogProvider.METHOD_ANIMEKO_DEFAULT_SOURCES,
                "animeko", args, cancellationSignal);
        ArrayList<Bundle> rows = response.getParcelableArrayList(CatalogProvider.KEY_MEDIA_SOURCES);
        ArrayList<BuiltinMediaSourceSummary> result = new ArrayList<>();
        if (rows != null) {
            for (Bundle row : rows) {
                result.add(new BuiltinMediaSourceSummary(row.getString("id"),
                        row.getString("subscription_id"), row.getString("factory_id"),
                        row.getInt("version"), row.getString("name")));
            }
        }
        ArrayList<String> failed = response.getStringArrayList(
                CatalogProvider.KEY_FAILED_SUBSCRIPTIONS);
        ArrayList<BuiltinMediaSourceRegistry.Update> updates = new ArrayList<>();
        ArrayList<Bundle> updateRows = response.getParcelableArrayList("source_updates");
        if (updateRows != null) {
            for (Bundle row : updateRows) {
                if (row == null) continue;
                updates.add(new BuiltinMediaSourceRegistry.Update(row.getString("id"),
                        row.getString("factory_id"), row.getInt("version"),
                        row.getString("status"), row.getLong("fetched_at_ms"),
                        row.getString("protocol_issue")));
            }
        }
        return new BuiltinMediaSourceRegistry(result, failed == null
                ? new ArrayList<>() : failed, updates);
    }

    /** Tests only the bundled source's search and episode metadata stages; never resolves media. */
    public static AnimekoSourceProbe probeAnimekoJsonApi(Context context, String keyword,
            CancellationSignal cancellationSignal) throws IOException {
        Bundle args = new Bundle();
        args.putString("keyword", keyword);
        Bundle response = call(context, CatalogProvider.METHOD_PROBE_ANIMEKO_JSON_API,
                "animeko", args, cancellationSignal);
        ArrayList<Bundle> rows = response.getParcelableArrayList("exact_subjects");
        ArrayList<AnimekoSourceProbe.Subject> subjects = new ArrayList<>();
        if (rows != null) {
            for (Bundle row : rows) {
                subjects.add(new AnimekoSourceProbe.Subject(row.getString("title", ""),
                        row.getInt("episodes"), row.getInt("channels")));
            }
        }
        ArrayList<String> failed = response.getStringArrayList(
                CatalogProvider.KEY_FAILED_SUBSCRIPTIONS);
        return new AnimekoSourceProbe(response.getInt("search_count"),
                response.getInt("exact_count"), subjects,
                failed == null ? new ArrayList<>() : failed);
    }

    /**
     * Runs the bundled CSS1 selector inventory inside :catalog and returns counters only.
     * Source URLs, headers, and page data never cross this diagnostic IPC.
     */
    public static AnimekoWebSelectorProbe probeAnimekoWebSelectors(Context context,
            CatalogIdentity subject, CatalogIdentity episode,
            CancellationSignal cancellationSignal) throws IOException {
        if (subject == null || episode == null || !"animeko".equals(subject.provider)
                || !"animeko".equals(episode.provider) || !"subject".equals(subject.kind)
                || !"episode".equals(episode.kind))
            throw new IOException("Animeko selector probe identity mismatch");
        Bundle args = identityArgs(episode);
        args.putString("subject_remote_key", subject.remoteKey);
        Bundle response = call(context, CatalogProvider.METHOD_PROBE_ANIMEKO_WEB_SELECTORS,
                "animeko", args, cancellationSignal);
        Bundle rawCategories = response.getBundle("failure_categories");
        LinkedHashMap<String, Integer> failureCategories = new LinkedHashMap<>();
        if (rawCategories != null) {
            for (String key : rawCategories.keySet()) {
                int count = rawCategories.getInt(key, 0);
                if (AnimekoSourceFailureCategory.isKnown(key) && count > 0)
                    failureCategories.put(key, count);
            }
        }
        return new AnimekoWebSelectorProbe(response.getInt("attempted"),
                response.getInt("completed"), response.getInt("failed"),
                response.getInt("timed_out"), failureCategories, response.getInt("streams"),
                response.getInt("episode_rows"), response.getInt("exact_episodes"),
                response.getInt("web_view_attempts"), response.getInt("web_view_matches"),
                response.getInt("episode_web_view_attempts"),
                response.getInt("episode_web_view_rows"),
                response.getInt("episode_web_view_errors"),
                response.getLong("active_elapsed_ms"));
    }

    public static final class AnimekoWebSelectorProbe {
        public final int attempted;
        public final int completed;
        public final int failed;
        public final int timedOut;
        public final Map<String, Integer> failureCategories;
        public final int streams;
        public final int episodeRows;
        public final int exactEpisodes;
        public final int webViewAttempts;
        public final int webViewMatches;
        public final int episodeWebViewAttempts;
        public final int episodeWebViewRows;
        public final int episodeWebViewErrors;
        public final long activeElapsedMs;

        private AnimekoWebSelectorProbe(int attempted, int completed, int failed,
                int timedOut, Map<String, Integer> failureCategories, int streams,
                int episodeRows, int exactEpisodes,
                int webViewAttempts, int webViewMatches, int episodeWebViewAttempts,
                int episodeWebViewRows, int episodeWebViewErrors, long activeElapsedMs) {
            this.attempted = attempted;
            this.completed = completed;
            this.failed = failed;
            this.timedOut = timedOut;
            this.failureCategories = Collections.unmodifiableMap(
                    new LinkedHashMap<>(failureCategories));
            this.streams = streams;
            this.episodeRows = episodeRows;
            this.exactEpisodes = exactEpisodes;
            this.webViewAttempts = webViewAttempts;
            this.webViewMatches = webViewMatches;
            this.episodeWebViewAttempts = episodeWebViewAttempts;
            this.episodeWebViewRows = episodeWebViewRows;
            this.episodeWebViewErrors = episodeWebViewErrors;
            this.activeElapsedMs = activeElapsedMs;
        }
    }

    /** Test-only probe; never call this from code running inside Bilibili. */
    static List<ResolvedMedia> resolveAnimekoMedia(
            Context context, CatalogIdentity subject, CatalogIdentity episode,
            CancellationSignal cancellationSignal) throws IOException {
        if (subject == null || episode == null || !"subject".equals(subject.kind)
                || !"episode".equals(episode.kind)
                || !subject.provider.equals(episode.provider))
            throw new IOException("catalog media identity mismatch");
        Bundle args = identityArgs(episode);
        args.putString("subject_remote_key", subject.remoteKey);
        Bundle response = call(context, CatalogProvider.METHOD_RESOLVE_ANIMEKO_MEDIA,
                episode.provider, args, cancellationSignal);
        ArrayList<Bundle> rows = response.getParcelableArrayList("streams");
        ArrayList<ResolvedMedia> result = new ArrayList<>();
        if (rows != null) {
            for (Bundle row : rows) {
                result.add(new ResolvedMedia(row.getString("source_key", ""),
                        row.getString("source_name", ""),
                        row.getString("channel_name", ""), row.getString("url", ""),
                        row.getString("user_agent", ""), row.getString("referer", ""),
                        row.getLong("duration_ms", 0L)));
            }
        }
        if (result.isEmpty()) throw new IOException("Animeko returned no exact media stream");
        return result;
    }

    /**
     * Resolves the source and creates its loopback proxy entirely inside :catalog. Only an
     * opaque local route and normalized playback metadata cross into the calling process.
     */
    public static ResolvedPlayback resolveAnimekoNativePlayback(Context context,
            CatalogIdentity subject, CatalogIdentity episode, int requestedSourceIndex,
            CancellationSignal cancellationSignal) throws IOException {
        return resolveAnimekoNativePlayback(context, subject, episode, requestedSourceIndex,
                "", cancellationSignal);
    }

    public static ResolvedPlayback resolveAnimekoNativePlayback(Context context,
            CatalogIdentity subject, CatalogIdentity episode, int requestedSourceIndex,
            String route, CancellationSignal cancellationSignal) throws IOException {
        if (subject == null || episode == null || !"animeko".equals(subject.provider)
                || !"animeko".equals(episode.provider) || !"subject".equals(subject.kind)
                || !"episode".equals(episode.kind)
                || requestedSourceIndex < MEDIA_INDEX_FIRST_WEB_SELECTOR
                || requestedSourceIndex > 3)
            throw new IOException("Animeko playback identity or source index mismatch");
        Bundle args = identityArgs(episode);
        args.putString("subject_remote_key", subject.remoteKey);
        args.putInt("media_index", requestedSourceIndex);
        args.putString("scan_route", route);
        Bundle response = call(context, CatalogProvider.METHOD_RESOLVE_ANIMEKO_NATIVE_PLAYBACK,
                "animeko", args, cancellationSignal);
        String format = response.getString("format", "");
        String playbackUrl = response.getString("playback_url", "");
        String expectedPath = "mp4".equals(format) ? "media\\.mp4"
                : "m3u8".equals(format) ? "index\\.m3u8" : "unsupported";
        if (!playbackUrl.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/[0-9a-f]{32}/"
                + expectedPath))
            throw new IOException("catalog returned an invalid native playback route");
        long durationMs = response.getLong("duration_ms", 0L);
        long mediaBytes = safeMediaBytes(response.getLong("media_bytes", 0L));
        int sourceIndex = response.getInt("source_index", -1);
        int sourceCount = response.getInt("source_count", 0);
        int jsonApiStreamCount = response.getInt("json_api_stream_count", -1);
        int webSelectorStreamCount = response.getInt("web_selector_stream_count", -1);
        int btStreamCount = response.getInt("bt_stream_count", 0);
        boolean selectorScanSkipped = response.getBoolean("selector_scan_skipped", false);
        int parsedJsonApiCount = 0;
        int parsedWebSelectorCount = 0;
        int parsedBtCount = 0;
        String videoCodec = response.getString("video_codec", "unknown");
        if (!("h264".equals(videoCodec) || "h265".equals(videoCodec)
                || "av1".equals(videoCodec)))
            videoCodec = "unknown";
        ArrayList<Bundle> optionRows = response.getParcelableArrayList("variants");
        ArrayList<PlaybackVariant> variants = new ArrayList<>();
        java.util.HashSet<Integer> seenSourceIndexes = new java.util.HashSet<>();
        if (optionRows != null) {
            for (Bundle row : optionRows) {
                String optionFormat = row.getString("format", "");
                String optionUrl = row.getString("playback_url", "");
                String optionPath = "mp4".equals(optionFormat) ? "media\\.mp4"
                        : "m3u8".equals(optionFormat) ? "index\\.m3u8" : "unsupported";
                int optionIndex = row.getInt("source_index", -1);
                long optionDuration = row.getLong("duration_ms", 0L);
                long optionBytes = safeMediaBytes(row.getLong("media_bytes", 0L));
                String optionSourceKey = row.getString("source_key", "");
                String optionSourceKind = row.getString("source_kind", "");
                String optionCodec = row.getString("video_codec", "unknown");
                boolean bt = "rss".equals(optionSourceKind) && isBtSourceKey(optionSourceKey)
                        && "mp4".equals(optionFormat) && optionBytes > 0;
                if (!optionUrl.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/[0-9a-f]{32}/"
                        + optionPath) || optionIndex < 0 || optionIndex > 3
                        || !seenSourceIndexes.add(optionIndex) || (!bt && optionDuration <= 0)
                        || (!bt && !isSafeAnimekoSourceKey(optionSourceKey))
                        || !("json-api".equals(optionSourceKind)
                        || "web-selector".equals(optionSourceKind) || bt))
                    continue;
                if (!("h264".equals(optionCodec) || "h265".equals(optionCodec)
                        || "av1".equals(optionCodec))) optionCodec = "unknown";
                variants.add(new PlaybackVariant(optionUrl, optionFormat, optionDuration,
                        optionBytes, optionIndex, optionSourceKey, optionSourceKind, optionCodec,
                        playbackLabel(
                        row.getString("source_name", ""),
                        row.getString("channel_name", ""), optionFormat, optionIndex)));
                if ("json-api".equals(optionSourceKind)) parsedJsonApiCount++;
                else if (bt) parsedBtCount++;
                else parsedWebSelectorCount++;
            }
        }
        PlaybackVariant selected = null;
        for (PlaybackVariant variant : variants) {
            if (variant.sourceIndex == sourceIndex) selected = variant;
        }
        if ((durationMs <= 0 && (selected == null || !"rss".equals(selected.sourceKind)))
                || sourceCount <= 0 || sourceIndex < 0
                || sourceCount > 4 || sourceCount != variants.size() || selected == null
                || jsonApiStreamCount < 0 || webSelectorStreamCount < 0
                || jsonApiStreamCount + webSelectorStreamCount + btStreamCount != sourceCount
                || parsedBtCount != btStreamCount
                || parsedJsonApiCount != jsonApiStreamCount
                || parsedWebSelectorCount != webSelectorStreamCount
                || (selectorScanSkipped && (webSelectorStreamCount != 0
                        || jsonApiStreamCount == 0))
                || !playbackUrl.equals(selected.playbackUrl) || !format.equals(selected.format)
                || mediaBytes != selected.bytes)
            throw new IOException("catalog returned invalid playback metadata");
        return new ResolvedPlayback(playbackUrl, format, durationMs,
                mediaBytes, sourceIndex, sourceCount, jsonApiStreamCount,
                webSelectorStreamCount, selectorScanSkipped, videoCodec, variants);
    }

    private static boolean isBtSourceKey(String key) {
        return "animeko-source:bt1:animegarden".equals(key) || "animeko-source:bt1:nyaa-land".equals(key);
    }

    public static Bundle animekoSourceScan(Context context, CatalogIdentity subject,
            CatalogIdentity episode, String route, String operation, String url) throws IOException {
        return animekoSourceScan(context, subject, episode, route, operation, url, false);
    }

    public static boolean hasCatalogProgress(Context context, CatalogIdentity subject) throws IOException {
        return call(context, CatalogProvider.METHOD_CATALOG_HAS_PROGRESS, "animeko",
                identityArgs(subject), null).getBoolean("has_progress");
    }

    public static String lastCatalogEpisode(Context context, CatalogIdentity subject) throws IOException {
        String last = call(context, CatalogProvider.METHOD_CATALOG_HAS_PROGRESS, "animeko",
                identityArgs(subject), null).getString("last_episode", "");
        if (!last.isEmpty() && CatalogIdentity.fromSource("animeko", "episode", last).remoteId <= 0)
            throw new IOException("invalid saved episode");
        return last;
    }

    public static long catalogProgress(Context context, CatalogIdentity subject, CatalogIdentity episode,
            boolean save, long position) throws IOException {
        Bundle args = animekoBtArgs(subject, episode);
        args.putBoolean("save", save);
        args.putLong("position_ms", position);
        return call(context, CatalogProvider.METHOD_CATALOG_PROGRESS, "animeko", args, null)
                .getLong("position_ms");
    }

    public static Bundle animekoSourceScan(Context context, CatalogIdentity subject,
            CatalogIdentity episode, String route, String operation, String url, boolean watch)
            throws IOException {
        return animekoSourceScan(context, subject, episode, route, operation, url, watch, null);
    }

    public static Bundle animekoSourceScan(Context context, CatalogIdentity subject,
            CatalogIdentity episode, String route, String operation, String url, boolean watch,
            CancellationSignal signal) throws IOException {
        Bundle args = animekoBtArgs(subject, episode);
        args.putString("scan_route", route);
        args.putString("operation", operation);
        args.putString("playback_url", url);
        args.putBoolean("catalog_watch", watch);
        return call(context, CatalogProvider.METHOD_ANIMEKO_SOURCE_SCAN, "animeko", args, signal);
    }

    private static long safeMediaBytes(long bytes) {
        return bytes > 0L && bytes <= (1L << 40) ? bytes : 0L;
    }

    public static Bundle searchAnimekoBt(Context context, CatalogIdentity subject,
            CatalogIdentity episode, CancellationSignal signal) throws IOException {
        return call(context, CatalogProvider.METHOD_SEARCH_ANIMEKO_BT, "animeko",
                animekoBtArgs(subject, episode), signal);
    }

    public static Bundle openAnimekoBt(Context context, CatalogIdentity subject,
            CatalogIdentity episode, String token, CancellationSignal signal) throws IOException {
        Bundle args = animekoBtArgs(subject, episode);
        if (token == null || !token.matches("[0-9a-f]{32}"))
            throw new IOException("invalid BT release token");
        args.putString("token", token);
        Bundle response = call(context, CatalogProvider.METHOD_OPEN_ANIMEKO_BT, "animeko", args, signal);
        if (!response.getString("playback_url", "")
                .matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/[0-9a-f]{32}/media\\.mp4")
                || safeMediaBytes(response.getLong("media_bytes")) <= 0)
            throw new IOException("invalid BT playback metadata");
        return response;
    }

    public static void releaseAnimekoBt(Context context, String url) throws IOException {
        Bundle args = new Bundle();
        args.putString("playback_url", url);
        call(context, CatalogProvider.METHOD_RELEASE_ANIMEKO_BT, "animeko", args, null);
    }

    private static Bundle animekoBtArgs(CatalogIdentity subject, CatalogIdentity episode)
            throws IOException {
        if (subject == null || episode == null || !"animeko".equals(subject.provider)
                || !"animeko".equals(episode.provider) || !"subject".equals(subject.kind)
                || !"episode".equals(episode.kind)) throw new IOException("invalid BT episode");
        Bundle args = identityArgs(episode);
        args.putString("subject_remote_key", subject.remoteKey);
        return args;
    }

    static boolean isSafeAnimekoSourceKey(String sourceKey) {
        if (MediaPlaybackAuthorization.CUSTOM_DM84_KEY.equals(sourceKey)) return true;
        if (sourceKey == null || !sourceKey.startsWith("animeko-source:")
                || sourceKey.length() > 256) return false;
        for (int index = 0; index < sourceKey.length(); index++) {
            char value = sourceKey.charAt(index);
            if (Character.isISOControl(value) || Character.isWhitespace(value)) return false;
        }
        return sourceKey.length() > "animeko-source:".length();
    }

    private static String playbackLabel(String sourceName, String channelName, String format,
                                        int sourceIndex) {
        StringBuilder label = new StringBuilder();
        appendLabelPart(label, sourceName);
        appendLabelPart(label, channelName);
        appendLabelPart(label, "mp4".equals(format) ? "MP4" : "HLS");
        if (label.length() == 0) label.append("Source ").append(sourceIndex + 1);
        return label.length() > 48 ? label.substring(0, 48).trim() : label.toString();
    }

    private static void appendLabelPart(StringBuilder label, String value) {
        if (value == null || value.trim().isEmpty() || label.length() >= 48) return;
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < value.length() && safe.length() < 24; i++) {
            char ch = value.charAt(i);
            if (Character.isLetterOrDigit(ch) || " ._/-·()[]".indexOf(ch) >= 0)
                safe.append(ch);
            else if (!Character.isISOControl(ch)) safe.append(' ');
        }
        String part = safe.toString().trim();
        if (part.isEmpty()) return;
        if (label.length() > 0) label.append(" · ");
        label.append(part);
    }

    /** Creates a loopback media route for one authorized Animeko episode in :catalog. */
    static String createAnimekoMediaProxy(Context context, CatalogIdentity subject,
            CatalogIdentity episode, ResolvedMedia stream, String format,
            CancellationSignal cancellationSignal)
            throws IOException {
        if (subject == null || episode == null || stream == null
                || !"animeko".equals(subject.provider) || !"subject".equals(subject.kind)
                || !"animeko".equals(episode.provider) || !"episode".equals(episode.kind)
                || !MediaPlaybackAuthorization.isAuthorized(stream.sourceKey,
                        subject.remoteKey, episode.remoteKey))
            throw new IOException("Animeko proxy mapping is not authorized");
        if (!("mp4".equals(format) || "m3u8".equals(format)))
            throw new IOException("isolated media proxy format is unsupported");
        Bundle args = identityArgs(episode);
        args.putString("subject_remote_key", subject.remoteKey);
        args.putString("source_key", stream.sourceKey);
        args.putString("format", format);
        args.putString("url", stream.url);
        args.putString("user_agent", stream.userAgent);
        args.putString("referer", stream.referer);
        Bundle response = call(context, CatalogProvider.METHOD_CREATE_MEDIA_PROXY,
                "animeko", args, cancellationSignal);
        String playbackUrl = response.getString("playback_url", "");
        String expectedPath = "mp4".equals(format) ? "media\\.mp4" : "index\\.m3u8";
        if (!playbackUrl.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/[0-9a-f]{32}/"
                + expectedPath))
            throw new IOException("catalog provider returned an invalid loopback media route");
        return playbackUrl;
    }

    /** Fetches exact Animeko episode danmaku through the isolated catalog provider. */
    public static DanmakuWindowPage fetchDanmakuWindowPage(Context context,
            CatalogIdentity episode, long fromMs, long toMs, String snapshotToken, int offset,
            CancellationSignal signal) throws IOException {
        return fetchDanmakuSourceWindowPage(context, null, episode, "animeko", fromMs, toMs, snapshotToken, offset, signal);
    }

    private static DanmakuWindowPage fetchDanmakuSourceWindowPage(Context context, CatalogIdentity subject,
            CatalogIdentity episode, String source, long fromMs, long toMs, String snapshotToken, int offset,
            CancellationSignal signal) throws IOException {
        if (episode == null || !"animeko".equals(episode.provider)
                || !"episode".equals(episode.kind) || episode.remoteId <= 0)
            throw new IOException("Animeko episode identity mismatch");
        Bundle args = identityArgs(episode);
        args.putString("danmaku_source", source);
        if (subject != null && "animeko".equals(subject.provider) && "subject".equals(subject.kind))
            args.putString("subject_remote_key", subject.remoteKey);
        args.putLong("from_ms", fromMs);
        args.putLong("to_ms", toMs);
        args.putInt("offset", offset);
        args.putString("snapshot_token", snapshotToken == null ? "" : snapshotToken);
        Bundle response = call(context, CatalogProvider.METHOD_FETCH_DANMAKU_WINDOW,
                "animeko", args, signal);
        String token = response.getString("snapshot_token", "");
        int total = response.getInt("total_items", -1);
        int next = response.getInt("next_offset", -2);
        int filtered = response.getInt("filtered_count", -1);
        ArrayList<Bundle> rows = response.getParcelableArrayList("danmaku");
        if (!token.matches("[0-9a-f]{32}") || total < 0 || total > 2000 || filtered < 0
                || rows == null || rows.size() > 150 || offset < 0 || offset > total
                || offset + rows.size() > total
                || (snapshotToken != null && !snapshotToken.isEmpty() && !snapshotToken.equals(token))
                || (next == -1 && offset + rows.size() != total)
                || (next != -1 && (next <= offset || next != offset + rows.size() || next >= total)))
            throw new IOException("invalid danmaku window page");
        ArrayList<ThirdPartyDanmaku> items = new ArrayList<>();
        for (Bundle row : rows) {
            try {
                String id = row.getString("source_id", "");
                String text = row.getString("text", "");
                long time = row.getLong("play_time_ms", -1);
                ThirdPartyDanmaku.Location location = ThirdPartyDanmaku.Location.valueOf(
                        row.getString("location", ""));
                if (id.isEmpty() || text.isEmpty() || text.length() > 512
                        || time < 0 || time > 86_400_000L) throw new IOException("invalid danmaku row");
                items.add(new ThirdPartyDanmaku(id, "", time, row.getInt("color", 0xFFFFFF),
                        text, location));
            } catch (IllegalArgumentException invalid) {
                throw new IOException("invalid danmaku row", invalid);
            }
        }
        return new DanmakuWindowPage(items, token, next, total, filtered,
                response.getBoolean("may_be_truncated"), response.getString("source_status", "ready"));
    }

    public static final class DanmakuWindowPage {
        public final List<ThirdPartyDanmaku> items;
        public final String snapshotToken;
        public final String sourceStatus;
        public final int nextOffset, totalItems, filteredCount;
        public final boolean mayBeTruncated;
        DanmakuWindowPage(List<ThirdPartyDanmaku> items, String snapshotToken,
                int nextOffset, int totalItems, int filteredCount, boolean mayBeTruncated) {
            this(items, snapshotToken, nextOffset, totalItems, filteredCount, mayBeTruncated, "ready");
        }
        DanmakuWindowPage(List<ThirdPartyDanmaku> items, String snapshotToken,
                int nextOffset, int totalItems, int filteredCount, boolean mayBeTruncated, String sourceStatus) {
            this.sourceStatus = sourceStatus;
            this.items = java.util.Collections.unmodifiableList(new ArrayList<>(items));
            this.snapshotToken = snapshotToken;
            this.nextOffset = nextOffset;
            this.totalItems = totalItems;
            this.filteredCount = filteredCount;
            this.mayBeTruncated = mayBeTruncated;
        }
    }

    /** Reads independent sources in :catalog; updates after Ani so a slow second source cannot hide it. */
    public static DanmakuSources.Result loadDanmakuSources(Context context, CatalogIdentity subject, CatalogIdentity episode,
            long durationMs, CancellationSignal signal, java.util.function.Consumer<DanmakuSources.Result> update) throws IOException {
        return DanmakuSources.load(source -> {
            if (signal != null) signal.throwIfCanceled();
            java.util.concurrent.atomic.AtomicReference<String> state = new java.util.concurrent.atomic.AtomicReference<>("ready");
            io.github.luckylca.bilienhance.data.danmaku.DanmakuWindowLoader.Result data = loadAnimekoDanmaku((from,to,token,offset) -> {
                DanmakuWindowPage page = fetchDanmakuSourceWindowPage(context, subject, episode, source, from, to, token, offset, signal);
                state.set(page.sourceStatus); return page;
            }, durationMs, signal);
            return new DanmakuSources.SourceResult(data, state.get());
        }, update);
    }

    /** Bounded IPC pages and time-window subdivision; never returns one oversized Binder payload. */
    public static io.github.luckylca.bilienhance.data.danmaku.DanmakuWindowLoader.Result loadAnimekoDanmaku(
            Context context, CatalogIdentity episode, long durationMs, CancellationSignal signal) throws IOException {
        return loadAnimekoDanmaku((from, to, token, offset) ->
                fetchDanmakuWindowPage(context, episode, from, to, token, offset, signal), durationMs, signal);
    }

    interface DanmakuPageFetcher {
        DanmakuWindowPage fetch(long from, long to, String token, int offset) throws IOException;
    }

    static io.github.luckylca.bilienhance.data.danmaku.DanmakuWindowLoader.Result loadAnimekoDanmaku(
            DanmakuPageFetcher fetcher, long durationMs, CancellationSignal signal) throws IOException {
        return io.github.luckylca.bilienhance.data.danmaku.DanmakuWindowLoader.load((from, to) -> {
            ArrayList<ThirdPartyDanmaku> items = new ArrayList<>();
            String token = ""; int offset = 0, total = -1, filtered = -1; boolean saturated = false;
            do {
                if (signal != null) signal.throwIfCanceled();
                DanmakuWindowPage page = fetcher.fetch(from, to, token, offset);
                if (offset > 0 && (!token.equals(page.snapshotToken) || total != page.totalItems
                        || filtered != page.filteredCount || saturated != page.mayBeTruncated))
                    throw new IOException("danmaku window changed during paging");
                if (page.items.size() > 150 || page.totalItems < 0 || page.totalItems > 2000
                        || page.filteredCount < 0 || page.snapshotToken == null
                        || !page.snapshotToken.matches("[0-9a-f]{32}")
                        || offset + page.items.size() > page.totalItems
                        || (page.nextOffset == -1 && offset + page.items.size() != page.totalItems)
                        || (page.nextOffset != -1 && (page.nextOffset <= offset
                            || page.nextOffset != offset + page.items.size() || page.nextOffset >= page.totalItems)))
                    throw new IOException("invalid danmaku window page");
                items.addAll(page.items); token = page.snapshotToken; total = page.totalItems;
                filtered = page.filteredCount; saturated = page.mayBeTruncated; offset = page.nextOffset;
            } while (offset >= 0);
            return new io.github.luckylca.bilienhance.data.danmaku.DanmakuWindowLoader.Window(items, saturated, filtered);
        }, durationMs);
    }

    /** Legacy callers also use bounded pages; native playback supplies duration and consumes completeness. */
    public static List<ThirdPartyDanmaku> fetchAnimekoDanmaku(
            Context context, CatalogIdentity episode, CancellationSignal signal) throws IOException {
        return loadAnimekoDanmaku(context, episode, -1, signal).items;
    }

    /** Reads a read-only public review page matched to this provider-scoped catalog subject. */
    public static AniListReviewPage fetchAniListReviews(Context context,
            CatalogIdentity subject, int page, CancellationSignal cancellationSignal)
            throws IOException {
        if (subject == null || !"subject".equals(subject.kind) || page < 1 || page > 100)
            throw new IOException("catalog review identity or page invalid");
        Bundle args = identityArgs(subject);
        args.putInt("page", page);
        Bundle response = call(context, CatalogProvider.METHOD_FETCH_ANILIST_REVIEWS,
                subject.provider, args, cancellationSignal);
        ArrayList<Bundle> rows = response.getParcelableArrayList(CatalogProvider.KEY_ITEMS);
        ArrayList<AniListReview> reviews = new ArrayList<>();
        if (rows != null) {
            for (Bundle row : rows) {
                int id = row.getInt("id", 0);
                String body = row.getString("body", "");
                String summary = row.getString("summary", "");
                String sourceUrl = row.getString("source_url", "");
                if (id <= 0 || (body.isEmpty() && summary.isEmpty())
                        || !sourceUrl.startsWith("https://anilist.co/")) continue;
                String avatarUrl = row.getString("avatar_url", "");
                if (!AniListAvatarProxy.isLoopbackUrl(avatarUrl)) avatarUrl = "";
                reviews.add(new AniListReview(id, row.getString("author_name", ""),
                        avatarUrl, summary, body,
                        row.getInt("rating", 0), row.getInt("score", 0),
                        row.getLong("created_at", 0L), sourceUrl));
            }
        }
        int mediaId = response.getInt("media_id", 0);
        String mediaUrl = response.getString("media_url", "");
        if (mediaId <= 0 || !mediaUrl.startsWith("https://anilist.co/"))
            throw new IOException("AniList mapping metadata invalid");
        return new AniListReviewPage(subject, mediaId, mediaUrl, page,
                response.getBoolean(CatalogProvider.KEY_HAS_MORE), reviews);
    }

    public static final class AniListReviewPage {
        public final CatalogIdentity catalogSubject;
        public final int anilistMediaId;
        public final String mediaUrl;
        public final int page;
        public final boolean hasMore;
        public final List<AniListReview> reviews;

        private AniListReviewPage(CatalogIdentity catalogSubject, int anilistMediaId,
                String mediaUrl, int page, boolean hasMore, List<AniListReview> reviews) {
            this.catalogSubject = catalogSubject;
            this.anilistMediaId = anilistMediaId;
            this.mediaUrl = mediaUrl;
            this.page = page;
            this.hasMore = hasMore;
            this.reviews = java.util.Collections.unmodifiableList(new ArrayList<>(reviews));
        }
    }

    public static final class AniListReview {
        public final int id;
        public final String authorName;
        public final String avatarUrl;
        public final String summary;
        public final String body;
        public final int rating;
        public final int score;
        public final long createdAt;
        public final String sourceUrl;

        private AniListReview(int id, String authorName, String avatarUrl, String summary,
                String body, int rating, int score, long createdAt, String sourceUrl) {
            this.id = id;
            this.authorName = authorName;
            this.avatarUrl = avatarUrl;
            this.summary = summary;
            this.body = body;
            this.rating = rating;
            this.score = score;
            this.createdAt = createdAt;
            this.sourceUrl = sourceUrl;
        }
    }

    /** Reads the public review source selected for page one and fixes that source for paging. */
    public static PublicReviewPage fetchPublicReviews(Context context,
            CatalogIdentity subject, int page, String preferredSource,
            CancellationSignal cancellationSignal) throws IOException {
        if (subject == null || !"subject".equals(subject.kind) || page < 1 || page > 100
                || (preferredSource != null && !preferredSource.isEmpty()
                        && !"animeko".equals(preferredSource)
                        && !"anilist".equals(preferredSource) && !"kitsu".equals(preferredSource)))
            throw new IOException("public review identity, page, or provider invalid");
        Bundle args = identityArgs(subject);
        args.putInt("page", page);
        if (preferredSource != null && !preferredSource.isEmpty())
            args.putString("review_provider", preferredSource);
        Bundle response = call(context, CatalogProvider.METHOD_FETCH_PUBLIC_REVIEWS,
                subject.provider, args, cancellationSignal);
        return parsePublicReviewPage(subject, response, page);
    }

    public static PublicReviewPage fetchAnimekoEpisodeComments(Context context,
            CatalogIdentity episode, String after, CancellationSignal signal) throws IOException {
        return fetchAnimekoEpisodeComments(context, episode, after, "", signal);
    }

    public static PublicReviewPage fetchAnimekoEpisodeComments(Context context,
            CatalogIdentity episode, String after, String parent, CancellationSignal signal)
            throws IOException {
        if (episode == null || !"animeko".equals(episode.provider) || !"episode".equals(episode.kind))
            throw new IOException("canonical Animeko episode required");
        Bundle args = identityArgs(episode);
        args.putString("after", after == null ? "" : after);
        args.putString("parent_comment", parent);
        Bundle response = call(context, CatalogProvider.METHOD_FETCH_ANIMEKO_EPISODE_COMMENTS,
                episode.provider, args, signal);
        return parsePublicReviewPage(episode, response, 1);
    }

    /** Direct read-only Kitsu operation used for provider paging and avatar verification. */
    public static PublicReviewPage fetchKitsuMediaReactions(Context context,
            CatalogIdentity subject, int page, CancellationSignal cancellationSignal)
            throws IOException {
        if (subject == null || !"subject".equals(subject.kind) || page < 1 || page > 100)
            throw new IOException("Kitsu review identity or page invalid");
        Bundle args = identityArgs(subject);
        args.putInt("page", page);
        Bundle response = call(context, CatalogProvider.METHOD_FETCH_KITSU_REVIEWS,
                subject.provider, args, cancellationSignal);
        return parsePublicReviewPage(subject, response, page);
    }

    private static PublicReviewPage parsePublicReviewPage(CatalogIdentity subject,
            Bundle response, int requestedPage) throws IOException {
        String provider = response.getString("review_provider", "");
        String sourceName = response.getString("source_name", "");
        String mediaIdentity = response.getString("media_identity", "");
        String mediaUrl = response.getString("media_url", "");
        boolean animeko = "animeko".equals(provider);
        String mediaPrefix = animeko ? "animeko:" + subject.kind + ":"
                : "anilist".equals(provider) ? "anilist:anime:"
                : "kitsu".equals(provider) ? "kitsu:anime:" : "";
        if (mediaPrefix.isEmpty() || !mediaIdentity.startsWith(mediaPrefix)
                || !mediaIdentity.substring(mediaPrefix.length()).matches("[1-9][0-9]{0,17}")
                || !((animeko && subject.key.equals(mediaIdentity) && mediaUrl.isEmpty())
                    || ("anilist".equals(provider) && mediaUrl.startsWith("https://anilist.co/"))
                    || ("kitsu".equals(provider) && (mediaUrl.equals("https://kitsu.app/")
                        || mediaUrl.matches("https://kitsu\\.app/anime/[A-Za-z0-9-]{1,128}")))))
            throw new IOException("public review mapping metadata invalid");

        ArrayList<Bundle> rows = response.getParcelableArrayList(CatalogProvider.KEY_ITEMS);
        ArrayList<PublicReview> reviews = new ArrayList<>();
        if (rows != null) {
            for (Bundle row : rows) {
                Object rawId = row.get("id");
                String id = rawId == null ? "" : String.valueOf(rawId);
                String reviewIdentity = "anilist".equals(provider)
                        ? "anilist:review:" + id : id;
                String expectedReviewPrefix = animeko
                        ? ("episode".equals(subject.kind) ? "animeko:comment:" : "animeko:review:")
                        : "anilist".equals(provider)
                        ? "anilist:review:" : "kitsu:media-reaction:";
                String body = row.getString("body", "");
                String summary = row.getString("summary", "");
                String sourceUrl = row.getString("source_url", "");
                boolean sourceUrlValid = sourceUrl.isEmpty()
                        || ("anilist".equals(provider)
                                && sourceUrl.startsWith("https://anilist.co/"))
                        || ("kitsu".equals(provider)
                                && (sourceUrl.equals("https://kitsu.app/")
                                    || sourceUrl.matches(
                                            "https://kitsu\\.app/anime/[A-Za-z0-9-]{1,128}")));
                String idPattern = animeko ? "(?:animeko|bangumi):[A-Za-z0-9:_-]{1,120}"
                        : "[1-9][0-9]{0,17}";
                if (!reviewIdentity.startsWith(expectedReviewPrefix)
                        || !reviewIdentity.substring(expectedReviewPrefix.length()).matches(idPattern)
                        || (body.isEmpty() && summary.isEmpty()) || !sourceUrlValid) continue;
                String avatarUrl = row.getString("avatar_url", "");
                if (!AniListAvatarProxy.isLoopbackUrl(avatarUrl)) avatarUrl = "";
                String rowSourceName = animeko && reviewIdentity.startsWith(expectedReviewPrefix + "bangumi:")
                        ? "Bangumi" : sourceName;
                reviews.add(new PublicReview(reviewIdentity, rowSourceName,
                        row.getString("author_name", ""), avatarUrl, summary, body,
                        row.getInt("rating", 0), row.getInt("score", 0),
                        row.getLong("created_at", 0L), sourceUrl, row.getInt("reply_count")));
            }
        }
        if (sourceName.isEmpty() || requestedPage != response.getInt("page", 0))
            throw new IOException("public review page metadata invalid");
        return new PublicReviewPage(subject, provider, sourceName, mediaIdentity,
                mediaUrl, requestedPage, response.getBoolean(CatalogProvider.KEY_HAS_MORE),
                reviews, response.getString("next_cursor", ""),
                response.getBoolean("bangumi_unavailable"));
    }

    public static final class PublicReviewPage {
        public final CatalogIdentity catalogSubject;
        public final String sourceProvider;
        public final String sourceName;
        public final String sourceMediaIdentity;
        public final String mediaUrl;
        public final int page;
        public final boolean hasMore;
        public final String nextCursor;
        public final boolean bangumiUnavailable;
        public final List<PublicReview> reviews;

        private PublicReviewPage(CatalogIdentity catalogSubject, String sourceProvider,
                String sourceName, String sourceMediaIdentity, String mediaUrl, int page,
                boolean hasMore, List<PublicReview> reviews, String nextCursor,
                boolean bangumiUnavailable) {
            this.catalogSubject = catalogSubject;
            this.sourceProvider = sourceProvider;
            this.sourceName = sourceName;
            this.sourceMediaIdentity = sourceMediaIdentity;
            this.mediaUrl = mediaUrl;
            this.page = page;
            this.hasMore = hasMore;
            this.nextCursor = nextCursor;
            this.bangumiUnavailable = bangumiUnavailable;
            this.reviews = java.util.Collections.unmodifiableList(new ArrayList<>(reviews));
        }
    }

    public static final class PublicReview {
        public final String id;
        public final String sourceName;
        public final String authorName;
        public final String avatarUrl;
        public final String summary;
        public final String body;
        public final int rating;
        public final int score;
        public final long createdAt;
        public final String sourceUrl;
        public final int replyCount;

        private PublicReview(String id, String sourceName, String authorName,
                String avatarUrl, String summary, String body, int rating, int score,
                long createdAt, String sourceUrl, int replyCount) {
            this.id = id;
            this.sourceName = sourceName;
            this.authorName = authorName;
            this.avatarUrl = avatarUrl;
            this.summary = summary;
            this.body = body;
            this.rating = rating;
            this.score = score;
            this.createdAt = createdAt;
            this.sourceUrl = sourceUrl;
            this.replyCount = replyCount;
        }
    }

    static final class ResolvedMedia {
        public final String sourceKey;
        public final String sourceName;
        public final String channelName;
        public final String url;
        public final String userAgent;
        public final String referer;
        public final long durationMs;

        private ResolvedMedia(String sourceKey, String sourceName, String channelName,
                              String url, String userAgent, String referer, long durationMs) {
            this.sourceKey = sourceKey;
            this.sourceName = sourceName;
            this.channelName = channelName;
            this.url = url;
            this.userAgent = userAgent;
            this.referer = referer;
            this.durationMs = durationMs;
        }
    }

    /** Metadata safe to transfer to Bilibili; contains no upstream URL or source headers. */
    public static final class ResolvedPlayback {
        public final String playbackUrl;
        public final String format;
        public final long durationMs;
        public final long bytes;
        public final int sourceIndex;
        public final int sourceCount;
        public final int jsonApiStreamCount;
        public final int webSelectorStreamCount;
        public final boolean selectorScanSkipped;
        public final String videoCodec;
        public final List<PlaybackVariant> variants;

        private ResolvedPlayback(String playbackUrl, String format, long durationMs,
                                 long bytes, int sourceIndex, int sourceCount,
                                 int jsonApiStreamCount, int webSelectorStreamCount,
                                 boolean selectorScanSkipped,
                                 String videoCodec, List<PlaybackVariant> variants) {
            this.playbackUrl = playbackUrl;
            this.format = format;
            this.durationMs = durationMs;
            this.bytes = bytes;
            this.sourceIndex = sourceIndex;
            this.sourceCount = sourceCount;
            this.jsonApiStreamCount = jsonApiStreamCount;
            this.webSelectorStreamCount = webSelectorStreamCount;
            this.selectorScanSkipped = selectorScanSkipped;
            this.videoCodec = videoCodec;
            this.variants = java.util.Collections.unmodifiableList(
                    new ArrayList<>(variants));
        }
    }

    /** Opaque catalog-owned route plus safe display metadata, never the upstream source URL. */
    public static final class PlaybackVariant {
        public final String playbackUrl;
        public final String format;
        public final long durationMs;
        public final long bytes;
        public final int sourceIndex;
        public final String sourceKey;
        public final String sourceKind;
        public final String videoCodec;
        public final String displayLabel;

        private PlaybackVariant(String playbackUrl, String format, long durationMs,
                               long bytes, int sourceIndex, String sourceKey, String sourceKind,
                               String videoCodec, String displayLabel) {
            this.playbackUrl = playbackUrl;
            this.format = format;
            this.durationMs = durationMs;
            this.bytes = bytes;
            this.sourceIndex = sourceIndex;
            this.sourceKey = sourceKey;
            this.sourceKind = sourceKind;
            this.videoCodec = videoCodec;
            this.displayLabel = displayLabel;
        }
    }

    public static final class AnimekoSourceProbe {
        public final int searchCount;
        public final int exactCount;
        public final List<Subject> subjects;
        public final List<String> failedSubscriptions;

        private AnimekoSourceProbe(int searchCount, int exactCount, List<Subject> subjects,
                                   List<String> failedSubscriptions) {
            this.searchCount = searchCount;
            this.exactCount = exactCount;
            this.subjects = java.util.Collections.unmodifiableList(
                    new ArrayList<>(subjects));
            this.failedSubscriptions = java.util.Collections.unmodifiableList(
                    new ArrayList<>(failedSubscriptions));
        }

        public static final class Subject {
            public final String title;
            public final int episodeCount;
            public final int channelCount;

            private Subject(String title, int episodeCount, int channelCount) {
                this.title = title;
                this.episodeCount = episodeCount;
                this.channelCount = channelCount;
            }
        }
    }

    public static final class SearchUnavailableException extends IOException {
        public final String reason;

        private SearchUnavailableException(String reason, Throwable cause) {
            super("Animeko catalog search failed: " + reason, cause);
            this.reason = reason;
        }
    }

    private static Bundle call(Context context, String method, String provider,
                               Bundle args, CancellationSignal cancellationSignal)
            throws IOException {
        if (cancellationSignal != null && cancellationSignal.isCanceled())
            throw new IOException("catalog request cancelled");
        args.putString("provider", provider);
        boolean animekoSearch = CatalogProvider.METHOD_SEARCH.equals(method)
                && "animeko".equals(provider);
        ContentResolver resolver = context.getContentResolver();
        String requestId = UUID.randomUUID().toString();
        Bundle beginArgs = new Bundle();
        beginArgs.putString(CatalogProvider.KEY_REQUEST_ID, requestId);
        Bundle began;
        try {
            began = resolver.call(CatalogProvider.CONTENT_URI,
                    CatalogProvider.METHOD_BEGIN, null, beginArgs);
        } catch (RuntimeException e) {
            if (animekoSearch) throw new SearchUnavailableException("provider_unavailable", e);
            throw new IOException("catalog IPC begin failed (" + safeFailureTypes(e) + ")", e);
        }
        if (began == null) {
            if (animekoSearch) throw new SearchUnavailableException("provider_unavailable", null);
            throw new IOException("catalog begin returned no result");
        }
        if (!began.getBoolean(CatalogProvider.KEY_OK, false)) {
            String reason = began.getString(CatalogProvider.KEY_ERROR, "provider_error");
            if (reason == null || !reason.matches("[A-Za-z0-9_-]{1,64}"))
                reason = "provider_error";
            throw new IOException("catalog request begin refused: " + reason);
        }

        args.putString(CatalogProvider.KEY_REQUEST_ID, requestId);
        boolean listenerInstalled = false;
        boolean providerReturned = false;
        Bundle response;
        try {
            if (cancellationSignal != null) {
                cancellationSignal.setOnCancelListener(() -> cancelAsync(resolver, requestId));
                listenerInstalled = true;
                if (cancellationSignal.isCanceled())
                    throw new IOException("catalog request cancelled");
            }
            try {
                response = resolver.call(CatalogProvider.CONTENT_URI, method, provider, args);
                providerReturned = true;
            } catch (RuntimeException e) {
                if (animekoSearch) throw new SearchUnavailableException("provider_unavailable", e);
                throw new IOException("catalog IPC failed (" + safeFailureTypes(e) + ")", e);
            }
            if (cancellationSignal != null && cancellationSignal.isCanceled()) {
                if (CatalogProvider.METHOD_OPEN_ANIMEKO_BT.equals(method) && response != null) {
                    String abandoned = response.getString("playback_url", "");
                    if (!abandoned.isEmpty()) {
                        try { releaseAnimekoBt(context, abandoned); } catch (IOException ignored) { }
                    }
                }
                if ((CatalogProvider.METHOD_PROBE_PENDING_SOURCE.equals(method)
                        || CatalogProvider.METHOD_RESOLVE_LAB_CANDIDATE.equals(method)) && response != null) {
                    String abandoned = response.getString("playback_url", "");
                    if (!abandoned.isEmpty()) {
                        try { releaseLabRoute(context, abandoned); } catch (IOException ignored) { }
                    }
                }
                throw new IOException("catalog request cancelled");
            }
        } finally {
            if (listenerInstalled) cancellationSignal.setOnCancelListener(null);
            // The provider removes completed calls in finally. Cancel only a call whose Binder
            // response was lost or whose request was interrupted.
            if (!providerReturned) cancelAsync(resolver, requestId);
        }
        if (response == null) {
            if (animekoSearch) throw new SearchUnavailableException("provider_unavailable", null);
            throw new IOException("catalog provider returned no response");
        }
        if (!response.getBoolean(CatalogProvider.KEY_OK, false)) {
            String error = response.getString(CatalogProvider.KEY_ERROR, "provider_error");
            String detail = response.getString(CatalogProvider.KEY_ERROR_DETAIL, "");
            if ("source_search_incomplete".equals(detail))
                throw new IncompleteSourceSearchException();
            int status = response.getInt(CatalogProvider.KEY_HTTP_STATUS, 0);
            if (status > 0 && "bangumi".equals(provider)) {
                throw new BangumiCatalogSource.CatalogHttpException(status,
                        response.getLong(CatalogProvider.KEY_RETRY_AFTER, -1));
            }
            if (status > 0 && "animeko".equals(provider))
                throw new AnimekoCatalogSource.CatalogHttpException(status);
            if (animekoSearch) {
                String reason = detail != null && detail.matches("[A-Za-z0-9_>$-]{1,120}")
                        ? detail : error;
                if (reason == null || !reason.matches("[A-Za-z0-9_>$-]{1,120}"))
                    reason = "provider_error";
                throw new SearchUnavailableException(reason, null);
            }
            throw new IOException("catalog provider error: " + error
                    + (detail.isEmpty() ? "" : " (" + detail + ")"));
        }
        return response;
    }

    /** Bounded exception class names only; messages may contain hostnames or response data. */
    private static String safeFailureTypes(Throwable error) {
        StringBuilder result = new StringBuilder();
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 4 && result.length() < 120) {
            if (result.length() > 0) result.append("->");
            result.append(current.getClass().getSimpleName());
            current = current.getCause();
        }
        return result.length() > 120 ? result.substring(0, 120) : result.toString();
    }

    private static void cancelAsync(ContentResolver resolver, String requestId) {
        try {
            CANCELLER.execute(() -> {
                Bundle args = new Bundle();
                args.putString(CatalogProvider.KEY_REQUEST_ID, requestId);
                try {
                    resolver.call(CatalogProvider.CONTENT_URI,
                            CatalogProvider.METHOD_CANCEL, null, args);
                } catch (RuntimeException ignored) {
                    // Provider process death leaves its request signal unreachable; source HTTP
                    // timeouts still bound that request and a later call prunes stale sessions.
                }
            });
        } catch (RejectedExecutionException ignored) {
            // The provider enforces a 60-second request lifetime if cancellation is saturated.
        }
    }

    private static Bundle identityArgs(CatalogIdentity identity) {
        if (identity == null) throw new IllegalArgumentException("catalog identity required");
        Bundle args = new Bundle();
        args.putString("provider", identity.provider);
        args.putString("kind", identity.kind);
        args.putString("remote_key", identity.remoteKey);
        return args;
    }

    private static CatalogIdentity readIdentity(Bundle bundle) {
        return CatalogIdentity.fromSource(bundle.getString("provider"),
                bundle.getString("kind"), bundle.getString("remote_key"));
    }
}
