package io.github.luckylca.bilienhance.data.media;

import android.util.Log;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import java.net.*;
import static org.junit.Assume.assumeTrue;

/** Opt-in, content-free connectivity diagnostics from the module's actual Android UID. */
public final class NativeNetworkProbeDeviceTest {
    @Test public void comparesCurrentHlsRangeInsideCatalogOnly() throws Exception {
        assumeTrue("Explicit opt-in required", "true".equals(InstrumentationRegistry.getArguments()
                .getString("enableCurrentHlsRangeProbe", "false")));
        android.content.Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        android.os.Bundle args = new android.os.Bundle();
        args.putInt("minimum_asset_index", Integer.parseInt(InstrumentationRegistry.getArguments()
                .getString("minimumAssetIndex", "1")));
        android.os.Bundle result = null;
        int waitMs = Math.max(30_000, Math.min(300_000, Integer.parseInt(InstrumentationRegistry.getArguments()
                .getString("waitForCurrentHlsMs", "150000"))));
        long deadline = android.os.SystemClock.elapsedRealtime() + waitMs;
        report("Waiting for a real HLS media demand inside catalog");
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            try {
                result = io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient.compareCurrentHlsRange(
                        context, args.getInt("minimum_asset_index"));
            } catch (java.io.IOException noRouteYet) { result = null; }
            if (result != null && result.containsKey("samples")) break;
            Thread.sleep(1000L);
        }
        org.junit.Assert.assertNotNull(result);
        report("hlsRangeComparison host=" + result.getString("host", "")
                + " asset=" + result.getInt("asset_index") + " ok=" + result.getBoolean("ok"));
        java.util.ArrayList<android.os.Bundle> rows = result.getParcelableArrayList("samples");
        org.junit.Assert.assertNotNull("No comparison samples returned", rows);
        for (android.os.Bundle row : rows) report("hlsRangeSample ranged=" + row.getBoolean("ranged")
                + " status=" + row.getInt("status") + " headersMs=" + row.getLong("headers_ms")
                + " firstMs=" + row.getLong("first_byte_ms", -1L) + " bytes=" + row.getLong("bytes")
                + " elapsedMs=" + row.getLong("elapsed_ms") + " container=" + row.getString("container", "")
                + " error=" + row.getString("error", ""));
    }
    private static void report(String text) {
        Log.i("BiliCacheFixTest", text);
        android.os.Bundle result = new android.os.Bundle();
        result.putString("stream", "\n" + text + "\n");
        InstrumentationRegistry.getInstrumentation().sendStatus(0, result);
    }
    @Test public void reportsModuleUidDnsAndHttpsSeparately() {
        assumeTrue("Explicit opt-in required", "true".equals(InstrumentationRegistry.getArguments()
                .getString("enableNativeNetworkProbe", "false")));
        for (String host : new String[]{"www.baidu.com", "m3u8.girigirilove.com", "dm84.vip"}) {
            long started = android.os.SystemClock.elapsedRealtime();
            HttpURLConnection connection = null;
            try {
                InetAddress[] addresses = InetAddress.getAllByName(host);
                long dns = android.os.SystemClock.elapsedRealtime() - started;
                int v4 = 0, v6 = 0;
                for (InetAddress address : addresses) { if (address instanceof Inet4Address) v4++; else v6++; }
                report("nativeNetworkDns host=" + host + " v4=" + v4 + " v6=" + v6 + " ms=" + dns);
                connection = (HttpURLConnection) new URL("https://" + host + "/").openConnection();
                connection.setConnectTimeout(5000); connection.setReadTimeout(5000);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestMethod("HEAD");
                report("nativeNetworkHttps host=" + host + " status="
                        + connection.getResponseCode() + " ms=" + (android.os.SystemClock.elapsedRealtime() - started));
            } catch (Exception failed) {
                report("nativeNetworkFailed host=" + host + " error="
                        + failed.getClass().getSimpleName() + " ms=" + (android.os.SystemClock.elapsedRealtime() - started));
            } finally { if (connection != null) connection.disconnect(); }
        }
    }
}
