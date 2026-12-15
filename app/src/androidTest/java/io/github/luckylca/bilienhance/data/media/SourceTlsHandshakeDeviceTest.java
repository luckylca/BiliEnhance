package io.github.luckylca.bilienhance.data.media;

import android.util.Log;

import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Reports, per pinned source host, whether a TLS handshake succeeds with the platform defaults and
 * with a curated browser-like configuration.
 *
 * <p>This exists because the remaining unusable pinned sources all fail at the root manifest with
 * {@code SSLHandshakeException: connection closed} or HTTP 403/404 while the same URL and headers
 * answer normally from a workstation, which points at server-side rejection of the platform
 * {@code com.android.okhttp} ClientHello rather than at parsing or bandwidth. The probe separates
 * two explanations that would otherwise look identical: a TLS-fingerprint rejection (curated
 * configuration helps) versus plain IP/SNI reachability (neither configuration helps).
 *
 * <p>Report-only: it never asserts a particular outcome, because "this third-party host is
 * currently reachable" is not a property the module can guarantee.
 */
public final class SourceTlsHandshakeDeviceTest {

    private static final String TAG = "BiliCacheFix/TlsProbe";
    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int HANDSHAKE_TIMEOUT_MS = 8_000;
    private static final int PARALLELISM = 6;

    /** The public hosts of the pinned CSS1 sources, in the bundled asset's order. */
    private static final String[] HOSTS = {
            "dm1.xfdm.pro",
            "ani.girigirilove.com",
            "www.2kdm.com",
            "www.didahd.pro",
            "www.jibi.cc",
            "www.eacg1.com",
            "senfun.in",
            "www.dongmandaquan.vip",
            "11kt.net",
            "www.haixingdmx.com",
            "www.yinghua2.com",
            "dilidili.io",
            "www.youknow.tv",
            "www.fqdm.cc",
            "hanime1.me",
            "www.vdm5.com",
            "www.hc34567.com",
            "www.rebozj.pro",
    };

    /** Chrome's TLS 1.2 preference order, restricted to suites the platform actually supports. */
    private static final String[] CURATED_SUITES = {
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256",
            "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
            "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA",
            "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA",
            "TLS_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_RSA_WITH_AES_256_GCM_SHA384",
            "TLS_RSA_WITH_AES_128_CBC_SHA",
            "TLS_RSA_WITH_AES_256_CBC_SHA",
    };

    private static final class Outcome {
        final String host;
        final String variant;
        final boolean ok;
        final String detail;

        Outcome(String host, String variant, boolean ok, String detail) {
            this.host = host;
            this.variant = variant;
            this.ok = ok;
            this.detail = detail;
        }
    }

