package io.github.luckylca.bilienhance.data.danmaku;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class IdentityQueryPolicyTest {

    @Test public void theRecordedKeywordWins() {
        IdentityQueryPolicy.Query query = IdentityQueryPolicy.resolve("葬送的芙莉莲", "葬送的芙莉莲 第二季");
        assertEquals("葬送的芙莉莲", query.text);
        assertEquals("recorded", query.source);
    }

    @Test public void aRouteOpenedFromBilibilisOwnListStillHasAQuery() {
        IdentityQueryPolicy.Query query = IdentityQueryPolicy.resolve(null, "  葬送的芙莉莲 第二季 ");
        assertEquals("葬送的芙莉莲 第二季", query.text);
        assertEquals("title", query.source);
    }

    @Test public void anEmptyRecordedKeywordFallsThrough() {
        assertEquals("title", IdentityQueryPolicy.resolve("   ", "作品名").source);
    }

    @Test public void nothingUsableIsReportedRatherThanGuessed() {
        IdentityQueryPolicy.Query query = IdentityQueryPolicy.resolve("", null);
        assertEquals("", query.text);
        assertEquals("none", query.source);
    }
}
