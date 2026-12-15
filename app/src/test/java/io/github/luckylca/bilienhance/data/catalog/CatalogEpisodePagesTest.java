package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.*;

import android.os.CancellationSignal;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public final class CatalogEpisodePagesTest {
    private static final CatalogIdentity SUBJECT = CatalogIdentity.fromSource(
            "animeko_src_fixture", "subject", "s1");

    private static final class Fixture implements CatalogSource {
        final List<Integer> offsets = new ArrayList<>();
        int finalPage;
        int failAt = -1;
        Fixture(int finalPage) { this.finalPage = finalPage; }
        @Override public String providerId() { return SUBJECT.provider; }
        @Override public CatalogModels.Page<CatalogModels.Subject> search(String q, int o, CancellationSignal s) {
            throw new UnsupportedOperationException();
        }
        @Override public CatalogModels.Subject detail(CatalogIdentity id, CancellationSignal s) {
            throw new UnsupportedOperationException();
        }
        @Override public CatalogModels.Page<CatalogModels.Episode> episodes(
                CatalogIdentity id, int offset, CancellationSignal signal) throws IOException {
            offsets.add(offset);
            if (offset == failAt) throw new IOException("fixture page failed");
            CatalogModels.Episode row = new CatalogModels.Episode(CatalogIdentity.fromSource(
                    SUBJECT.provider, "episode", "e" + offset), SUBJECT, 0, offset + 1,
                    "", "", "", "", "", 0);
            return new CatalogModels.Page<>(Collections.singletonList(row), offset, 1, -1,
                    offset < finalPage);
        }
    }

    @Test public void readsEveryPageBeforeReturningCandidates() throws Exception {
        Fixture fixture = new Fixture(2);
        List<CatalogModels.Episode> result = CatalogEpisodePages.readComplete(fixture, SUBJECT, null);
        assertEquals(3, result.size());
        assertEquals(java.util.Arrays.asList(0, 1, 2), fixture.offsets);
        assertEquals("e2", result.get(2).identity.remoteKey);
    }

    @Test public void refusesAnIncompleteOrFailedEnumeration() throws Exception {
        Fixture incomplete = new Fixture(12);
        assertNull(CatalogEpisodePages.readComplete(incomplete, SUBJECT, null));
        assertEquals(10, incomplete.offsets.size());
        Fixture failed = new Fixture(2);
        failed.failAt = 1;
        try {
            CatalogEpisodePages.readComplete(failed, SUBJECT, null);
            fail("partial data must not be accepted after a page failure");
        } catch (IOException expected) {
            assertEquals("fixture page failed", expected.getMessage());
        }
    }
}
