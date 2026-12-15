package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class ArtworkPathPolicyTest {

    private static final String TOKEN = "0123456789abcdef0123456789abcdef";

    @Test public void readsAPlainCoverPath() {
        assertEquals(TOKEN, ArtworkPathPolicy.token("/" + TOKEN + "/cover"));
        assertEquals("cover", ArtworkPathPolicy.kind("/" + TOKEN + "/cover"));
        assertEquals(0, ArtworkPathPolicy.suffixLength("/" + TOKEN + "/cover"));
    }

    @Test public void readsAPlainAvatarPath() {
        assertEquals("avatar", ArtworkPathPolicy.kind("/" + TOKEN + "/avatar"));
    }

    @Test public void toleratesACdnThumbnailSuffix() {
        // The regression: a transformed URL used to 404 because the path no longer ended in the
        // kind, so a cover this module handed out itself was answered "route missing".
        String path = "/" + TOKEN + "/cover@172w_97h_1c.webp";
        assertEquals(TOKEN, ArtworkPathPolicy.token(path));
        assertEquals("cover", ArtworkPathPolicy.kind(path));
        assertEquals("@172w_97h_1c.webp".length(), ArtworkPathPolicy.suffixLength(path));
    }

    @Test public void toleratesASuffixOnAnAvatarToo() {
        String path = "/" + TOKEN + "/avatar@48w_48h_1c.webp";
        assertEquals("avatar", ArtworkPathPolicy.kind(path));
        assertEquals("@48w_48h_1c.webp".length(), ArtworkPathPolicy.suffixLength(path));
    }

    @Test public void rejectsAnUnknownKind() {
        assertNull(ArtworkPathPolicy.token("/" + TOKEN + "/poster"));
    }

    @Test public void rejectsATokenThatIsNotThirtyTwoHexDigits() {
        assertNull(ArtworkPathPolicy.token("/0123456789abcdef/cover"));
        assertNull(ArtworkPathPolicy.token("/" + TOKEN.toUpperCase() + "/cover"));
    }

    @Test public void rejectsAMissingLeadingSlash() {
        assertNull(ArtworkPathPolicy.token(TOKEN + "/cover"));
    }

    @Test public void toleratesAnyTrailingTextBecauseOnlyTheTokenAndKindAreUsed() {
        // The suffix is never dereferenced: the route is found by the validated 32 hex token and
        // the exact kind, so trailing text cannot select a different resource or escape a path.
        String path = "/" + TOKEN + "/cover/";
        assertEquals(TOKEN, ArtworkPathPolicy.token(path));
        assertEquals("cover", ArtworkPathPolicy.kind(path));
        assertEquals(1, ArtworkPathPolicy.suffixLength(path));
    }

    @Test public void rejectsNull() {
        assertNull(ArtworkPathPolicy.token(null));
        assertNull(ArtworkPathPolicy.kind(null));
        assertEquals(-1, ArtworkPathPolicy.suffixLength(null));
    }
}
