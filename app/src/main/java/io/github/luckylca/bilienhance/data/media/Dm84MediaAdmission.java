package io.github.luckylca.bilienhance.data.media;

import android.net.Uri;
import android.os.CancellationSignal;
import android.os.SystemClock;
import android.util.Log;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.UriUtil;
import androidx.media3.datasource.*;
import androidx.media3.exoplayer.hls.playlist.*;
import java.io.*;
import java.net.URL;

/** Small reads with the player's own HTTP factory; only definitive HTTP denials reject a line. */
@OptIn(markerClass = UnstableApi.class)
public final class Dm84MediaAdmission {
    private Dm84MediaAdmission() { }

    public static void verify(String opaqueRoute, String format, CancellationSignal signal) throws IOException {
        Result result = probe(opaqueRoute, format, signal);
        Log.i("BiliCacheFixAnimekoSource", "dm84MediaAdmission host=" + result.host + " status=" + result.status
                + " bytes=" + result.bytes + " elapsedMs=" + result.elapsedMs + " outcome=" + result.outcome);
        if (denied(result.status)) throw new AnimekoWebSelectorAdapter.SourceHttpException(result.status);
    }

    static boolean denied(int status) { return status == 401 || status == 403 || status == 404 || status == 410; }

    static final class Result {
        String host = ""; int status, bytes; long elapsedMs; String outcome = "unknown";
    }

    static Result probe(String opaqueRoute, String format, CancellationSignal signal) throws IOException {
        AuthorizedMediaProxy.RouteMedia media = AuthorizedMediaProxy.playerMedia(opaqueRoute, format);
        Result result = new Result(); long started = SystemClock.elapsedRealtime(), deadline = started + 6000;
        String address = media.url; long offset = 0, length = C.LENGTH_UNSET;
        try {
            result.host = new URL(address).getHost();
            if ("m3u8".equals(format)) {
                HlsMediaPlaylist playlist = null;
                for (int depth = 0; depth < 4; depth++) {
                    check(signal, deadline);
                    result.host = new URL(address).getHost();
                    DefaultHttpDataSource data = http(media, deadline);
                    try (DataSourceInputStream raw = new DataSourceInputStream(data, new DataSpec(Uri.parse(address)));
                            InputStream input = bounded(raw, signal, deadline)) {
                        HlsPlaylist parsed = new HlsPlaylistParser().parse(Uri.parse(address), input);
                        if (parsed instanceof HlsMediaPlaylist) { playlist = (HlsMediaPlaylist) parsed; break; }
                        HlsMultivariantPlaylist master = (HlsMultivariantPlaylist) parsed;
                        // A failed first rendition must not reject another working rendition.
                        if (master.variants.size() != 1) { result.outcome = "multiple_or_no_variants"; return result; }
                        address = master.variants.get(0).url.toString();
                    }
                }
                if (playlist == null || playlist.segments.isEmpty()) { result.outcome = "no_segment"; return result; }
                HlsMediaPlaylist.Segment segment = playlist.segments.get(0);
                address = UriUtil.resolve(playlist.baseUri, segment.url);
                if (segment.byteRangeLength > 0) { offset = segment.byteRangeOffset; length = segment.byteRangeLength; }
            }
            check(signal, deadline);
            result.host = new URL(address).getHost();
            DefaultHttpDataSource data = http(media, deadline);
            try {
                data.open(new DataSpec.Builder().setUri(address).setPosition(offset).setLength(length).build());
                result.status = data.getResponseCode();
                byte[] prefix = new byte[1024];
                while (result.bytes < prefix.length) {
                    check(signal, deadline);
                    int count = data.read(prefix, result.bytes, prefix.length - result.bytes);
                    if (count < 0) break;
                    result.bytes += count;
                }
                result.outcome = result.bytes == prefix.length ? "prefix_read" : "short_body";
            } finally { data.close(); }
        } catch (HttpDataSource.InvalidResponseCodeException rejected) {
            result.status = rejected.responseCode;
            result.outcome = denied(result.status) ? "denied" : "temporary_http";
        } catch (IOException uncertain) {
            if (signal != null) signal.throwIfCanceled();
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("dm84_media_cancelled");
            result.outcome = uncertain.getClass().getSimpleName();
        } finally { result.elapsedMs = SystemClock.elapsedRealtime() - started; }
        return result;
    }

    private static DefaultHttpDataSource http(AuthorizedMediaProxy.RouteMedia media, long deadline) throws IOException {
        int timeout = (int) Math.max(1, Math.min(2000, deadline - SystemClock.elapsedRealtime()));
        if (SystemClock.elapsedRealtime() >= deadline) throw new java.net.SocketTimeoutException("dm84_media_deadline");
        return CatalogEngineService.httpFactory(media, null).setConnectTimeoutMs(timeout).setReadTimeoutMs(timeout).createDataSource();
    }

    private static void check(CancellationSignal signal, long deadline) throws IOException {
        if (signal != null) signal.throwIfCanceled();
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("dm84_media_cancelled");
        if (SystemClock.elapsedRealtime() >= deadline) throw new java.net.SocketTimeoutException("dm84_media_deadline");
    }

    private static InputStream bounded(InputStream input, CancellationSignal signal, long deadline) {
        return new FilterInputStream(input) {
            int bytes;
            @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                check(signal, deadline);
                if (bytes >= 512 * 1024) throw new IOException("dm84_playlist_limit");
                int count = in.read(buffer, offset, Math.min(length, 512 * 1024 - bytes));
                if (count > 0) bytes += count;
                return count;
            }
            @Override public int read() throws IOException {
                byte[] one = new byte[1]; return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
            }
        };
    }
}
