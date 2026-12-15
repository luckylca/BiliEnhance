package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HlsKeyDirectiveTest {

    @Test public void parsesAMethodAndUri() {
        HlsKeyDirective directive = HlsKeyDirective.parse(
                "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"");
        assertNotNull(directive);
        assertEquals("AES-128", directive.method);
        assertEquals("key.bin", directive.uri);
        assertNull(directive.iv);
        assertTrue(directive.isAes128());
    }

    @Test public void parsesAnExplicitIv() {
        HlsKeyDirective directive = HlsKeyDirective.parse(
                "#EXT-X-KEY:METHOD=AES-128,URI=\"https://host/k\",IV=0x000102030405060708090A0B0C0D0E0F");
        assertNotNull(directive);
        byte[] expected = new byte[16];
        for (int index = 0; index < 16; index++) expected[index] = (byte) index;
        assertArrayEquals(expected, directive.iv);
    }

    @Test public void parsesTheUriWhenItComesFirst() {
        HlsKeyDirective directive = HlsKeyDirective.parse(
                "#EXT-X-KEY:URI=\"k\",METHOD=AES-128,IV=0x00");
        assertNotNull(directive);
        assertEquals("AES-128", directive.method);
        assertEquals("k", directive.uri);
        assertNull(directive.iv);
    }

    @Test public void rejectsAMalformedIvInsteadOfGuessing() {
        HlsKeyDirective directive = HlsKeyDirective.parse(
                "#EXT-X-KEY:METHOD=AES-128,URI=\"k\",IV=0x1234");
        assertNotNull(directive);
        assertNull(directive.iv);
    }

    @Test public void isNotAes128ForSampleLevelDrm() {
        HlsKeyDirective directive = HlsKeyDirective.parse(
                "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://x\"");
        assertNotNull(directive);
        assertFalse(directive.isAes128());
    }

    @Test public void returnsNullWithoutAUri() {
        assertNull(HlsKeyDirective.parse("#EXT-X-KEY:METHOD=AES-128"));
        assertNull(HlsKeyDirective.parse("#EXT-X-KEY:METHOD=NONE"));
        assertNull(HlsKeyDirective.parse(null));
    }
}
