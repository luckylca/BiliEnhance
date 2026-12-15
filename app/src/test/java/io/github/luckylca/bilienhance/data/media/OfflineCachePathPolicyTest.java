package io.github.luckylca.bilienhance.data.media;

import java.io.*;
import java.nio.file.Files;
import org.junit.Test;
import static org.junit.Assert.*;

public final class OfflineCachePathPolicyTest {
    private final String key = OfflineCacheIdentity.PREFIX + "a".repeat(64);
    @Test public void oldRootValuedRecordsMigrateToAnIndependentJobDirectory() throws Exception {
        File root = Files.createTempDirectory("offline-path").toFile();
        File job = OfflineCachePathPolicy.directory(root, key, root.getPath());
        assertNotEquals(root.getCanonicalFile(), job);
        assertEquals(new File(new File(root, "bcf-offline"), key).getCanonicalFile(), job);
        assertEquals(job, OfflineCachePathPolicy.directory(root, key, job.getPath()));
        root.delete();
    }
    @Test public void aDifferentJobsDirectoryCannotBeReused() throws Exception {
        File root = Files.createTempDirectory("offline-path").toFile();
        File other = new File(new File(root, "bcf-offline"), OfflineCacheIdentity.PREFIX + "b".repeat(64));
        try { OfflineCachePathPolicy.directory(root, key, other.getPath()); fail(); }
        catch (IOException expected) { }
        root.delete();
    }
    @Test public void outsideDirectoriesAndTraversalKeysAreRejected() throws Exception {
        File root = Files.createTempDirectory("offline-path").toFile();
        try { OfflineCachePathPolicy.directory(root, key, root.getParent()); fail(); }
        catch (IOException expected) { }
        try { OfflineCachePathPolicy.directory(root, "../other", root.getPath()); fail(); }
        catch (IOException expected) { }
        root.delete();
    }
}
