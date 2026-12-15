package io.github.luckylca.bilienhance.data.media;

import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;
import java.util.ArrayList;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Explicitly opted-in live source diagnosis; never prints media URLs or source headers. */
public final class SourcePlaybackAuditDeviceTest {
    @Test public void dm84ExactEpisodeLinesResolve() throws Exception {
        assumeTrue("Live source audit requires opt-in", "true".equals(
                InstrumentationRegistry.getArguments().getString("enableDm84Audit", "false")));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "400602");
        CatalogIdentity episode = CatalogIdentity.fromSource("animeko", "episode",
                InstrumentationRegistry.getArguments().getString("episode", "1227089"));
        String sourceKey = InstrumentationRegistry.getArguments().getString("auditSourceKey", "custom-source:dm84");
        String route = java.util.UUID.randomUUID().toString().replace("-", "");
        try {
            Bundle dm84 = null;
            long deadline = SystemClock.elapsedRealtime() + 65000;
            while (SystemClock.elapsedRealtime() < deadline) {
                Bundle snapshot = CatalogProviderClient.animekoSourceScan(context, subject, episode,
                        route, "snapshot", "");
                ArrayList<Bundle> sources = snapshot.getParcelableArrayList("sources");
                if (sources != null) for (Bundle source : sources) {
                    ArrayList<Bundle> options = source.getParcelableArrayList("variants");
                    if (sourceKey.equals(source.getString("source_key"))
                            || "custom-source:dm84".equals(sourceKey) && source.getBoolean("custom")
                                && source.getString("source", "").contains("DM84")
                            || options != null && options.stream().anyMatch(option ->
                                    sourceKey.equals(option.getString("source_key")))) dm84 = source;
                }
                if (dm84 != null && !"queued".equals(dm84.getString("state"))
                        && !"searching".equals(dm84.getString("state"))) break;
                Thread.sleep(500);
            }
            assertNotNull("DM84 not found in executable sources", dm84);
            ArrayList<Bundle> variants = dm84.getParcelableArrayList("variants");
            report("sourceDiscovery sourceKey=" + sourceKey + " state=" + dm84.getString("state") + " detail="
                    + dm84.getString("detail") + " lines=" + (variants == null ? 0 : variants.size()));
            assertNotNull(variants);
            assertFalse("No exact E3 lines", variants.isEmpty());
            int successes = 0, attempted = 0, mediaDenials = 0;
            boolean allowDenial = "true".equals(InstrumentationRegistry.getArguments().getString("allowExpectedMediaDenial", "false"));
            for (Bundle variant : variants) {
                attempted++;
                long at = SystemClock.elapsedRealtime();
                try {
                    Bundle result = CatalogProviderClient.animekoSourceScan(context, subject, episode,
                            route, "choose", variant.getString("playback_url"));
                    boolean ok = result.getBoolean("ok") && !result.getString("playback_url", "").isEmpty();
                    report("sourceLine sourceKey=" + sourceKey + " channel=" + variant.getString("channel_name") + " ok=" + ok
                            + " format=" + result.getString("format") + " elapsedMs="
                            + (SystemClock.elapsedRealtime() - at));
                    if (ok) successes++;
                    else if (allowDenial && confirmedDenial(context, subject, episode, route, variant)) mediaDenials++;
                    if (ok && "true".equals(InstrumentationRegistry.getArguments()
                            .getString("enableMediaTransferAudit", "false"))) {
                        Bundle audit = CatalogProviderClient.compareMediaTransfer(context,
                                result.getString("playback_url"), result.getString("format"),
                                "true".equals(InstrumentationRegistry.getArguments().getString("media3First", "false")),
                                Long.parseLong(InstrumentationRegistry.getArguments().getString("benchmarkPositionMs", "0")));
                        report("transferObject host=" + audit.getString("host") + " format="
                                + audit.getString("format") + " offset=" + audit.getLong("offset")
                                + " requestedBytes=" + audit.getLong("requested_bytes") + " ranged=" + audit.getBoolean("ranged")
                                + " segmentDurationUs=" + audit.getLong("segment_duration_us")
                                + " positionMs=" + audit.getLong("position_ms")
                                + " sameCompleteBytes=" + audit.getBoolean("same_complete_bytes"));
                        ArrayList<Bundle> samples = audit.getParcelableArrayList("samples");
                        assertNotNull(samples);
                        for (Bundle sample : samples) report("transferSample reader=" + sample.getString("reader")
                                + " status=" + sample.getInt("status") + " bytes=" + sample.getLong("bytes")
                                + " availableBytes=" + sample.getLong("available_bytes")
                                + " elapsedMs=" + sample.getLong("elapsed_ms") + " headersMs="
                                + sample.getLong("headers_ms") + " firstMs=" + sample.getLong("first_byte_ms")
                                + " bytesPerSecond=" + sample.getLong("bytes_per_second")
                                + " error=" + sample.getString("error", "") + " cause=" + sample.getString("cause", "")
                                + " errorCode=" + sample.getInt("error_code") + " errorPhase=" + sample.getInt("error_phase"));
                    }
                    if (ok && "true".equals(InstrumentationRegistry.getArguments().getString("firstLineOnly", "false"))) break;
                } catch (Exception failed) {
                    report("dm84Line channel=" + variant.getString("channel_name") + " ok=false type="
                            + failed.getClass().getSimpleName() + " elapsedMs="
                            + (SystemClock.elapsedRealtime() - at));
                    if (allowDenial && confirmedDenial(context, subject, episode, route, variant)) mediaDenials++;
                }
            }
            assertTrue("No usable line resolved", successes > 0);
            assertEquals("An attempted line neither resolved nor had a confirmed media denial", attempted, successes + mediaDenials);
        } finally {
            CatalogProviderClient.animekoSourceScan(context, subject, episode, route, "close", "");
        }
    }

    private static boolean confirmedDenial(Context context, CatalogIdentity subject, CatalogIdentity episode,
            String route, Bundle variant) throws Exception {
        Bundle snapshot = CatalogProviderClient.animekoSourceScan(context, subject, episode, route, "snapshot", "");
        ArrayList<Bundle> sources = snapshot.getParcelableArrayList("sources");
        if (sources != null) for (Bundle source : sources) {
            ArrayList<Bundle> rows = source.getParcelableArrayList("variants");
            if (rows != null) for (Bundle row : rows) {
                if (!variant.getString("playback_url").equals(row.getString("playback_url"))) continue;
                String detail = row.getString("resolution_detail", "");
                boolean denied = "failed".equals(row.getString("resolution_state"))
                        && "media_probe".equals(row.getString("resolution_stage"))
                        && detail.matches("HTTP (401|403|404|410)");
                report("sourceRejection channel=" + variant.getString("channel_name") + " stage="
                        + row.getString("resolution_stage") + " detail=" + detail + " confirmedMediaDenial=" + denied);
                return denied;
            }
        }
        return false;
    }

    static void report(String text) {
        Bundle status = new Bundle(); status.putString("stream", "\n" + text + "\n");
        InstrumentationRegistry.getInstrumentation().sendStatus(0, status);
    }
}
