package io.github.luckylca.bilienhance.data.media;

import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.SystemClock;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.UriUtil;
import androidx.media3.datasource.DataSourceInputStream;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Map;

/** Sequential, same-device/same-object HTTP A/B/A; private origin metadata never leaves :catalog. */
@OptIn(markerClass = UnstableApi.class)
public final class MediaTransferAudit {
    private MediaTransferAudit() { }

    public static Bundle compare(String opaqueRoute, String format, boolean media3First, long positionMs, CancellationSignal signal)
            throws Exception {
        AuthorizedMediaProxy.RouteMedia media = AuthorizedMediaProxy.playerMedia(opaqueRoute, format);
        String address = media.url;
        long offset = 0, length = 1024 * 1024;
        boolean ranged = false;
        long segmentDurationUs = 0;
        if ("m3u8".equals(format)) {
            HlsMediaPlaylist playlist = null;
            for (int i = 0; i < 4; i++) {
                signal.throwIfCanceled();
                DefaultHttpDataSource data = CatalogEngineService.httpFactory(media, null).createDataSource();
                try (DataSourceInputStream input = new DataSourceInputStream(data,
                        new DataSpec(Uri.parse(address)))) {
                    HlsPlaylist parsed = new HlsPlaylistParser().parse(Uri.parse(address), input);
                    if (parsed instanceof HlsMediaPlaylist) { playlist = (HlsMediaPlaylist) parsed; break; }
                    HlsMultivariantPlaylist master = (HlsMultivariantPlaylist) parsed;
                    if (master.variants.isEmpty()) throw new java.io.IOException("audit_no_hls_variant");
                    address = master.variants.get(0).url.toString();
                }
            }
            if (playlist == null || playlist.segments.isEmpty())
                throw new java.io.IOException("audit_no_hls_segment");
            HlsMediaPlaylist.Segment segment = playlist.segments.get(0);
            for (HlsMediaPlaylist.Segment candidate : playlist.segments) {
                if (candidate.relativeStartTimeUs / 1000 > positionMs) break;
                segment = candidate;
            }
            segmentDurationUs = segment.durationUs;
            address = UriUtil.resolve(playlist.baseUri, segment.url);
            offset = Math.max(0, segment.byteRangeOffset);
            if (segment.byteRangeLength > 0) {
                length = Math.min(length, segment.byteRangeLength);
                ranged = true;
            }
        }
        Bundle result = new Bundle();
        result.putBoolean("ok", true);
        result.putString("host", new URL(address).getHost());
        result.putString("format", format);
        result.putLong("offset", offset); result.putLong("requested_bytes", length);
        result.putBoolean("ranged", ranged);
        result.putLong("segment_duration_us", segmentDurationUs);
        result.putLong("position_ms", positionMs);
        ArrayList<Bundle> samples = new ArrayList<>();
        for (boolean media3 : new boolean[]{media3First, !media3First, media3First}) {
            signal.throwIfCanceled();
            samples.add(read(media, address, offset, length, ranged, media3, signal));
        }
        result.putParcelableArrayList("samples", samples);
        boolean same = true;
        for (Bundle sample : samples) same &= sample.getLong("bytes") > 0
                && (sample.getLong("bytes") == length || sample.getBoolean("eof"))
                && sample.getLong("bytes") == samples.get(0).getLong("bytes")
                && sample.getString("error", "").isEmpty()
                && sample.getString("sha256", "").equals(samples.get(0).getString("sha256", ""));
        result.putBoolean("same_complete_bytes", same);
        return result;
    }

    private static Bundle read(AuthorizedMediaProxy.RouteMedia media, String address, long offset,
                               long length, boolean ranged, boolean useMedia3, CancellationSignal signal) {
        Bundle row = new Bundle(); row.putString("reader", useMedia3 ? "media3" : "http");
        long at = SystemClock.elapsedRealtime(), first = -1, bytes = 0;
        HttpURLConnection connection = null;
        DefaultHttpDataSource source = null;
        InputStream input = null;
        java.security.MessageDigest digest;
        try { digest = java.security.MessageDigest.getInstance("SHA-256"); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
        try {
            if (useMedia3) {
                source = CatalogEngineService.httpFactory(media, null)
                        .setConnectTimeoutMs(8000).setReadTimeoutMs(8000).createDataSource();
                long available = source.open(new DataSpec.Builder().setUri(address).setPosition(offset)
                        .setLength(ranged ? length : androidx.media3.common.C.LENGTH_UNSET).build());
                row.putLong("available_bytes", available);
                row.putInt("status", source.getResponseCode());
            } else {
                connection = (HttpURLConnection) new URL(address).openConnection();
                connection.setInstanceFollowRedirects(true);
                connection.setConnectTimeout(8000); connection.setReadTimeout(8000);
                connection.setUseCaches(false);
                connection.setRequestProperty("Accept-Encoding", "identity");
                for (Map.Entry<String, String> header : media.headers.entrySet())
                    connection.setRequestProperty(header.getKey(), header.getValue());
                if (ranged) connection.setRequestProperty("Range", "bytes=" + offset + "-" + (offset + length - 1));
                int status = connection.getResponseCode(); row.putInt("status", status);
                row.putLong("available_bytes", connection.getContentLengthLong());
                if (status != 206 && !(status == 200 && offset == 0))
                    throw new java.io.IOException("audit_http_status");
                input = connection.getInputStream();
            }
            row.putLong("headers_ms", SystemClock.elapsedRealtime() - at);
            byte[] buffer = new byte[16 * 1024];
            while (bytes < length && SystemClock.elapsedRealtime() - at < 15000) {
                signal.throwIfCanceled();
                int count = (int) Math.min(buffer.length, length - bytes);
                int read = useMedia3 ? source.read(buffer, 0, count) : input.read(buffer, 0, count);
                if (read < 0) { row.putBoolean("eof", true); break; }
                if (read > 0 && first < 0) first = SystemClock.elapsedRealtime() - at;
                if (read > 0) digest.update(buffer, 0, read);
                bytes += Math.max(0, read);
            }
        } catch (Exception error) {
            row.putString("error", error.getClass().getSimpleName());
            Throwable cause = error;
            for (int i = 0; i < 12 && cause.getCause() != null && cause.getCause() != cause; i++)
                cause = cause.getCause();
            row.putString("cause", cause.getClass().getSimpleName());
            if (error instanceof androidx.media3.datasource.HttpDataSource.HttpDataSourceException) {
                androidx.media3.datasource.HttpDataSource.HttpDataSourceException httpError =
                        (androidx.media3.datasource.HttpDataSource.HttpDataSourceException) error;
                row.putInt("error_code", httpError.reason);
                row.putInt("error_phase", httpError.type);
            }
            if (error instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)
                row.putInt("status", ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) error).responseCode);
        } finally {
            long elapsed = Math.max(1, SystemClock.elapsedRealtime() - at);
            row.putLong("bytes", bytes); row.putLong("elapsed_ms", elapsed);
            row.putLong("first_byte_ms", first);
            row.putLong("bytes_per_second", bytes * 1000 / elapsed);
            StringBuilder hash = new StringBuilder();
            for (byte value : digest.digest()) hash.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
            row.putString("sha256", hash.toString());
            if (input != null) try { input.close(); } catch (Exception ignored) { }
            if (source != null) try { source.close(); } catch (Exception ignored) { }
            if (connection != null) connection.disconnect();
        }
        return row;
    }
}