    @Test public void pinnedSourceHostsReportTheirTlsHandshakeOutcome() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(PARALLELISM);
        List<Future<List<Outcome>>> pending = new ArrayList<>();
        try {
            for (final String host : HOSTS) {
                pending.add(pool.submit(new Callable<List<Outcome>>() {
                    @Override public List<Outcome> call() {
                        List<Outcome> rows = new ArrayList<>(2);
                        rows.add(handshake(host, "default", false));
                        rows.add(handshake(host, "curated", true));
                        return rows;
                    }
                }));
            }
            int defaultOk = 0;
            int curatedOk = 0;
            int curatedOnly = 0;
            int defaultOnly = 0;
            for (Future<List<Outcome>> future : pending) {
                for (Outcome outcome : future.get(60, TimeUnit.SECONDS)) {
                    if (outcome.ok) {
                        if ("default".equals(outcome.variant)) defaultOk++;
                        else curatedOk++;
                    }
                    Log.i(TAG, "tlsHandshake host=" + outcome.host + " variant=" + outcome.variant
                            + " ok=" + outcome.ok + " detail=" + outcome.detail);
                }
            }
            for (int i = 0; i < HOSTS.length; i++) {
                List<Outcome> rows = pending.get(i).get();
                boolean d = rows.get(0).ok;
                boolean c = rows.get(1).ok;
                if (c && !d) curatedOnly++;
                if (d && !c) defaultOnly++;
            }
            Log.i(TAG, "tlsHandshakeSummary hosts=" + HOSTS.length
                    + " defaultOk=" + defaultOk + " curatedOk=" + curatedOk
                    + " curatedOnly=" + curatedOnly + " defaultOnly=" + defaultOnly);
        } finally {
            pool.shutdownNow();
        }
    }


    /**
     * The handshake probe above shows every pinned host completes TLS with the platform defaults,
     * so a rejected ClientHello cannot be the cause of the failing routes. This second probe walks
     * one layer up and reports the HTTP status of a plain {@code GET /} under two header profiles,
     * which separates "the server rejects our request headers" from "the earlier failure was
     * intermittent or happened on a different host".
     */
    @Test public void pinnedSourceHostsReportTheirHttpsGetOutcome() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(PARALLELISM);
        List<Future<List<Outcome>>> pending = new ArrayList<>();
        try {
            for (final String host : HOSTS) {
                pending.add(pool.submit(new Callable<List<Outcome>>() {
                    @Override public List<Outcome> call() {
                        List<Outcome> rows = new ArrayList<>(2);
                        rows.add(httpGet(host, "platform", false));
                        rows.add(httpGet(host, "browser", true));
                        return rows;
                    }
                }));
            }
            int platform2xx = 0;
            int browser2xx = 0;
            int platformRejected = 0;
            int browserRejected = 0;
            for (Future<List<Outcome>> future : pending) {
                for (Outcome outcome : future.get(90, TimeUnit.SECONDS)) {
                    boolean ok = outcome.detail.startsWith("2");
                    if ("platform".equals(outcome.variant)) {
                        if (ok) platform2xx++; else platformRejected++;
                    } else {
                        if (ok) browser2xx++; else browserRejected++;
                    }
                    Log.i(TAG, "httpsGet host=" + outcome.host + " variant=" + outcome.variant
                            + " ok=" + outcome.ok + " detail=" + outcome.detail);
                }
            }
            Log.i(TAG, "httpsGetSummary hosts=" + HOSTS.length
                    + " platform2xx=" + platform2xx + " browser2xx=" + browser2xx
                    + " platformNot2xx=" + platformRejected + " browserNot2xx=" + browserRejected);
        } finally {
            pool.shutdownNow();
        }
    }

    private static Outcome httpGet(String host, String variant, boolean browserHeaders) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL("https://" + host + "/").openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(HANDSHAKE_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestProperty("Accept", "*/*");
            if (browserHeaders) {
                connection.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
                                + "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36");
                connection.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
                connection.setRequestProperty("Accept-Encoding", "gzip, deflate, br");
            }
            int status = connection.getResponseCode();
            // Drain a bounded prefix so the connection is not torn down mid-response.
            InputStream stream = status >= 400 ? connection.getErrorStream()
                    : connection.getInputStream();
            if (stream != null) {
                byte[] buffer = new byte[1024];
                int total = 0;
                while (total < 4096) {
                    int read = stream.read(buffer);
                    if (read < 0) break;
                    total += read;
                }
                stream.close();
            }
            return new Outcome(host, variant, status >= 200 && status < 300,
                    String.valueOf(status));
        } catch (Throwable error) {
            return new Outcome(host, variant, false, describe(error));
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static Outcome handshake(String host, String variant, boolean curated) {
        SSLSocket socket = null;
        try {
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            socket = (SSLSocket) factory.createSocket();
            socket.connect(new InetSocketAddress(host, 443), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            if (curated) applyCuratedConfiguration(socket);
            socket.startHandshake();
            String protocol = socket.getSession().getProtocol();
            return new Outcome(host, variant, true, protocol);
        } catch (Throwable error) {
            return new Outcome(host, variant, false, describe(error));
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // The outcome is already recorded.
                }
            }
        }
    }

    private static void applyCuratedConfiguration(SSLSocket socket) {
        Set<String> supported = new LinkedHashSet<>();
        for (String suite : socket.getSupportedCipherSuites()) supported.add(suite);
        List<String> enabled = new ArrayList<>();
        for (String suite : CURATED_SUITES) {
            if (supported.contains(suite)) enabled.add(suite);
        }
        if (!enabled.isEmpty()) {
            socket.setEnabledCipherSuites(enabled.toArray(new String[0]));
        }
        List<String> protocols = new ArrayList<>();
        for (String protocol : socket.getSupportedProtocols()) {
            if ("TLSv1.3".equals(protocol) || "TLSv1.2".equals(protocol)) protocols.add(protocol);
        }
        if (!protocols.isEmpty()) socket.setEnabledProtocols(protocols.toArray(new String[0]));
        SSLParameters parameters = socket.getSSLParameters();
        parameters.setApplicationProtocols(new String[]{"http/1.1"});
        socket.setSSLParameters(parameters);
    }

    /** Exception class plus a coarse bucket, so the log stays free of server payloads. */
    private static String describe(Throwable error) {
        String type = error.getClass().getSimpleName();
        if (error instanceof java.net.SocketTimeoutException) return type + ":timeout";
        if (error instanceof java.net.UnknownHostException) return type + ":dns";
        if (error instanceof java.net.ConnectException) return type + ":refused";
        String message = error.getMessage() == null ? "" : error.getMessage();
        if (error instanceof javax.net.ssl.SSLException) {
            if (message.contains("closed")) return type + ":connection_closed";
            if (message.contains("certificate") || message.contains("Certificate"))
                return type + ":certificate";
            return type + ":handshake";
        }
        // Plain IO failures carry a short fixed message from the platform stack; bucket it rather
        // than logging the raw text, which can embed a URL.
        if (error instanceof java.io.IOException) {
            if (message.contains("unexpected end of stream")) return type + ":truncated";
            if (message.contains("Too many redirects") || message.contains("redirect"))
                return type + ":redirect";
            if (message.contains("reset")) return type + ":reset";
            if (message.contains("closed")) return type + ":closed";
            if (message.contains("Cleartext") || message.contains("cleartext"))
                return type + ":cleartext_blocked";
            return type + ":other";
        }
        return type;
    }
}
