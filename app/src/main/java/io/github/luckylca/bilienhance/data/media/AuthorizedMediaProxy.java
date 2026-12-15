package io.github.luckylca.bilienhance.data.media;

import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.URI;
import java.net.URL;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;

/**
 * Short-lived, loopback-only MP4 range proxy hosted by the isolated :catalog process.
 * The Bilibili process receives only an opaque local playback URL; source headers and the
 * upstream media URL remain in this process and are never written to logs.
 */
public final class AuthorizedMediaProxy {
    private static final String TAG = "BiliCacheFixMediaProxy";
    public static String createOfflinePlaybackRoute(String localUrl, String format) throws IOException {
        if (!localUrl.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/[a-f0-9]{32}/(?:media\\.mp4|index\\.m3u8)")
                || !("mp4".equals(format) || "m3u8".equals(format))) throw new IOException("offline capability");
        return createRouteForAuthorizedIdentity("offline", "offline", localUrl, "", "", "", format);
    }

    /** Private catalog-side snapshot. Source headers must never be returned through IPC. */
    public static org.json.JSONObject snapshotForOffline(String playbackUrl, String format)
            throws Exception {
        Route route = routeForLoopbackUrl(playbackUrl, format);
        if (route == null || route.torrentMedia != null) throw new IOException("offline route unavailable");
        org.json.JSONObject result = new org.json.JSONObject().put("token", route.token)
                .put("url", route.upstreamUrl).put("ua", route.userAgent)
                .put("referer", route.referer).put("cookie", route.cookie).put("format", format);
        org.json.JSONArray assets = new org.json.JSONArray();
        for (Map.Entry<Integer, String> item : route.assets.entrySet()) {
            int id = item.getKey();
            org.json.JSONObject asset = new org.json.JSONObject().put("id", id).put("url", item.getValue());
            if (route.assetKeyUri.containsKey(id)) {
                asset.put("key", route.assetKeyUri.get(id));
                asset.put("keyBytes", android.util.Base64.encodeToString(hlsKeyFor(route, id), android.util.Base64.NO_WRAP));
                asset.put("sequence", route.assetKeySequence.getOrDefault(id, 0L));
                if (route.assetKeyIv.containsKey(id)) asset.put("iv", android.util.Base64.encodeToString(
                        route.assetKeyIv.get(id), android.util.Base64.NO_WRAP));
            }
            assets.put(asset);
        }
        return result.put("assets", assets);
    }

