package io.github.luckylca.bilienhance.data.media;

import org.json.JSONException;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;

/** Safe, content-free failure buckets for the isolated Animeko source resolver. */
public final class AnimekoSourceFailureCategory {
    public static final String HTTP_RATE_LIMIT = "http_rate_limit";
    public static final String HTTP_CLIENT = "http_client";
    public static final String HTTP_SERVER = "http_server";
    public static final String HTTP_STATUS = "http_status";
    public static final String DNS = "dns";
    public static final String TIMEOUT = "timeout";
    public static final String TLS = "tls";
    public static final String SOCKET = "socket";
    public static final String URL_BLOCKED = "url_blocked";
    public static final String RESPONSE_LIMIT = "response_limit";
    public static final String SELECTOR_CONFIG = "selector_config";
    public static final String INVALID_RESPONSE = "invalid_response";
    public static final String CANCELLED = "cancelled";
    public static final String EXECUTOR_REJECTED = "executor_rejected";
    public static final String IO = "io";
    public static final String RUNTIME = "runtime";
    public static final String OTHER = "other";

    private AnimekoSourceFailureCategory() { }

    public static boolean isKnown(String category) {
        return HTTP_RATE_LIMIT.equals(category) || HTTP_CLIENT.equals(category)
                || HTTP_SERVER.equals(category) || HTTP_STATUS.equals(category)
                || DNS.equals(category) || TIMEOUT.equals(category) || TLS.equals(category)
                || SOCKET.equals(category) || URL_BLOCKED.equals(category)
                || RESPONSE_LIMIT.equals(category) || SELECTOR_CONFIG.equals(category)
                || INVALID_RESPONSE.equals(category) || CANCELLED.equals(category)
                || EXECUTOR_REJECTED.equals(category) || IO.equals(category)
                || RUNTIME.equals(category) || OTHER.equals(category);
    }

    /** Returns a fixed enum-like token; exception messages, hosts, and source IDs are discarded. */
    public static String classify(Throwable error) {
        Throwable cursor = error;
        int depth = 0;
        boolean sawIo = false;
        boolean sawRuntime = false;
        while (cursor != null && depth++ < 12) {
            if (cursor instanceof AnimekoWebSelectorAdapter.SourceHttpException) {
                int status = ((AnimekoWebSelectorAdapter.SourceHttpException) cursor).statusCode;
                if (status == 429) return HTTP_RATE_LIMIT;
                if (status >= 400 && status < 500) return HTTP_CLIENT;
                if (status >= 500 && status < 600) return HTTP_SERVER;
                return HTTP_STATUS;
            }
            if (cursor instanceof UnknownHostException) return DNS;
            if (cursor instanceof SocketTimeoutException || cursor instanceof TimeoutException)
                return TIMEOUT;
            if (cursor instanceof SSLException) return TLS;
            if (cursor instanceof ConnectException || cursor instanceof NoRouteToHostException
                    || cursor instanceof SocketException) return SOCKET;
            if (cursor instanceof RejectedExecutionException) return EXECUTOR_REJECTED;
            if (cursor instanceof CancellationException || cursor instanceof InterruptedException)
                return CANCELLED;
            if (cursor instanceof JSONException) return INVALID_RESPONSE;
            if (cursor instanceof InterruptedIOException) return TIMEOUT;
            if (cursor instanceof IOException) {
                sawIo = true;
                String message = cursor.getMessage();
                if (message != null) {
                    String safe = message.toLowerCase(java.util.Locale.ROOT);
                    if (safe.startsWith("source request cancelled")
                            || safe.startsWith("animeko source batch cancelled"))
                        return CANCELLED;
                    if (safe.contains("private source host")
                            || safe.contains("non-public address")
                            || safe.contains("only public https")) return URL_BLOCKED;
                    if (safe.contains("response exceeds size limit")) return RESPONSE_LIMIT;
                    if (safe.startsWith("unsupported") || safe.contains("selector config")
                            || safe.contains("selector format")
                            || safe.startsWith("invalid rendered episode data"))
                        return SELECTOR_CONFIG;
                }
            } else if (cursor instanceof RuntimeException) {
                sawRuntime = true;
            }
            cursor = cursor.getCause();
        }
        if (sawIo) return IO;
        if (sawRuntime) return RUNTIME;
        return OTHER;
    }
}
