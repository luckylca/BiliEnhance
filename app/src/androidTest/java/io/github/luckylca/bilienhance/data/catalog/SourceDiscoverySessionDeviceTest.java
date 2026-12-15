package io.github.luckylca.bilienhance.data.catalog;

import android.content.Context;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.SystemClock;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.media.SelectorTestSite;
import io.github.luckylca.bilienhance.data.media.SourceEpisodeRequest;
import org.junit.Test;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.*;
import static org.junit.Assert.*;

public final class SourceDiscoverySessionDeviceTest {
    @Test public void knownDurationMedia3SelectionLeavesTheFirstManifestFetchToThePlayer() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        SourceEpisodeRequest original = SelectorTestSite.request(1);
        CatalogModels.Episode episode = new CatalogModels.Episode(original.episode.identity,
                original.subject.identity, 0, 1, "", "", "00:00:10", "", "", 0);
        SourceEpisodeRequest request = new SourceEpisodeRequest(original.subject, episode, 1,
                Collections.singletonList(episode), Collections.singletonMap(episode.identity.remoteKey, 1),
                Collections.emptySet(), false);
        try (SelectorTestSite site = new SelectorTestSite()) {
            site.hls = true;
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                    Collections.singletonList(site.config()), request.subject.identity, episode.identity, false, true);
            try {
                scan.start(context, () -> request, (owner, entry, selected) -> fail("not BT"));
                awaitCompleted(scan, 1);
                Bundle selected = scan.resolveNativePlayback(new CancellationSignal());
                assertEquals("m3u8", selected.getString("format"));
                assertEquals(10_000L, selected.getLong("duration_ms"));
                assertEquals(0, site.manifests.get());
                assertEquals(0, site.media.get());
            } finally { scan.close(); }
        }
    }
    @Test public void twoChannelsSharingAPlayerPageRemainSeparateSelectableCandidates() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        SourceEpisodeRequest request = SelectorTestSite.request(1);
        try (SelectorTestSite site = new SelectorTestSite()) {
            site.channelCopies = 2;
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                    Collections.singletonList(site.config()), request.subject.identity, request.episode.identity, false);
            try {
                scan.start(context, () -> request, (owner, entry, selected) -> fail("not BT"));
                awaitCompleted(scan, 1);
                java.util.ArrayList<Bundle> variants = scan.snapshot().<Bundle>getParcelableArrayList("sources")
                        .get(0).getParcelableArrayList("variants");
                assertEquals(2, variants.size());
                assertNotEquals(variants.get(0).getString("candidate_id"), variants.get(1).getString("candidate_id"));
                assertNotEquals(variants.get(0).getString("channel_name"), variants.get(1).getString("channel_name"));
                assertEquals(0, site.players.get());
            } finally { scan.close(); }
        }
    }
    @Test public void nativeStartupHonorsTheRememberedSourceBeforeFasterSourceOrder() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        SourceEpisodeRequest request = SelectorTestSite.request(1);
        android.content.SharedPreferences preferences = context.getSharedPreferences("animeko_source_preference", Context.MODE_PRIVATE);
        String previous = preferences.getString(request.subject.identity.key, null);
        try (SelectorTestSite first = new SelectorTestSite(); SelectorTestSite remembered = new SelectorTestSite()) {
            first.nativeRange = remembered.nativeRange = true;
            remembered.sourceId = "2k-dongman";
            preferences.edit().putString(request.subject.identity.key, remembered.config().stableKey()).commit();
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                    java.util.Arrays.asList(first.config(), remembered.config()), request.subject.identity, request.episode.identity, false);
            try {
                scan.start(context, () -> request, (owner, entry, selected) -> fail("not BT"));
                awaitCompleted(scan, 2);
                Bundle selected = scan.resolveNativePlayback(new CancellationSignal());
                assertEquals(remembered.config().stableKey(), selected.getString("source_key"));
                assertEquals(0, first.players.get());
            } finally { scan.close(); }
        } finally {
            if (previous == null) preferences.edit().remove(request.subject.identity.key).commit();
            else preferences.edit().putString(request.subject.identity.key, previous).commit();
        }
    }
    @Test public void remoteMedia3ReadsManifestButDoesNotDownloadHlsMediaTwice() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        try (SelectorTestSite site = new SelectorTestSite()) {
            site.hls = true;
            site.hlsSegmentStatus = 503;
            SourceEpisodeRequest request = SelectorTestSite.request(1);
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                    Collections.singletonList(site.config()), request.subject.identity,
                    request.episode.identity, false, true);
            try {
                scan.start(context, () -> request, (owner, entry, selected) -> fail("not BT"));
                awaitCompleted(scan, 1);
                Bundle selected = scan.resolveNativePlayback(new CancellationSignal());
                assertEquals("m3u8", selected.getString("format"));
                assertEquals(10_000L, selected.getLong("duration_ms"));
                assertEquals("Engine opens media once; resolver must not fetch an opening segment", 0, site.media.get());
            } finally { scan.close(); }
        }
    }

    @Test public void closingNativeRaceCancelsEveryActiveExtraction() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (SelectorTestSite first = new SelectorTestSite(); SelectorTestSite second = new SelectorTestSite()) {
            first.blockPlayer = second.blockPlayer = true;
            first.nativeRange = second.nativeRange = true; second.sourceId = "2k-dongman";
            SourceEpisodeRequest request = SelectorTestSite.request(1);
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                    java.util.Arrays.asList(first.config(), second.config()), request.subject.identity, request.episode.identity, false);
            try {
                scan.start(context, () -> request, (owner, entry, selected) -> fail("not BT"));
                awaitCompleted(scan, 2);
                Future<Bundle> automatic = worker.submit(() -> scan.resolveNativePlayback(new CancellationSignal()));
                assertTrue(first.playerRequested.await(3, TimeUnit.SECONDS));
                assertTrue(second.playerRequested.await(3, TimeUnit.SECONDS));
                scan.close();
                try { automatic.get(3, TimeUnit.SECONDS); fail("A closed scan returned a winner"); }
                catch (ExecutionException expected) { assertNotNull(expected.getCause()); }
                first.releasePlayer.countDown(); second.releasePlayer.countDown();
                assertEquals(0, first.media.get()); assertEquals(0, second.media.get());
            } finally { scan.close(); }
        } finally { worker.shutdownNow(); }
    }

    @Test public void manualSelectionSupersedesTheWholeNativeRaceAndKeepsItsRoute() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (SelectorTestSite first = new SelectorTestSite(); SelectorTestSite second = new SelectorTestSite();
                SelectorTestSite manual = new SelectorTestSite()) {
            first.blockPlayer = second.blockPlayer = true;
            first.nativeRange = second.nativeRange = manual.nativeRange = true;
            second.sourceId = "2k-dongman"; manual.sourceId = "girigiri-ai-dongman";
            SourceEpisodeRequest request = SelectorTestSite.request(1);
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                    java.util.Arrays.asList(first.config(), second.config(), manual.config()),
                    request.subject.identity, request.episode.identity, false);
            try {
                scan.start(context, () -> request, (owner, entry, selected) -> fail("not BT"));
                awaitCompleted(scan, 3);
                String manualId = scan.snapshot().<Bundle>getParcelableArrayList("sources").get(2)
                        .<Bundle>getParcelableArrayList("variants").get(0).getString("playback_url");
                Future<Bundle> automatic = worker.submit(() -> scan.resolveNativePlayback(new CancellationSignal()));
                assertTrue(first.playerRequested.await(3, TimeUnit.SECONDS));
                assertTrue(second.playerRequested.await(3, TimeUnit.SECONDS));
                Bundle selected = scan.choose(manualId);
                try { automatic.get(3, TimeUnit.SECONDS); fail("Automatic race overrode a manual selection"); }
                catch (ExecutionException expected) { assertNotNull(expected.getCause()); }
                assertEquals(manual.config().stableKey(), selected.getString("source_key"));
                assertEquals(200_000L, io.github.luckylca.bilienhance.data.media.AuthorizedMediaProxy
                        .probeMp4OpeningRange(selected.getString("playback_url")));
                first.releasePlayer.countDown(); second.releasePlayer.countDown();
                assertEquals(0, first.media.get()); assertEquals(0, second.media.get());
            } finally { scan.close(); }
        } finally { worker.shutdownNow(); }
    }

    @Test public void nativeSelectionDoesNotWaitForABlockedPreferredPlayerPage() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (SelectorTestSite slow = new SelectorTestSite(); SelectorTestSite good = new SelectorTestSite()) {
            slow.blockPlayer = true; slow.nativeRange = true;
            good.sourceId = "2k-dongman"; good.nativeRange = true;
            SourceEpisodeRequest request = SelectorTestSite.request(1);
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                    java.util.Arrays.asList(slow.config(), good.config()), request.subject.identity, request.episode.identity, false);
            try {
                scan.start(context, () -> request, (owner, entry, selected) -> fail("not BT"));
                awaitCompleted(scan, 2);
                Future<Bundle> resolving = worker.submit(() -> scan.resolveNativePlayback(new CancellationSignal()));
                assertTrue(slow.playerRequested.await(3, TimeUnit.SECONDS));
                Bundle selected = resolving.get(3, TimeUnit.SECONDS);
                assertEquals(good.config().stableKey(), selected.getString("source_key"));
                assertEquals("The slow origin is still blocked, so it did not decide the result", 1L,
                        slow.releasePlayer.getCount());
            } finally { scan.close(); }
        } finally { worker.shutdownNow(); }
    }

    @Test public void nativeRecoveryCanReachAFourthDistinctVerifiedSource() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        try (SelectorTestSite first = new SelectorTestSite(); SelectorTestSite second = new SelectorTestSite();
                SelectorTestSite third = new SelectorTestSite(); SelectorTestSite fourth = new SelectorTestSite()) {
            second.sourceId = "2k-dongman"; third.sourceId = "girigiri-ai-dongman";
            fourth.sourceId = "jibi-dongman";
            first.nativeRange = second.nativeRange = third.nativeRange = fourth.nativeRange = true;
            SourceEpisodeRequest request = SelectorTestSite.request(1);
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                    java.util.Arrays.asList(first.config(), second.config(), third.config(), fourth.config()),
                    request.subject.identity, request.episode.identity, false);
            try {
                scan.start(context, () -> request, (owner, entry, selected) -> fail("not BT"));
                awaitCompleted(scan, 4);
                java.util.Set<String> sources = new java.util.HashSet<>();
                String failed = "";
                for (int i = 0; i < 4; i++) {
                    Bundle selected = scan.resolveNativePlayback(failed, new CancellationSignal());
                    assertFalse("There are still untried sources after three successes", selected.isEmpty());
                    assertTrue(sources.add(selected.getString("source_key")));
                    failed = selected.getString("playback_url");
                }
                assertTrue("An exhausted scan must stop", scan.resolveNativePlayback(failed, new CancellationSignal()).isEmpty());
            } finally { scan.close(); }
        }
    }

    private static void awaitCompleted(AnimekoAutoPlayback.Scan scan, int count) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 5000;
        while (scan.snapshot().getInt("completed") < count && SystemClock.elapsedRealtime() < deadline) Thread.sleep(20);
        assertEquals(count, scan.snapshot().getInt("completed"));
    }

    @Test public void nativeSelectionSkipsAnHlsManifestWhoseOpeningSegmentReturns403() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        try (SelectorTestSite bad = new SelectorTestSite(); SelectorTestSite good = new SelectorTestSite()) {
            bad.hls = true; bad.hlsSegmentStatus = 403;
            good.nativeRange = true; good.sourceId = "2k-dongman";
            SourceEpisodeRequest request = SelectorTestSite.request(1);
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                    java.util.Arrays.asList(bad.config(), good.config()), request.subject.identity, request.episode.identity, false);
            try {
                scan.start(context, () -> request, (owner, entry, selected) -> fail("not BT"));
                long deadline = SystemClock.elapsedRealtime() + 5000;
                while (scan.snapshot().getInt("completed") < 2 && SystemClock.elapsedRealtime() < deadline) Thread.sleep(20);
                Bundle selected = scan.resolveNativePlayback(null);
                assertEquals("A readable playlist must not hide forbidden media", good.config().stableKey(), selected.getString("source_key"));
                assertTrue(bad.media.get() > 0);
                ArrayList<Bundle> sources = scan.snapshot().getParcelableArrayList("sources");
                assertEquals("failed", sources.get(0).<Bundle>getParcelableArrayList("variants").get(0).getString("resolution_state"));
            } finally { scan.close(); }
        }
    }
    @Test public void refreshingDiscoveryDoesNotCloseTheCurrentlyPlayingHttpClient() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        SourceEpisodeRequest request = SelectorTestSite.request(1);
        io.github.luckylca.bilienhance.data.media.NativeProxyTransportDeviceTest.assertCurrentClientSurvivesDiscoveryClose(route -> {
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context, Collections.emptyList(),
                    request.subject.identity, request.episode.identity, false);
            scan.routes.register(route);
            scan.selectedRoutes.add(route);
            scan.close();
        });
    }
    @Test public void startupRecoverySkipsASecondCandidateThatCannotResolve() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        try (SelectorTestSite first = new SelectorTestSite(); SelectorTestSite bad = new SelectorTestSite();
                SelectorTestSite good = new SelectorTestSite()) {
            first.nativeRange = true;
            bad.sourceId = "2k-dongman";
            good.sourceId = "girigiri-ai-dongman";
            good.nativeRange = true;
            SourceEpisodeRequest request = SelectorTestSite.request(1);
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                    java.util.Arrays.asList(first.config(), bad.config(), good.config()),
                    request.subject.identity, request.episode.identity, false);
            try {
                scan.start(context, () -> request, (owner, entry, selected) -> fail("not BT"));
                long deadline = SystemClock.elapsedRealtime() + 10_000;
                while (scan.snapshot().getInt("completed") < 3 && SystemClock.elapsedRealtime() < deadline)
                    Thread.sleep(20);
                assertEquals(3, scan.snapshot().getInt("completed"));
                Bundle initial = scan.resolveNativePlayback(new CancellationSignal());
                assertEquals(first.config().stableKey(), initial.getString("source_key"));
                Bundle replacement = scan.resolveNativePlayback(initial.getString("playback_url"), new CancellationSignal());
                assertEquals(good.config().stableKey(), replacement.getString("source_key"));
                assertEquals("failed", scan.snapshot().<Bundle>getParcelableArrayList("sources").get(1)
                        .<Bundle>getParcelableArrayList("variants").get(0).getString("resolution_state"));
                assertEquals("media_probe", scan.snapshot().<Bundle>getParcelableArrayList("sources").get(1)
                        .<Bundle>getParcelableArrayList("variants").get(0).getString("resolution_stage"));
            } finally { scan.close(); }
        }
    }

    @Test public void automaticPlaybackSkipsFailedParsingAndPublishesBothOutcomes() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        try (SelectorTestSite bad = new SelectorTestSite(); SelectorTestSite good = new SelectorTestSite()) {
            good.nativeRange = true;
            good.sourceId = "2k-dongman";
            SourceEpisodeRequest request = SelectorTestSite.request(1);
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                    java.util.Arrays.asList(bad.config(), good.config()), request.subject.identity, request.episode.identity, false);
            try {
                scan.start(context, () -> request, (owner, entry, selected) -> fail("not BT"));
                long deadline = SystemClock.elapsedRealtime() + 10_000;
                while (scan.snapshot().getInt("completed") < 2 && SystemClock.elapsedRealtime() < deadline)
                    Thread.sleep(20);
                assertEquals(2, scan.snapshot().getInt("completed"));
                Bundle winner = scan.resolveNativePlayback(new CancellationSignal());
                assertEquals(good.config().stableKey(), winner.getString("source_key"));
                ArrayList<Bundle> sources = scan.snapshot().getParcelableArrayList("sources");
                Bundle failed = sources.get(0).<Bundle>getParcelableArrayList("variants").get(0);
                Bundle passed = sources.get(1).<Bundle>getParcelableArrayList("variants").get(0);
                assertEquals("failed", failed.getString("resolution_state"));
                assertEquals("resolved", passed.getString("resolution_state"));
                assertEquals(winner.getString("playback_url"), passed.getString("resolved_playback_url"));
            } finally { scan.close(); }
        }
    }

    @Test public void nativeSelectionResolvesTheCandidateAndPublishesRealMp4RangeLength() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        try (SelectorTestSite site = new SelectorTestSite()) {
            site.nativeRange = true;
            SourceEpisodeRequest request = SelectorTestSite.request(1);
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                    Collections.singletonList(site.config()), request.subject.identity, request.episode.identity, false);
            try {
                scan.start(context, () -> request, (owner, entry, selected) -> fail("not BT"));
                String candidate = awaitCandidate(scan);
                assertEquals(0, site.media.get());
                Bundle resolved = scan.choose(candidate, null, false);
                assertEquals("mp4", resolved.getString("format"));
                assertEquals(200_000L, resolved.getLong("media_bytes"));
                assertFalse(resolved.getBoolean("needs_resolution"));
                assertTrue(site.media.get() > 0);
                Bundle encoded = CatalogProvider.encodeNativePlayback(new ArrayList<>(Collections.singletonList(resolved)), 0, false);
                assertEquals(0, encoded.getInt("source_index", -1));
                ArrayList<Bundle> variants = encoded.getParcelableArrayList("variants");
                assertEquals(0, variants.get(0).getInt("source_index", -1));
                assertTrue(scan.resolveNativePlayback(resolved.getString("playback_url"), null).isEmpty());
            } finally { scan.close(); }
        }
    }
    @Test public void automaticOpeningDoesNotOverwriteTheRememberedManualSource() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        SourceEpisodeRequest request = SelectorTestSite.request(1);
        android.content.SharedPreferences preferences = context.getSharedPreferences(
                "animeko_source_preference", Context.MODE_PRIVATE);
        String key = request.subject.identity.key;
        String previous = preferences.getString(key, null);
        String manual = "animeko-source:css1:girigiri-ai-dongman";
        try (SelectorTestSite site = new SelectorTestSite()) {
            preferences.edit().putString(key, manual).apply();
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                    Collections.singletonList(site.config()), request.subject.identity, request.episode.identity, true);
            try {
                scan.start(context, () -> request, (owner, entry, selected) -> fail("fixture is not BT"));
                String candidate = awaitCandidate(scan);
                Bundle resolved = scan.choose(candidate, null, false);
                assertEquals("mp4", resolved.getString("format"));
                assertEquals("1080P", resolved.getString("declared_resolution"));
                assertEquals(Collections.singletonList("CHS"), resolved.getStringArrayList("subtitle_languages"));
                assertEquals(candidate, resolved.getString("candidate_id"));
                assertEquals(manual, preferences.getString(key, ""));
                scan.choose(candidate, null, true);
                assertEquals(site.config().stableKey(), preferences.getString(key, ""));
            } finally { scan.close(); }
        } finally {
            if (previous == null) preferences.edit().remove(key).apply();
            else preferences.edit().putString(key, previous).apply();
        }
    }
    @Test public void cancellingOnlyTheSelectionKeepsDiscoveryAndAllowsAnotherAttempt() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (SelectorTestSite site = new SelectorTestSite()) {
            SourceEpisodeRequest request = SelectorTestSite.request(1);
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                    Collections.singletonList(site.config()), request.subject.identity, request.episode.identity, true);
            try {
                scan.start(context, () -> request, (owner, entry, selected) -> fail("fixture is not BT"));
                String candidate = awaitCandidate(scan);
                site.blockPlayer = true;
                CancellationSignal selection = new CancellationSignal();
                Future<Bundle> resolving = worker.submit(() -> scan.choose(candidate, selection));
                assertTrue(site.playerRequested.await(5, TimeUnit.SECONDS));
                selection.cancel();
                try {
                    resolving.get(5, TimeUnit.SECONDS);
                    fail("Cancelled selection returned a playback route");
                } catch (ExecutionException expected) { assertNotNull(expected.getCause()); }
                assertEquals(1, scan.snapshot().getInt("completed"));
                site.blockPlayer = false;
                site.releasePlayer.countDown();
                Bundle retried = scan.choose(candidate);
                assertEquals("mp4", retried.getString("format"));
                assertEquals(candidate, retried.getString("candidate_id"));
                assertTrue(retried.getString("playback_url").startsWith("http://127.0.0.1:"));
            } finally { scan.close(); }
        } finally { worker.shutdownNow(); }
    }

    @Test public void resolvingCandidateDoesNotBlockStatusAndClosingCancelsIt() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try (SelectorTestSite site = new SelectorTestSite()) {
            site.blockPlayer = true;
            SourceEpisodeRequest request = SelectorTestSite.request(1);
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                    Collections.singletonList(site.config()), request.subject.identity, request.episode.identity, true);
            try {
                scan.start(context, () -> request, (owner, entry, selected) -> fail("fixture is not BT"));
                String candidate = awaitCandidate(scan);
                assertTrue(candidate.startsWith("candidate:"));
                String selected = candidate;
                Future<Bundle> resolving = workers.submit(() -> scan.choose(selected));
                assertTrue("Selected page request started", site.playerRequested.await(5, TimeUnit.SECONDS));
                Bundle status = workers.submit(scan::snapshot).get(500, TimeUnit.MILLISECONDS);
                assertEquals(1, status.getInt("completed"));
                Bundle variant = status.<Bundle>getParcelableArrayList("sources").get(0)
                        .<Bundle>getParcelableArrayList("variants").get(0);
                assertEquals("resolving", variant.getString("resolution_state"));
                scan.close();
                try {
                    resolving.get(5, TimeUnit.SECONDS);
                    fail("A closed episode session must not return a new playback route");
                } catch (ExecutionException expected) {
                    assertNotNull(expected.getCause());
                }
                assertEquals("Cancelled extraction must not touch the CDN", 0, site.media.get());
            } finally { scan.close(); }
        } finally { workers.shutdownNow(); }
    }

    private static String awaitCandidate(AnimekoAutoPlayback.Scan scan) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 10_000;
        while (SystemClock.elapsedRealtime() < deadline) {
            ArrayList<Bundle> sources = scan.snapshot().getParcelableArrayList("sources");
            if (sources != null) for (Bundle source : sources) {
                ArrayList<Bundle> variants = source.getParcelableArrayList("variants");
                if (variants != null && !variants.isEmpty()) return variants.get(0).getString("playback_url");
            }
            Thread.sleep(20);
        }
        fail("Discovery should publish an episode without loading its player page");
        return null;
    }
}
