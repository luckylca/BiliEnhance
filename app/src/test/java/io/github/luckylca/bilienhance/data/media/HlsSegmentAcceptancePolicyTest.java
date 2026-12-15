package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HlsSegmentAcceptancePolicyTest {

    @Test public void acceptsEveryRecognisableMediaContainer() {
        for (String container : new String[] {"mpegts", "mp4", "webm"}) {
            assertTrue(container, HlsSegmentAcceptancePolicy.accepts(container, false));
            assertTrue(container + " keyed", HlsSegmentAcceptancePolicy.accepts(container, true));
        }
    }

    @Test public void acceptsOpaqueBytesWhenThePlaylistDeclaresAKey() {
        // An AES-128 segment is ciphertext: no signature matches, but the stream is playable.
        assertTrue(HlsSegmentAcceptancePolicy.accepts("unknown", true));
    }

    @Test public void rejectsOpaqueBytesWhenNoKeyExplainsThem() {
        assertFalse(HlsSegmentAcceptancePolicy.accepts("unknown", false));
    }

    @Test public void rejectsAnErrorPageEvenWhenKeyed() {
        // A keyed playlist that actually serves HTML/JSON is still a broken route.
        assertFalse(HlsSegmentAcceptancePolicy.accepts("html", true));
        assertFalse(HlsSegmentAcceptancePolicy.accepts("json", true));
        assertFalse(HlsSegmentAcceptancePolicy.accepts("text", true));
        assertFalse(HlsSegmentAcceptancePolicy.accepts("gzip", true));
        assertFalse(HlsSegmentAcceptancePolicy.accepts("jpeg", true));
    }

    @Test public void rejectsAPlaylistThatListsNoSegmentEvenWhenKeyed() {
        assertFalse(HlsSegmentAcceptancePolicy.accepts("none", true));
        assertFalse(HlsSegmentAcceptancePolicy.accepts("none", false));
    }

    @Test public void rejectsAnAbsentOrNullContainer() {
        assertFalse(HlsSegmentAcceptancePolicy.accepts(null, true));
        assertFalse(HlsSegmentAcceptancePolicy.accepts("", true));
    }
}
