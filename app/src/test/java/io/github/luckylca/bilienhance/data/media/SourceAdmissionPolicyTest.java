package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class SourceAdmissionPolicyTest {
    @Test public void aPinnedSourceIsAdmittedWithoutFurtherAuthorization() {
        SourceAdmissionPolicy.Decision decision =
                SourceAdmissionPolicy.decide("animeko_src_wedm", true, false);
        assertTrue(decision.admitted);
        assertEquals(SourceAdmissionPolicy.REASON_PINNED, decision.reason);
    }

    @Test public void aFeedOnlySourceIsRefusedByDefault() {
        SourceAdmissionPolicy.Decision decision =
                SourceAdmissionPolicy.decide("animeko_src_new-site", false, false);
        assertFalse("a subscription alone must never make a source executable", decision.admitted);
        assertEquals(SourceAdmissionPolicy.REASON_NOT_AUTHORIZED, decision.reason);
    }

    @Test public void anOperatorAuthorizationIsTheOnlyWayInForAFeedOnlySource() {
        SourceAdmissionPolicy.Decision decision =
                SourceAdmissionPolicy.decide("animeko_src_new-site", false, true);
        assertTrue(decision.admitted);
        assertEquals(SourceAdmissionPolicy.REASON_OPERATOR, decision.reason);
    }

    @Test public void anEmptyIdentityIsNeverAdmitted() {
        assertFalse(SourceAdmissionPolicy.decide("", true, true).admitted);
        assertFalse(SourceAdmissionPolicy.decide(null, true, true).admitted);
    }
}
