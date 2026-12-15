package io.github.luckylca.bilienhance.data.media;

import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Public player HTTP protocol, with independent GET retry and fresh bootstrap on POST retry. */
final class Dm84HttpResolver {
    interface Transport {
        Reply exchange(String stage, String address, byte[] body, String referer, int timeoutMs) throws IOException;
    }
    interface Observer {
        void request(String stage, int attempt, int status, long elapsedMs, int bytes, String error);
    }
    static final class Reply {
        final int status;
        final String address, text;
        Reply(int status, String address, String text) { this.status = status; this.address = address; this.text = text; }
    }
    static final class Failure extends IOException {
        final String stage;
        Failure(String stage, IOException cause) { super("dm84_" + stage + "_failed", cause); this.stage = stage; }
        boolean browserMayHelp() {
            return ("player".equals(stage) || "bootstrap".equals(stage))
                    && getCause() instanceof AnimekoWebSelectorAdapter.SourceHttpException
                    && ((AnimekoWebSelectorAdapter.SourceHttpException) getCause()).statusCode == 403;
        }
    }
    private final Transport transport;
    private final BooleanSupplier cancelled;
    private final Observer observer;
    private final LongSupplier clock;
    private final long budgetMs, pauseMs;
    private long deadline;

    Dm84HttpResolver(Transport transport, BooleanSupplier cancelled, Observer observer) {
        this(transport, cancelled, observer, () -> System.nanoTime() / 1_000_000, 16000, 200);
    }
    Dm84HttpResolver(Transport transport, BooleanSupplier cancelled, Observer observer,
            LongSupplier clock, long budgetMs, long pauseMs) {
        this.transport = transport; this.cancelled = cancelled; this.observer = observer;
        this.clock = clock; this.budgetMs = budgetMs; this.pauseMs = pauseMs;
    }

    /** Null means a different/unsupported page protocol needs the ordinary browser resolver. */
    String resolve(String episodePage) throws IOException {
        deadline = clock.getAsLong() + budgetMs;
        Reply player = get("player", episodePage, episodePage);
        String frame = Dm84ParserProtocol.frame(player.text, player.address);
        if (frame.isEmpty()) return null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            Reply bootstrap = get("bootstrap", frame, episodePage);
            if (!sameParserOrigin(bootstrap.address)) return null;
            JSONObject body;
            try { body = Dm84ParserProtocol.request(bootstrap.text); }
            catch (IOException invalid) {
                if ("dm84_bootstrap_missing".equals(invalid.getMessage())) return null;
                throw new Failure("bootstrap", invalid);
            }
            try {
                JSONObject parsed = parse(call("api", Dm84ParserProtocol.ORIGIN + "api/parse",
                        body.toString().getBytes(StandardCharsets.UTF_8), frame, attempt));
                String media = Dm84ParserProtocol.media(parsed);
                if (!media.isEmpty()) return media;
                // The published page calls the same endpoint with client_fallback=true when
                // it cannot use an ext browser instruction. This is the server's own fallback.
                body.put("client_fallback", true);
                JSONObject fallback = parse(call("api_fallback", Dm84ParserProtocol.ORIGIN + "api/parse",
                        body.toString().getBytes(StandardCharsets.UTF_8), frame, attempt));
                media = Dm84ParserProtocol.media(fallback);
                return media.isEmpty() ? null : media;
            } catch (IOException failed) {
                check();
                if (attempt == 2 || !retryable(failed)) throw new Failure("api", failed);
                pause();
                // A lost response may have consumed the old bootstrap. Do not blindly replay it.
            } catch (org.json.JSONException invalid) {
                throw new Failure("api", new IOException("dm84_request_invalid", invalid));
            }
        }
        throw new IOException("dm84_api_unavailable");
    }

    private Reply get(String stage, String address, String referer) throws IOException {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try { return call(stage, address, null, referer, attempt); }
            catch (IOException failed) {
                check();
                if (attempt == 2 || !retryable(failed)) throw new Failure(stage, failed);
                pause();
            }
        }
        throw new IOException("dm84_get_unavailable");
    }

    private Reply call(String stage, String address, byte[] body, String referer, int attempt) throws IOException {
        check();
        long started = clock.getAsLong(); int status = 0;
        try {
            Reply reply = transport.exchange(stage, address, body, referer,
                    (int) Math.max(1, Math.min(8000, deadline - started)));
            status = reply.status;
            if (status != 200) throw new AnimekoWebSelectorAdapter.SourceHttpException(status);
            check();
            observer.request(stage, attempt, status, clock.getAsLong() - started,
                    reply.text.getBytes(StandardCharsets.UTF_8).length, "");
            return reply;
        } catch (IOException error) {
            observer.request(stage, attempt, status, clock.getAsLong() - started, 0, error.getClass().getSimpleName());
            throw error;
        }
    }

    private static JSONObject parse(Reply reply) throws IOException {
        try { return new JSONObject(reply.text); }
        catch (org.json.JSONException invalid) { throw new IOException("dm84_parser_response_invalid", invalid); }
    }
    private static boolean sameParserOrigin(String address) {
        try {
            URI uri = URI.create(address);
            return "https".equals(uri.getScheme()) && "hhjx.hhplayer.com".equalsIgnoreCase(uri.getHost())
                    && (uri.getPort() == -1 || uri.getPort() == 443) && uri.getUserInfo() == null;
        } catch (IllegalArgumentException invalid) { return false; }
    }
    private static boolean retryable(IOException failure) {
        if (failure instanceof AnimekoWebSelectorAdapter.SourceHttpException) {
            int status = ((AnimekoWebSelectorAdapter.SourceHttpException) failure).statusCode;
            return status == 500 || status == 502 || status == 503 || status == 504;
        }
        return failure instanceof SocketException || failure instanceof SocketTimeoutException
                || failure instanceof EOFException || failure instanceof UnknownHostException;
    }
    private void check() throws IOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("dm84_cancelled");
        if (clock.getAsLong() >= deadline) throw new SocketTimeoutException("dm84_deadline");
    }
    private void pause() throws IOException {
        check();
        if (pauseMs > 0) try { Thread.sleep(Math.min(pauseMs, Math.max(1, deadline - clock.getAsLong()))); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new InterruptedIOException("dm84_cancelled"); }
        check();
    }
}
