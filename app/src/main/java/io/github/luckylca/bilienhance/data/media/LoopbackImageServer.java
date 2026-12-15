package io.github.luckylca.bilienhance.data.media;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Loopback HTTP server that fetches third-party catalog images in the isolated {@code :catalog}
 * process and serves them to the Bilibili process over {@code 127.0.0.1}.
 *
 * <p>The server owns a single route table shared by every image policy (review avatars and
 * catalog covers). Each route is an opaque 32-hex token; the upstream URL never leaves this
 * process. Requests are single-flight per route so a client that retries (the Bilibili image
 * loader does) cannot start parallel upstream downloads or serialize on a lock while a socket
 * read is in progress. Failures are answered with a real HTTP status instead of a bare socket
 * close, which is what previously caused unbounded client retry storms.
 *
 * <p>Every image records a bounded diagnostic state (see {@link #diagnostics()}); the state is
 * content-free and never contains a URL.
 */
public final class LoopbackImageServer {
    private static final String TAG = "BiliCacheFixImageServer";

    private static final long ROUTE_TTL_MS = TimeUnit.MINUTES.toMillis(30);
    private static final int MAX_ROUTES = 256;
    private static final int MAX_LINE_BYTES = 8 * 1024;
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final int MAX_DIAGNOSTIC_ENTRIES = 200;
    private static final long FAILURE_COOLDOWN_MS = TimeUnit.SECONDS.toMillis(15);
    private static final long FETCH_WAIT_SECONDS = 25L;

    private static final Map<String, Route> ROUTES = new ConcurrentHashMap<>();
    private static final Map<String, String> ROUTES_BY_URL = new ConcurrentHashMap<>();
    private static final Deque<DiagnosticEntry> DIAGNOSTICS = new ArrayDeque<>();
    private static final Map<String, Integer> STATE_COUNTS = new ConcurrentHashMap<>();

    private static final ThreadPoolExecutor REQUESTS = new ThreadPoolExecutor(
            2, 6, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32), runnable -> {
                Thread thread = new Thread(runnable, "bcf-image-proxy");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    private static final ThreadPoolExecutor FETCHES = new ThreadPoolExecutor(
            2, 6, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32), runnable -> {
                Thread thread = new Thread(runnable, "bcf-image-fetch");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    private static volatile ServerSocket serverSocket;
    private static volatile int port;

    private LoopbackImageServer() {}

    /** Image source policy: which upstream URLs are accepted and how they are requested. */
    public interface Policy {
        /** Short, content-free label used in diagnostics, for example {@code cover}. */
        String kind();

        boolean isAllowedUrl(String url);

        /** Optional Referer sent upstream; hotlink-protected sites require it. */
        String refererFor(String url);

        String userAgent();

        int maxBytes();

        int maxRedirects();
    }

    /** Diagnostic states for one image route, in the order a failure can occur. */
    public enum State {
        SERVED,
        SERVED_FROM_CACHE,
        ROUTE_NOT_FOUND,
        ROUTE_CREATE_FAILED,
        UPSTREAM_CONNECT_FAILED,
        UPSTREAM_HTTP_ERROR,
        UNSUPPORTED_CONTENT_TYPE,
        TOO_LARGE,
        EMPTY_BODY,
        CLIENT_ABORTED
    }

    /** Register an upstream image URL and return its opaque loopback URL. */
    public static String register(String upstreamUrl, Policy policy) throws IOException {
        return register(upstreamUrl, policy, null);
    }

    /**
     * Register an upstream image URL and return its opaque loopback URL.
     *
     * @param refererOverride page URL to send as {@code Referer}; hotlink-protected hosts accept
     *                        the page that embedded the image even when the image host differs.
     */
    public static String register(String upstreamUrl, Policy policy, String refererOverride)
            throws IOException {
        return register(upstreamUrl, policy, refererOverride, "");
    }

    /**
     * @param label content-free origin label (a source id such as {@code wedm}) used in
     *              diagnostics so a failing image can be attributed without logging its URL.
     */
    public static String register(String upstreamUrl, Policy policy, String refererOverride,
                                  String label) throws IOException {
        if (policy == null) throw new IOException("image policy missing");
        if (upstreamUrl == null || upstreamUrl.isEmpty() || upstreamUrl.length() > 2048) {
            record(policy.kind(), "", State.ROUTE_CREATE_FAILED, 0, "", 0, 0, "url_invalid");
            throw new IOException("image URL invalid");
        }
        if (!policy.isAllowedUrl(upstreamUrl)) {
            record(policy.kind(), "", State.ROUTE_CREATE_FAILED, 0, "", 0, 0, "url_rejected");
            throw new IOException("image URL rejected by policy");
        }
        prune();
        String routeKey = policy.kind() + '\u0000' + upstreamUrl;
        String existingToken = ROUTES_BY_URL.get(routeKey);
        Route existing = existingToken == null ? null : ROUTES.get(existingToken);
        if (existing != null && !existing.expired()) {
            return localUrl(existing.token, existing.kind);
        }
        if (ROUTES.size() >= MAX_ROUTES) evictOldest();
        ensureServer();
        String token = UUID.randomUUID().toString().replace("-", "");
        Route route = new Route(token, upstreamUrl, policy, refererOverride, label,
                System.currentTimeMillis());
        ROUTES.put(token, route);
        ROUTES_BY_URL.put(routeKey, token);
        return localUrl(token, policy.kind());
    }

    /** True only for the opaque URL shape emitted by this server. */
    public static boolean isLoopbackUrl(String value) {
        if (value == null || value.length() > 256) return false;
        try {
            URI uri = URI.create(value);
            return "http".equalsIgnoreCase(uri.getScheme())
                    && "127.0.0.1".equals(uri.getHost())
                    && uri.getPort() > 0 && uri.getUserInfo() == null
                    && uri.getQuery() == null && uri.getFragment() == null
                    && uri.getPath().matches("/[0-9a-f]{32}/(avatar|cover)");
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    /** True when the value is a loopback URL of the given kind. */
    public static boolean isLoopbackUrl(String value, String kind) {
        return isLoopbackUrl(value) && value != null && value.endsWith("/" + kind);
    }

    /** Drop a route once the owning UI is gone so the table does not accumulate stale images. */
    public static void release(String loopbackUrl) {
        if (!isLoopbackUrl(loopbackUrl)) return;
        String token = tokenFromPath(URI.create(loopbackUrl).getPath());
        Route route = token == null ? null : ROUTES.get(token);
        if (route != null) remove(route);
    }

    /** Content-free diagnostic snapshot, newest last. */
    public static synchronized List<String> diagnostics() {
        List<String> lines = new ArrayList<>(DIAGNOSTICS.size() + STATE_COUNTS.size() + 1);
        lines.add("server=" + (serverSocket == null || serverSocket.isClosed() ? "stopped" : "running")
                + " routes=" + ROUTES.size() + " port=" + port);
        for (Map.Entry<String, Integer> entry : STATE_COUNTS.entrySet()) {
            lines.add("count state=" + entry.getKey() + " value=" + entry.getValue());
        }
        for (DiagnosticEntry entry : DIAGNOSTICS) lines.add(entry.describe());
        return lines;
    }

    private static void record(Route route, State state, int status, String mime,
                               int bytes, long elapsedMs, String detail) {
        record(route == null ? "unknown" : route.kind, route == null ? null : route.token,
                route == null ? "" : route.label, state, status, mime, bytes, elapsedMs, detail);
    }

    private static void record(String kind, String token, State state, int status, String mime,
                               int bytes, long elapsedMs, String detail) {
        record(kind, token, "", state, status, mime, bytes, elapsedMs, detail);
    }

    private static void record(String kind, String token, String label, State state, int status,
                               String mime, int bytes, long elapsedMs, String detail) {
        STATE_COUNTS.merge(state.name(), 1, Integer::sum);
        String line = "kind=" + kind + (label.isEmpty() ? "" : " label=" + label)
                + " token=" + shortToken(token) + " state=" + state.name()
                + " status=" + status + " mime=" + (mime == null ? "" : mime)
                + " bytes=" + bytes + " ms=" + elapsedMs
                + (detail == null || detail.isEmpty() ? "" : " detail=" + detail);
        synchronized (LoopbackImageServer.class) {
            DIAGNOSTICS.addLast(new DiagnosticEntry(line));
            while (DIAGNOSTICS.size() > MAX_DIAGNOSTIC_ENTRIES) DIAGNOSTICS.removeFirst();
        }
        // Warnings only for real transport/format problems; success stays at debug level.
        if (state == State.SERVED || state == State.SERVED_FROM_CACHE) {
            Log.d(TAG, line);
        } else {
            Log.w(TAG, line);
        }
    }

    private static String shortToken(String token) {
        if (token == null || token.isEmpty()) return "-";
        return token.length() <= 8 ? token : token.substring(0, 8);
    }

    private static String localUrl(String token, String kind) {
        return "http://127.0.0.1:" + port + "/" + token + "/" + kind;
    }

    private static synchronized void ensureServer() throws IOException {
        if (serverSocket != null && !serverSocket.isClosed()) return;
        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16);
        serverSocket = server;
        port = server.getLocalPort();
        Thread acceptor = new Thread(() -> acceptLoop(server), "bcf-image-accept");
        acceptor.setDaemon(true);
        acceptor.start();
        Log.i(TAG, "serverStarted bind=loopback routes=" + ROUTES.size());
    }

    private static void acceptLoop(ServerSocket server) {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                socket.setSoTimeout(10_000);
                socket.setTcpNoDelay(true);
                try {
                    REQUESTS.execute(() -> handle(socket));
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

    private static void handle(Socket socket) {
        Route route = null;
        String method = "GET";
        try (Socket client = socket;
             InputStream input = new BufferedInputStream(client.getInputStream());
             OutputStream output = new BufferedOutputStream(client.getOutputStream())) {
            String line = readLine(input, MAX_LINE_BYTES);
            if (line == null) return;
            String[] request = line.split(" ", 3);
            if (request.length != 3 || !("GET".equals(request[0]) || "HEAD".equals(request[0]))) {
                writeStatus(output, 405, "Method Not Allowed", "text/plain", null);
                return;
            }
            method = request[0];
            String path = request[1];
            int headerBytes = 0;
            while ((line = readLine(input, MAX_LINE_BYTES)) != null && !line.isEmpty()) {
                headerBytes += line.length() + 2;
                if (headerBytes > MAX_HEADER_BYTES) {
                    writeStatus(output, 431, "Request Header Fields Too Large", "text/plain", null);
                    return;
                }
            }
            String token = ArtworkPathPolicy.token(path);
            String kind = ArtworkPathPolicy.kind(path);
            int suffixLength = ArtworkPathPolicy.suffixLength(path);
            if (suffixLength > 0) {
                // The native image loader rewrites an artwork URL through its CDN thumbnail
                // strategy before fetching it, which appends a transform suffix such as
                // "@172w_97h_1c.webp". The route is still identified by the token and kind, so
                // tolerate the suffix instead of answering 404 for a URL we handed out ourselves.
                Log.i(TAG, "imagePathSuffix length=" + suffixLength);
            }
            route = token == null ? null : ROUTES.get(token);
            if (route == null || route.expired() || kind == null || !kind.equals(route.kind)) {
                if (route != null && route.expired()) remove(route);
                record(route == null ? "unknown" : route.kind, token, State.ROUTE_NOT_FOUND,
                        404, "", 0, 0, "route_missing_or_expired");
                writeStatus(output, 404, "Not Found", "text/plain", null);
                return;
            }
            Image image = route.image();
            if (image == null) {
                // The route already recorded its precise failure state; answer with a real status
                // and no-store so the client stops re-requesting immediately.
                writeStatus(output, route.lastStatus == 0 ? 502 : route.lastStatus,
                        route.lastReason.isEmpty() ? "Bad Gateway" : route.lastReason,
                        "text/plain", null);
                return;
            }
            writeImage(output, method, image);
        } catch (IOException error) {
            // A client that closes early (image loader cancellation) is expected, not a failure.
            record(route == null ? "unknown" : route.kind, route == null ? null : route.token,
                    State.CLIENT_ABORTED, 0, "", 0, 0, error.getClass().getSimpleName());
        } catch (Throwable error) {
            Log.w(TAG, "requestFailed error=" + error.getClass().getSimpleName());
        }
    }

    private static String tokenFromPath(String path) {
        return ArtworkPathPolicy.token(path);
    }

    private static void writeImage(OutputStream output, String method, Image image)
            throws IOException {
        String head = "HTTP/1.1 200 OK\r\nContent-Type: " + image.mime
                + "\r\nContent-Length: " + image.body.length
                + "\r\nCache-Control: private, max-age=600"
                + "\r\nX-Content-Type-Options: nosniff"
                + "\r\nConnection: close\r\n\r\n";
        output.write(head.getBytes(StandardCharsets.US_ASCII));
        if (!"HEAD".equals(method)) output.write(image.body);
        output.flush();
    }

    private static void writeStatus(OutputStream output, int status, String reason, String mime,
                                    byte[] body) throws IOException {
        int length = body == null ? 0 : body.length;
        String head = "HTTP/1.1 " + status + " " + reason
                + "\r\nContent-Type: " + mime
                + "\r\nContent-Length: " + length
                + "\r\nCache-Control: no-store"
                + "\r\nConnection: close\r\n\r\n";
        output.write(head.getBytes(StandardCharsets.US_ASCII));
        if (length > 0) output.write(body);
        output.flush();
    }

    private static String readLine(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int value;
        while ((value = input.read()) != -1) {
            if (value == '\n') break;
            if (value != '\r') output.write(value);
            if (output.size() > limit) throw new IOException("image request line too large");
        }
        if (value == -1 && output.size() == 0) return null;
        return output.toString("US-ASCII");
    }

    private static synchronized void prune() {
        long now = System.currentTimeMillis();
        for (Route route : ROUTES.values()) {
            if (now - route.createdAt > ROUTE_TTL_MS) remove(route);
        }
    }

    private static synchronized void evictOldest() {
        Route oldest = null;
        for (Route route : ROUTES.values()) {
            if (oldest == null || route.createdAt < oldest.createdAt) oldest = route;
        }
        if (oldest != null) remove(oldest);
    }

    private static synchronized void remove(Route route) {
        ROUTES.remove(route.token, route);
        ROUTES_BY_URL.remove(route.policy.kind() + '\u0000' + route.upstreamUrl, route.token);
    }

    private static void close(Socket socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }

    /** Decode a bounded body, preferring the declared image type but sniffing magic bytes. */
    private static String resolveMime(String declared, byte[] body) {
        String sniffed = sniffMime(body);
        String normalized = declared == null ? "" : declared.split(";", 2)[0].trim()
                .toLowerCase(Locale.ROOT);
        if (sniffed != null) {
            // Trust the bytes over a wrong or generic Content-Type (many CDNs send
            // application/octet-stream or text/plain for real images).
            return sniffed;
        }
        if (normalized.startsWith("image/") && !"image/svg+xml".equals(normalized)) {
            return normalized;
        }
        return null;
    }

    private static String sniffMime(byte[] body) {
        if (body.length >= 3 && (body[0] & 0xff) == 0xff && (body[1] & 0xff) == 0xd8
                && (body[2] & 0xff) == 0xff) return "image/jpeg";
        if (body.length >= 8 && (body[0] & 0xff) == 0x89 && body[1] == 'P' && body[2] == 'N'
                && body[3] == 'G') return "image/png";
        if (body.length >= 6 && body[0] == 'G' && body[1] == 'I' && body[2] == 'F')
            return "image/gif";
        if (body.length >= 12 && body[0] == 'R' && body[1] == 'I' && body[2] == 'F'
                && body[3] == 'F' && body[8] == 'W' && body[9] == 'E'
                && body[10] == 'B' && body[11] == 'P') return "image/webp";
        if (body.length >= 12 && body[4] == 'f' && body[5] == 't' && body[6] == 'y'
                && body[7] == 'p') return "image/avif";
        if (body.length >= 2 && body[0] == 'B' && body[1] == 'M') return "image/bmp";
        return null;
    }

    private static byte[] readBounded(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(limit, 32 * 1024));
        byte[] buffer = new byte[16 * 1024];
        while (output.size() <= limit) {
            int read = input.read(buffer, 0, Math.min(buffer.length, limit + 1 - output.size()));
            if (read < 0) break;
            output.write(buffer, 0, read);
            if (output.size() > limit) throw new TooLargeException();
        }
        return output.toByteArray();
    }

    private static final class TooLargeException extends IOException {}

    private static final class DiagnosticEntry {
        final String line;

        DiagnosticEntry(String line) {
            this.line = line;
        }

        String describe() {
            return line;
        }
    }

    private static final class Image {
        final String mime;
        final byte[] body;

        Image(String mime, byte[] body) {
            this.mime = mime;
            this.body = body;
        }
    }

    private static final class Route {
        final String token;
        final String upstreamUrl;
        final Policy policy;
        final String refererOverride;
        final String label;
        final String kind;
        final long createdAt;
        private volatile Image cached;
        private volatile FutureTask<Image> inFlight;
        private volatile long failedAt;
        private volatile int lastStatus;
        private volatile String lastReason = "";

        Route(String token, String upstreamUrl, Policy policy, String refererOverride,
              String label, long createdAt) {
            this.token = token;
            this.upstreamUrl = upstreamUrl;
            this.policy = policy;
            this.refererOverride = refererOverride == null ? "" : refererOverride;
            this.label = label == null ? "" : label;
            this.kind = policy.kind();
            this.createdAt = createdAt;
        }

        boolean expired() {
            return System.currentTimeMillis() - createdAt > ROUTE_TTL_MS;
        }

        Image image() throws IOException {
            Image ready = cached;
            if (ready != null) return ready;
            if (System.currentTimeMillis() - failedAt < FAILURE_COOLDOWN_MS) {
                // Serve the cached failure instead of hammering a broken upstream again.
                return null;
            }
            FutureTask<Image> task;
            synchronized (this) {
                ready = cached;
                if (ready != null) return ready;
                if (inFlight == null) {
                    inFlight = new FutureTask<>(this::fetch);
                    try {
                        FETCHES.execute(inFlight);
                    } catch (RuntimeException rejected) {
                        inFlight = null;
                        lastStatus = 503;
                        lastReason = "Busy";
                        record(this, State.UPSTREAM_CONNECT_FAILED, 503, "", 0, 0,
                                "fetch_rejected");
                        return null;
                    }
                }
                task = inFlight;
            }
            try {
                return task.get(FETCH_WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException timeout) {
                synchronized (this) { inFlight = null; }
                lastStatus = 504;
                lastReason = "Gateway Timeout";
                record(this, State.UPSTREAM_CONNECT_FAILED, 504, "", 0, 0, "fetch_timeout");
                return null;
            } catch (ExecutionException failure) {
                synchronized (this) { inFlight = null; }
                return null; // fetch() recorded the precise state
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                synchronized (this) { inFlight = null; }
                return null;
            }
        }

        private Image fetch() {
            long started = System.currentTimeMillis();
            URL current;
            try {
                current = new URL(upstreamUrl);
            } catch (Exception error) {
                fail(State.ROUTE_CREATE_FAILED, 0, "", 0, started, "url_unparseable");
                return null;
            }
            int redirects = Math.max(0, policy.maxRedirects());
            // Some source CDNs answer 403 to an unexpected Referer but serve the same image when
            // the referer is the image origin, or when no referer is sent at all. Try the
            // configured referer first, then those bounded fallbacks, and stop at the first 200.
            java.util.ArrayList<String> referers = new java.util.ArrayList<>();
            String primaryReferer = refererOverride.isEmpty()
                    ? policy.refererFor(upstreamUrl) : refererOverride;
            if (primaryReferer != null && !primaryReferer.isEmpty()) referers.add(primaryReferer);
            String ownOrigin = originOf(upstreamUrl);
            if (!ownOrigin.isEmpty() && !referers.contains(ownOrigin)) referers.add(ownOrigin);
            referers.add("");
            int refererIndex = 0;
            for (int attempt = 0; attempt <= redirects + referers.size(); attempt++) {
                if (!policy.isAllowedUrl(current.toString())) {
                    fail(State.ROUTE_CREATE_FAILED, 0, "", 0, started, "redirect_rejected");
                    return null;
                }
                HttpURLConnection connection = null;
                try {
                    connection = (HttpURLConnection) current.openConnection();
                    connection.setConnectTimeout(8_000);
                    connection.setReadTimeout(12_000);
                    connection.setInstanceFollowRedirects(false);
                    connection.setUseCaches(false);
                    connection.setRequestMethod("GET");
                    connection.setRequestProperty("Accept",
                            "image/webp,image/png,image/jpeg,image/gif;q=0.9,*/*;q=0.5");
                    connection.setRequestProperty("User-Agent", policy.userAgent());
                    String referer = referers.get(Math.min(refererIndex, referers.size() - 1));
                    if (!referer.isEmpty()) connection.setRequestProperty("Referer", referer);
                    int status = connection.getResponseCode();
                    if ((status == HttpURLConnection.HTTP_UNAUTHORIZED
                            || status == HttpURLConnection.HTTP_FORBIDDEN)
                            && refererIndex + 1 < referers.size()) {
                        refererIndex++;
                        continue;
                    }
                    if (status >= 300 && status < 400) {
                        String location = connection.getHeaderField("Location");
                        if (location == null || attempt == redirects) {
                            fail(State.UPSTREAM_HTTP_ERROR, status, "", 0, started,
                                    "redirect_limit");
                            return null;
                        }
                        current = new URL(current, location);
                        continue;
                    }
                    if (status != HttpURLConnection.HTTP_OK) {
                        fail(State.UPSTREAM_HTTP_ERROR, status, "", 0, started, "http_status");
                        return null;
                    }
                    int declaredLength = connection.getContentLength();
                    if (declaredLength > policy.maxBytes()) {
                        fail(State.TOO_LARGE, status, "", declaredLength, started,
                                "content_length=" + declaredLength);
                        return null;
                    }
                    byte[] body;
                    try (InputStream stream = connection.getInputStream()) {
                        body = readBounded(stream, policy.maxBytes());
                    } catch (TooLargeException tooLarge) {
                        fail(State.TOO_LARGE, status, "", 0, started,
                                "limit=" + policy.maxBytes());
                        return null;
                    }
                    if (body.length == 0) {
                        fail(State.EMPTY_BODY, status, "", 0, started, "empty");
                        return null;
                    }
                    String mime = resolveMime(connection.getContentType(), body);
                    if (mime == null) {
                        fail(State.UNSUPPORTED_CONTENT_TYPE, status,
                                connection.getContentType() == null ? ""
                                        : connection.getContentType(), body.length, started,
                                "not_an_image");
                        return null;
                    }
                    Image image = new Image(mime, body);
                    cached = image;
                    record(this, State.SERVED, status, mime, body.length,
                            System.currentTimeMillis() - started,
                            "type=" + (connection.getContentType() == null ? "none"
                                    : connection.getContentType().split(";", 2)[0]));
                    return image;
                } catch (IOException error) {
                    fail(State.UPSTREAM_CONNECT_FAILED, 0, "", 0, started,
                            error.getClass().getSimpleName());
                    return null;
                } finally {
                    if (connection != null) connection.disconnect();
                }
            }
            fail(State.UPSTREAM_HTTP_ERROR, 0, "", 0, started, "redirect_exhausted");
            return null;
        }

        /** Scheme+authority of a URL, or {@code ""} when it cannot be parsed. */
        private static String originOf(String url) {
            try {
                java.net.URI uri = java.net.URI.create(url);
                if (uri.getScheme() == null || uri.getHost() == null) return "";
                StringBuilder origin = new StringBuilder(uri.getScheme()).append("://")
                        .append(uri.getHost());
                if (uri.getPort() > 0) origin.append(':').append(uri.getPort());
                return origin.toString();
            } catch (IllegalArgumentException ignored) {
                return "";
            }
        }

        private void fail(State state, int status, String mime, int bytes, long started,
                          String detail) {
            failedAt = System.currentTimeMillis();
            lastStatus = status;
            lastReason = state == State.TOO_LARGE ? "Payload Too Large"
                    : state == State.UPSTREAM_HTTP_ERROR ? "Bad Gateway"
                    : state == State.UNSUPPORTED_CONTENT_TYPE ? "Unsupported Media Type"
                    : state == State.EMPTY_BODY ? "Bad Gateway" : "Bad Gateway";
            record(this, state, status, mime, bytes, System.currentTimeMillis() - started,
                    detail);
        }
    }
}
