package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.CancellationSignal;
import android.util.Log;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

/** Real-network identity census; completion never means that a source played video. */
public final class CanonicalSourceCensusDeviceTest {
    private static final String TAG = "BCFCanonicalCensus";
    private static final String QUERY = "葬送的芙莉莲";

    @Test public void probeProductionFallbackFromSenzhiwuToWedm() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogModels.Page<CatalogModels.Subject> search = CatalogProviderClient.search(context,
                "animeko_src_senzhiwu-dongman", QUERY, 0, null);
        CatalogModels.Subject chosen = null;
        for (CatalogModels.Subject row : search.items) {
            if (QUERY.equals(row.title)) {
                if (chosen != null) throw new AssertionError("ambiguous original subject");
                chosen = row;
            }
        }
        assertNotNull("original source did not provide an exact subject", chosen);
        CatalogModels.Page<CatalogModels.Episode> episodes = CatalogProviderClient.episodes(
                context, chosen.identity, 0, QUERY, null);
        CatalogModels.Episode selected = null;
        for (CatalogModels.Episode item : episodes.items) {
            if (item.type == 0 && Math.abs(item.sort - 1) < 0.0001) {
                if (selected != null) throw new AssertionError("ambiguous original episode");
                selected = item;
            }
        }
        assertNotNull("original source did not provide episode one", selected);
        long start = android.os.SystemClock.elapsedRealtime();
        android.os.Bundle result = CatalogProviderClient.probeCrossSourceFallback(context,
                chosen.identity, selected.identity, QUERY, "animeko_src_wedm", null);
        boolean passed = result.getBoolean("media_probe_passed", false);
        Log.i(TAG, "fallback senzhiwu_to_wedm mediaProbe=" + passed + " format="
                + result.getString("format", "none") + " elapsedMs="
                + (android.os.SystemClock.elapsedRealtime() - start));
        assertTrue("real candidate did not complete canonical mapping and media probe", passed);
        assertEquals("animeko-source:css1:wedm", result.getString("source_key"));
    }

    @Test public void retainCrossSourceCandidateOnlyForMatchingCanonicalEpisode() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogModels.Page<CatalogModels.Subject> search = CatalogProviderClient.search(context,
                "animeko_src_senzhiwu-dongman", QUERY, 0, null);
        CatalogModels.Subject chosen = null;
        for (CatalogModels.Subject row : search.items) {
            if (QUERY.equals(row.title)) {
                if (chosen != null) throw new AssertionError("ambiguous original subject");
                chosen = row;
            }
        }
        assertNotNull("original source did not provide an exact subject", chosen);
        CatalogModels.Page<CatalogModels.Episode> episodes = CatalogProviderClient.episodes(
                context, chosen.identity, 0, QUERY, null);
        CatalogModels.Episode selected = null;
        for (CatalogModels.Episode item : episodes.items) {
            if (item.type == 0 && Math.abs(item.sort - 1) < 0.0001) {
                if (selected != null) throw new AssertionError("ambiguous original episode");
                selected = item;
            }
        }
        assertNotNull("original source did not provide episode one", selected);
        android.os.IBinder client = new android.os.Binder();
        try {
            CatalogProviderClient.resolveLabCandidate(context, chosen.identity, selected.identity,
                    CatalogIdentity.fromSource("animeko", "episode", "1227088"), QUERY,
                    "animeko_src_wedm", client, null);
            throw new AssertionError("incorrect standard episode must be rejected");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("selected_candidate_unavailable"));
        }
        android.os.Bundle result = CatalogProviderClient.resolveLabCandidate(context,
                chosen.identity, selected.identity,
                CatalogIdentity.fromSource("animeko", "episode", "1227087"), QUERY,
                "animeko_src_wedm", client, null);
        String route = result.getString("playback_url", "");
        assertEquals("animeko-source:css1:wedm", result.getString("source_key"));
        assertTrue("claimed candidate route missing", !route.isEmpty());
        assertTrue("candidate route was not released", CatalogProviderClient.releaseLabRoute(context, route));
    }

    @Test public void reportIndependentSourceIdentityStages() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String[] providers = {"animeko_src_senzhiwu-dongman", "animeko_src_wedm",
                "animeko_src_xifan-dongman", "animeko_src_girigiri-ai-dongman"};
        ExecutorService pool = Executors.newFixedThreadPool(providers.length);
        ArrayList<Future<String>> futures = new ArrayList<>();
        ArrayList<CancellationSignal> signals = new ArrayList<>();
        long deadline = android.os.SystemClock.elapsedRealtime() + 120_000L;
        try {
            for (String provider : providers) {
                CancellationSignal signal = new CancellationSignal();
                signals.add(signal);
                futures.add(pool.submit(() -> censusOne(context, provider, signal)));
            }
            int reports = 0;
            for (int i = 0; i < providers.length; i++) {
                long remaining = Math.max(1, deadline - android.os.SystemClock.elapsedRealtime());
                try {
                    Log.i(TAG, futures.get(i).get(remaining, TimeUnit.MILLISECONDS));
                } catch (java.util.concurrent.TimeoutException timedOut) {
                    signals.get(i).cancel();
                    Log.i(TAG, "source=" + providers[i] + " stage=timeout");
                }
                reports++;
            }
            assertEquals(providers.length, reports);
        } finally {
            for (CancellationSignal signal : signals) signal.cancel();
            pool.shutdownNow();
        }
    }

    private static String censusOne(Context context, String provider, CancellationSignal signal) {
        String stage = "search";
        try {
            CatalogModels.Page<CatalogModels.Subject> search =
                    CatalogProviderClient.search(context, provider, QUERY, 0, signal);
            CatalogModels.Subject selected = null;
            for (CatalogModels.Subject row : search.items) {
                if (!QUERY.equals(row.title)) continue;
                if (selected != null && !selected.identity.equals(row.identity))
                    return "source=" + provider + " stage=search outcome=ambiguous";
                selected = row;
            }
            if (selected == null) return "source=" + provider + " stage=search outcome=no_exact_row";
            stage = "detail";
            CatalogModels.Subject detail = CatalogProviderClient.detail(context, selected.identity, QUERY, signal);
            stage = "episodes";
            CatalogModels.Page<CatalogModels.Episode> episodes =
                    CatalogProviderClient.episodes(context, selected.identity, 0, QUERY, signal);
            CatalogModels.Episode first = null;
            for (CatalogModels.Episode item : episodes.items) {
                if (item.type == 0 && Math.abs(item.sort - 1) < 0.0001) {
                    if (first != null) return "source=" + provider + " stage=episodes outcome=ambiguous";
                    first = item;
                }
            }
            if (first == null) return "source=" + provider + " stage=episodes outcome=no_episode_one";
            stage = "canonical";
            CatalogProviderClient.CanonicalEpisodeMatch match = CatalogProviderClient.matchCanonicalEpisode(
                    context, selected.identity, first.identity, QUERY, signal);
            return "source=" + provider + " stage=" + stage + " outcome=" + match.status
                    + " yearPresent=" + !CanonicalMatchPolicy.year(detail.airDate).isEmpty()
                    + " standardSubject=" + (match.subject == null ? "none" : match.subject.remoteKey)
                    + " standardEpisode=" + (match.episode == null ? "none" : match.episode.remoteKey);
        } catch (Exception failure) {
            return "source=" + provider + " stage=" + stage + " outcome=error type="
                    + failure.getClass().getSimpleName();
        }
    }
}
