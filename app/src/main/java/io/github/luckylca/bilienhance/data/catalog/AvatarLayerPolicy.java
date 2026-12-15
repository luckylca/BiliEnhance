package io.github.luckylca.bilienhance.data.catalog;

import io.github.luckylca.bilienhance.data.media.LoopbackImageServer;

/** Display size and route guard for synthetic comment portraits. */
public final class AvatarLayerPolicy {
    private static final float PORTRAIT_SIZE_DP = 36f;

    private AvatarLayerPolicy() {}

    public static boolean canDescribe(String faceUrl) {
        return LoopbackImageServer.isLoopbackUrl(faceUrl, "avatar");
    }

    public static int avatarPixels(float density) {
        return Math.round(PORTRAIT_SIZE_DP * density);
    }
}