    public static synchronized String restoreOfflineSnapshot(org.json.JSONObject snapshot) throws Exception {
        ensureServer();
        String token = snapshot.getString("token"), format = snapshot.getString("format");
        if (!token.matches("[a-f0-9]{32}") || !("mp4".equals(format) || "m3u8".equals(format)))
            throw new IOException("offline snapshot shape");
        Route route = ROUTES.get(token);
        if (route == null) {
            requireSupportedHttpUrl(new java.net.URI(snapshot.getString("url")));
            route = new Route(token, snapshot.getString("url"), snapshot.getString("ua"),
                    snapshot.getString("referer"), snapshot.getString("cookie"), System.currentTimeMillis(), format);
            org.json.JSONArray assets = snapshot.getJSONArray("assets");
            if (assets.length() > MAX_HLS_ASSETS) throw new IOException("offline asset count");
            for (int index = 0; index < assets.length(); index++) {
                org.json.JSONObject asset = assets.getJSONObject(index); int id = asset.getInt("id");
                route.putAsset(id, asset.getString("url"));
                route.nextAssetId.set(Math.max(route.nextAssetId.get(), id + 1));
                if (asset.has("key")) {
                    route.assetKeyUri.put(id, asset.getString("key"));
                    byte[] key = android.util.Base64.decode(asset.getString("keyBytes"), android.util.Base64.NO_WRAP);
                    if (!HlsAes128.isValidKey(key)) throw new IOException("offline key length");
                    route.hlsKeys.put(asset.getString("key"), key);
                    route.assetKeySequence.put(id, asset.getLong("sequence"));
                    if (asset.has("iv")) route.assetKeyIv.put(id, android.util.Base64.decode(
                            asset.getString("iv"), android.util.Base64.NO_WRAP));
                }
            }
            ROUTES.put(token, route);
        }
        route.offlineDownload = true;
        route.touch();
        return "http://127.0.0.1:" + port + "/" + token + "/" +
                ("mp4".equals(format) ? "media.mp4" : "index.m3u8");
    }
    // A single episode can easily outlive a short TTL; the route is refreshed on every request
    // so an actively playing stream never expires under the player, while an abandoned route is
    // still reclaimed.
    private static final long ROUTE_TTL_MS = TimeUnit.HOURS.toMillis(6);
    private static final long TORRENT_IDLE_MS = TimeUnit.MINUTES.toMillis(3);
    private static final java.util.concurrent.ScheduledExecutorService TORRENT_EXPIRY =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(job -> {
                Thread thread = new Thread(job, "bcf-torrent-expiry");
                thread.setDaemon(true);
                return thread;
            });
    private static final int MAX_ROUTES = 64;
    private static final int MAX_HEADER_BYTES = 32 * 1024;
    private static final int MAX_LINE_BYTES = 8 * 1024;
    private static final int COPY_BUFFER_BYTES = 32 * 1024;
    private static final long MAX_MEDIA_LENGTH_BYTES = 1L << 40;
    private static final int CODEC_PROBE_RANGE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_PLAYLIST_BYTES = 1024 * 1024;
    private static final int MAX_HLS_ASSETS = 4096;
    private static final int MAX_RANGE_RESUMES = 8;
    private static final int MAX_LOGGED_ROUTE_REQUESTS = 128;
    /** Bounded retries for one HLS segment or key fetch before the segment is reported failed. */
    private static final int SEGMENT_FETCH_ATTEMPTS = 3;
    private static final long SEGMENT_FETCH_RETRY_MS = 400L;
    private static final int HLS_PLAYLIST_FETCH_ATTEMPTS = 2;
    // How many media segments past the one just served are fetched speculatively.
    //
    // This was 1, on the strength of an early trace that showed three concurrent prefetches and a
    // saturated queue while foreground playback was stalled. Serialising the look-ahead removed
    // that contention but replaced it with a worse problem: the player was then never more than
    // one segment ahead of the network, so every segment slower than its own duration was a
    // visible stall. Measured on 2026-10-27 (experiment 236), a run where the primary source failed
    // and the concurrent cross-source fan-out recovered it delivered segments at 1.5-5 s each
    // against roughly 10 s of media per segment, i.e. barely real time, and the seekbar never got
    // ahead. With 8 segments of look-ahead (~80 s of media) a cache hit is the normal case, and the
    // foreground yield below only fires on an actual miss, so the buffer can finally build.
    //
    // Bandwidth is still reserved for the player: a foreground miss pre-empts the speculative
    // fetch of that exact segment through `cancelSegmentPrefetchForPlayback`, and the prefetch pool
    // has its own threads so the two never share a worker.
    private static final int HLS_PREFETCH_AHEAD = 8;
    // How long the foreground waits for a speculative fetch of the exact segment it wants before
    // taking the segment over. Observed segment fetches run 1.5-6.5 s, so this covers a slow one
    // with headroom while staying inside the player's own patience.
    private static final long PREFETCH_ADOPT_WAIT_MS = 25_000L;
    private static final long PREFETCH_ADOPT_POLL_MS = 40L;
    private static final int MAX_CACHED_SEGMENTS = 24;
    private static final long MAX_SEGMENT_CACHE_BYTES = 48L * 1024L * 1024L;
    private static final long MAX_PREFETCH_SEGMENT_BYTES = 16L * 1024L * 1024L;
    private static final Pattern CONTENT_RANGE = Pattern.compile(
            "(?i)^bytes ([0-9]+)-([0-9]+)/([0-9]+)$");
    private static final Pattern HLS_URI_ATTRIBUTE = Pattern.compile(
            "(?i)URI=(?:\"([^\"]*)\"|([^,]*))");
    /**
     * IJK/FFmpeg decrypts ordinary AES-128 HLS itself once the key URI resolves, so a source that
     * protects its segments that way is still playable and must not be rejected as "encrypted".
     * Only the sample-level (DRM) methods stay unsupported.
     */
    private static boolean isPlayableHlsKey(String line) {
        String upper = line.toUpperCase(Locale.ROOT);
        int method = upper.indexOf("METHOD=");
        if (method < 0) return true;
        String value = upper.substring(method + "METHOD=".length()).trim();
        int end = value.length();
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == ',' || ch == '"' || Character.isWhitespace(ch)) { end = i; break; }
        }
        value = value.substring(0, end);
        if (value.isEmpty() || value.equals("NONE") || value.equals("AES-128")) return true;
        return false;
    }

    /** {@code #EXT-X-KEY:METHOD=NONE} clears encryption and must not be read as a key. */
    private static boolean isNoKeyDirective(String line) {
        int method = line.toUpperCase(java.util.Locale.US).indexOf("METHOD=");
        if (method < 0) return true;
        String value = line.substring(method + "METHOD=".length()).trim().toUpperCase(
                java.util.Locale.US);
        return value.startsWith("NONE");
    }

    private static final Pattern HLS_DURATION = Pattern.compile(
            "(?i)^#EXTINF:([0-9]+(?:\\.[0-9]+)?)");
    private static final Pattern HLS_ASSET_PATH = Pattern.compile(
            "^([0-9]+)(\\.[a-z0-9]{1,8})?$");
    private static final Map<String, Route> ROUTES = new ConcurrentHashMap<>();
    private static final Map<String, CachedSegment> SEGMENT_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<String, CachedSegment>(16, 0.75f, true));
    private static final Set<String> SEGMENT_PREFETCH_IN_FLIGHT = ConcurrentHashMap.newKeySet();
    private static final Set<String> SEGMENT_PREFETCH_FAILED = ConcurrentHashMap.newKeySet();
    private static final Set<String> SEGMENT_PLAYBACK_IN_FLIGHT = ConcurrentHashMap.newKeySet();
    private static final Set<String> SEGMENT_PREFETCH_SUPERSEDED = ConcurrentHashMap.newKeySet();
    private static final Map<String, HttpURLConnection> SEGMENT_PREFETCH_CONNECTIONS =
            new ConcurrentHashMap<>();
    private static final Map<String, HlsSegmentTransfer> SEGMENT_TRANSFERS =
            new ConcurrentHashMap<>();
    private static final Set<String> SEGMENT_PREFETCH_REJECTION_LOGGED =
            ConcurrentHashMap.newKeySet();
    /** Only the last actual media demand may schedule speculative IO, never a playlist/probe. */
    private static volatile Set<String> prefetchWindow = Collections.emptySet();
    private static final ThreadPoolExecutor PREFETCH_CANCELLATIONS = new ThreadPoolExecutor(
            2, 2, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), job -> {
                Thread thread = new Thread(job, "bcf-prefetch-cancel");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardOldestPolicy());
    private static final ThreadPoolExecutor REQUESTS = new ThreadPoolExecutor(
            4, 4, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16), runnable -> {
                Thread thread = new Thread(runnable, "bcf-authorized-media-proxy");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    // Two workers, not one: with 8 segments of look-ahead a single worker cannot fill the buffer
    // faster than the player drains it, which is what made the look-ahead useless. The queue is
    // sized to hold the whole look-ahead so a burst of schedules is never rejected.
    private static final ThreadPoolExecutor PREFETCH = new ThreadPoolExecutor(
            2, 2, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16), runnable -> {
                Thread thread = new Thread(runnable, "bcf-hls-segment-prefetch");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    private static volatile ServerSocket serverSocket;
    private static volatile int port;

    private AuthorizedMediaProxy() {}

    /** Create a local route only for an exact provider-authorized Animeko episode. */
    public static synchronized String createMp4Route(String sourceKey, String subjectRemoteKey,
            String episodeRemoteKey, String upstreamUrl, String userAgent, String referer,
            String cookie) throws IOException {
        return createRoute(sourceKey, subjectRemoteKey, episodeRemoteKey, upstreamUrl,
                userAgent, referer, cookie, "mp4");
    }

    /** Create a loopback HLS route; every playlist and segment request stays in :catalog. */
    public static synchronized String createHlsRoute(String sourceKey, String subjectRemoteKey,
            String episodeRemoteKey, String upstreamUrl, String userAgent, String referer,
            String cookie) throws IOException {
        return createRoute(sourceKey, subjectRemoteKey, episodeRemoteKey, upstreamUrl,
                userAgent, referer, cookie, "m3u8");
    }

    /** Release one module-owned root route and stop its speculative network requests. */
    public static boolean releaseRoute(String playbackUrl) {
        try {
            URI uri = new URI(playbackUrl);
            if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost())
                    || uri.getPort() != port || uri.getQuery() != null || uri.getFragment() != null
                    || !uri.getPath().matches("/[0-9a-f]{32}/(?:index\\.m3u8|media\\.mp4)"))
                return false;
            String token = uri.getPath().split("/")[1];
            Route route = ROUTES.remove(token);
            if (route == null) return false;
            for (Socket client : route.clients) close(client);
            route.closeTorrentMedia();
            route.cancelPlaylistConnections();
            String prefix = token + "/";
            for (Map.Entry<String, HttpURLConnection> entry : SEGMENT_PREFETCH_CONNECTIONS.entrySet()) {
                if (!entry.getKey().startsWith(prefix)) continue;
                SEGMENT_PREFETCH_SUPERSEDED.add(entry.getKey());
                HlsSegmentTransfer transfer = SEGMENT_TRANSFERS.get(entry.getKey());
                if (transfer != null) transfer.finish();
                entry.getValue().disconnect();
            }
            pruneSegmentCache(token);
            return true;
        } catch (Exception invalid) {
            return false;
        }
    }

    static synchronized String createLicensedTestTorrentRoute(TorrentFileMedia media) throws IOException {
        if (!io.github.luckylca.bilienhance.BuildConfig.DEBUG)
            throw new IOException("licensed test media route unavailable");
        return createTorrentRoute(media);
    }

    static synchronized String createTorrentRoute(TorrentFileMedia media) throws IOException {
        ensureServer();
        pruneRoutes();
        if (ROUTES.size() >= MAX_ROUTES) throw new IOException("media route limit reached");
        String token = UUID.randomUUID().toString().replace("-", "");
        Route route = new Route(token, "", "", "", "", System.currentTimeMillis(), "mp4");
        route.torrentMedia = media;
        ROUTES.put(token, route);
        String url = "http://127.0.0.1:" + port + "/" + token + "/media.mp4";
        scheduleTorrentExpiry(route, url, TORRENT_IDLE_MS);
        return url;
    }

    private static void scheduleTorrentExpiry(Route route, String url, long delayMs) {
        TORRENT_EXPIRY.schedule(() -> {
            if (ROUTES.get(route.token) != route) return;
            long remaining = TORRENT_IDLE_MS - (System.currentTimeMillis() - route.lastUsedAt);
            if (remaining > 0) scheduleTorrentExpiry(route, url, remaining);
            else releaseTorrentRoute(url);
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    public static boolean releaseTorrentRoute(String playbackUrl) {
        return hasTorrentRoute(playbackUrl) && releaseRoute(playbackUrl);
    }

    public static boolean hasTorrentRoute(String playbackUrl) {
        Route route = routeForLoopbackUrl(playbackUrl, "mp4");
        return route != null && route.torrentMedia != null;
    }

    /** Resolve an existing opaque route inside the catalog process for the module player. */
    static RouteMedia playerMedia(String playbackUrl, String format) throws IOException {
        if (!"mp4".equals(format) && !"m3u8".equals(format))
            throw new IOException("unknown media format");
        Route route = routeForLoopbackUrl(playbackUrl, format);
        if (route == null) throw new IOException("catalog route unavailable");
        // Media3 handles HLS manifests, key rotation and segment streaming natively.
        // Keep the proxy only for torrent byte serving and the separate legacy IJK path.
        if (route.torrentMedia != null)
            return new RouteMedia(playbackUrl, Collections.emptyMap());
        Map<String, String> headers = new LinkedHashMap<>();
        if (!route.userAgent.isEmpty()) headers.put("User-Agent", route.userAgent);
        if (!route.referer.isEmpty()) headers.put("Referer", route.referer);
        if (!route.cookie.isEmpty()) headers.put("Cookie", route.cookie);
        return new RouteMedia(route.upstreamUrl, headers);
    }

    static final class RouteMedia {
        final String url;
        final Map<String, String> headers;

        RouteMedia(String url, Map<String, String> headers) {
            this.url = url;
            this.headers = headers;
        }
    }

    /** Exact CC BY Bunny fixture route used to exercise the real proxy-to-IJK path. */
    public static synchronized String createLicensedTestHlsRoute(
            CatalogIdentity subject, CatalogIdentity episode) throws IOException {
        if (!io.github.luckylca.bilienhance.BuildConfig.DEBUG
                || !isLicensedTestIdentity(subject, "subject", "big-buck-bunny-cc-by")
                || !isLicensedTestIdentity(episode, "episode", "big-buck-bunny-30s-hls"))
            throw new IOException("licensed test media identity rejected");
        return createRouteForAuthorizedIdentity(subject.remoteKey, episode.remoteKey,
                "http://127.0.0.1:18765/loop/bbb30.m3u8", "", "", "", "m3u8");
    }

    /** Probe only HLS playlist/TS headers in :catalog; return normalized codec metadata. */
    public static String probeHlsVideoCodec(String playbackUrl) {
        try {
            URL local = new URL(playbackUrl);
            if (!"http".equals(local.getProtocol()) || !"127.0.0.1".equals(local.getHost())
                    || local.getQuery() != null || local.getRef() != null) return "unknown";
            String[] path = local.getPath().split("/");
            if (path.length != 3 || !path[2].equals("index.m3u8")
                    || !path[1].matches("[0-9a-f]{32}")) return "unknown";
            Route route = ROUTES.get(path[1]);
            if (route == null || !"m3u8".equals(route.format)) return "unknown";
            return probePlaylistCodec(route, 0, 0);
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    /** Probe bounded ISO-BMFF metadata ranges in :catalog; no media sample bytes are retained. */
    public static String probeMp4VideoCodec(String playbackUrl) {
        return probeMp4Metadata(playbackUrl).videoCodec;
    }

    /** Probe the codec and Content-Range total for a catalog-owned MP4 route. */
    public static Mp4ProbeResult probeMp4Metadata(String playbackUrl) {
        try {
            URL local = new URL(playbackUrl);
            if (!"http".equals(local.getProtocol()) || !"127.0.0.1".equals(local.getHost())
                    || local.getQuery() != null || local.getRef() != null)
                return Mp4ProbeResult.unknown();
            String[] path = local.getPath().split("/");
            if (path.length != 3 || !path[2].equals("media.mp4")
                    || !path[1].matches("[0-9a-f]{32}")) return Mp4ProbeResult.unknown();
            Route route = ROUTES.get(path[1]);
            if (route == null || !"mp4".equals(route.format)) return Mp4ProbeResult.unknown();
            String url = route.resolveAsset(-1);
            RangeProbe prefix = probeMp4Range(route, url, 0L,
                    CODEC_PROBE_RANGE_BYTES - 1L);
            String codec = Mp4CodecProbe.detectVideoCodec(prefix.bytes);
            long durationMs = Mp4CodecProbe.durationMs(prefix.bytes);
            if (("unknown".equals(codec) || durationMs <= 0L) && prefix.total > 0L
                    && prefix.total > prefix.bytes.length) {
                long start = Math.max(0L, prefix.total - CODEC_PROBE_RANGE_BYTES);
                long end = prefix.total - 1L;
                RangeProbe tail = probeMp4Range(route, url, start, end);
                if ("unknown".equals(codec)) codec = Mp4CodecProbe.detectVideoCodec(tail.bytes);
                if (durationMs <= 0L) durationMs = Mp4CodecProbe.durationMs(tail.bytes);
            }
            return new Mp4ProbeResult(codec, prefix.total > 0L
                    && prefix.total <= MAX_MEDIA_LENGTH_BYTES ? prefix.total : 0L, durationMs);
        } catch (Throwable ignored) {
            return Mp4ProbeResult.unknown();
        }
    }

    /** Result of inspecting an HLS route before it is offered to the official player. */
    public static final class HlsPlayability {
        public final boolean encrypted;
        public final boolean playlistValid;
        public final long durationMs;
        public final String detail;

        HlsPlayability(boolean encrypted, boolean playlistValid, long durationMs, String detail) {
            this.encrypted = encrypted;
            this.playlistValid = playlistValid;
            this.durationMs = durationMs;
            this.detail = detail == null ? "" : detail;
        }
    }

    /**
     * Inspect an HLS route so an unplayable variant is never handed to the player.
     *
     * <p>The proxy refuses encrypted HLS by policy. Detecting that here (instead of only when the
     * player opens the manifest) lets the resolver drop the variant and either pick a playable one
     * or fail fast with a reason, rather than leaving the official player retrying an empty 415.
     */
    public static HlsPlayability probeHlsPlayability(String playbackUrl) {
        Route route = routeForLoopbackUrl(playbackUrl, "m3u8");
        if (route == null) return new HlsPlayability(false, false, 0L, "route_unavailable");
        try {
            long durationMs = playlistDurationMs(route, 0, 0);
            return new HlsPlayability(false, true, durationMs, "ok");
        } catch (UnsupportedHlsException encrypted) {
            return new HlsPlayability(true, true, 0L, "encrypted_hls");
        } catch (IOException failure) {
            return new HlsPlayability(false, false, 0L,
                    failure.getMessage() == null ? "playlist_unavailable"
                            : failure.getMessage());
        } catch (Throwable failure) {
            return new HlsPlayability(false, false, 0L, "playlist_probe_failed");
        }
    }

    private static Route routeForLoopbackUrl(String playbackUrl, String format) {
        if (playbackUrl == null) return null;
        try {
            URL local = new URL(playbackUrl);
            if (!"http".equals(local.getProtocol()) || !"127.0.0.1".equals(local.getHost())
                    || local.getQuery() != null || local.getRef() != null) return null;
            String[] path = local.getPath().split("/");
            if (path.length != 3 || !path[1].matches("[0-9a-f]{32}")) return null;
            Route route = ROUTES.get(path[1]);
            if (route == null || !format.equals(route.format)) return null;
            return route;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Media duration of an HLS route that has actually reached the official player, in
     * milliseconds. IJK's HLS demuxer only reports its own IO buffer, so the official progress bar
     * sees a few hundred milliseconds; this is the real delivered duration the proxy can vouch for.
     */
    /** Bytes the official player has pulled through this route, sampled into a rate per second. */
    /** Lab affordance: delay every media response by this many milliseconds (0 disables). */
    public static void setThrottleMillis(long millis) {
        throttleMillis = Math.max(0L, Math.min(millis, 30_000L));
    }

    /** Spreads the throttled delay across the body, so the transfer is slow rather than merely late. */
    private static void paceThrottledBytes(long count) {
        long perMb = throttleMillis;
        if (perMb <= 0L || count <= 0L) return;
        long pauseMs = perMb * count / (1024L * 1024L);
        if (pauseMs <= 0L) return;
        try {
            Thread.sleep(pauseMs);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void applyThrottle(String assetKind) {
        long delay = throttleMillis;
        if (delay <= 0L || !"media".equals(assetKind)) return;
        try {
            Thread.sleep(delay);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    public static long bytesPerSecond(String playbackUrl) {
        Route route = routeForLoopbackUrl(playbackUrl, "m3u8");
        return route == null ? 0L : route.deliveredBytesPerSecond();
    }

    /** How far back a throughput reading is allowed to average; older traffic is history, not speed. */
    private static final long SPEED_WINDOW_MS = 2_000L;
    private static final long MIN_MEASURABLE_TRANSFER_MS = 50L;
    /** A single transfer longer than the sampling window may still be the basis of a rate, up to this age. */
    private static final long MAX_TRANSFER_AGE_MS = 20_000L;
    /** A transfer in flight reports its own rate once it has run long enough to mean something. */
    private static final long MIN_LIVE_TRANSFER_MS = 300L;
    /**
     * Lab-only delay added to each media response, so a stall can be produced on demand instead of waited for. Zero
     * in ordinary use; the buffering badge cannot be observed at all without a deterministic stall on a route that
     * is simultaneously delivering bytes.
     */
    private static volatile long throttleMillis;
    private static final java.util.concurrent.atomic.AtomicInteger DELIVERY_COUNTED =
            new java.util.concurrent.atomic.AtomicInteger();

    public static long bufferedMediaMs(String playbackUrl) {
        Route route = routeForLoopbackUrl(playbackUrl, "m3u8");
        if (route == null) return 0L;
        return route.deliveredMediaMs.get();
    }

    /**
     * Container signature of the first media segment of an HLS route. A source can answer the
     * manifest and still serve an error page or an undecodable payload; such a route must be
     * skipped instead of being handed to the official player. Returns "none" when unreadable.
     */
    public static String probeHlsFirstSegmentContainer(String playbackUrl) {
        return firstSegmentContainer(routeForLoopbackUrl(playbackUrl, "m3u8"), 0, 0, false);
    }

    /** Check the opening bytes with the same range shape used by IJK. */
    public static String probeHlsOpeningSample(String playbackUrl) {
        return firstSegmentContainer(routeForLoopbackUrl(playbackUrl, "m3u8"), 0, 0, true);
    }

    /**
     * Whether the playlist the first-segment probe walked declares an HLS key. Ciphertext cannot be
     * recognised by signature, so a caller gating on the segment container must exempt these routes
     * instead of rejecting a stream the official player can decrypt.
     */
    public static boolean hlsRouteDeclaresKey(String playbackUrl) {
        Route route = routeForLoopbackUrl(playbackUrl, "m3u8");
        return route != null && route.declaresKey;
    }

    private static String firstSegmentContainer(Route route, int playlistId, int depth,
            boolean measureTransfer) {
        if (depth > 2) return "none";
        if (route == null) return "none";
        try {
            String text = new String(getRewrittenPlaylist(route, playlistId), StandardCharsets.UTF_8);
            String first = null;
            for (String raw : text.split("\\r?\\n")) {
                String line = raw.trim();
                if (line.regionMatches(true, 0, "#EXT-X-KEY:", 0, 11)
                        && !isNoKeyDirective(line)) route.declaresKey = true;
                if (line.isEmpty() || line.startsWith("#")) continue;
                first = line;
                break;
            }
            if (first == null) return "none";
            RouteTarget target = parseRouteTarget(new URL(first).getPath());
            if (target == null || !route.token.equals(target.token)) return "none";
            if (target.rootPlaylist || route.isPlaylistAsset(target.assetId))
                return firstSegmentContainer(route, target.assetId, depth + 1, measureTransfer);
            String assetUrl = route.resolveAsset(target.assetId);
            if (assetUrl == null) return "none";
            if (route.isEncryptedAsset(target.assetId)) {
                if (measureTransfer) {
                    String keyUri = route.assetKeyUri.get(target.assetId);
                    byte[] key = route.hlsKeys.get(keyUri);
                    if (key == null) {
                        key = readOpeningPrefix(route, keyUri, null, 17);
                        if (!HlsAes128.isValidKey(key)) return "none";
                        route.hlsKeys.put(keyUri, key);
                    }
                    byte[] cipher = readOpeningSample(route, assetUrl);
                    byte[] prefix = HlsAes128.decryptPrefix(cipher, key, hlsIvFor(route, target.assetId));
                    return prefix == null ? "none" : containerOf(prefix);
                }
                // This probe reads the origin directly, so it would classify ciphertext. Decrypt
                // the first segment instead, otherwise every AES-128 route looks like "not media".
                byte[] plain;
                try {
                    plain = fetchAndDecryptSegment(route, assetUrl, target.assetId);
                } catch (Throwable failure) {
                    return "none";
                }
                String format = plain.length == 0 ? "none" : containerOf(plain);
                if (measureTransfer && HlsSegmentAcceptancePolicy.accepts(format, false)
                        && SegmentPrefetchPolicy.isCacheable(plain.length))
                    cacheSegment(route, segmentCacheKey(route, target.assetId), plain);
                return format;
            }
            if (measureTransfer) {
                HlsSegmentTransfer transfer = SEGMENT_TRANSFERS.get(segmentCacheKey(route, target.assetId));
                if (transfer != null) {
                    String container = transfer.awaitContainer();
                    if (!container.isEmpty()) return container;
                }
                CachedSegment cached = cachedSegment(route, target.assetId);
                if (cached != null) return containerOf(cached.bytes);
            }
            byte[] head = measureTransfer ? readOpeningSample(route, assetUrl)
                    : readFirstSegmentHead(route, assetUrl);
            return head.length == 0 ? "none" : containerOf(head);
        } catch (Throwable failure) {
            return "none";
        }
    }

    private static final int HLS_OPENING_SAMPLE_BYTES = 1024;
    private static final int MP4_OPENING_SAMPLE_BYTES = 64 * 1024;

    private static byte[] readOpeningSample(Route route, String assetUrl) throws IOException {
        byte[] prefix = readOpeningPrefix(route, assetUrl, "bytes=0-", HLS_OPENING_SAMPLE_BYTES);
        return prefix.length < HLS_OPENING_SAMPLE_BYTES ? new byte[0] : prefix;
    }

    private static byte[] readOpeningPrefix(Route route, String assetUrl, String requestRange,
            int maximumBytes) throws IOException {
        HttpURLConnection connection = openRange(route, assetUrl, requestRange, null);
        connection.setConnectTimeout(4000);
        connection.setReadTimeout(4000);
        long deadline = SystemClock.elapsedRealtime() + 6000L;
        try {
            int status = connection.getResponseCode();
            if (status != 200 && status != 206) return new byte[0];
            if (status == 206) {
                RangeInfo range = RangeInfo.parse(connection.getHeaderField("Content-Range"));
                if (range == null || range.start != 0L) return new byte[0];
            }
            try (InputStream input = connection.getInputStream();
                    ByteArrayOutputStream output = new ByteArrayOutputStream(maximumBytes)) {
                byte[] buffer = new byte[8192];
                while (output.size() < maximumBytes) {
                    if (Thread.currentThread().isInterrupted()
                            || SystemClock.elapsedRealtime() >= deadline)
                        throw new IOException("opening sample timed out");
                    int count = input.read(buffer, 0,
                            Math.min(buffer.length, maximumBytes - output.size()));
                    if (count < 0) break;
                    output.write(buffer, 0, count);
                }
                return output.toByteArray();
            }
        } finally {
            connection.disconnect();
        }
    }

    /**
     * Read the leading bytes of the first segment, retrying a transport failure once.
     *
     * <p>One dropped range request must not decide that a whole source is unplayable: the probe
     * exists to recognise an error page served in place of media, and a request that never
     * completed proves nothing either way.
     */
    private static byte[] readFirstSegmentHead(Route route, String assetUrl) {
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection connection = null;
            try {
                connection = openRange(route, assetUrl, "bytes=0-1023", null);
                return readBoundedBody(connection.getInputStream(), 2048);
            } catch (Throwable failure) {
                // Fall through to the second attempt; the caller treats an empty read as "none".
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
        return new byte[0];
    }

    /** Read the bounded HLS playlist chain to obtain its exact media duration. */
    public static long probeHlsDurationMs(String playbackUrl) {
        try {
            URL local = new URL(playbackUrl);
            if (!"http".equals(local.getProtocol()) || !"127.0.0.1".equals(local.getHost())
                    || local.getQuery() != null || local.getRef() != null) return 0L;
            String[] path = local.getPath().split("/");
            if (path.length != 3 || !path[2].equals("index.m3u8")
                    || !path[1].matches("[0-9a-f]{32}")) return 0L;
            Route route = ROUTES.get(path[1]);
            if (route == null || !"m3u8".equals(route.format)) return 0L;
            return playlistDurationMs(route, 0, 0);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static long playlistDurationMs(Route route, int assetId, int depth)
            throws IOException {
        if (depth > 3) return 0L;
        String text = new String(getRewrittenPlaylist(route, assetId), StandardCharsets.UTF_8);
        double totalSeconds = 0.0;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            Matcher duration = HLS_DURATION.matcher(line);
            if (duration.find()) {
                try {
                    double seconds = Double.parseDouble(duration.group(1));
                    if (Double.isFinite(seconds) && seconds > 0.0) totalSeconds += seconds;
                } catch (NumberFormatException ignored) { }
                continue;
            }
            if (!line.startsWith("http://127.0.0.1:")) continue;
            URL child;
            try { child = new URL(line); }
            catch (Exception invalid) { continue; }
            RouteTarget target = parseRouteTarget(child.getPath());
            if (target == null || !route.token.equals(target.token)
                    || target.rootPlaylist || !route.isPlaylistAsset(target.assetId)) continue;
            long childDuration = playlistDurationMs(route, target.assetId, depth + 1);
            if (childDuration > 0L) return childDuration;
        }
        if (totalSeconds <= 0.0 || totalSeconds > 7.0 * 24.0 * 60.0 * 60.0) return 0L;
        return Math.round(totalSeconds * 1000.0);
    }

    /** Read only one byte to obtain the exact MP4 object length for a source-picker option. */
    public static long probeMp4TotalBytes(String playbackUrl) {
        try {
            URL local = new URL(playbackUrl);
            if (!"http".equals(local.getProtocol()) || !"127.0.0.1".equals(local.getHost())
                    || local.getQuery() != null || local.getRef() != null) return 0L;
            String[] path = local.getPath().split("/");
            if (path.length != 3 || !path[2].equals("media.mp4")
                    || !path[1].matches("[0-9a-f]{32}")) return 0L;
            Route route = ROUTES.get(path[1]);
            if (route == null || !"mp4".equals(route.format)) return 0L;
            RangeProbe probe = probeMp4Range(route, route.resolveAsset(-1), 0L, 0L);
            return probe.total > 0L && probe.total <= MAX_MEDIA_LENGTH_BYTES
                    ? probe.total : 0L;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    /** Verify a small real MP4 range as well as its seekable length. */
    public static long probeMp4OpeningRange(String playbackUrl) {
        Route route = routeForLoopbackUrl(playbackUrl, "mp4");
        if (route == null) return 0L;
        try {
            RangeProbe probe = probeMp4Range(route, route.resolveAsset(-1), 0L,
                    MP4_OPENING_SAMPLE_BYTES - 1L);
            if (probe.total <= 0L || probe.total > MAX_MEDIA_LENGTH_BYTES
                    || probe.bytes.length != Math.min(probe.total, MP4_OPENING_SAMPLE_BYTES)
                    || !"mp4".equals(containerOf(probe.bytes))) return 0L;
            if (probe.total > probe.bytes.length) {
                long indexStart = Mp4CodecProbe.indexSearchStart(probe.bytes, probe.total);
                long tailStart = indexStart > 0L ? indexStart
                        : Math.max(probe.bytes.length, probe.total - 1024L);
                long tailEnd = Math.min(probe.total - 1L, tailStart
                        + (indexStart > 0L ? MP4_OPENING_SAMPLE_BYTES : 1024L) - 1L);
                RangeProbe tail = probeMp4Range(route, route.resolveAsset(-1), tailStart,
                        tailEnd);
                if (tail.total != probe.total || tail.bytes.length != tailEnd - tailStart + 1L
                        || (probe.validator != null && tail.validator != null
                        && !probe.validator.equals(tail.validator)))
                    return 0L;
                route.mp4SeekProbe = tail;
            }
            route.mp4OpeningProbe = probe;
            return probe.total;
        } catch (IOException unavailable) {
            return 0L;
        }
    }

    /** Offline transfer needs the true length, without downloading megabytes of codec metadata. */
    public static long probeOfflineMp4Length(String playbackUrl) {
        Route route = routeForLoopbackUrl(playbackUrl, "mp4");
        if (route == null) return 0;
        try {
            RangeProbe probe = probeMp4Range(route, route.resolveAsset(-1), 0, 16383);
            return probe.total > 0 && probe.total <= MAX_MEDIA_LENGTH_BYTES
                    && "mp4".equals(containerOf(probe.bytes)) ? probe.total : 0;
        } catch (IOException e) { return 0; }
    }

    private static RangeProbe probeMp4Range(Route route, String mediaUrl, long start, long end)
            throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(mediaUrl).openConnection();
        try {
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(8000);
            connection.setInstanceFollowRedirects(true);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept-Encoding", "identity");
            connection.setRequestProperty("Range", "bytes=" + start + "-" + end);
            applySourceHeaders(connection, route);
            int status = connection.getResponseCode();
            URL finalUrl = connection.getURL();
            requireSupportedHttpUrl(finalUrl.toURI());
            if (status != 206)
                return new RangeProbe(new byte[0], -1L);
            RangeInfo info = RangeInfo.parse(connection.getHeaderField("Content-Range"));
            if (info == null || info.start != start || info.end > end
                    || info.length() > CODEC_PROBE_RANGE_BYTES)
                return new RangeProbe(new byte[0], -1L);
            byte[] bytes;
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream(
                         (int) Math.min(info.length(), 64 * 1024L))) {
                byte[] buffer = new byte[16 * 1024];
                while (output.size() < CODEC_PROBE_RANGE_BYTES) {
                    int read = input.read(buffer, 0,
                            Math.min(buffer.length, CODEC_PROBE_RANGE_BYTES - output.size()));
                    if (read < 0) break;
                    output.write(buffer, 0, read);
                }
                bytes = output.toByteArray();
            }
            return new RangeProbe(bytes, info.total, info.start, strongEtag(connection));
        } catch (java.net.URISyntaxException error) {
            throw new IOException("invalid MP4 range URI", error);
        } finally {
            connection.disconnect();
        }
    }

    private static String probePlaylistCodec(Route route, int playlistAsset, int depth)
            throws IOException {
        if (depth > 2) return "unknown";
        byte[] playlist = getRewrittenPlaylist(route, playlistAsset);
        String text = new String(playlist, StandardCharsets.UTF_8);
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            URL local;
            try {
                local = new URL(line);
            } catch (Exception ignored) {
                continue;
            }
            if (!"127.0.0.1".equals(local.getHost())) continue;
            RouteTarget target = parseRouteTarget(local.getPath());
            if (target == null || !route.token.equals(target.token)
                    || target.rootPlaylist || !route.hasExpectedSuffix(target.assetId,
                            target.suffix)) continue;
            if (route.isPlaylistAsset(target.assetId))
                return probePlaylistCodec(route, target.assetId, depth + 1);
            return probeTransportStreamCodec(route, target.assetId);
        }
        return "unknown";
    }

    private static String probeTransportStreamCodec(Route route, int assetId) throws IOException {
        String assetUrl = route.resolveAsset(assetId);
        if (assetUrl == null) return "unknown";
        HttpURLConnection connection = (HttpURLConnection) new URL(assetUrl).openConnection();
        try {
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            connection.setInstanceFollowRedirects(true);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept-Encoding", "identity");
            connection.setRequestProperty("Range", "bytes=0-16383");
            applySourceHeaders(connection, route);
            int status = connection.getResponseCode();
            URL finalUrl = connection.getURL();
            requireSupportedHttpUrl(finalUrl.toURI());
            if (status != 200 && status != 206) return "unknown";
            InputStream input = connection.getInputStream();
            byte[] prefix;
            try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[2048];
                while (output.size() < 16 * 1024) {
                    int read = stream.read(buffer, 0,
                            Math.min(buffer.length, 16 * 1024 - output.size()));
                    if (read < 0) break;
                    output.write(buffer, 0, read);
                }
                prefix = output.toByteArray();
            }
            return MpegTsCodecProbe.detectVideoCodec(prefix);
        } catch (java.net.URISyntaxException error) {
            throw new IOException("invalid HLS segment URI", error);
        } finally {
            connection.disconnect();
        }
    }

    private static String createRoute(String sourceKey, String subjectRemoteKey,
            String episodeRemoteKey, String upstreamUrl, String userAgent, String referer,
            String cookie, String format) throws IOException {
        if (!MediaPlaybackAuthorization.isAuthorized(sourceKey, subjectRemoteKey,
                episodeRemoteKey)) throw new IOException("source authorization denied");
        return createRouteForAuthorizedIdentity(subjectRemoteKey, episodeRemoteKey,
                upstreamUrl, userAgent, referer, cookie, format);
    }

    private static String createRouteForAuthorizedIdentity(String subjectRemoteKey,
            String episodeRemoteKey, String upstreamUrl, String userAgent, String referer,
            String cookie, String format) throws IOException {
        URI uri;
        try {
            uri = new URI(upstreamUrl);
        } catch (Exception error) {
            throw new IOException("invalid upstream media URI", error);
        }
        requireSupportedHttpUrl(uri);

        ensureServer();
        pruneRoutes();
        // Evict the least recently used route instead of failing: normal browsing creates a new
        // route per episode and the previous behaviour turned that into "route limit reached".
        while (ROUTES.size() >= MAX_ROUTES) {
            Map.Entry<String, Route> oldest = null;
            for (Map.Entry<String, Route> entry : ROUTES.entrySet()) {
                if (entry.getValue().offlineDownload
                        && System.currentTimeMillis() - entry.getValue().lastUsedAt < 60_000L) continue;
                if (oldest == null || entry.getValue().lastUsedAt < oldest.getValue().lastUsedAt)
                    oldest = entry;
            }
            if (oldest == null || !ROUTES.remove(oldest.getKey(), oldest.getValue())) break;
            oldest.getValue().closeTorrentMedia();
            pruneSegmentCache(oldest.getKey());
            Log.i(TAG, "routeEvicted reason=capacity");
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        Route route = new Route(token, upstreamUrl,
                MediaRequestHeaders.safeUserAgent(userAgent),
                MediaRequestHeaders.safeSourceReferer(referer),
                MediaRequestHeaders.safeCookie(cookie), System.currentTimeMillis(), format);
        ROUTES.put(token, route);
        if ("m3u8".equals(format))
            route.putAsset(0, upstreamUrl);
        return "http://127.0.0.1:" + port + "/" + token + "/"
                + ("mp4".equals(format) ? "media.mp4" : "index.m3u8");
    }

    private static boolean isLicensedTestIdentity(CatalogIdentity identity, String kind,
            String remoteKey) {
        return identity != null && "testmedia".equals(identity.provider)
                && kind.equals(identity.kind) && remoteKey.equals(identity.remoteKey);
    }

    private static void ensureServer() throws IOException {
        if (serverSocket != null && !serverSocket.isClosed()) return;
        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16);
        serverSocket = server;
        port = server.getLocalPort();
        Thread acceptor = new Thread(() -> acceptLoop(server), "bcf-media-proxy-accept");
        acceptor.setDaemon(true);
        acceptor.start();
        Log.i(TAG, "serverStarted bind=loopback");
    }

    private static void acceptLoop(ServerSocket server) {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                socket.setSoTimeout(20_000);
                socket.setTcpNoDelay(true);
                try {
                    long acceptedAt = System.nanoTime();
                    REQUESTS.execute(() -> handle(socket, acceptedAt));
                } catch (RuntimeException rejected) {
                    close(socket);
                }
            } catch (IOException error) {
                if (!server.isClosed()) Log.w(TAG, "acceptFailed error="
                        + error.getClass().getSimpleName());
                return;
            }
        }
    }

    private static void handle(Socket socket, long acceptedAt) {
        long requestStartedNanos = System.nanoTime();
        HttpURLConnection upstream = null;
        Route route = null;
        String foregroundSegmentKey = null;
        boolean scheduleHlsPrefetch = false;
        String method = "unknown";
        String[] stage = {"request_line"};
        String requestRange = null;
        String assetKind = "unknown";
        int assetIndex = -2;
        int status = -1;
        int requestIndex = 0;
        long bytesSent = 0L;
        long[] bytesWritten = {0L};
        try (Socket client = socket;
             InputStream input = new BufferedInputStream(client.getInputStream());
             OutputStream output = new BufferedOutputStream(client.getOutputStream())) {
            String requestLine = readLine(input, MAX_LINE_BYTES);
            if (requestLine == null) return;
            String[] request = requestLine.split(" ", 3);
            if (request.length != 3 || !("GET".equals(request[0]) || "HEAD".equals(request[0]))) {
                writeError(output, 405, "Method Not Allowed");
                return;
            }
            method = request[0];
            stage[0] = "request_headers";
            Map<String, String> headers = readHeaders(input);
            if (headers == null) {
                writeError(output, 431, "Request Header Fields Too Large");
                return;
            }
            RouteTarget routeTarget = parseRouteTarget(request[1]);
            route = routeTarget == null ? null : ROUTES.get(routeTarget.token);
            if (route == null || route.expired()) {
                if (route != null && ROUTES.remove(routeTarget.token, route))
                    route.closeTorrentMedia();
                writeError(output, 404, "Not Found");
                return;
            }
            // Sliding expiry: an episode being watched keeps its route alive.
            route.touch();
            route.clients.add(client);
            logRouteClient(route, headers);
            assetIndex = routeTarget.rootPlaylist ? -1 : routeTarget.assetId;
            assetKind = routeTarget.rootPlaylist
                    || route.isPlaylistAsset(routeTarget.assetId) ? "playlist"
                    : route.isKeyAsset(routeTarget.assetId) ? "key" : "media";
            if (!routeTarget.rootPlaylist && routeTarget.assetId >= 0
                    && !route.hasExpectedSuffix(routeTarget.assetId, routeTarget.suffix)) {
                writeError(output, 404, "Not Found");
                return;
            }
            requestIndex = route.requests.incrementAndGet();
            // Applied before the cache check: a cache hit is still a response the player waits for, and the point of
            // the lab delay is to make the player wait, not to exercise the upstream path.
            applyThrottle(assetKind);
            if (route.torrentMedia != null) {
                if (routeTarget.assetId != -1 || routeTarget.rootPlaylist) {
                    writeError(output, 404, "Not Found");
                    return;
                }
                stage[0] = "torrent_read";
                serveTorrentMedia(route, method, headers.get("range"), output);
                return;
            }
            if (routeTarget.rootPlaylist || route.isPlaylistAsset(routeTarget.assetId)) {
                stage[0] = "rewrite_hls_playlist";
                byte[] playlist;
                try {
                    playlist = getRewrittenPlaylist(route, routeTarget.assetId);
                } catch (UnsupportedHlsException unsupported) {
                    writeError(output, 415, "Unsupported Media Type");
                    Log.w(TAG, "hlsRejected reason=encryptedContent");
                    return;
                } catch (IOException error) {
                    writeError(output, 502, "Bad Gateway");
                    throw error;
                }
                status = 200;
                writePlaylistResponse(output, method, playlist);
                if (requestIndex <= 4) Log.i(TAG, "requestComplete format=m3u8 method="
                        + method + " status=200 playlist=true assetIndex=" + assetIndex
                        + " routeRequest=" + requestIndex + " bytes=" + playlist.length
                        + " elapsedMs=" + elapsedMillis(requestStartedNanos));
                return;
            }
            String upstreamUrl = route.resolveAsset(routeTarget.assetId);
            if (upstreamUrl == null) {
                writeError(output, 404, "Not Found");
                return;
            }
            stage[0] = "upstream_request";
            requestRange = headers.get("range");
            if (requestRange != null && !MediaRangePolicy.isWellFormed(requestRange)) {
                writeError(output, 416, "Range Not Satisfiable");
                return;
            }
            if ("m3u8".equals(route.format) && route.assetDurationMs.containsKey(assetIndex)
                    && "GET".equals(method)) {
                route.lastHlsMediaRequest = assetIndex;
                movePrefetchWindow(route, assetIndex);
            } else if ("mp4".equals(route.format) && "GET".equals(method)) {
                movePrefetchWindow(route, -1); // A switch to MP4 also retires old HLS lookahead.
            }
            if ("m3u8".equals(route.format)) {
                CachedSegment cached = cachedSegment(route, routeTarget.assetId);
                if (cached == null && "GET".equals(request[0])) {
                    foregroundSegmentKey = segmentCacheKey(route, routeTarget.assetId);
                    SEGMENT_PLAYBACK_IN_FLIGHT.add(foregroundSegmentKey);
                    HlsSegmentTransfer transfer = SEGMENT_TRANSFERS.get(foregroundSegmentKey);
                    if (transfer != null && (requestRange == null || "bytes=0-".equals(requestRange))
                            && !transfer.awaitContainer().isEmpty()) {
                        status = requestRange == null ? 200 : 206;
                        stage[0] = "stream_shared_hls_segment";
                        int length = transfer.length();
                        writeSegmentResponseHead(output, upstreamUrl, status, length - 1L, length);
                        transfer.copyTo(output, bytesWritten);
                        route.noteDelivery(bytesWritten[0], elapsedMillis(requestStartedNanos));
                        route.noteAssetDelivered(assetIndex);
                        Log.i(TAG, "segmentPrefetchStreamed assetIndex=" + assetIndex
                                + " bytes=" + bytesWritten[0]
                                + " elapsedMs=" + elapsedMillis(requestStartedNanos));
                        scheduleHlsPrefetch = true;
                        return;
                    }
                    if (SEGMENT_PREFETCH_CONNECTIONS.containsKey(foregroundSegmentKey))
                        cached = adoptInFlightPrefetch(route, routeTarget.assetId, foregroundSegmentKey);
                    if (cached == null) {
                        // Nothing to adopt - no prefetch, or it aborted when it saw this request.
                        // Take the segment over now. A prefetch may also have completed between the
                        // first lookup and the foreground marker, so recheck before connecting.
                        cancelSegmentPrefetchForPlayback(route, routeTarget.assetId,
                                foregroundSegmentKey);
                        cached = cachedSegment(route, routeTarget.assetId);
                    }
                }
                if (cached != null && serveCachedSegment(request[0], requestRange,
                        cached, upstreamUrl, output)) {
                    status = requestRange == null ? 200 : 206;
                    // A cache hit still hands real bytes to the player, and those bytes are what it is told the
                    // throughput is. Reporting only cache misses would read as zero whenever the cache is warm.
                    route.noteDelivery(cached.bytes.length,
                            elapsedMillis(requestStartedNanos));
                    // The decrypted path below records this and says why; the cache-hit path did not, so a
                    // replayed episode - the common case, and the one the buffer display exists for - kept a
                    // delivered duration of zero: mediaProxyBufferedMs stayed 0 and the official seekbar had
                    // nothing to fill with even though every segment had reached the player.
                    route.noteAssetDelivered(assetIndex);
                    logSegmentContainer(assetIndex, cached.bytes);
                    Log.i(TAG, "requestComplete format=m3u8 method=" + request[0]
                            + " assetKind=" + assetKind + " assetIndex=" + assetIndex
                            + " routeRequest=" + requestIndex
                            + " status=" + status + " rangeMode=" + rangeMode(requestRange)
                            + " cacheHit=true bytes=" + cached.bytes.length
                            + " elapsedMs=" + elapsedMillis(requestStartedNanos));
                    scheduleHlsPrefetch = true;
                    return;
                }
            }

            if (route.isEncryptedAsset(assetIndex)) {
                // The player never fetches an #EXT-X-KEY URI, so serve decrypted plaintext.
                stage[0] = "decrypt_hls_segment";
                byte[] plain = fetchAndDecryptSegment(route, upstreamUrl, assetIndex);
                logSegmentContainer(assetIndex, plain);
                bytesSent = writeDecryptedBody(output, plain, requestRange);
                bytesWritten[0] = bytesSent;
                // The decrypted path returns early, so it must still record the delivery. Without
                // this the route's buffered duration stays 0 and the official seekbar never fills
                // for exactly the encrypted sources that need the buffer display most.
                route.noteDelivery(bytesWritten[0] > 0 ? bytesWritten[0] : plain.length,
                        elapsedMillis(requestStartedNanos));
                route.noteAssetDelivered(assetIndex);
                if (requestIndex <= MAX_LOGGED_ROUTE_REQUESTS)
                    Log.i(TAG, "requestComplete format=m3u8 method=" + request[0]
                            + " assetKind=" + assetKind + " assetIndex=" + assetIndex
                            + " routeRequest=" + requestIndex
                            + " status=" + (bytesSent == plain.length ? 200 : 206)
                            + " rangeMode=" + rangeMode(requestRange)
                            + " decrypted=true bytes=" + bytesSent
                            + " elapsedMs=" + elapsedMillis(requestStartedNanos));
                scheduleHlsPrefetch = true;
                return;
            }

            String ifRange = headers.get("if-range");
            if ("mp4".equals(route.format) && "GET".equals(method)
                    && MediaRangePolicy.isOpenEndedRange(requestRange)
                    && (rangeStart(requestRange) > 0L || route.mp4OpeningProbe != null)) {
                stage[0] = "mp4_seek_window";
                if (serveMp4Seek(route, upstreamUrl, rangeStart(requestRange),
                        ifRange, output, bytesWritten, stage)) {
                    Log.i(TAG, "mp4SeekWindowComplete bytes=" + bytesWritten[0]
                            + " elapsedMs=" + elapsedMillis(requestStartedNanos));
                    return;
                }
            }
            upstream = (HttpURLConnection) new URL(upstreamUrl).openConnection();
            upstream.setConnectTimeout(15_000);
            upstream.setReadTimeout(30_000);
            upstream.setInstanceFollowRedirects(true);
            upstream.setUseCaches(false);
            upstream.setRequestMethod(request[0]);
            upstream.setRequestProperty("Accept-Encoding", "identity");
            upstream.setRequestProperty("Accept", "*/*");
            applySourceHeaders(upstream, route);
            // An open-ended request for an HLS media asset represents one complete segment or
            // initialization map. Capping it to MediaRangePolicy.MAX_UPSTREAM_RANGE_BYTES while forwarding the
            // upstream Content-Range makes IJK treat the truncated segment as a broken file.
            // Playlist assets have already returned above, so m3u8 routes here are media assets.
            boolean preserveOpenRange = shouldPreserveOpenRange(route.format, requestRange);
            if (requestRange != null)
                upstream.setRequestProperty("Range", upstreamRange(requestRange,
                        preserveOpenRange));
            if (ifRange != null && safeHeaderValue(ifRange))
                upstream.setRequestProperty("If-Range", ifRange);

            stage[0] = "upstream_response";
            SegmentTimings timings = "m3u8".equals(route.format) && "media".equals(assetKind)
                    && requestIndex <= MAX_LOGGED_ROUTE_REQUESTS ? new SegmentTimings() : null;
            for (int attempt = 1; ; attempt++) {
                try {
                    status = upstream.getResponseCode();
                    break;
                } catch (IOException failure) {
                    // Body range-resume cannot help when no response head arrived. A single
                    // transient disconnect here used to end an otherwise playable HLS item.
                    if (!"m3u8".equals(route.format) || !"media".equals(assetKind)
                            || !"GET".equals(method) || attempt >= SEGMENT_FETCH_ATTEMPTS
                            || client.isClosed() || Thread.currentThread().isInterrupted()) throw failure;
                    upstream.disconnect();
                    Log.i(TAG, "hlsHeaderRetry assetIndex=" + assetIndex + " attempt=" + (attempt + 1)
                            + " error=" + failure.getClass().getSimpleName());
                    sleepQuietly(SEGMENT_FETCH_RETRY_MS);
                    if (client.isClosed() || Thread.currentThread().isInterrupted()) throw failure;
                    upstream = openRange(route, upstreamUrl, requestRange == null ? null
                            : upstreamRange(requestRange, preserveOpenRange), ifRange);
                }
            }
            if (timings != null) timings.receivedHeaders(upstream);
            boolean acceptedIgnoredHlsRange = mayAcceptIgnoredHlsOpenRange(
                    route.format, requestRange, status, request[0]);
            if (requestRange != null && status >= 200 && status < 300 && status != 206) {
                if (acceptedIgnoredHlsRange) {
                    // Many HLS origins ignore Range and return the complete segment with 200.
                    // IJK asks for bytes=0- for a whole segment, so this is a valid response.
                    // Stream it immediately, like Media3. Reading the whole body before the
                    // response head turned a slow segment into a local first-byte timeout.
                    long contentLength = upstream.getContentLengthLong();
                    if (contentLength > MAX_PREFETCH_SEGMENT_BYTES) {
                        writeError(output, 502, "Bad Gateway");
                        throw new IOException("complete HLS asset exceeds size limit");
                    }
                } else {
                    stage[0] = "upstream_ignored_range";
                    writeError(output, 502, "Bad Gateway");
                    throw new IOException("upstream ignored a media range request");
                }
            }
            if (requestRange != null && status == 206) {
                RangeInfo responseRange = RangeInfo.parse(upstream.getHeaderField("Content-Range"));
                long requestedStart = rangeStart(requestRange);
                long maximumEnd = preserveOpenRange
                        ? responseRange == null ? -1L : responseRange.total - 1L
                        : rangeEnd(boundedRange(requestRange));
                if (responseRange == null || responseRange.start != requestedStart
                        || responseRange.end > maximumEnd
                        || (preserveOpenRange && responseRange.end != maximumEnd)) {
                    writeError(output, 502, "Bad Gateway");
                    throw new IOException("upstream returned a mismatched media range");
                }
            }
            stage[0] = "response_headers";
            writeResponseHead(output, status, upstream, acceptedIgnoredHlsRange);
            output.flush();
            stage[0] = "response_body";
            if (!"HEAD".equals(request[0]) && status != 204 && status != 304) {
                InputStream body = status >= 400 ? upstream.getErrorStream()
                        : upstream.getInputStream();
                if (body != null) {
                    boolean counted = "media".equals(assetKind);
                    if (counted) route.beginActiveTransfer();
                    try {
                        java.io.OutputStream sink = counted
                                ? new CountingOutputStream(output, route) : output;
                        if (counted) body = new CountingInputStream(body, route);
                        bytesSent = copyWithRangeResume(route, upstreamUrl,
                                upstream, body, preserveOpenRange,
                                requestRange, ifRange, sink, bytesWritten, stage, assetIndex, timings);
                    } finally {
                        if (counted) route.endActiveTransfer();
                    }
                }
            }
            stage[0] = "response_flush";
            output.flush();
            if (timings != null)
                timings.log("player", assetIndex, elapsedMillis(acceptedAt, requestStartedNanos),
                        elapsedMillis(requestStartedNanos, timings.started), bytesSent);
            // Every media path that reached the player counts toward the throughput it is told about.
            if ("media".equals(assetKind))
                route.noteDelivery(bytesWritten[0] > 0 ? bytesWritten[0] : bytesSent,
                        elapsedMillis(requestStartedNanos));
            if ("media".equals(assetKind) && status >= 200 && status < 300)
                route.noteAssetDelivered(assetIndex);
            if (requestIndex <= MAX_LOGGED_ROUTE_REQUESTS)
                Log.i(TAG, "requestComplete format=" + route.format
                    + " method=" + method
                    + " assetKind=" + assetKind + " assetIndex=" + assetIndex
                    + " routeRequest=" + requestIndex
                    + " status=" + status + " rangeMode=" + rangeMode(requestRange)
                    + " responseSpan=" + rangeSpan(upstream)
                    + " responseTail=" + rangeTail(upstream)
                    + " totalBucket=" + totalBucket(upstream)
                    + " sourceUserAgent=" + !route.userAgent.isEmpty()
                    + " bytes=" + bytesSent
                    + " elapsedMs=" + elapsedMillis(requestStartedNanos));
            if ("m3u8".equals(route.format) && status >= 200 && status < 300)
                scheduleHlsPrefetch = true;
        } catch (Throwable error) {
            if (route == null || requestIndex <= MAX_LOGGED_ROUTE_REQUESTS)
                Log.w(TAG, "requestFailed format=" + (route == null ? "unknown" : route.format)
                        + " method=" + method + " status=" + status
                        + " assetKind=" + assetKind + " assetIndex=" + assetIndex
                        + " routeRequest=" + requestIndex
                        + " stage=" + stage[0] + " bytes="
                        + Math.max(bytesSent, bytesWritten[0])
                        + " rangeMode=" + rangeMode(requestRange)
                        + " responseSpan=" + (upstream == null ? "unknown"
                        : rangeSpan(upstream))
                        + " responseTail=" + (upstream == null ? "unknown"
                        : rangeTail(upstream))
                        + " totalBucket=" + (upstream == null ? "unknown"
                        : totalBucket(upstream))
                        + " error="
                        + error.getClass().getSimpleName()
                        + " reason=" + safeReason(error)
                        + " elapsedMs=" + elapsedMillis(requestStartedNanos));
        } finally {
            if (route != null) route.clients.remove(socket);
            if (foregroundSegmentKey != null)
                SEGMENT_PLAYBACK_IN_FLIGHT.remove(foregroundSegmentKey);
            if (upstream != null) upstream.disconnect();
            close(socket);
            // Schedule only after foreground traffic has released its route-level priority.
            if (scheduleHlsPrefetch && route != null)
                scheduleSegmentPrefetch(route, assetIndex);
        }
    }

    /** Convert open or oversized player ranges into bounded upstream requests. */
    static String boundedRange(String requestRange) throws IOException {
        return MediaRangePolicy.boundedRange(requestRange);
    }

    static boolean isOpenEndedRange(String requestRange) {
        return MediaRangePolicy.isOpenEndedRange(requestRange);
    }

    static boolean shouldPreserveOpenRange(String format, String requestRange) {
        return MediaRangePolicy.shouldPreserveOpenRange(format, requestRange);
    }

    static boolean mayAcceptIgnoredHlsOpenRange(String format, String requestRange,
                                                int status, String method) {
        return MediaRangePolicy.mayAcceptIgnoredHlsOpenRange(format, requestRange, status, method);
    }

    static String upstreamRange(String requestRange, boolean preserveOpenRange)
            throws IOException {
        return MediaRangePolicy.upstreamRange(requestRange, preserveOpenRange);
    }

    private static long rangeStart(String requestRange) throws IOException {
        return MediaRangePolicy.rangeStart(requestRange);
    }

    private static long rangeEnd(String requestRange) throws IOException {
        return MediaRangePolicy.rangeEnd(requestRange);
    }

    private static byte[] readBoundedBody(InputStream body, long maximumBytes)
            throws IOException {
        if (body == null || maximumBytes < 0 || maximumBytes > Integer.MAX_VALUE)
            throw new IOException("invalid bounded body");
        try (InputStream input = body;
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[COPY_BUFFER_BYTES];
            long total = 0L;
            while (true) {
                int read = input.read(buffer);
                if (read < 0) return output.toByteArray();
                total += read;
                if (total > maximumBytes)
                    throw new IOException("response body exceeds size limit");
                output.write(buffer, 0, read);
            }
        }
    }

    private static void writeResponseHead(OutputStream output, int status,
            HttpURLConnection connection, boolean suppressContentRange) throws IOException {
        String reason = reason(status);
        StringBuilder head = new StringBuilder(384);
        head.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        copyHeader(connection, head, "Content-Type");
        copyHeader(connection, head, "Content-Length");
        if (!suppressContentRange) copyHeader(connection, head, "Content-Range");
        copyHeader(connection, head, "Accept-Ranges");
        copyHeader(connection, head, "Last-Modified");
        copyHeader(connection, head, "ETag");
        head.append("Connection: close\r\n");
        head.append("Cache-Control: no-store\r\n\r\n");
        output.write(head.toString().getBytes(StandardCharsets.US_ASCII));
    }

    /** Preserve IJK's continuous open range; reconnect only after a real interrupted read. */
    private static boolean serveMp4Seek(Route route, String upstreamUrl, long start,
            String ifRange, OutputStream output, long[] bytesWritten, String[] stage)
            throws IOException {
        if (start >= MAX_MEDIA_LENGTH_BYTES) return false;
        long next = start;
        long total = -1L;
        String validator = safeHeaderValue(ifRange) ? ifRange : null;
        RangeProbe cached = start == 0L ? route.mp4OpeningProbe : route.mp4SeekProbe;
        if (cached != null && start >= cached.start && start < cached.start + cached.bytes.length
                && (validator == null || validator.equals(cached.validator))) {
            total = cached.total;
            validator = cached.validator;
            writeMp4SeekHead(output, start, total);
            int offset = (int) (start - cached.start);
            int count = cached.bytes.length - offset;
            output.write(cached.bytes, offset, count);
            output.flush();
            next += count;
            bytesWritten[0] = count;
            Log.i(TAG, "mp4ProbeBytesServed nonzero=" + (start > 0L) + " bytes=" + count);
        }
        if (total >= 0L && next >= total) return true;
        HttpURLConnection stream = openRange(route, upstreamUrl, "bytes=" + next + "-", validator);
        try {
            stage[0] = "mp4_stream_headers";
            int status = stream.getResponseCode();
            RangeInfo range = RangeInfo.parse(stream.getHeaderField("Content-Range"));
            if (status != 206 || range == null || range.total > MAX_MEDIA_LENGTH_BYTES
                    || range.start != next || range.end != range.total - 1L
                    || (total >= 0L && range.total != total)) {
                Log.w(TAG, "mp4StreamRejected status=" + status
                        + " rangePresent=" + (range != null)
                        + " startMatches=" + (range != null && range.start == next)
                        + " totalMatches=" + (range != null && (total < 0L || range.total == total))
                        + " responseTail=" + rangeTail(stream)
                        + " responseSpan=" + rangeSpan(stream));
                if (total < 0L) return false;
                throw new IOException("MP4 stream does not match the requested range");
            }
            Log.i(TAG, "mp4StreamOpened nonzero=" + (next > 0L)
                    + " responseTail=" + rangeTail(stream) + " totalBucket=" + totalBucket(stream));
            if (total < 0L) writeMp4SeekHead(output, start, range.total);
            long prefixBytes = bytesWritten[0];
            long[] streamed = {0L};
            try (InputStream body = stream.getInputStream()) {
                try {
                    copyWithRangeResume(route, upstreamUrl, stream, body, true,
                            "bytes=" + next + "-", validator, output, streamed, stage, -1, null);
                } finally {
                    bytesWritten[0] = prefixBytes + streamed[0];
                }
            }
            output.flush();
            return true;
        } finally {
            stream.disconnect();
        }
    }

    private static void writeMp4SeekHead(OutputStream output, long start, long total)
            throws IOException {
        String head = "HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\n"
                + "Content-Range: bytes " + start + "-" + (total - 1L) + "/" + total
                + "\r\nContent-Length: " + (total - start)
                + "\r\nAccept-Ranges: bytes\r\nConnection: close\r\n"
                + "Cache-Control: no-store\r\n\r\n";
        output.write(head.getBytes(StandardCharsets.US_ASCII));
        output.flush();
    }

    private static String strongEtag(HttpURLConnection connection) {
        String etag = connection.getHeaderField("ETag");
        return etag != null && etag.startsWith("\"") && safeHeaderValue(etag) ? etag : null;
    }

    private static byte[] getRewrittenPlaylist(Route route, int assetId) throws IOException {
        String upstreamUrl = route.resolveAsset(assetId);
        if (upstreamUrl == null) throw new IOException("HLS asset route missing");
        byte[] cached = route.playlists.get(upstreamUrl);
        if (cached != null) return cached;

        for (int attempt = 1; attempt <= HLS_PLAYLIST_FETCH_ATTEMPTS; attempt++) {
            try {
                return fetchAndRewritePlaylist(route, upstreamUrl);
            } catch (UnsupportedHlsException unsupported) {
                throw unsupported;
            } catch (IOException error) {
                if (attempt >= HLS_PLAYLIST_FETCH_ATTEMPTS
                        || !isTransientPlaylistFailure(error)) throw error;
                Log.w(TAG, "playlistRetry attempt=" + (attempt + 1)
                        + " error=" + rootNetworkError(error).getClass().getSimpleName());
                try {
                    Thread.sleep(300L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("HLS playlist retry interrupted", interrupted);
                }
            }
        }
        throw new IOException("HLS playlist retry exhausted");
    }

    static boolean isTransientPlaylistFailure(IOException error) {
        if (error == null) return false;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof UnknownHostException || cause instanceof SocketTimeoutException
                    || cause instanceof ConnectException || cause instanceof NoRouteToHostException)
                return true;
            if (cause.getCause() == cause) break;
        }
        return false;
    }

    private static Throwable rootNetworkError(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current)
            current = current.getCause();
        return current;
    }

    /** Keep a failure message only when it cannot carry a host, URL, or token. */
    private static String safeFailureDetail(IOException failure) {
        String message = failure.getMessage();
        if (message == null || message.isEmpty()) return "";
        if (message.length() > 96) return "redacted";
        for (int i = 0; i < message.length(); i++) {
            char ch = message.charAt(i);
            if (ch == '/' || ch == ':' || ch == '?' || ch == '=' || ch == '@') return "redacted";
        }
        return message;
    }

    private static byte[] fetchAndRewritePlaylist(Route route, String upstreamUrl)
            throws IOException {
        return fetchAndRewritePlaylist(route, upstreamUrl, 0);
    }

    private static byte[] fetchAndRewritePlaylist(Route route, String upstreamUrl, int depth)
            throws IOException {
        String[] fetched;
        try {
            fetched = fetchPlaylistBody(route, upstreamUrl);
        } catch (IOException failure) {
            // Distinguish a dead root manifest from a variant the source only serves to its own
            // player; the two need different fixes.
            Log.i(TAG, "playlistFetchFailed depth=" + depth
                    + " root=" + (depth == 0)
                    + " reason=" + failure.getClass().getSimpleName()
                    + " detail=" + safeFailureDetail(failure));
            throw failure;
        }
        String finalUrl = fetched[0];
        String text = fetched[1];
        // A master playlist with exactly one variant only adds an indirection the official
        // player does not need. Serve the media playlist at the original route instead, which is
        // how a source that publishes a media playlist directly already behaves. Masters with
        // several variants are left alone so quality selection keeps working.
        String onlyVariant = depth == 0 ? singleVariantUri(text) : null;
        if (onlyVariant != null) {
            String variantUrl;
            try {
                variantUrl = new URL(new URL(finalUrl), onlyVariant).toString();
            } catch (Exception invalid) {
                throw new IOException("invalid HLS variant URL", invalid);
            }
            Log.i(TAG, "masterPlaylistFlattened variants=1");
            byte[] rewritten = route.playlists.get(variantUrl);
            if (rewritten == null) rewritten = fetchAndRewritePlaylist(route, variantUrl, depth + 1);
            byte[] cached = route.playlists.putIfAbsent(upstreamUrl, rewritten);
            return cached == null ? rewritten : cached;
        }
        URL base;
        try {
            base = new URL(finalUrl);
        } catch (Exception invalid) {
            throw new IOException("invalid HLS redirect URL", invalid);
        }
        byte[] rewritten = rewritePlaylist(route, base, text);
        route.playlists.putIfAbsent(upstreamUrl, rewritten);
        byte[] result = route.playlists.get(upstreamUrl);
        return result == null ? rewritten : result;
    }

    /** The single media URI of a master playlist, or {@code null} when it is not one. */
    private static String singleVariantUri(String text) {
        if (text == null || text.indexOf("#EXT-X-STREAM-INF") < 0) return null;
        String only = null;
        int variants = 0;
        for (String raw : text.split("\\r?\\n", -1)) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (++variants > 1) return null;
            only = line;
        }
        return variants == 1 ? only : null;
    }

    /** Fetch a playlist body, returning the final URL and text, with bounded referer fallbacks. */
    private static String[] fetchPlaylistBody(Route route, String upstreamUrl) throws IOException {
        // A CDN can answer 403 to the page referer it was extracted from but serve the same
        // manifest for its own origin or with no referer at all. Try those bounded fallbacks
        // before reporting the route as unplayable.
        String[] referers = playlistReferers(route, upstreamUrl);
        IOException lastRejection = null;
        for (int index = 0; index < referers.length; index++) {
            for (int attempt = 0; attempt < 2; attempt++) {
                HttpURLConnection connection =
                        (HttpURLConnection) new URL(upstreamUrl).openConnection();
                try {
                    if (!route.trackPlaylistConnection(connection))
                        throw new IOException("HLS route released");
                    connection.setConnectTimeout(15_000);
                    connection.setReadTimeout(30_000);
                    connection.setInstanceFollowRedirects(true);
                    connection.setUseCaches(false);
                    connection.setRequestMethod("GET");
                    connection.setRequestProperty("Accept-Encoding", "identity");
                    connection.setRequestProperty("Accept", "application/vnd.apple.mpegurl,*/*");
                    if (!route.userAgent.isEmpty())
                        connection.setRequestProperty("User-Agent", route.userAgent);
                    if (!referers[index].isEmpty())
                        connection.setRequestProperty("Referer", referers[index]);
                    // The site preference cookie is what makes many sources serve a manifest at
                    // all; this fetch used to be the one path that dropped it.
                    if (!route.cookie.isEmpty())
                        connection.setRequestProperty("Cookie", route.cookie);
                    int status = connection.getResponseCode();
                    if (status < 200 || status >= 300) {
                        lastRejection =
                                new IOException("HLS playlist HTTP status rejected:" + status);
                        if ((status == HttpURLConnection.HTTP_UNAUTHORIZED
                                || status == HttpURLConnection.HTTP_FORBIDDEN)
                                && index + 1 < referers.length) break;
                        if (attempt == 0) {
                            sleepQuietly(200L);
                            continue;
                        }
                        throw lastRejection;
                    }
                    URL finalUrl = connection.getURL();
                    requireSupportedHttpUrl(finalUrl.toURI());
                    byte[] body = readBounded(connection.getInputStream(), MAX_PLAYLIST_BYTES);
                    String text = new String(body, StandardCharsets.UTF_8);
                    if (text.startsWith("\ufeff")) text = text.substring(1);
                    return new String[]{finalUrl.toString(), text};
                } catch (java.net.URISyntaxException error) {
                    throw new IOException("invalid HLS redirect URL", error);
                } catch (IOException transport) {
                    if (route.playlistConnectionsClosed() || Thread.currentThread().isInterrupted())
                        throw new IOException("HLS playlist request cancelled", transport);
                    // A fresh TLS connection to the origin can be closed before any response,
                    // which a browser and a pooled client both recover from by reconnecting.
                    // One bounded retry keeps that transient failure from becoming a dead route.
                    lastRejection = transport;
                    if (attempt == 0) sleepQuietly(250L);
                } finally {
                    route.untrackPlaylistConnection(connection);
                    connection.disconnect();
                }
            }
        }
        throw lastRejection == null ? new IOException("HLS playlist retry exhausted")
                : lastRejection;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Bounded referer candidates for a manifest fetch: page, media origin, then none. */
    private static String[] playlistReferers(Route route, String upstreamUrl) {
        java.util.LinkedHashSet<String> referers = new java.util.LinkedHashSet<>();
        if (!route.referer.isEmpty()) referers.add(route.referer);
        String origin = originOfUrl(upstreamUrl);
        if (!origin.isEmpty()) referers.add(origin);
        referers.add("");
        return referers.toArray(new String[0]);
    }

    /** Scheme and authority of a URL, or {@code ""} when it cannot be parsed. */
    private static String originOfUrl(String value) {
        try {
            java.net.URI uri = new java.net.URI(value);
            if (uri.getScheme() == null || uri.getHost() == null) return "";
            StringBuilder origin = new StringBuilder(uri.getScheme()).append("://")
                    .append(uri.getHost());
            if (uri.getPort() > 0) origin.append(':').append(uri.getPort());
            return origin.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static byte[] rewritePlaylist(Route route, URL base, String text) throws IOException {
        String[] lines = text.split("\\r?\\n", -1);
        if (lines.length == 0 || !"#EXTM3U".equals(lines[0].trim()))
            throw new IOException("invalid HLS playlist signature");
        if (lines.length > 50_000) throw new IOException("HLS playlist line limit exceeded");
        StringBuilder rewritten = new StringBuilder(Math.min(text.length() + 256, 1_500_000));
        int mediaUris = 0;
        int encryptedAssets = 0;
        boolean master = false;
        double totalSeconds = 0d;
        double pendingSeconds = 0d;
        String activeKeyUri = null;
        byte[] activeKeyIv = null;
        long mediaSequence = 0L;
        long segmentIndex = 0L;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-STREAM-INF:")) master = true;
            Matcher duration = HLS_DURATION.matcher(line);
            if (duration.find()) {
                try {
                    pendingSeconds = Double.parseDouble(duration.group(1));
                    totalSeconds += pendingSeconds;
                } catch (NumberFormatException ignored) { }
            }
            boolean keyDirective = line.regionMatches(true, 0, "#EXT-X-KEY:", 0, 11)
                    || line.regionMatches(true, 0, "#EXT-X-SESSION-KEY:", 0, 19);
            if (keyDirective && !isPlayableHlsKey(line))
                throw new UnsupportedHlsException("unsupported HLS key method");
            if (line.regionMatches(true, 0, "#EXT-X-MEDIA-SEQUENCE:", 0, 22)) {
                mediaSequence = parseLeadingLong(line.substring(22), mediaSequence);
                rewritten.append(raw).append('\n');
                continue;
            }
            if (line.regionMatches(true, 0, "#EXT-X-KEY:", 0, 11)) {
                if (isNoKeyDirective(line)) {
                    activeKeyUri = null;
                    activeKeyIv = null;
                    rewritten.append(raw).append('\n');
                } else {
                    // The player this module feeds never fetches a key URI, so it cannot decrypt
                    // and fails on the first segment. Fetch the key here, decrypt the segments and
                    // hand the player plaintext, which means the directive must not survive into
                    // the rewritten playlist.
                    HlsKeyDirective directive = HlsKeyDirective.parse(line);
                    if (directive != null && directive.isAes128()) {
                        activeKeyUri = new URL(base, directive.uri).toString();
                        activeKeyIv = directive.iv;
                        encryptedAssets++;
                        route.declaresKey = true;
                    } else {
                        activeKeyUri = null;
                        activeKeyIv = null;
                        rewritten.append(rewriteUriAttributes(route, base, raw)).append('\n');
                    }
                }
                continue;
            }
            if (line.isEmpty() || line.startsWith("#")) {
                rewritten.append(rewriteUriAttributes(route, base, raw)).append('\n');
            } else {
                mediaUris++;
                int assetId = registerHlsAsset(route, base, line);
                if (activeKeyUri != null) {
                    route.assetKeyUri.put(assetId, activeKeyUri);
                    if (activeKeyIv != null) route.assetKeyIv.put(assetId, activeKeyIv);
                    route.assetKeySequence.put(assetId, mediaSequence + segmentIndex);
                }
                segmentIndex++;
                if (pendingSeconds > 0d)
                    route.noteAssetDurationMs(assetId, Math.round(pendingSeconds * 1000.0));
                pendingSeconds = 0d;
                rewritten.append(route.localAssetUrl(assetId)).append('\n');
            }
            if (rewritten.length() > MAX_PLAYLIST_BYTES * 2)
                throw new IOException("rewritten HLS playlist exceeds size limit");
        }
        Log.i(TAG, "playlistRewritten format=m3u8 master=" + master
                + " mediaUris=" + mediaUris + " encryptedAssets=" + encryptedAssets
                + " durationBucket=" + durationBucket(totalSeconds));
        logPlaylistShape(master, mediaUris, totalSeconds, lines);
        return rewritten.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Log the structural shape of a rewritten playlist so a stalled official player can be told
     * apart from a malformed manifest. Tag names and durations only: never a URI.
     */
    private static void logPlaylistShape(boolean master, int mediaUris, double totalSeconds,
                                         String[] lines) {
        int targetDuration = -1;
        int version = -1;
        int maps = 0;
        int keys = 0;
        int byteRanges = 0;
        int discontinuities = 0;
        int programs = 0;
        int independent = 0;
        double maxSegment = 0d;
        double minSegment = Double.MAX_VALUE;
        double firstSegment = -1d;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                targetDuration = parseLeadingInt(line.substring(22));
            } else if (line.startsWith("#EXT-X-VERSION:")) {
                version = parseLeadingInt(line.substring(15));
            } else if (line.startsWith("#EXT-X-MAP")) {
                maps++;
            } else if (line.startsWith("#EXT-X-KEY")) {
                keys++;
            } else if (line.startsWith("#EXT-X-BYTERANGE")) {
                byteRanges++;
            } else if (line.startsWith("#EXT-X-DISCONTINUITY")) {
                discontinuities++;
            } else if (line.startsWith("#EXT-X-PROGRAM-DATE-TIME")) {
                programs++;
            } else if (line.startsWith("#EXT-X-INDEPENDENT-SEGMENTS")) {
                independent++;
            } else if (line.startsWith("#EXTINF:")) {
                try {
                    double seconds = Double.parseDouble(
                            line.substring(8, line.indexOf(',') > 0 ? line.indexOf(',') : line.length())
                                    .trim());
                    if (firstSegment < 0d) firstSegment = seconds;
                    maxSegment = Math.max(maxSegment, seconds);
                    minSegment = Math.min(minSegment, seconds);
                } catch (RuntimeException ignored) {
                    // A malformed EXTINF is reported by the duration statistics, not here.
                }
            }
        }
        boolean endList = false;
        for (String raw : lines) {
            if (raw.trim().equals("#EXT-X-ENDLIST")) {
                endList = true;
                break;
            }
        }
        Log.i(TAG, "playlistShape master=" + master + " version=" + version
                + " targetDuration=" + targetDuration + " mediaUris=" + mediaUris
                + " endList=" + endList + " map=" + maps + " key=" + keys
                + " byteRange=" + byteRanges + " discontinuity=" + discontinuities
                + " programDateTime=" + programs + " independent=" + independent
                + " firstSegmentMs=" + Math.round(firstSegment * 1000d)
                + " minSegmentMs=" + (minSegment == Double.MAX_VALUE ? -1
                        : Math.round(minSegment * 1000d))
                + " maxSegmentMs=" + Math.round(maxSegment * 1000d)
                + " totalMs=" + Math.round(totalSeconds * 1000d));
    }

    /**
     * Report the container of the first few HLS segments a route delivers. A player that keeps
     * fetching but never decodes is usually being handed something that is not media, and the
     * container name is enough to tell without logging any payload.
     */
    private static void logSegmentContainer(int assetIndex, byte[] bytes) {
        if (assetIndex < 0 || assetIndex > 3 || bytes == null) return;
        // Only the container classification and length are recorded, never a media byte.
        Log.i(TAG, "segmentContainer assetIndex=" + assetIndex
                + " container=" + containerOf(bytes) + " bytes=" + bytes.length);
    }

    /**
     * Report which client inside the target app is pulling a route. The official IJK player and
     * the app's own preload service both reach the loopback proxy, and a route that only ever
     * sees the preloader explains a player that never advances while bytes keep flowing.
     */
    private static void logRouteClient(Route route, Map<String, String> headers) {
        String agent = headers == null ? null : headers.get("user-agent");
        String client;
        if (agent == null || agent.isEmpty()) {
            client = "none";
        } else {
            String lower = agent.toLowerCase(Locale.ROOT);
            if (lower.contains("ijk")) client = "ijk";
            else if (lower.contains("okhttp")) client = "okhttp";
            else if (lower.contains("exoplayer")) client = "exoplayer";
            else if (lower.contains("stagefright")) client = "stagefright";
            else client = "other";
        }
        if (client.equals(route.loggedClient)) return;
        route.loggedClient = client;
        // The leading product token of a client agent names the HTTP stack, not the user.
        StringBuilder product = new StringBuilder();
        if (agent != null) {
            for (int index = 0; index < agent.length() && product.length() < 24; index++) {
                char value = agent.charAt(index);
                if (value == '/' || value == '.' || value == '-' || value == '_'
                        || (value >= '0' && value <= '9')
                        || (value >= 'a' && value <= 'z') || (value >= 'A' && value <= 'Z')) {
                    product.append(value);
                } else {
                    break;
                }
            }
        }
        Log.i(TAG, "mediaProxyClient client=" + client + " product=" + product
                + " hasRange=" + (headers != null && headers.get("range") != null)
                + " format=" + route.format);
    }

    /**
     * Apply the exact source request headers a resolved route carries. Sources gate their CDNs on
     * a browser agent, a page referer, and a site preference cookie, and dropping any of them is
     * what turns a resolvable stream into a closed connection or a 403.
     */
    private static void applySourceHeaders(HttpURLConnection connection, Route route) {
        if (!route.userAgent.isEmpty())
            connection.setRequestProperty("User-Agent", route.userAgent);
        if (!route.referer.isEmpty())
            connection.setRequestProperty("Referer", route.referer);
        if (!route.cookie.isEmpty())
            connection.setRequestProperty("Cookie", route.cookie);
    }

    private static String containerOf(byte[] bytes) {
        return MediaContainerPolicy.containerOf(bytes);
    }

    /**
     * Fetch the key once per route and decrypt one segment.
     *
     * <p>A failure here is not fatal to the session: the caller propagates it as a request failure
     * for this segment only, which is exactly what the player saw before this path existed.
     */
    private static byte[] fetchAndDecryptSegment(Route route, String upstreamUrl, int assetId)
            throws IOException {
        byte[] key = hlsKeyFor(route, assetId);
        byte[] iv = hlsIvFor(route, assetId);
        // One transient socket failure used to end the whole route: the player treats a single
        // failed segment as fatal and stops, which is what the user sees as an endless
        // "buffering" state. Retry a few times before giving up on the segment.
        byte[] ciphertext = null;
        IOException lastFailure = null;
        for (int attempt = 1; attempt <= SEGMENT_FETCH_ATTEMPTS; attempt++) {
            HttpURLConnection connection = null;
            try {
                connection = openRange(route, upstreamUrl, "bytes=0-", null);
                int status = connection.getResponseCode();
                if (status != 200 && status != 206)
                    throw new IOException("encrypted segment HTTP status rejected");
                long contentLength = connection.getContentLengthLong();
                if (contentLength > MAX_PREFETCH_SEGMENT_BYTES)
                    throw new IOException("encrypted segment size limit exceeded");
                ciphertext = readBoundedBody(connection.getInputStream(),
                        (int) MAX_PREFETCH_SEGMENT_BYTES);
                lastFailure = null;
                break;
            } catch (IOException failure) {
                lastFailure = failure;
                Log.i(TAG, "segmentFetchRetry assetIndex=" + assetId + " attempt=" + attempt
                        + " error=" + failure.getClass().getSimpleName());
                if (attempt < SEGMENT_FETCH_ATTEMPTS) sleepQuietly(SEGMENT_FETCH_RETRY_MS);
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
        if (ciphertext == null)
            throw lastFailure != null ? lastFailure : new IOException("segment fetch failed");
        byte[] plain = HlsAes128.decrypt(ciphertext, key, iv);
        if (plain == null) throw new IOException("HLS segment decryption failed");
        return plain;
    }

    /** Fetch the AES-128 key for one media asset once per route, with a bounded retry. */
    private static byte[] hlsKeyFor(Route route, int assetId) throws IOException {
        String keyUri = route.assetKeyUri.get(assetId);
        if (keyUri == null) throw new IOException("HLS key route missing");
        byte[] key = route.hlsKeys.get(keyUri);
        if (key != null) return key;
        IOException lastFailure = null;
        for (int attempt = 1; attempt <= SEGMENT_FETCH_ATTEMPTS; attempt++) {
            HttpURLConnection keyConnection = null;
            try {
                keyConnection = openRange(route, keyUri, null, null);
                int keyStatus = keyConnection.getResponseCode();
                if (keyStatus != 200) throw new IOException("HLS key HTTP status rejected");
                key = readBoundedBody(keyConnection.getInputStream(), 4096);
                lastFailure = null;
                break;
            } catch (IOException failure) {
                lastFailure = failure;
                Log.i(TAG, "hlsKeyFetchRetry attempt=" + attempt
                        + " error=" + failure.getClass().getSimpleName());
                if (attempt < SEGMENT_FETCH_ATTEMPTS) sleepQuietly(SEGMENT_FETCH_RETRY_MS);
            } finally {
                if (keyConnection != null) keyConnection.disconnect();
            }
        }
        if (key == null)
            throw lastFailure != null ? lastFailure : new IOException("HLS key fetch failed");
        if (!HlsAes128.isValidKey(key)) throw new IOException("HLS key length rejected");
        route.hlsKeys.put(keyUri, key);
        Log.i(TAG, "hlsKeyFetched length=" + key.length);
        return key;
    }

    /** The IV for one media asset: the declared one, else the media sequence number. */
    private static byte[] hlsIvFor(Route route, int assetId) {
        byte[] iv = route.assetKeyIv.get(assetId);
        if (iv != null) return iv;
        Long sequence = route.assetKeySequence.get(assetId);
        return HlsAes128.ivForSequence(sequence == null ? 0L : sequence);
    }

    /**
     * Serve a decrypted segment body, honouring the requested byte range over the plaintext.
     *
     * <p>The length must come from the plaintext, not from the upstream ciphertext: PKCS7 padding
     * makes the ciphertext longer, so forwarding the upstream {@code Content-Length} would tell the
     * player to expect bytes that no longer exist.
     */
    private static long writeDecryptedBody(OutputStream output, byte[] plain, String requestRange)
            throws IOException {
        long from = 0L;
        long to = plain.length - 1L;
        boolean partial = false;
        if (requestRange != null) {
            long requestedStart = rangeStart(requestRange);
            long requestedEnd = rangeEnd(boundedRange(requestRange));
            if (requestedStart > 0L || (requestedEnd >= 0L && requestedEnd < to)) {
                from = Math.max(0L, requestedStart);
                to = requestedEnd < 0L ? to : Math.min(to, requestedEnd);
                partial = true;
            }
        }
        if (from > to) throw new IOException("decrypted segment range is empty");
        long length = to - from + 1L;
        StringBuilder head = new StringBuilder(192);
        head.append("HTTP/1.1 ").append(partial ? 206 : 200).append(' ')
                .append(partial ? "Partial Content" : "OK").append("\r\n");
        head.append("Content-Type: video/mp2t\r\n");
        head.append("Content-Length: ").append(length).append("\r\n");
        if (partial)
            head.append("Content-Range: bytes ").append(from).append('-').append(to)
                    .append('/').append(plain.length).append("\r\n");
        head.append("Accept-Ranges: bytes\r\n");
        head.append("Connection: close\r\n");
        head.append("Cache-Control: no-store\r\n\r\n");
        output.write(head.toString().getBytes(StandardCharsets.US_ASCII));
        output.write(plain, (int) from, (int) length);
        output.flush();
        return length;
    }

    private static long parseLeadingLong(String value, long fallback) {
        if (value == null) return fallback;
        String trimmed = value.trim();
        int end = 0;
        while (end < trimmed.length() && Character.isDigit(trimmed.charAt(end))) end++;
        if (end == 0) return fallback;
        try {
            return Long.parseLong(trimmed.substring(0, end));
        } catch (NumberFormatException overflow) {
            return fallback;
        }
    }

    private static int parseLeadingInt(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (RuntimeException ignored) {
            return -1;
        }
    }

    private static String durationBucket(double seconds) {
        if (seconds <= 0d) return "unknown";
        if (seconds < 5d * 60d) return "lt_5m";
        if (seconds < 30d * 60d) return "5m_30m";
        return "ge_30m";
    }

    private static String rewriteUriAttributes(Route route, URL base, String line)
            throws IOException {
        return rewriteUriAttributes(route, base, line, null);
    }

    /**
     * @param registeredAssets optional sink that receives each asset id this line registered, so
     *                         the caller can tell an AES key URI from a media segment URI
     */
    private static String rewriteUriAttributes(Route route, URL base, String line,
            java.util.List<Integer> registeredAssets) throws IOException {
        Matcher matcher = HLS_URI_ATTRIBUTE.matcher(line);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            String rawUri = matcher.group(1) == null ? matcher.group(2).trim()
                    : matcher.group(1);
            if (rawUri.isEmpty() || rawUri.indexOf('"') >= 0)
                throw new IOException("invalid HLS URI attribute");
            int assetId = registerHlsAsset(route, base, rawUri);
            if (registeredAssets != null) registeredAssets.add(assetId);
            String local = route.localAssetUrl(assetId);
            matcher.appendReplacement(result, Matcher.quoteReplacement("URI=\"" + local + "\""));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static int registerHlsAsset(Route route, URL base, String reference)
            throws IOException {
        URL resolved;
        try {
            resolved = new URL(base, reference);
        } catch (Exception error) {
            throw new IOException("invalid HLS asset URL", error);
        }
        URI uri;
        try {
            uri = resolved.toURI();
        } catch (Exception error) {
            throw new IOException("invalid HLS asset URI", error);
        }
        requireSupportedHttpUrl(uri);
        return route.registerAsset(resolved.toString());
    }

    private static void writePlaylistResponse(OutputStream output, String method, byte[] body)
            throws IOException {
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/vnd.apple.mpegurl\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Accept-Ranges: none\r\n"
                + "Connection: close\r\n"
                + "Cache-Control: no-store\r\n\r\n";
        output.write(head.getBytes(StandardCharsets.US_ASCII));
        if (!"HEAD".equals(method)) output.write(body);
        output.flush();
    }

    private static String segmentCacheKey(Route route, int assetId) {
        return route.token + "/" + assetId;
    }

    private static CachedSegment cachedSegment(Route route, int assetId) {
        return SEGMENT_CACHE.get(segmentCacheKey(route, assetId));
    }

    /** Serve a fully prefetched HLS segment; returns false for ranges outside byte zero. */
    private static boolean serveCachedSegment(String method, String requestRange,
            CachedSegment cached, String upstreamUrl, OutputStream output) throws IOException {
        if (!"GET".equals(method) && !"HEAD".equals(method)) return false;
        int total = cached.bytes.length;
        long start = 0L;
        long end = total - 1L;
        int status = 200;
        if (requestRange != null) {
            try {
                start = rangeStart(requestRange);
            } catch (IOException error) {
                return false;
            }
            if (start != 0L) return false;
            String requestedEnd = requestRange.trim().substring("bytes=".length())
                    .split("-", 2)[1];
            if (!requestedEnd.isEmpty()) {
                try {
                    end = Math.min(Long.parseLong(requestedEnd), (long) total - 1L);
                } catch (NumberFormatException error) {
                    return false;
                }
            }
            status = 206;
        }
        writeSegmentResponseHead(output, upstreamUrl, status, end, total);
        if (!"HEAD".equals(method)) output.write(cached.bytes, (int) start, (int) (end - start + 1L));
        output.flush();
        return true;
    }

    private static void writeSegmentResponseHead(OutputStream output, String upstreamUrl,
            int status, long end, int total) throws IOException {
        StringBuilder head = new StringBuilder(256);
        head.append("HTTP/1.1 ").append(status).append(' ').append(reason(status))
                .append("\r\n");
        head.append("Content-Type: ").append(segmentContentType(upstreamUrl)).append("\r\n");
        head.append("Content-Length: ").append(end + 1L).append("\r\n");
        if (status == 206)
            head.append("Content-Range: bytes 0-").append(end)
                    .append('/').append(total).append("\r\n");
        head.append("Accept-Ranges: bytes\r\n");
        head.append("Connection: close\r\n");
        head.append("Cache-Control: no-store\r\n\r\n");
        output.write(head.toString().getBytes(StandardCharsets.US_ASCII));
    }

    private static String segmentContentType(String upstreamUrl) {
        String suffix = assetSuffixForUrl(upstreamUrl);
        switch (suffix) {
            case ".ts": return "video/mp2t";
            case ".m4s": case ".mp4": return "video/mp4";
            case ".m4a": case ".aac": return "audio/aac";
            case ".mp3": return "audio/mpeg";
            case ".vtt": case ".webvtt": return "text/vtt";
            default: return "application/octet-stream";
        }
    }

    /** Prefetch the media assets that follow the one the player just consumed. */
    private static void scheduleSegmentPrefetch(Route route, int servedAssetId) {
        List<Integer> ordered = new ArrayList<>();
        for (Integer assetId : route.assets.keySet())
            if (assetId != null && assetId > servedAssetId && prefetchWindow.contains(segmentCacheKey(route, assetId)))
                ordered.add(assetId);
        Collections.sort(ordered);
        prefetchOrderedAssets(route, ordered);
    }

    private static synchronized void movePrefetchWindow(Route route, int demandedAsset) {
        List<Integer> media = new ArrayList<>(route.assetDurationMs.keySet());
        Collections.sort(media);
        Set<String> wanted = new java.util.HashSet<>();
        for (Integer asset : media) {
            if (asset < demandedAsset) continue;
            wanted.add(segmentCacheKey(route, asset));
            if (wanted.size() >= HLS_PREFETCH_AHEAD + 1) break;
        }
        prefetchWindow = Collections.unmodifiableSet(wanted);
        cancelObsoletePrefetch();
    }

    /** Keep media routes reusable, but stop speculative bytes when their owning page closes. */
    public static synchronized void suspendPrefetch(String playbackUrl) {
        Route route = routeForLoopbackUrl(playbackUrl, "m3u8");
        if (route == null) return;
        String prefix = route.token + "/";
        Set<String> wanted = new java.util.HashSet<>(prefetchWindow);
        if (wanted.removeIf(key -> key.startsWith(prefix))) {
            prefetchWindow = Collections.unmodifiableSet(wanted);
            cancelObsoletePrefetch();
        }
    }

    /** Stop a replaced item's open local HTTP readers without invalidating its reusable URL. */
    public static void suspendPlayback(String playbackUrl) {
        Route route = routeForLoopbackUrl(playbackUrl, "m3u8");
        if (route == null) route = routeForLoopbackUrl(playbackUrl, "mp4");
        if (route == null) return;
        int clients = route.clients.size();
        for (Socket client : route.clients) close(client);
        suspendPrefetch(playbackUrl);
        if (clients > 0) Log.i(TAG, "obsoletePlaybackClientsClosed count=" + clients + " format=" + route.format);
    }

    /** Debug caller receives timing/container metadata only; source URL and headers stay here. */
    public static android.os.Bundle compareCurrentHlsRange(int minimumAsset, android.os.CancellationSignal signal)
            throws IOException {
        Route chosen = null;
        for (Route route : ROUTES.values()) {
            if (!"m3u8".equals(route.format) || route.lastHlsMediaRequest < minimumAsset) continue;
            if (chosen == null || route.lastUsedAt > chosen.lastUsedAt) chosen = route;
        }
        if (chosen == null) throw new IOException("no previously requested HLS media route");
        String asset = chosen.resolveAsset(chosen.lastHlsMediaRequest);
        if (asset == null) throw new IOException("no HLS media asset");
        suspendPlayback("http://127.0.0.1:" + port + "/" + chosen.token + "/index.m3u8");
        android.os.Bundle result = new android.os.Bundle();
        result.putBoolean("ok", true);
        result.putString("host", URI.create(asset).getHost());
        result.putInt("asset_index", chosen.lastHlsMediaRequest);
        java.util.ArrayList<android.os.Bundle> samples = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            if (signal != null) signal.throwIfCanceled();
            samples.add(sampleHlsRequest(chosen, asset, (i & 1) == 1, signal));
        }
        result.putParcelableArrayList("samples", samples);
        return result;
    }

    private static android.os.Bundle sampleHlsRequest(Route route, String asset, boolean ranged,
            android.os.CancellationSignal signal) {
        android.os.Bundle result = new android.os.Bundle();
        result.putBoolean("ranged", ranged);
        HttpURLConnection connection = null;
        long started = SystemClock.elapsedRealtime(), bytes = 0L;
        byte[] prefix = new byte[1024];
        int prefixLength = 0;
        try {
            connection = openRange(route, asset, ranged ? "bytes=0-" : null, null);
            connection.setConnectTimeout(4000); connection.setReadTimeout(4000);
            result.putInt("status", connection.getResponseCode());
            result.putLong("headers_ms", SystemClock.elapsedRealtime() - started);
            result.putLong("content_length", connection.getContentLengthLong());
            byte[] buffer = new byte[8192];
            try (InputStream input = connection.getInputStream()) {
                while (bytes < 256 * 1024L && SystemClock.elapsedRealtime() - started < 8000L) {
                    if (signal != null) signal.throwIfCanceled();
                    int read = input.read(buffer, 0, (int) Math.min(buffer.length, 256 * 1024L - bytes));
                    if (read < 0) break;
                    if (bytes == 0L) result.putLong("first_byte_ms", SystemClock.elapsedRealtime() - started);
                    int count = Math.min(read, prefix.length - prefixLength);
                    System.arraycopy(buffer, 0, prefix, prefixLength, count); prefixLength += count;
                    bytes += read;
                }
            }
        } catch (Exception failure) {
            result.putString("error", failure.getClass().getSimpleName());
        } finally {
            if (connection != null) connection.disconnect();
        }
        result.putLong("bytes", bytes);
        result.putLong("elapsed_ms", SystemClock.elapsedRealtime() - started);
        result.putString("container", containerOf(java.util.Arrays.copyOf(prefix, prefixLength)));
        return result;
    }

    private static void cancelObsoletePrefetch() {
        int queued = 0, active = 0;
        for (Runnable job : PREFETCH.getQueue().toArray(new Runnable[0])) {
            if (!(job instanceof SegmentPrefetchTask)) continue;
            SegmentPrefetchTask task = (SegmentPrefetchTask) job;
            if (!prefetchWindow.contains(task.key) && PREFETCH.remove(task)) {
                SEGMENT_PREFETCH_IN_FLIGHT.remove(task.key);
                queued++;
            }
        }
        for (Map.Entry<String, HttpURLConnection> entry : SEGMENT_PREFETCH_CONNECTIONS.entrySet()) {
            if (prefetchWindow.contains(entry.getKey()) || !SEGMENT_PREFETCH_SUPERSEDED.add(entry.getKey()))
                continue;
            HlsSegmentTransfer transfer = SEGMENT_TRANSFERS.get(entry.getKey());
            if (transfer != null) transfer.finish();
            // Android disconnect can wait for a blocked read: never do it on the foreground
            // request worker, otherwise the request at the new seek position waits too.
            PREFETCH_CANCELLATIONS.execute(entry.getValue()::disconnect);
            active++;
        }
        if (queued > 0 || active > 0) Log.i(TAG, "prefetchWindowMoved queuedCancelled="
                + queued + " activeCancelled=" + active + " retained=" + prefetchWindow.size());
    }

    private static void prefetchOrderedAssets(Route route, List<Integer> ordered) {
        if (ordered.isEmpty()) return;
        int ahead = usesSerialPrefetch(route, ordered.get(0)) ? 1 : HLS_PREFETCH_AHEAD;
        for (int index = 0; index < ordered.size() && index < ahead; index++)
            prefetchSegment(route, ordered.get(index));
    }

    private static boolean usesSerialPrefetch(Route route, int assetId) {
        String asset = route.resolveAsset(assetId);
        // On the same tablet UID, two concurrent downloads from this CDN took longer
        // than downloading both in sequence.
        return asset != null && "vip.ffzy-play9.com".equalsIgnoreCase(URI.create(asset).getHost());
    }

    private static void prefetchSegment(Route route, int assetId) {
        String key = segmentCacheKey(route, assetId);
        // Do not gate this on "is the player fetching anything right now". The player requests its
        // segments back to back, so that test blocks the look-ahead almost permanently and no buffer
        // can ever build. Contention is handled where it actually matters: a foreground miss
        // pre-empts exactly its own segment, and the prefetch pool has its own two threads.
        if (!prefetchWindow.contains(key) || SEGMENT_CACHE.containsKey(key) || SEGMENT_PREFETCH_FAILED.contains(key)
                || SEGMENT_PLAYBACK_IN_FLIGHT.contains(key)
                || !SEGMENT_PREFETCH_IN_FLIGHT.add(key)) return;
        try {
            PREFETCH.execute(new SegmentPrefetchTask(route, assetId, key));
        } catch (RuntimeException rejected) {
            SEGMENT_PREFETCH_IN_FLIGHT.remove(key);
            if (SEGMENT_PREFETCH_REJECTION_LOGGED.add(key))
                Log.w(TAG, "segmentPrefetchRejected assetIndex=" + assetId
                        + " queueSize=" + PREFETCH.getQueue().size()
                        + " activeThreads=" + PREFETCH.getActiveCount()
                        + " error=" + rejected.getClass().getSimpleName());
        }
    }

    private static final class SegmentPrefetchTask implements Runnable {
        final Route route;
        final int assetId;
        final String key;
        final long enqueued = System.nanoTime();
        SegmentPrefetchTask(Route route, int assetId, String key) {
            this.route = route;
            this.assetId = assetId;
            this.key = key;
        }
        @Override public void run() {
            try {
                if (prefetchWindow.contains(key)) fetchSegmentIntoCache(route, assetId, key, enqueued);
            } finally {
                SEGMENT_PREFETCH_IN_FLIGHT.remove(key);
            }
            if (prefetchWindow.contains(key) && assetId < route.lastHlsMediaRequest + 2
                    && cachedSegment(route, assetId) != null && usesSerialPrefetch(route, assetId))
                scheduleSegmentPrefetch(route, assetId);
        }
    }

    private static void fetchSegmentIntoCache(Route route, int assetId, String key,
                                              long enqueuedAtNanos) {
        long fetchStartedAtNanos = System.nanoTime();
        String upstreamUrl = route.resolveAsset(assetId);
        if (upstreamUrl == null || ROUTES.get(route.token) != route) return;
        HttpURLConnection connection = null;
        HlsSegmentTransfer transfer = null;
        try {
            if (!prefetchWindow.contains(key) || SEGMENT_PREFETCH_SUPERSEDED.contains(key)) {
                Log.i(TAG, "segmentPrefetchSuperseded assetIndex=" + assetId
                        + " reason=preempted beforeConnect=true");
                return;
            }
            connection = (HttpURLConnection) new URL(upstreamUrl).openConnection();
            connection.setConnectTimeout(15_000);
            connection.setReadTimeout(30_000);
            connection.setInstanceFollowRedirects(true);
            connection.setUseCaches(false);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept-Encoding", "identity");
            connection.setRequestProperty("Accept", "*/*");
            // Match the player's own ranged request. Observed upstreams answer the plain GET with a
            // tiny placeholder body while the ranged request returns the real segment.
            connection.setRequestProperty("Range", "bytes=0-");
            applySourceHeaders(connection, route);
            SEGMENT_PREFETCH_CONNECTIONS.put(key, connection);
            if (!route.isEncryptedAsset(assetId) && "video/mp2t".equals(segmentContentType(upstreamUrl))) {
                transfer = new HlsSegmentTransfer();
                SEGMENT_TRANSFERS.put(key, transfer);
            }
            if (ROUTES.get(route.token) != route) return;
            // Only this exact segment can pre-empt this exact fetch. A route-wide "the player is
            // fetching something right now" test aborts nearly every speculative fetch, because the
            // player asks for its segments back to back - which is why the look-ahead never built.
            if (!prefetchWindow.contains(key) || SEGMENT_PREFETCH_SUPERSEDED.contains(key)
                    || SEGMENT_PLAYBACK_IN_FLIGHT.contains(key)) {
                SEGMENT_PREFETCH_SUPERSEDED.add(key);
                Log.i(TAG, "segmentPrefetchSuperseded assetIndex=" + assetId
                        + " reason=preempted");
                return;
            }
            SegmentTimings timings = new SegmentTimings();
            int status = connection.getResponseCode();
            timings.receivedHeaders(connection);
            if (!SegmentPrefetchPolicy.isAcceptableStatus(status))
                throw new IOException("segment prefetch HTTP status rejected");
            long contentLength = connection.getContentLengthLong();
            if (contentLength > MAX_PREFETCH_SEGMENT_BYTES)
                throw new IOException("segment prefetch size limit exceeded");
            // A speculative fetch is a real transfer the player waits on when its own request adopts it, so it
            // counts toward the rate the buffering badge is told.
            byte[] bytes;
            route.beginActiveTransfer();
            try {
                InputStream input = new CountingInputStream(connection.getInputStream(), route);
                RangeInfo range = RangeInfo.parse(connection.getHeaderField("Content-Range"));
                boolean completeRange = status == 200 || (range != null && range.start == 0L
                        && range.length() == contentLength && range.total == contentLength);
                if (transfer != null && contentLength >= 1024 && completeRange) {
                    transfer.expect((int) contentLength);
                    copyWithRangeResume(route, upstreamUrl, connection, input, true, "bytes=0-",
                            null, transfer, new long[1], new String[1], assetId, timings);
                    bytes = transfer.completeBody();
                    if (assetId <= MAX_LOGGED_ROUTE_REQUESTS)
                        timings.log("prefetch", assetId,
                                elapsedMillis(enqueuedAtNanos, fetchStartedAtNanos), 0L, bytes.length);
                } else {
                    if (transfer != null) transfer.finish();
                    bytes = readBounded(input, (int) MAX_PREFETCH_SEGMENT_BYTES);
                }
            } finally {
                route.endActiveTransfer();
            }
            if (contentLength >= 0 && bytes.length != contentLength)
                throw new IOException("segment prefetch truncated");
            if (route.isEncryptedAsset(assetId)) {
                // Cache the plaintext, never the ciphertext: the player is handed a playlist with
                // no key directive, so a cached ciphertext entry would be served as raw media.
                byte[] plain = HlsAes128.decrypt(bytes, hlsKeyFor(route, assetId),
                        hlsIvFor(route, assetId));
                if (plain == null) throw new IOException("segment prefetch decryption failed");
                bytes = plain;
            }
            logSegmentContainer(assetId, bytes);
            if (!SegmentPrefetchPolicy.isCacheable(bytes.length)) {
                // A poisoned cache entry is worse than a miss: the player would read this body as
                // the segment and fail instead of re-fetching the real media.
                SEGMENT_PREFETCH_FAILED.add(key);
                Log.i(TAG, "segmentPrefetchRejected assetIndex=" + assetId
                        + " container=" + containerOf(bytes) + " bytes=" + bytes.length);
                return;
            }
            if (!cacheSegment(route, key, bytes)) return;
            Log.i(TAG, "segmentPrefetched assetIndex=" + assetId + " bytes=" + bytes.length
                    + " queueWaitMs=" + elapsedMillis(enqueuedAtNanos, fetchStartedAtNanos)
                    + " fetchMs=" + elapsedMillis(fetchStartedAtNanos)
                    + " totalMs=" + elapsedMillis(enqueuedAtNanos));
        } catch (Throwable error) {
            // Classify honestly. Testing the route-wide playback flag here (the previous
            // behaviour) reported every real network failure as a supersede: one measured run showed
            // 414 supersedes against 33 completed prefetches, and because a superseded segment is
            // never added to SEGMENT_PREFETCH_FAILED the dead segment was retried forever and the
            // pool never got ahead of the player. Only this exact segment being pre-empted counts.
            if (!prefetchWindow.contains(key) || SEGMENT_PREFETCH_SUPERSEDED.contains(key)) {
                Log.i(TAG, "segmentPrefetchSuperseded assetIndex=" + assetId
                        + " reason=preempted error="
                        + error.getClass().getSimpleName());
            } else {
                SEGMENT_PREFETCH_FAILED.add(key);
                Log.i(TAG, "segmentPrefetchFailed assetIndex=" + assetId
                        + " error=" + error.getClass().getSimpleName()
                        + " queueWaitMs=" + elapsedMillis(enqueuedAtNanos, fetchStartedAtNanos)
                        + " fetchMs=" + elapsedMillis(fetchStartedAtNanos)
                        + " totalMs=" + elapsedMillis(enqueuedAtNanos));
            }
        } finally {
            if (transfer != null) {
                transfer.finish();
                SEGMENT_TRANSFERS.remove(key, transfer);
            }
            if (connection != null) SEGMENT_PREFETCH_CONNECTIONS.remove(key, connection);
            SEGMENT_PREFETCH_SUPERSEDED.remove(key);
            if (ROUTES.get(route.token) != route) SEGMENT_PREFETCH_FAILED.remove(key);
            if (connection != null) connection.disconnect();
        }
    }

    /**
     * Wait, bounded, for a speculative fetch of this exact segment to land in the cache.
     *
     * <p>The player asking for a segment that is already being prefetched is the common case, not
     * the exception, so the useful move is to hand it the bytes that are already arriving rather
     * than disconnect and pay for them twice. Returns {@code null} when there was nothing to adopt,
     * which tells the caller to take the segment over itself.
     */
    private static CachedSegment adoptInFlightPrefetch(Route route, int assetId, String key) {
        if (!SEGMENT_PREFETCH_IN_FLIGHT.contains(key)) return null;
        long waitStartedNanos = System.nanoTime();
        long deadlineNanos = waitStartedNanos + TimeUnit.MILLISECONDS.toNanos(PREFETCH_ADOPT_WAIT_MS);
        while (System.nanoTime() < deadlineNanos) {
            CachedSegment cached = cachedSegment(route, assetId);
            if (cached != null) {
                Log.i(TAG, "segmentPrefetchAdopted assetIndex=" + assetId
                        + " waitedMs=" + elapsedMillis(waitStartedNanos) + " outcome=served");
                return cached;
            }
            if (!SEGMENT_PREFETCH_IN_FLIGHT.contains(key)) {
                // The fetch finished. Re-read once to cover the publish-then-clear ordering.
                cached = cachedSegment(route, assetId);
                if (cached != null)
                    Log.i(TAG, "segmentPrefetchAdopted assetIndex=" + assetId
                            + " waitedMs=" + elapsedMillis(waitStartedNanos)
                            + " outcome=finished");
                return cached;
            }
            // sleepQuietly leaves the interrupt flag set, so polling again would spin hot for the
            // rest of the window. Give up the adoption and let the caller take the segment over.
            if (Thread.currentThread().isInterrupted()) break;
            sleepQuietly(PREFETCH_ADOPT_POLL_MS);
        }
        Log.i(TAG, "segmentPrefetchAdoptExpired assetIndex=" + assetId
                + " waitedMs=" + elapsedMillis(waitStartedNanos));
        return null;
    }

    /**
     * Pre-empt only the speculative fetch of the exact segment the player is now asking for.
     *
     * <p>This used to cancel <em>every</em> in-flight prefetch on the route. Measured on
     * 2026-10-27 that destroyed the look-ahead precisely when it was needed: one playback run
     * logged 141 yields against 128 supersedes and only 9 prefetches that ever completed, so the
     * player stayed one segment ahead of the network no matter how deep the look-ahead was set.
     * The player misses segment N, so the proxy threw away N+1..N+8 as well, and the next miss
     * repeated it. Cancelling just N still gives the foreground request the upstream connection it
     * needs, and leaves the buffer to fill.
     */
    private static void cancelSegmentPrefetchForPlayback(Route route, int assetId, String key) {
        // Mark it superseded only when a speculative fetch of it is genuinely in flight; otherwise
        // the marker would accumulate one entry per foreground miss and a later real failure on the
        // same segment would be misreported as a supersede.
        boolean inFlight = SEGMENT_PREFETCH_IN_FLIGHT.contains(key);
        if (inFlight) SEGMENT_PREFETCH_SUPERSEDED.add(key);
        HttpURLConnection exactConnection = SEGMENT_PREFETCH_CONNECTIONS.get(key);
        if (exactConnection != null) exactConnection.disconnect();
        Log.i(TAG, "segmentPrefetchYieldedToPlayback assetIndex=" + assetId
                + " connectionOpen=" + (exactConnection != null));
    }

    private static boolean cacheSegment(Route route, String key, byte[] bytes) {
        synchronized (SEGMENT_CACHE) {
            if (ROUTES.get(route.token) != route) return false;
            SEGMENT_CACHE.put(key, new CachedSegment(bytes));
            long totalBytes = 0L;
            for (CachedSegment entry : SEGMENT_CACHE.values()) totalBytes += entry.bytes.length;
            java.util.Iterator<Map.Entry<String, CachedSegment>> entries =
                    SEGMENT_CACHE.entrySet().iterator();
            while ((SEGMENT_CACHE.size() > MAX_CACHED_SEGMENTS
                    || totalBytes > MAX_SEGMENT_CACHE_BYTES) && entries.hasNext()) {
                Map.Entry<String, CachedSegment> eldest = entries.next();
                if (eldest.getKey().equals(key) && SEGMENT_CACHE.size() == 1) break;
                totalBytes -= eldest.getValue().bytes.length;
                entries.remove();
            }
            return true;
        }
    }

    private static long elapsedMillis(long startedAtNanos) {
        return Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000L);
    }

    private static long elapsedMillis(long startedAtNanos, long finishedAtNanos) {
        return Math.max(0L, (finishedAtNanos - startedAtNanos) / 1_000_000L);
    }

    private static void pruneSegmentCache(String routeToken) {
        String prefix = routeToken + "/";
        synchronized (SEGMENT_CACHE) {
            SEGMENT_CACHE.keySet().removeIf(key -> key.startsWith(prefix));
        }
        SEGMENT_PREFETCH_FAILED.removeIf(key -> key.startsWith(prefix));
        SEGMENT_PREFETCH_REJECTION_LOGGED.removeIf(key -> key.startsWith(prefix));
    }

    private static byte[] readBounded(InputStream input, int limit) throws IOException {
        try (InputStream body = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = body.read(buffer)) != -1) {
                if (output.size() + read > limit)
                    throw new IOException("HLS playlist response exceeds size limit");
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    private static void requireSupportedHttpUrl(URI uri) throws IOException {
        String scheme = uri.getScheme();
        if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                || uri.getHost() == null || uri.getHost().isEmpty())
            throw new IOException("unsupported upstream URL");
    }

    private static void copyHeader(HttpURLConnection connection, StringBuilder target,
                                   String name) {
        String value = connection.getHeaderField(name);
        if (value == null || !safeHeaderValue(value)) return;
        target.append(name).append(": ").append(value).append("\r\n");
    }

    private static boolean safeHeaderValue(String value) {
        if (value == null) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == 0) return false;
        }
        return true;
    }

    private static String rangeMode(String value) {
        if (value == null || value.trim().isEmpty()) return "none";
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (normalized.matches("bytes=0-[0-9]+")) return "zero_bounded";
        if (normalized.matches("bytes=0-")) return "zero_open";
        if (normalized.matches("bytes=[1-9][0-9]*-[0-9]*")) return "nonzero";
        return "other";
    }

    private static String rangeSpan(HttpURLConnection connection) {
        RangeInfo range = RangeInfo.parse(connection.getHeaderField("Content-Range"));
        return range == null ? "unknown" : lengthBucket(range.length());
    }

    private static String rangeTail(HttpURLConnection connection) {
        RangeInfo range = RangeInfo.parse(connection.getHeaderField("Content-Range"));
        if (range == null) return "unknown";
        return range.end + 1L >= range.total ? "file_end" : "more_after_range";
    }

    private static String totalBucket(HttpURLConnection connection) {
        RangeInfo range = RangeInfo.parse(connection.getHeaderField("Content-Range"));
        return range == null ? "unknown" : lengthBucket(range.total);
    }

    private static String lengthBucket(long bytes) {
        if (bytes < 0) return "unknown";
        if (bytes < 256L * 1024L) return "lt_256k";
        if (bytes < 2L * 1024L * 1024L) return "256k_2m";
        if (bytes < 16L * 1024L * 1024L) return "2m_16m";
        if (bytes < 128L * 1024L * 1024L) return "16m_128m";
        return "ge_128m";
    }

    private static Map<String, String> readHeaders(InputStream input) throws IOException {
        Map<String, String> headers = new ConcurrentHashMap<>();
        int total = 0;
        while (true) {
            String line = readLine(input, MAX_LINE_BYTES);
            if (line == null) return null;
            total += line.length() + 2;
            if (total > MAX_HEADER_BYTES) return null;
            if (line.isEmpty()) return headers;
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            if (safeHeaderValue(value)) headers.put(name, value);
        }
    }

    private static String readLine(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int previous = -1;
        while (line.size() <= limit) {
            int current = input.read();
            if (current < 0) return line.size() == 0 ? null
                    : new String(line.toByteArray(), StandardCharsets.US_ASCII);
            if (previous == '\r' && current == '\n') {
                byte[] bytes = line.toByteArray();
                int size = bytes.length > 0 && bytes[bytes.length - 1] == '\r'
                        ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, size, StandardCharsets.US_ASCII);
            }
            line.write(current);
            previous = current;
        }
        throw new IOException("request line exceeds limit");
    }

    /** Counts bytes as they arrive from upstream, so an in-flight transfer can report its own rate. */
    private static final class CountingInputStream extends java.io.FilterInputStream {
        private final Route route;

        CountingInputStream(java.io.InputStream delegate, Route route) {
            super(delegate);
            this.route = route;
        }

        @Override
        public int read() throws java.io.IOException {
            int value = in.read();
            if (value >= 0) route.noteActiveBytes(1L);
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws java.io.IOException {
            int count = in.read(buffer, offset, length);
            if (count > 0) route.noteActiveBytes(count);
            return count;
        }
    }

    /** Counts body bytes as they reach the player, so an in-flight transfer can report its own rate. */
    private static final class CountingOutputStream extends java.io.FilterOutputStream {
        private final Route route;

        CountingOutputStream(java.io.OutputStream delegate, Route route) {
            super(delegate);
            this.route = route;
        }

        @Override
        public void write(int oneByte) throws java.io.IOException {
            out.write(oneByte);
            route.noteActiveBytes(1L);
        }

        @Override
        public void write(byte[] buffer, int offset, int length) throws java.io.IOException {
            out.write(buffer, offset, length);
            route.noteActiveBytes(length);
            paceThrottledBytes(length);
        }
    }

    private static long copyWithRangeResume(Route route, String upstreamUrl,
            HttpURLConnection initial, InputStream initialBody, boolean preserveOpenRange,
            String requestedRange,
            String ifRange, OutputStream output, long[] bytesWritten, String[] stage,
            int assetIndex, SegmentTimings timings)
            throws IOException {
        long copied = 0L;
        int resumes = 0;
        long progressAt = SystemClock.elapsedRealtime();
        long progressBytes = 0L;
        RangeInfo range = RangeInfo.parse(initial.getHeaderField("Content-Range"));
        long expectedLength = range == null ? -1L : range.length();
        long initialRangeStart = range == null ? 0L : range.start;
        long expectedRangeEnd = range == null ? -1L : range.end;
        long expectedRangeTotal = range == null ? -1L : range.total;
        HttpURLConnection current = initial;
        InputStream body = initialBody;
        byte[] buffer = new byte[COPY_BUFFER_BYTES];
        try {
            while (true) {
                if (expectedLength >= 0 && copied >= expectedLength) return copied;
                int read;
                stage[0] = "upstream_body_read";
                try {
                    long reading = timings == null ? 0L : System.nanoTime();
                    read = body.read(buffer);
                    if (timings != null) timings.read(reading, read);
                    if (read > 0 && copied == 0) {
                        byte[] head = new byte[Math.min(read, 16)];
                        System.arraycopy(buffer, 0, head, 0, head.length);
                        logSegmentContainer(assetIndex, head);
                    }
                } catch (IOException readFailure) {
                    if (range == null || resumes >= MAX_RANGE_RESUMES
                            || copied >= expectedLength) throw readFailure;
                    long nextStart = initialRangeStart + copied;
                    if (nextStart > expectedRangeEnd) throw readFailure;
                    HttpURLConnection resumed = openRange(route, upstreamUrl,
                            resumeRange(nextStart, expectedRangeEnd, preserveOpenRange), ifRange);
                    int resumedStatus;
                    try {
                        resumedStatus = resumed.getResponseCode();
                        RangeInfo resumedRange = RangeInfo.parse(
                                resumed.getHeaderField("Content-Range"));
                        if (resumedStatus != 206 || resumedRange == null
                                || resumedRange.start != nextStart
                                || resumedRange.total != expectedRangeTotal
                                || (preserveOpenRange
                                    ? resumedRange.end != expectedRangeTotal - 1L
                                    : resumedRange.end != expectedRangeEnd)) {
                            resumed.disconnect();
                            throw new IOException("upstream range resume mismatch");
                        }
                        InputStream resumedBody = resumed.getInputStream();
                        current.disconnect();
                        current = resumed;
                        body = resumedBody;
                        resumes++;
                        Log.i(TAG, "rangeResumeAccepted count=" + resumes
                                + " format=" + route.format);
                        continue;
                    } catch (IOException resumeFailure) {
                        resumed.disconnect();
                        throw resumeFailure;
                    }
                }
                if (read < 0) {
                    if (range != null && copied < expectedLength) {
                        IOException shortBody = new IOException("upstream range ended early");
                        if (resumes >= MAX_RANGE_RESUMES) throw shortBody;
                        long nextStart = initialRangeStart + copied;
                        if (nextStart > expectedRangeEnd) throw shortBody;
                        HttpURLConnection resumed = openRange(route, upstreamUrl,
                                resumeRange(nextStart, expectedRangeEnd, preserveOpenRange),
                                ifRange);
                        try {
                            int resumedStatus = resumed.getResponseCode();
                            RangeInfo resumedRange = RangeInfo.parse(
                                    resumed.getHeaderField("Content-Range"));
                            if (resumedStatus != 206 || resumedRange == null
                                    || resumedRange.start != nextStart
                                    || resumedRange.total != expectedRangeTotal
                                    || (preserveOpenRange
                                        ? resumedRange.end != expectedRangeTotal - 1L
                                        : resumedRange.end != expectedRangeEnd)) {
                                throw new IOException("upstream range resume mismatch");
                            }
                            InputStream resumedBody = resumed.getInputStream();
                            current.disconnect();
                            current = resumed;
                            body = resumedBody;
                            resumes++;
                            Log.i(TAG, "rangeResumeAccepted count=" + resumes
                                    + " format=" + route.format);
                            continue;
                        } catch (IOException resumeFailure) {
                            resumed.disconnect();
                            throw resumeFailure;
                        }
                    }
                    return copied;
                }
                stage[0] = "client_body_write";
                long writing = timings == null ? 0L : System.nanoTime();
                if ("m3u8".equals(route.format) && copied + read > MAX_PREFETCH_SEGMENT_BYTES)
                    throw new IOException("HLS asset exceeds size limit");
                output.write(buffer, 0, read);
                output.flush();
                if (timings != null) timings.writing += System.nanoTime() - writing;
                copied += read;
                bytesWritten[0] = copied;
                long now = SystemClock.elapsedRealtime();
                if ("mp4".equals(route.format) && now - progressAt >= 10_000L) {
                    Log.i(TAG, "mp4StreamProgress bytes=" + copied + " windowBytes="
                            + (copied - progressBytes) + " windowMs=" + (now - progressAt));
                    progressAt = now;
                    progressBytes = copied;
                }
            }
        } finally {
            try { body.close(); } catch (IOException ignored) { }
            if (current != initial) current.disconnect();
        }
    }

    private static final class SegmentTimings {
        final long started = System.nanoTime();
        long headers;
        long first;
        long reading;
        long longestRead;
        long writing;
        String protocol;

        void receivedHeaders(HttpURLConnection connection) {
            headers = System.nanoTime();
            String selected = connection.getHeaderField("X-Android-Selected-Protocol");
            protocol = "h2".equals(selected) ? "h2"
                    : "http/1.1".equals(selected) ? "http1" : "unknown";
        }

        void read(long startedAt, int bytes) {
            long now = System.nanoTime();
            long duration = now - startedAt;
            reading += duration;
            longestRead = Math.max(longestRead, duration);
            if (first == 0L && bytes > 0) first = now;
        }

        void log(String path, int assetId, long queueMs, long beforeOriginMs, long bytes) {
            Log.i(TAG, "hlsSegmentTiming path=" + path + " assetIndex=" + assetId
                    + " queueMs=" + queueMs + " beforeOriginMs=" + beforeOriginMs
                    + " protocol=" + protocol + " headersMs=" + elapsedMillis(started, headers)
                    + " firstBodyMs=" + (first == 0L ? -1L : elapsedMillis(started, first))
                    + " readMs=" + TimeUnit.NANOSECONDS.toMillis(reading)
                    + " maxReadMs=" + TimeUnit.NANOSECONDS.toMillis(longestRead)
                    + " writeMs=" + TimeUnit.NANOSECONDS.toMillis(writing)
                    + " totalMs=" + elapsedMillis(started) + " bytes=" + bytes);
        }
    }

    private static String resumeRange(long start, long end, boolean preserveOpenRange) {
        return preserveOpenRange ? "bytes=" + start + "-" : "bytes=" + start + "-" + end;
    }

    private static HttpURLConnection openRange(Route route, String upstreamUrl, String range,
                                                String ifRange) throws IOException {
        HttpURLConnection connection = (HttpURLConnection)
                new URL(upstreamUrl).openConnection();
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(30_000);
        connection.setInstanceFollowRedirects(true);
        connection.setUseCaches(false);
        connection.setRequestMethod("GET");
        connection.setRequestProperty("Accept-Encoding", "identity");
        connection.setRequestProperty("Accept", "*/*");
        applySourceHeaders(connection, route);
        connection.setRequestProperty("Range", range);
        if (ifRange != null && safeHeaderValue(ifRange))
            connection.setRequestProperty("If-Range", ifRange);
        return connection;
    }

    static RouteTarget parseRouteTarget(String requestTarget) {
        if (requestTarget == null || !requestTarget.startsWith("/")
                || requestTarget.indexOf('?') >= 0 || requestTarget.indexOf('#') >= 0) return null;
        int slash = requestTarget.indexOf('/', 1);
        if (slash <= 1) return null;
        String token = requestTarget.substring(1, slash);
        if (token.length() != 32) return null;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return null;
        }
        String assetPath = requestTarget.substring(slash);
        if ("/media.mp4".equals(assetPath))
            return new RouteTarget(token, -1, false);
        if ("/index.m3u8".equals(assetPath))
            return new RouteTarget(token, 0, true);
        if (assetPath.startsWith("/r/")) {
            Matcher asset = HLS_ASSET_PATH.matcher(assetPath.substring(3));
            if (!asset.matches()) return null;
            try {
                int assetId = Integer.parseInt(asset.group(1));
                String suffix = asset.group(2) == null ? "" : asset.group(2);
                if (assetId >= 0) return new RouteTarget(token, assetId, false, suffix);
            } catch (NumberFormatException ignored) { }
        }
        return null;
    }

    static String assetSuffixForUrl(String value) {
        if (value == null) return "";
        try {
            String path = new URL(value).getPath();
            if (path == null) return "";
            int slash = path.lastIndexOf('/');
            int dot = path.lastIndexOf('.');
            if (dot <= slash || dot == path.length() - 1) return "";
            String suffix = path.substring(dot).toLowerCase(Locale.ROOT);
            switch (suffix) {
                case ".ts": case ".m3u8": case ".m3u": case ".m4s":
                case ".mp4": case ".m4a": case ".aac": case ".mp3":
                case ".vtt": case ".webvtt": case ".ac3": case ".ec3":
                case ".cmfv": case ".cmfa":
                    return suffix;
                default:
                    return "";
            }
        } catch (Exception ignored) {
            return "";
        }
    }

    private static void pruneRoutes() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Route> entry : ROUTES.entrySet()) {
            if (now - entry.getValue().lastUsedAt > ROUTE_TTL_MS
                    && ROUTES.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().closeTorrentMedia();
                pruneSegmentCache(entry.getKey());
            }
        }
    }

    private static void serveTorrentMedia(Route route, String method,
            String range, OutputStream output) throws IOException {
        TorrentFileMedia media = route.torrentMedia;
        long start = 0;
        long end = media.size - 1;
        if (range != null) {
            try {
                if (range.matches("(?i)bytes=-[0-9]+")) {
                    long suffix = Long.parseLong(range.substring(7));
                    if (suffix == 0) throw new IllegalArgumentException();
                    start = Math.max(0, media.size - suffix);
                } else {
                    if (!MediaRangePolicy.isWellFormed(range)) throw new IllegalArgumentException();
                    start = MediaRangePolicy.rangeStart(range);
                    if (!MediaRangePolicy.isOpenEndedRange(range))
                        end = Math.min(end, MediaRangePolicy.rangeEnd(range));
                }
                if (start > end) throw new IllegalArgumentException();
            } catch (IOException | IllegalArgumentException invalid) {
                String response = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */"
                        + media.size + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                output.write(response.getBytes(StandardCharsets.US_ASCII));
                output.flush();
                return;
            }
        }
        if ("GET".equals(method)) {
            try {
                media.await(start);
            } catch (IOException unavailable) {
                writeError(output, 503, "Service Unavailable");
                return;
            }
        }
        long length = end - start + 1;
        String status = range == null ? "200 OK" : "206 Partial Content";
        String contentRange = range == null ? "" : "Content-Range: bytes " + start + "-" + end
                + "/" + media.size + "\r\n";
        String response = "HTTP/1.1 " + status + "\r\nAccept-Ranges: bytes\r\nContent-Type: "
                + media.mimeType + "\r\n"
                + contentRange + "Content-Length: " + length + "\r\nConnection: close\r\n\r\n";
        output.write(response.getBytes(StandardCharsets.US_ASCII));
        output.flush();
        if ("GET".equals(method)) {
            media.copy(start, length, output, route::touch);
            output.flush();
        }
    }

    /**
     * Map an internal failure to a fixed, content-free reason code.
     *
     * <p>Exception messages from socket layers can embed a host name, so only the module's own
     * literal reasons are reported; everything else collapses to {@code other}.
     */
    private static String safeReason(Throwable error) {
        if (error == null) return "none";
        String message = error.getMessage();
        if (message == null) return "none";
        switch (message) {
            case "HLS playlist HTTP status rejected:401": return "playlist_http_401";
            case "HLS playlist HTTP status rejected:403": return "playlist_http_403";
            case "HLS playlist HTTP status rejected:404": return "playlist_http_404";
            case "HLS playlist HTTP status rejected:405": return "playlist_http_405";
            case "HLS playlist HTTP status rejected:410": return "playlist_http_410";
            case "HLS playlist HTTP status rejected:429": return "playlist_http_429";
            case "HLS playlist HTTP status rejected:500": return "playlist_http_500";
            case "HLS playlist HTTP status rejected:502": return "playlist_http_502";
            case "HLS playlist HTTP status rejected:503": return "playlist_http_503";
            case "HLS playlist HTTP status rejected:504": return "playlist_http_504";
            case "HLS playlist retry exhausted": return "playlist_retry_exhausted";
            case "HLS playlist retry interrupted": return "playlist_retry_interrupted";
            case "invalid HLS playlist signature": return "playlist_signature";
            case "HLS playlist line limit exceeded": return "playlist_line_limit";
            case "HLS playlist response exceeds size limit": return "playlist_too_large";
            case "rewritten HLS playlist exceeds size limit": return "playlist_rewrite_too_large";
            case "invalid HLS redirect URL": return "playlist_redirect_invalid";
            case "invalid HLS asset URI": return "asset_uri_invalid";
            case "invalid HLS asset URL": return "asset_url_invalid";
            case "invalid HLS segment URI": return "segment_uri_invalid";
            case "invalid HLS URI attribute": return "uri_attribute_invalid";
            case "HLS asset limit exceeded": return "asset_limit";
            case "HLS asset route missing": return "asset_route_missing";
            case "complete HLS asset exceeds size limit": return "asset_too_large";
            case "segment prefetch HTTP status rejected": return "prefetch_http_status";
            case "segment prefetch size limit exceeded": return "prefetch_too_large";
            case "segment prefetch truncated": return "prefetch_truncated";
            case "upstream ignored a media range request": return "range_ignored";
            case "upstream returned a mismatched media range": return "range_mismatch";
            case "invalid upstream media URI": return "upstream_uri_invalid";
            case "unsupported upstream URL": return "upstream_url_unsupported";
            case "source authorization denied": return "authorization_denied";
            default:
                if (message.startsWith("HLS playlist HTTP status rejected"))
                    return "playlist_http_other";
                return "other";
        }
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 206: return "Partial Content";
            case 301: return "Moved Permanently";
            case 302: return "Found";
            case 304: return "Not Modified";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 416: return "Range Not Satisfiable";
            case 429: return "Too Many Requests";
            case 500: return "Internal Server Error";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            case 504: return "Gateway Timeout";
            default: return status >= 200 && status < 300 ? "OK" : "Upstream Error";
        }
    }

    private static void writeError(OutputStream output, int status, String reason)
            throws IOException {
        byte[] body = new byte[0];
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Length: 0\r\nConnection: close\r\n\r\n";
        output.write(head.getBytes(StandardCharsets.US_ASCII));
        output.flush();
    }

    private static void close(Socket socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }

    private static final class Route {
        volatile RangeProbe mp4OpeningProbe;
        volatile RangeProbe mp4SeekProbe;
        final String token;
        volatile boolean offlineDownload;
        final String upstreamUrl;
        final String userAgent;
        final String referer;
        final String cookie;
        final long createdAt;
        volatile long lastUsedAt;
        volatile int lastHlsMediaRequest;
        final String format;
        TorrentFileMedia torrentMedia;
        final AtomicInteger requests = new AtomicInteger();
        final Set<Socket> clients = ConcurrentHashMap.newKeySet();
        final AtomicInteger nextAssetId = new AtomicInteger(1);
        final Map<Integer, String> assets = new ConcurrentHashMap<>();
        final Map<String, Integer> assetIds = new ConcurrentHashMap<>();
        final Map<String, byte[]> playlists = new ConcurrentHashMap<>();
        private final java.util.Set<HttpURLConnection> playlistConnections = new java.util.HashSet<>();
        private boolean playlistConnectionsCancelled;
        volatile String loggedClient = "";
        /** Set while the first-segment probe walks a playlist that declares an HLS key. */
        volatile boolean declaresKey;
        /** Asset ids that came from an {@code #EXT-X-KEY} URI rather than a media segment. */
        final java.util.Set<Integer> keyAssets = java.util.concurrent.ConcurrentHashMap.newKeySet();
        /** Media asset id -> upstream key URI, present only for AES-128 encrypted assets. */
        final java.util.Map<Integer, String> assetKeyUri = new java.util.concurrent.ConcurrentHashMap<>();
        /** Media asset id -> explicit IV, absent when the media sequence number supplies it. */
        final java.util.Map<Integer, byte[]> assetKeyIv = new java.util.concurrent.ConcurrentHashMap<>();
        /** Media asset id -> media sequence number, used to derive the IV when none is declared. */
        final java.util.Map<Integer, Long> assetKeySequence = new java.util.concurrent.ConcurrentHashMap<>();
        /** Upstream key URI -> 16-byte key, fetched once per route. */
        final java.util.Map<String, byte[]> hlsKeys = new java.util.concurrent.ConcurrentHashMap<>();
        /** Media duration of each registered playlist asset, keyed by asset id. */
        final java.util.Map<Integer, Long> assetDurationMs =
                new java.util.concurrent.ConcurrentHashMap<>();
        /** Asset ids whose media bytes were fully delivered to the official player. */
        final java.util.Set<Integer> deliveredAssets =
                java.util.concurrent.ConcurrentHashMap.newKeySet();
        /** Cumulative media duration actually handed to the official player. */
        /**
         * Bytes handed to the player, used to tell it the real throughput it is getting.
         *
         * <p>The rate is measured against a retained history rather than against the previous poll: the player
         * asks for a burst of segments, then goes quiet while it plays them back, so a poll-to-poll delta reads
         * zero for most of a well-buffered route even though the delivery that just happened was fast. Keeping the
         * last second of delivery samples means the reader sees the rate of the traffic that actually occurred.
         */
        final java.util.concurrent.atomic.AtomicLong deliveredBytes = new java.util.concurrent.atomic.AtomicLong();
        /**
         * The transfer in flight right now. A segment slower than the sampling window would otherwise read as
         * zero for its whole duration, because nothing is recorded until it completes - and that is exactly the
         * stall the buffering badge is explaining.
         */
        private volatile long activeTransferStartMs;
        private volatile long activeTransferBytes;
        private volatile boolean activeTransferRunning;
        private int activeTransfers;
        private final long[] speedSampleAtMs = new long[16];
        private final long[] speedSampleBytes = new long[16];
        private int speedSampleCursor;

        /** Overlapping transfers on one route share a single window, so they cannot blank each other out. */
        synchronized void beginActiveTransfer() {
            if (activeTransfers++ == 0) {
                activeTransferBytes = 0L;
                activeTransferStartMs = System.currentTimeMillis();
            }
            activeTransferRunning = true;
        }

        synchronized void noteActiveBytes(long count) {
            if (count > 0L && activeTransferRunning) activeTransferBytes += count;
        }

        synchronized void endActiveTransfer() {
            if (activeTransfers > 0 && --activeTransfers == 0) activeTransferRunning = false;
        }

        /** Records one transfer together with how long it took, so a single burst is measurable on its own. */
        void noteDelivery(long bytes, long elapsedMs) {
            if (bytes <= 0L) return;
            long now = System.currentTimeMillis();
            long total = deliveredBytes.addAndGet(bytes);
            synchronized (speedSampleAtMs) {
                if (elapsedMs >= MIN_MEASURABLE_TRANSFER_MS) {
                    appendSample(now - elapsedMs, total - bytes);
                }
                appendSample(now, total);
            }
        }

        private void appendSample(long at, long total) {
            int previous = (speedSampleCursor + speedSampleAtMs.length - 1) % speedSampleAtMs.length;
            if (speedSampleAtMs[previous] != 0L && at - speedSampleAtMs[previous] < 250L) {
                speedSampleBytes[previous] = total;
                return;
            }
            speedSampleAtMs[speedSampleCursor] = at;
            speedSampleBytes[speedSampleCursor] = total;
            speedSampleCursor = (speedSampleCursor + 1) % speedSampleAtMs.length;
        }

        void noteBytesDelivered(long bytes) {
            if (bytes <= 0) return;
            long total = deliveredBytes.addAndGet(bytes);
            long now = System.currentTimeMillis();
            appendSample(now, total);
        }

        /** The sample recorded immediately before {@code index} in time order. */
        private int previousSample(int index) {
            int best = -1;
            for (int candidate = 0; candidate < speedSampleAtMs.length; candidate++) {
                if (candidate == index || speedSampleAtMs[candidate] == 0L) continue;
                if (speedSampleAtMs[candidate] >= speedSampleAtMs[index]) continue;
                if (best < 0 || speedSampleAtMs[candidate] > speedSampleAtMs[best]) best = candidate;
            }
            return best;
        }

        long deliveredBytesPerSecond() {
            long now = System.currentTimeMillis();
            synchronized (speedSampleAtMs) {
                int newest = -1;
                int oldestInWindow = -1;
                for (int index = 0; index < speedSampleAtMs.length; index++) {
                    long at = speedSampleAtMs[index];
                    if (at == 0L) continue;
                    if (newest < 0 || at > speedSampleAtMs[newest]) newest = index;
                    if (now - at > SPEED_WINDOW_MS) continue;
                    if (oldestInWindow < 0 || at < speedSampleAtMs[oldestInWindow]) oldestInWindow = index;
                }
                // Nothing has moved bytes for longer than the window: the honest answer is zero.
                if (newest < 0 || now - speedSampleAtMs[newest] > SPEED_WINDOW_MS) return 0L;
                int from = oldestInWindow;
                if (from < 0 || from == newest) {
                    // A single transfer slower than the window leaves only its end point inside it. Its start point
                    // is still the honest baseline for that transfer, and dropping it would report 0KB/s during
                    // exactly the slow segment the badge is meant to explain.
                    from = previousSample(newest);
                    if (from < 0 || now - speedSampleAtMs[from] > MAX_TRANSFER_AGE_MS) return 0L;
                }
                long elapsed = speedSampleAtMs[newest] - speedSampleAtMs[from];
                if (elapsed < 100L) return 0L;
                long delta = speedSampleBytes[newest] - speedSampleBytes[from];
                return delta <= 0L ? 0L : delta * 1000L / elapsed;
            }
        }

        final java.util.concurrent.atomic.AtomicLong deliveredMediaMs =
                new java.util.concurrent.atomic.AtomicLong();

        Route(String token, String upstreamUrl, String userAgent, String referer, String cookie,
              long createdAt, String format) throws IOException {
            this.token = token;
            this.upstreamUrl = upstreamUrl;
            this.userAgent = userAgent;
            this.referer = referer;
            this.cookie = cookie;
            this.createdAt = createdAt;
            this.lastUsedAt = createdAt;
            this.format = format;
        }

        boolean expired() {
            return System.currentTimeMillis() - lastUsedAt > ROUTE_TTL_MS;
        }

        void touch() {
            lastUsedAt = System.currentTimeMillis();
        }

        void closeTorrentMedia() {
            if (torrentMedia != null) torrentMedia.close();
        }

        synchronized boolean trackPlaylistConnection(HttpURLConnection connection) {
            if (playlistConnectionsCancelled) return false;
            playlistConnections.add(connection);
            return true;
        }

        synchronized void untrackPlaylistConnection(HttpURLConnection connection) {
            playlistConnections.remove(connection);
        }

        synchronized boolean playlistConnectionsClosed() { return playlistConnectionsCancelled; }

        void cancelPlaylistConnections() {
            java.util.ArrayList<HttpURLConnection> active;
            synchronized (this) {
                playlistConnectionsCancelled = true;
                active = new java.util.ArrayList<>(playlistConnections);
                playlistConnections.clear();
            }
            for (HttpURLConnection connection : active) connection.disconnect();
        }

        void putAsset(int assetId, String url) {
            assets.put(assetId, url);
            assetIds.put(url, assetId);
        }

        synchronized int registerAsset(String url) throws IOException {
            Integer previous = assetIds.get(url);
            if (previous != null) return previous;
            if (assets.size() >= MAX_HLS_ASSETS)
                throw new IOException("HLS asset limit exceeded");
            int assetId = nextAssetId.getAndIncrement();
            assets.put(assetId, url);
            assetIds.put(url, assetId);
            return assetId;
        }

        /** Remember how much media a playlist asset contributes, from its own EXTINF. */
        void noteAssetDurationMs(int assetId, long durationMs) {
            if (assetId < 0 || durationMs <= 0L) return;
            assetDurationMs.put(assetId, durationMs);
        }

        /** Count an asset as buffered exactly once, when its bytes reached the player. */
        void noteAssetDelivered(int assetId) {
            Long duration = assetDurationMs.get(assetId);
            if (duration == null || duration <= 0L) {
                if (DELIVERY_COUNTED.getAndIncrement() < 3)
                    Log.i(TAG, "assetDeliveryWithoutDuration assetIndex=" + assetId
                            + " knownDurations=" + assetDurationMs.size());
                return;
            }
            if (!deliveredAssets.add(assetId)) return;
            long total = deliveredMediaMs.addAndGet(duration);
            if (DELIVERY_COUNTED.getAndIncrement() < 3)
                Log.i(TAG, "assetDelivered assetIndex=" + assetId + " durationMs=" + duration
                        + " bufferedMs=" + total + " knownDurations=" + assetDurationMs.size());
        }

        String resolveAsset(int assetId) {
            if ("mp4".equals(format) && assetId == -1) return upstreamUrl;
            return assets.get(assetId);
        }

        boolean isKeyAsset(int assetId) {
            return keyAssets.contains(assetId);
        }

        /** True when this media asset must be decrypted before it is served. */
        boolean isEncryptedAsset(int assetId) {
            return assetKeyUri.containsKey(assetId);
        }

        boolean isPlaylistAsset(int assetId) {
            String url = resolveAsset(assetId);
            if (url == null) return false;
            try {
                String path = new URL(url).getPath().toLowerCase(Locale.ROOT);
                return path.endsWith(".m3u8") || path.endsWith(".m3u");
            } catch (Exception ignored) {
                return false;
            }
        }

        boolean hasExpectedSuffix(int assetId, String suffix) {
            String url = assets.get(assetId);
            return url != null && assetSuffixForUrl(url).equals(suffix == null ? "" : suffix);
        }

        String localAssetUrl(int assetId) {
            return "http://127.0.0.1:" + port + "/" + token + "/r/" + assetId
                    + assetSuffixForUrl(assets.get(assetId));
        }
    }

    static final class RouteTarget {
        final String token;
        final int assetId;
        final boolean rootPlaylist;
        final String suffix;

        RouteTarget(String token, int assetId, boolean rootPlaylist) {
            this(token, assetId, rootPlaylist, "");
        }

        RouteTarget(String token, int assetId, boolean rootPlaylist, String suffix) {
            this.token = token;
            this.assetId = assetId;
            this.rootPlaylist = rootPlaylist;
            this.suffix = suffix;
        }
    }

    private static final class UnsupportedHlsException extends IOException {
        UnsupportedHlsException(String message) { super(message); }
    }

    private static final class CachedSegment {
        final byte[] bytes;

        CachedSegment(byte[] bytes) {
            this.bytes = bytes;
        }
    }

    private static final class RangeInfo {
        final long start;
        final long end;
        final long total;

        RangeInfo(long start, long end, long total) {
            this.start = start;
            this.end = end;
            this.total = total;
        }

        long length() { return end - start + 1L; }

        static RangeInfo parse(String value) {
            if (value == null) return null;
            java.util.regex.Matcher matcher = CONTENT_RANGE.matcher(value.trim());
            if (!matcher.matches()) return null;
            try {
                long start = Long.parseLong(matcher.group(1));
                long end = Long.parseLong(matcher.group(2));
                long total = Long.parseLong(matcher.group(3));
                return start >= 0 && end >= start && total > end
                        ? new RangeInfo(start, end, total) : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
    }

    private static final class RangeProbe {
        final byte[] bytes;
        final long total;
        final long start;
        final String validator;

        RangeProbe(byte[] bytes, long total) {
            this(bytes, total, 0L, null);
        }

        RangeProbe(byte[] bytes, long total, long start, String validator) {
            this.bytes = bytes;
            this.total = total;
            this.start = start;
            this.validator = validator;
        }
    }

    public static final class Mp4ProbeResult {
        public final String videoCodec;
        public final long totalBytes;
        public final long durationMs;

        private Mp4ProbeResult(String videoCodec, long totalBytes, long durationMs) {
            this.videoCodec = videoCodec == null ? "unknown" : videoCodec;
            this.totalBytes = totalBytes;
            this.durationMs = Math.max(0L, durationMs);
        }

        private static Mp4ProbeResult unknown() {
            return new Mp4ProbeResult("unknown", 0L, 0L);
        }
    }
}
