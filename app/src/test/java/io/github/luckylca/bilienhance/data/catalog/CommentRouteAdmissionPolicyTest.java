package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class CommentRouteAdmissionPolicyTest {

    @Test public void siteSubjectsAreAdmitted() {
        assertTrue(CommentRouteAdmissionPolicy.accepts(
                CatalogIdentity.fromSource("animeko_src_wedm", "subject", "abc")));
        assertTrue(CommentRouteAdmissionPolicy.accepts(
                CatalogIdentity.fromSource("animeko_src_senzhiwu-dongman", "subject", "abc")));
    }

    @Test public void theStandardAndBangumiSubjectsStayAdmitted() {
        assertTrue(CommentRouteAdmissionPolicy.acceptsProvider("animeko"));
        assertTrue(CommentRouteAdmissionPolicy.acceptsProvider("bangumi"));
    }

    @Test public void bilibiliIdentitiesAreNeverAdmitted() {
        assertFalse(CommentRouteAdmissionPolicy.acceptsProvider("bilibili"));
        assertFalse(CommentRouteAdmissionPolicy.accepts(
                CatalogIdentity.fromSource("bilibili", "subject", "123")));
    }

    @Test public void episodesAndEmptyKeysAreRefused() {
        assertFalse(CommentRouteAdmissionPolicy.accepts(
                CatalogIdentity.fromSource("animeko_src_wedm", "episode", "abc")));
        assertFalse(CommentRouteAdmissionPolicy.accepts(null));
    }
}
