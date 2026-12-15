package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AvatarLayerPolicyTest {
    private static final String LOOPBACK = "http://127.0.0.1:35279/"
            + "f1f01225de5f49ce84add6695aa39fa2/";

    @Test public void acceptsOnlyAnOpaqueLoopbackAvatarRoute() {
        assertTrue(AvatarLayerPolicy.canDescribe(LOOPBACK + "avatar"));
        assertFalse(AvatarLayerPolicy.canDescribe(LOOPBACK + "cover"));
        assertFalse(AvatarLayerPolicy.canDescribe(LOOPBACK + "avatar?size=72"));
        assertFalse(AvatarLayerPolicy.canDescribe("https://s4.anilist.co/file/avatar.png"));
        assertFalse(AvatarLayerPolicy.canDescribe(null));
    }

    @Test public void portraitSizeLeavesSpaceInsideTheNativeSlot() {
        assertEquals(95, AvatarLayerPolicy.avatarPixels(2.625f));
    }
}
