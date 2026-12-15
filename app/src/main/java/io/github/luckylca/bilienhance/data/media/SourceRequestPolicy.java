package io.github.luckylca.bilienhance.data.media;

import android.os.CancellationSignal;
import java.io.IOException;
import java.io.InterruptedIOException;

/** Anonymous source HTTP boundary, matching upstream DefaultClient's 30s socket/connect
 * timeouts and one network retry after 1s. HTTP rejection and cancellation are not retried.
 */
final class SourceRequestPolicy {
    static final int TIMEOUT_MS = 30_000;
    @FunctionalInterface interface Request<T> { T run() throws IOException; }
    static <T> T call(CancellationSignal signal, Request<T> request) throws IOException {
        for (int attempt = 0; ; attempt++) {
            if (signal != null) signal.throwIfCanceled();
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("source request cancelled");
            try { return request.run(); }
            catch (IOException failed) {
                if (signal != null) signal.throwIfCanceled();
                if (attempt >= 1 || failed instanceof AnimekoWebSelectorAdapter.SourceHttpException
                        || failed instanceof AnimekoJsonApiAdapter.SourceHttpException
                        || !isNetworkFailure(failed)
                        || Thread.currentThread().isInterrupted()) throw failed;
                try {
                    for (int tick = 0; tick < 20; tick++) {
                        if (signal != null) signal.throwIfCanceled();
                        Thread.sleep(50);
                    }
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("source retry cancelled");
                }
            }
        }
    }

    static boolean isNetworkFailure(IOException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.net.SocketException || cause instanceof java.net.SocketTimeoutException
                    || cause instanceof java.net.UnknownHostException || cause instanceof java.net.NoRouteToHostException
                    || cause instanceof javax.net.ssl.SSLException || cause instanceof java.io.EOFException) return true;
            String message = cause.getMessage();
            if (message != null && message.toLowerCase(java.util.Locale.ROOT).contains("unexpected end of stream")) return true;
        }
        return false;
    }
}
