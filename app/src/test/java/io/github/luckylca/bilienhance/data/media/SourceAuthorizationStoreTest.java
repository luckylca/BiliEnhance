package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public final class SourceAuthorizationStoreTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test public void anAuthorizationNeedsAStatedReason() throws Exception {
        SourceAuthorizationStore store = new SourceAuthorizationStore(folder.newFolder("a"));
        store.load();
        assertFalse(store.authorize("animeko_src_new", "", 1L));
        assertFalse(store.authorize("animeko_src_new", "   ", 1L));
        assertFalse(store.isAuthorized("animeko_src_new"));
        assertTrue(store.authorize("animeko_src_new", "Ethan approved 2026-11-15", 2L));
        assertTrue(store.isAuthorized("animeko_src_new"));
    }

    @Test public void anAuthorizationSurvivesARestartAndCanBeRevoked() throws Exception {
        File dir = folder.newFolder("a");
        SourceAuthorizationStore store = new SourceAuthorizationStore(dir);
        store.load();
        store.authorize("animeko_src_new", "approved", 5L);
        SourceAuthorizationStore reopened = new SourceAuthorizationStore(dir);
        reopened.load();
        assertTrue(reopened.isAuthorized("animeko_src_new"));
        assertTrue(reopened.revoke("animeko_src_new"));
        SourceAuthorizationStore third = new SourceAuthorizationStore(dir);
        third.load();
        assertFalse(third.isAuthorized("animeko_src_new"));
    }

    @Test public void aMalformedLineDoesNotLoseTheRest() throws Exception {
        File dir = folder.newFolder("a");
        Files.write(new File(dir, "source-authorizations.tsv").toPath(),
                ("garbage\nanimeko_src_bad\tNaN\tnote\nanimeko_src_new\t9\tapproved\n"
                        + "no-note\t9\t\n").getBytes(StandardCharsets.UTF_8));
        SourceAuthorizationStore store = new SourceAuthorizationStore(dir);
        store.load();
        assertEquals(1, store.size());
        assertTrue(store.isAuthorized("animeko_src_new"));
    }

    @Test public void authorizationNeverWidensTheExecutableAllowlist() {
        // The policy may admit an authorized source, but execution is gated elsewhere and stays closed.
        assertTrue(SourceAdmissionPolicy.decide("animeko_src_new", false, true).admitted);
        assertFalse("executable allowlist is unchanged by an authorization record",
                MediaPlaybackAuthorization.isKnownSourceKey("animeko_src_new"));
    }
}
