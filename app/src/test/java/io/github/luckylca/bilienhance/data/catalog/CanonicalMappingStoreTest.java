package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** A site episode's standard identity survives a process restart and never crosses providers. */
public final class CanonicalMappingStoreTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private static final long NOW = 1_800_000_000_000L;
    private static final CatalogIdentity SITE_SUBJECT = CatalogIdentity.fromSource(
            "animeko_src_senzhiwu-dongman", "subject", "4242");
    private static final CatalogIdentity SITE_EPISODE = CatalogIdentity.fromSource(
            "animeko_src_senzhiwu-dongman", "episode", "4242-1");
    private static final CatalogIdentity STANDARD_SUBJECT =
            CatalogIdentity.fromSource("animeko", "subject", "400602");
    private static final CatalogIdentity STANDARD_EPISODE =
            CatalogIdentity.fromSource("animeko", "episode", "1227087");

    private File storeFile() throws Exception {
        return new File(folder.getRoot(), "canonical-mapping.json");
    }

    private CanonicalMappingStore store() throws Exception {
        return new CanonicalMappingStore(storeFile());
    }

    private void record(CanonicalMappingStore store, long nowMs) {
        store.record(SITE_SUBJECT, SITE_EPISODE, "葬送的芙莉莲",
                STANDARD_SUBJECT, STANDARD_EPISODE, nowMs);
    }

    @Test public void aRecordedMappingIsReadBackInAFreshStore() throws Exception {
        record(store(), NOW);
        CanonicalMappingStore reopened = store();
        CanonicalMappingStore.Entry entry = reopened.lookup(SITE_EPISODE, NOW + 1_000L);
        assertNotNull(entry);
        assertEquals("400602", entry.standardSubjectKey);
        assertEquals("1227087", entry.standardEpisodeKey);
        assertEquals("葬送的芙莉莲", entry.query);
        assertEquals(STANDARD_EPISODE, entry.standardEpisode());
        assertEquals(STANDARD_SUBJECT, entry.standardSubject());
    }

    @Test public void recordingTheSameEpisodeReplacesInsteadOfDuplicating() throws Exception {
        CanonicalMappingStore store = store();
        record(store, NOW);
        store.record(SITE_SUBJECT, SITE_EPISODE, "芙莉莲",
                STANDARD_SUBJECT, CatalogIdentity.fromSource("animeko", "episode", "1227088"),
                NOW + 10L);
        assertEquals(1, store().size());
        assertEquals("1227088", store().lookup(SITE_EPISODE, NOW + 20L).standardEpisodeKey);
    }

    @Test public void anotherProviderNeverReusesTheMapping() throws Exception {
        CanonicalMappingStore store = store();
        record(store, NOW);
        assertNull(store.lookup(CatalogIdentity.fromSource(
                "animeko_src_wedm", "episode", "4242-1"), NOW));
        assertNull(store.lookup(CatalogIdentity.fromSource(
                "animeko_src_senzhiwu-dongman", "episode", "4242-2"), NOW));
    }

    @Test public void anExpiredMappingIsDroppedAndMustBeRedone() throws Exception {
        CanonicalMappingStore store = store();
        record(store, NOW);
        assertNotNull(store.lookup(SITE_EPISODE, NOW + CanonicalMappingStore.TTL_MS));
        assertNull(store.lookup(SITE_EPISODE, NOW + CanonicalMappingStore.TTL_MS + 1L));
        assertEquals(0, store().size());
    }

    @Test public void aClockThatWentBackwardsIsNotTrusted() throws Exception {
        CanonicalMappingStore store = store();
        record(store, NOW);
        assertNull(store.lookup(SITE_EPISODE, NOW - 60_000L));
    }

    @Test public void nonStandardOrNonNumericIdsAreRefused() throws Exception {
        CanonicalMappingStore store = store();
        store.record(SITE_SUBJECT, SITE_EPISODE, "芙莉莲",
                CatalogIdentity.fromSource("bangumi", "subject", "400602"),
                CatalogIdentity.fromSource("animeko", "episode", "1227087"), NOW);
        store.record(SITE_SUBJECT, SITE_EPISODE, "芙莉莲",
                STANDARD_SUBJECT, CatalogIdentity.fromSource("animeko", "episode", "abc"), NOW);
        assertNull(store.lookup(SITE_EPISODE, NOW));
        assertEquals(0, store.size());
    }

    @Test public void theTableStaysBoundedAndDropsTheLeastRecentlyUsed() throws Exception {
        CatalogMappingFixture fixture = new CatalogMappingFixture();
        CanonicalMappingStore store = store();
        for (int index = 0; index < CanonicalMappingStore.CAPACITY + 8; index++) {
            fixture.record(store, "animeko_src_jibi-dongman", "ep-" + index, 900000 + index, NOW + index);
        }
        assertEquals(CanonicalMappingStore.CAPACITY, store.size());
        CanonicalMappingStore reopened = store();
        assertEquals(CanonicalMappingStore.CAPACITY, reopened.size());
        // The first eight were the least recently used and are gone; the newest survive.
        assertNull(reopened.lookup(CatalogIdentity.fromSource(
                "animeko_src_jibi-dongman", "episode", "ep-0"), NOW + 500));
        assertNotNull(reopened.lookup(CatalogIdentity.fromSource(
                "animeko_src_jibi-dongman", "episode", "ep-" + (CanonicalMappingStore.CAPACITY + 7)),
                NOW + 500));
    }

    @Test public void aCorruptFileIsTreatedAsEmptyAndRebuilt() throws Exception {
        File target = storeFile();
        try (FileOutputStream stream = new FileOutputStream(target)) {
            stream.write("{\"version\":1,\"entries\":[{\"sitePro".getBytes(StandardCharsets.UTF_8));
        }
        CanonicalMappingStore store = store();
        assertNull(store.lookup(SITE_EPISODE, NOW));
        record(store, NOW);
        assertNotNull(store().lookup(SITE_EPISODE, NOW + 1L));
        assertTrue(target.isFile());
        assertTrue(!new File(target.getPath() + ".tmp").exists());
    }

    @Test public void aStoreWithoutAFileStillServesTheCurrentProcess() throws Exception {
        CanonicalMappingStore store = new CanonicalMappingStore(null);
        record(store, NOW);
        assertNotNull(store.lookup(SITE_EPISODE, NOW));
        assertEquals(1, store.size());
    }

    /** Builds records for the eviction case without repeating the identity plumbing. */
    private static final class CatalogMappingFixture {
        void record(CanonicalMappingStore store, String provider, String episodeKey,
                    long standardEpisodeId, long nowMs) {
            store.record(CatalogIdentity.fromSource(provider, "subject", "4242"),
                    CatalogIdentity.fromSource(provider, "episode", episodeKey),
                    "keyword",
                    CatalogIdentity.fromSource("animeko", "subject", "400602"),
                    CatalogIdentity.fromSource("animeko", "episode",
                            Long.toString(standardEpisodeId)),
                    nowMs);
        }
    }
}
