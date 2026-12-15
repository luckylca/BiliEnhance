package io.github.luckylca.bilienhance.data.media;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.util.Collections;

import static org.junit.Assert.*;

public final class SelectorEpisodeCacheTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private static SelectorEpisodeCache.Page page(String source, String subjectId, double sort) {
        AnimekoWebSelectorAdapter.SourceSubject subject = new AnimekoWebSelectorAdapter.SourceSubject(
                source, subjectId, "Fixture", "https://example.org/subject/" + subjectId, "", "", "2025");
        AnimekoWebSelectorAdapter.SourceEpisode episode = new AnimekoWebSelectorAdapter.SourceEpisode(
                source, subjectId, "episode-" + sort, "第" + sort + "集", "https://example.org/play/" + sort,
                sort, 0, "播放Ⅰ");
        return new SelectorEpisodeCache.Page(subject, Collections.singletonList(episode), false);
    }

    @Test public void reopeningStoreRetainsPageAndEpisodeIdentity() throws Exception {
        File dir = temporary.newFolder();
        new SelectorEpisodeCache(dir).put("animeko/subject/1|revision-a", page("source-a", "site-1", 125), 100, 1000);
        SelectorEpisodeCache.Page stored = new SelectorEpisodeCache(dir)
                .get("animeko/subject/1|revision-a", 200).get(0);
        assertEquals("source-a", stored.episodes.get(0).sourceKey);
        assertEquals("site-1", stored.episodes.get(0).subjectRemoteId);
        assertEquals(125, stored.episodes.get(0).sort, 0);
        assertEquals("播放Ⅰ", stored.episodes.get(0).channelName);
    }

    @Test public void anotherProviderSubjectOrSourceRevisionCannotReuseRecord() throws Exception {
        SelectorEpisodeCache cache = new SelectorEpisodeCache(temporary.newFolder());
        cache.put("animeko/subject/1|revision-a", page("source-a", "site-1", 1), 100, 1000);
        assertTrue(cache.get("bangumi/subject/1|revision-a", 200).isEmpty());
        assertTrue(cache.get("animeko/subject/2|revision-a", 200).isEmpty());
        assertTrue(cache.get("animeko/subject/1|revision-b", 200).isEmpty());
    }

    @Test public void expiryAndClockRollbackBothFailClosed() throws Exception {
        SelectorEpisodeCache cache = new SelectorEpisodeCache(temporary.newFolder());
        cache.put("scope", page("source-a", "site-1", 1), 100, 1000);
        assertTrue(cache.get("scope", 99).isEmpty());
        assertFalse(cache.get("scope", 1099).isEmpty());
        assertTrue(cache.get("scope", 1100).isEmpty());
    }

    @Test public void corruptDiskRecordFallsBackToOnline() throws Exception {
        File dir = temporary.newFolder();
        SelectorEpisodeCache cache = new SelectorEpisodeCache(dir);
        cache.put("scope", page("source-a", "site-1", 1), 100, 1000);
        Files.write(dir.listFiles()[0].toPath(), new byte[]{'{'});
        assertTrue(new SelectorEpisodeCache(dir).get("scope", 200).isEmpty());
    }

    @Test public void mismatchedEpisodeParentIsNeverWritten() throws Exception {
        SelectorEpisodeCache.Page a = page("source-a", "site-a", 1);
        SelectorEpisodeCache.Page b = page("source-b", "site-b", 1);
        SelectorEpisodeCache cache = new SelectorEpisodeCache(temporary.newFolder());
        cache.put("scope", new SelectorEpisodeCache.Page(a.subject, b.episodes, false), 100, 1000);
        assertTrue(cache.get("scope", 200).isEmpty());
    }

    @Test public void emptyRefreshDoesNotDestroyPreviousSuccessfulPage() throws Exception {
        SelectorEpisodeCache cache = new SelectorEpisodeCache(temporary.newFolder());
        SelectorEpisodeCache.Page good = page("source-a", "site-a", 1);
        cache.put("scope", good, 100, 1000);
        cache.put("scope", new SelectorEpisodeCache.Page(good.subject, Collections.emptyList(), false), 200, 1000);
        assertEquals(1, cache.get("scope", 300).size());
    }

    @Test public void refreshingAnotherPageDoesNotExtendAnOldPagesLifetime() throws Exception {
        SelectorEpisodeCache cache = new SelectorEpisodeCache(temporary.newFolder());
        cache.put("scope", page("source-a", "old-page", 1), 100, 100);
        cache.put("scope", page("source-a", "new-page", 1), 150, 1000);
        assertEquals(2, cache.get("scope", 199).size());
        assertEquals(1, cache.get("scope", 250).size());
        assertEquals("new-page", cache.get("scope", 250).get(0).subject.remoteId);
    }
}
