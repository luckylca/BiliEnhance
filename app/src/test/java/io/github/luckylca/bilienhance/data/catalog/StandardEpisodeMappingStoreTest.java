package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public final class StandardEpisodeMappingStoreTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private static CatalogIdentity site(int episode) {
        return CatalogIdentity.fromSource("animeko_src_wedm", "episode", "wedm|ep|" + episode);
    }

    private static CatalogIdentity standard(int episode) {
        return CatalogIdentity.fromSource("animeko", "episode", String.valueOf(episode));
    }

    @Test public void aMappingSurvivesARestart() throws Exception {
        File dir = folder.newFolder("mappings");
        StandardEpisodeMappingStore first = new StandardEpisodeMappingStore(dir);
        first.load();
        assertTrue(first.put(site(1), standard(1227087), 1_700_000_000_000L));

        StandardEpisodeMappingStore reopened = new StandardEpisodeMappingStore(dir);
        reopened.load();
        CatalogIdentity restored = reopened.standardFor(site(1));
        assertNotNull(restored);
        assertEquals("animeko:episode:1227087", restored.key);
    }

    @Test public void anotherSiteEpisodeNeverBorrowsTheSameAnswer() throws Exception {
        File dir = folder.newFolder("mappings");
        StandardEpisodeMappingStore store = new StandardEpisodeMappingStore(dir);
        store.load();
        store.put(site(1), standard(1227087), 1L);
        assertNull(store.standardFor(site(2)));
    }

    @Test public void anUnparsableLineDoesNotLoseTheRest() throws Exception {
        File dir = folder.newFolder("mappings");
        File file = new File(dir, StandardEpisodeMappingStore.FILE_NAME);
        Files.write(file.toPath(), ("garbage line\n"
                + "animeko_src_wedm\tepisode\twedm|ep|1\tanimeko\tepisode\t99\t123\n"
                + "too\tfew\n").getBytes(StandardCharsets.UTF_8));
        StandardEpisodeMappingStore store = new StandardEpisodeMappingStore(dir);
        store.load();
        assertEquals(1, store.size());
        assertEquals("animeko:episode:99", store.standardFor(site(1)).key);
    }

    @Test public void rewritingTheSameAnswerIsNotAChange() throws Exception {
        File dir = folder.newFolder("mappings");
        StandardEpisodeMappingStore store = new StandardEpisodeMappingStore(dir);
        store.load();
        assertTrue(store.put(site(1), standard(11), 1L));
        assertTrue(!store.put(site(1), standard(11), 2L));
        assertTrue(store.put(site(1), standard(12), 3L));
        assertEquals("animeko:episode:12", store.standardFor(site(1)).key);
        assertEquals(1, store.size());
    }

    @Test public void unverifiableOldOrdinalDerivedCacheIsPreservedButNotReused() throws Exception {
        File dir = folder.newFolder("old-policy-cache");
        File old = new File(dir, "standard-episode-mappings.tsv");
        Files.write(old.toPath(), "animeko_src_wedm\tepisode\twedm|ep|1\tanimeko\tepisode\t99\t123\n".getBytes(StandardCharsets.UTF_8));
        StandardEpisodeMappingStore store = new StandardEpisodeMappingStore(dir); store.load();
        assertNull(store.standardFor(site(1))); assertTrue(old.isFile());
        store.put(site(1), standard(1227087), 124);
        StandardEpisodeMappingStore reopened = new StandardEpisodeMappingStore(dir); reopened.load();
        assertEquals(standard(1227087), reopened.standardFor(site(1)));
        assertTrue("Old records are preserved for diagnosis", new String(Files.readAllBytes(old.toPath()), StandardCharsets.UTF_8).contains("\t99\t"));
    }

    @Test public void conflictingAnswersForOneWorkAndOrdinalFailClosed() throws Exception {
        StandardEpisodeMappingStore store = new StandardEpisodeMappingStore(folder.newFolder("ambiguous"));
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko_src_wedm", "subject", "work");
        store.put(site(1), subject, 1d, standard(100), 1L);
        store.put(site(2), subject, 1d, standard(200), 2L);
        assertNull(store.standardEpisodeAtSort(subject, 1d, "", 0L));
    }

    @Test public void anOrdinalIsScopedToTheExactSiteWork() throws Exception {
        File dir = folder.newFolder("mappings");
        StandardEpisodeMappingStore store = new StandardEpisodeMappingStore(dir);
        store.load();
        CatalogIdentity wedmSubject = CatalogIdentity.fromSource("animeko_src_wedm", "subject", "w1");
        store.put(site(1), wedmSubject, 1.0d, standard(1227087), 1L);

        // The proven work may reuse its ordinal; another work or provider may not.
        StandardEpisodeMappingStore reopened = new StandardEpisodeMappingStore(dir);
        reopened.load();
        assertEquals("animeko:episode:1227087", reopened.standardEpisodeAtSort(wedmSubject, 1.0d, "", 0L).key);
        assertEquals("animeko:episode:1227087", reopened.standardSubjectFor(wedmSubject).key);
        assertNull(reopened.standardEpisodeAtSort(CatalogIdentity.fromSource(wedmSubject.provider, "subject", "other"), 1d, "", 0L));
        assertNull(reopened.standardEpisodeAtSort(CatalogIdentity.fromSource("animeko_src_other", "subject", "w1"), 1d, "", 0L));
        assertNull(reopened.standardEpisodeAtSort(null, 1d, "", 0L));
        assertNull("an ordinal nobody recorded must not answer", reopened.standardEpisodeAtSort(wedmSubject, 7.0d, "", 0L));
    }

    @Test public void theStoreStaysBounded() throws Exception {
        File dir = folder.newFolder("mappings");
        StandardEpisodeMappingStore store = new StandardEpisodeMappingStore(dir);
        store.load();
        for (int i = 0; i < StandardEpisodeMappingStore.MAX_ENTRIES + 25; i++)
            store.put(site(i), standard(i), i);
        assertEquals(StandardEpisodeMappingStore.MAX_ENTRIES, store.size());
        assertNull("the oldest entry is the one dropped", store.standardFor(site(0)));
        assertNotNull(store.standardFor(site(StandardEpisodeMappingStore.MAX_ENTRIES + 24)));
    }

    @Test
    public void removingOneRowLeavesTheOthersInPlace() throws Exception {
        java.io.File dir = folder.newFolder("remove");
        StandardEpisodeMappingStore store = new StandardEpisodeMappingStore(dir);
        store.load();
        io.github.luckylca.bilienhance.data.catalog.CatalogIdentity first =
                io.github.luckylca.bilienhance.data.catalog.CatalogIdentity.fromSource(
                        "animeko_src_wedm", "episode", "a");
        io.github.luckylca.bilienhance.data.catalog.CatalogIdentity second =
                io.github.luckylca.bilienhance.data.catalog.CatalogIdentity.fromSource(
                        "animeko_src_senzhiwu-dongman", "episode", "b");
        io.github.luckylca.bilienhance.data.catalog.CatalogIdentity standard =
                io.github.luckylca.bilienhance.data.catalog.CatalogIdentity.fromSource(
                        "animeko", "episode", "1227087");
        store.put(first, null, 1d, standard, 1L);
        store.put(second, null, 2d, standard, 2L);

        org.junit.Assert.assertTrue(store.remove(first));
        org.junit.Assert.assertFalse(store.remove(first));
        StandardEpisodeMappingStore reopened = new StandardEpisodeMappingStore(dir);
        reopened.load();
        org.junit.Assert.assertEquals(1, reopened.size());
        org.junit.Assert.assertNull(reopened.standardFor(first));
        org.junit.Assert.assertEquals(standard, reopened.standardFor(second));
    }
}
