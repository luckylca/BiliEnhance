package io.github.luckylca.bilienhance.data.catalog;

import android.content.Context;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.SystemClock;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.media.AnimekoDefaultMediaSources;
import io.github.luckylca.bilienhance.data.media.AnimekoWebSelectorAdapter;
import java.util.ArrayList;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Opt-in real catalog/source diagnosis; reports titles and states, never playback addresses. */
public final class SourceTitleAuditDeviceTest {
    @Test public void selectedCatalogEpisodeReportsDiscoveryAndResolution() throws Exception {
        Bundle arguments = InstrumentationRegistry.getArguments();
        assumeTrue("Live title audit requires opt-in", "true".equals(arguments.getString("enableTitleAudit")));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject",
                arguments.getString("subject", "406306"));
        CatalogIdentity episode = CatalogIdentity.fromSource("animeko", "episode",
                arguments.getString("episode", "1202370"));
        String route = java.util.UUID.randomUUID().toString().replace("-", "");
        int discovered = 0;
        try {
            Bundle snapshot = null;
            long deadline = SystemClock.elapsedRealtime() + 100000;
            do {
                snapshot = CatalogProviderClient.animekoSourceScan(context, subject, episode,
                        route, "snapshot", "");
                if (snapshot.getInt("total") > 0 && snapshot.getInt("completed") >= snapshot.getInt("total")) break;
                Thread.sleep(500);
            } while (SystemClock.elapsedRealtime() < deadline);
            ArrayList<Bundle> sources = snapshot.getParcelableArrayList("sources");
            assertNotNull(sources);
            String preferred = arguments.getString("auditSourceKey", "");
            Bundle chosen = null;
            for (Bundle source : sources) {
                ArrayList<Bundle> variants = source.getParcelableArrayList("variants");
                int count = variants == null ? 0 : variants.size();
                report("titleSource key=" + source.getString("source_key") + " state="
                        + source.getString("state") + " detail=" + source.getString("detail") + " lines=" + count);
                if (count > 0) {
                    java.util.Set<Double> numbers = new java.util.TreeSet<>();
                    for (Bundle variant : variants) if (variant.containsKey("source_episode_sort"))
                        numbers.add(variant.getDouble("source_episode_sort"));
                    report("titleSourceNumbers key=" + source.getString("source_key") + " sourceSorts=" + numbers);
                }
                if (!"rss".equals(source.getString("kind"))) {
                    discovered += count;
                    if (count > 0 && (chosen == null || preferred.equals(source.getString("source_key"))))
                        chosen = variants.get(0);
                }
            }
            report("titleDiscovery subject=" + subject.remoteKey + " episode=" + episode.remoteKey + " lines=" + discovered);
            if (chosen != null && "true".equals(arguments.getString("resolveTitleAudit"))) {
                Bundle result = CatalogProviderClient.animekoSourceScan(context, subject, episode,
                        route, "choose", chosen.getString("playback_url"));
                report("titleResolution key=" + chosen.getString("source_key") + " ok=" + result.getBoolean("ok")
                        + " format=" + result.getString("format"));
                assertTrue(result.getBoolean("ok"));
            }
        } finally {
            CatalogProviderClient.animekoSourceScan(context, subject, episode, route, "close", "");
        }
        assertTrue("No online source matched exact catalog episode", discovered > 0);
    }

    @Test public void sourceSearchReportsPublicTitlesAndEpisodeNumbers() throws Exception {
        Bundle arguments = InstrumentationRegistry.getArguments();
        assumeTrue("Live title audit requires opt-in", "true".equals(arguments.getString("enableTitleAudit")));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String key = arguments.getString("auditSourceKey", "custom-source:dm84");
        AnimekoDefaultMediaSources.SourceConfig config = AnimekoDefaultMediaSources.loadExecutable(context).sources.stream()
                .filter(source -> key.equals(source.stableKey())).findFirst().orElseThrow(AssertionError::new);
        AnimekoWebSelectorAdapter adapter = new AnimekoWebSelectorAdapter(config, context);
        CancellationSignal signal = new CancellationSignal();
        for (AnimekoWebSelectorAdapter.SourceSubject row : adapter.searchSubjects("凡人修仙传", signal)) {
            report("publicTitle key=" + key + " title=" + row.name);
            if (!row.name.contains("凡人")) continue;
            java.util.List<AnimekoWebSelectorAdapter.SourceEpisode> episodes = adapter.listEpisodes(row, signal);
            report("publicEpisodes title=" + row.name + " count=" + episodes.size()
                    + " has1=" + episodes.stream().anyMatch(item -> item.sort == 1)
                    + " has76=" + episodes.stream().anyMatch(item -> item.sort == 76)
                    + " has77=" + episodes.stream().anyMatch(item -> item.sort == 77)
                    + " has124=" + episodes.stream().anyMatch(item -> item.sort == 124));
        }
    }

    @Test public void officialAliasesResolveExactSeriesNumberOnPublicSource() throws Exception {
        Bundle arguments = InstrumentationRegistry.getArguments();
        assumeTrue("Live title audit requires opt-in", "true".equals(arguments.getString("enableTitleAudit")));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subjectId = CatalogIdentity.fromSource("animeko", "subject", arguments.getString("subject", "406306"));
        String episodeId = arguments.getString("episode", "1202370");
        CancellationSignal signal = new CancellationSignal();
        CatalogModels.Subject subject = AnimekoCatalogSource.detail(subjectId, signal);
        java.util.List<CatalogModels.Episode> episodes = AnimekoCatalogSource.episodePage(subjectId, 0, signal).items;
        CatalogModels.Episode selected = episodes.stream().filter(item -> episodeId.equals(item.identity.remoteKey))
                .findFirst().orElseThrow(AssertionError::new);
        io.github.luckylca.bilienhance.data.media.SourceEpisodeRequest request =
                AnimekoCatalogSource.sourceRequest(subject, selected, episodes, signal);
        String key = arguments.getString("auditSourceKey", "custom-source:dm84");
        AnimekoDefaultMediaSources.SourceConfig source = AnimekoDefaultMediaSources.loadExecutable(context).sources.stream()
                .filter(item -> key.equals(item.stableKey())).findFirst().orElseThrow(AssertionError::new);
        AnimekoWebSelectorAdapter adapter = new AnimekoWebSelectorAdapter(source, context);
        java.util.List<AnimekoWebSelectorAdapter.MatchedEpisode> found = adapter.discoverEpisode(
                request, subject.airDate.length() >= 4 ? subject.airDate.substring(0, 4) : "", signal,
                state -> report("exactStage state=" + state));
        assertFalse("Public source must map the exact selected catalog episode", found.isEmpty());
        for (AnimekoWebSelectorAdapter.MatchedEpisode row : found) {
            report("exactSeriesMatch key=" + key + " title=" + row.subject.name
                    + " catalogSort=" + selected.sort + " local=" + request.localNumber
                    + " sourceSort=" + row.episode.sort + " channel=" + row.episode.channelName);
            assertTrue("Selected source episode must use a supported numbering system",
                    row.episode.sort == selected.sort || row.episode.sort == request.localNumber);
            if ("406306".equals(subjectId.remoteKey) && "凡人修仙传".equals(row.subject.name))
                assertEquals("A verified combined page must use series numbering", selected.sort, row.episode.sort, 0);
        }
    }

    private static void report(String text) {
        Bundle status = new Bundle(); status.putString("stream", "\n" + text + "\n");
        InstrumentationRegistry.getInstrumentation().sendStatus(0, status);
    }
}
