package io.github.luckylca.bilienhance.data.media;

import java.io.File;
import java.io.IOException;

/** Native storagePath is the complete per-video directory, never the download root. */
public final class OfflineCachePathPolicy {
    public static File directory(File downloadRoot, String key, String storedPath) throws IOException {
        if (downloadRoot == null || !OfflineCacheIdentity.validKey(key)) throw new IOException("offline storage identity");
        File root = downloadRoot.getCanonicalFile();
        File target = new File(new File(root, "bcf-offline"), key).getCanonicalFile();
        File recorded = new File(storedPath).getCanonicalFile();
        // Accept and migrate only our earlier root-valued records. Other directories fail closed.
        if (!recorded.equals(root) && !recorded.equals(target)) throw new IOException("offline storage directory");
        if (!target.getPath().startsWith(root.getPath() + File.separator)) throw new IOException("offline storage containment");
        return target;
    }
    private OfflineCachePathPolicy() { }
}
