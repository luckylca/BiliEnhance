package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import java.io.File;
import java.nio.file.Files;
import java.util.List;
import static org.junit.Assert.*;

public final class SourceKeywordMemoryTest {
    @Rule public TemporaryFolder directory = new TemporaryFolder();

    @Test public void successfulKeywordSurvivesReopenButNotSourceOrSubjectChanges() {
        File root = directory.getRoot();
        new SourceKeywordMemory(root, "subject1/source1/revision1", 1000).remember("银河航行 第二季", 100);
        assertEquals(List.of("银河航行 第二季"),
                new SourceKeywordMemory(root, "subject1/source1/revision1", 1000)
                        .remembered(List.of("银河航行", "银河航行 第二季"), 200));
        for (String scope : List.of("subject2/source1/revision1", "subject1/source2/revision1", "subject1/source1/revision2"))
            assertTrue(new SourceKeywordMemory(root, scope, 1000).remembered(List.of("银河航行 第二季"), 200).isEmpty());
    }

    @Test public void ttlClockRollbackDisabledCacheAndCorruptFileFallBackToOnline() throws Exception {
        SourceKeywordMemory memory = new SourceKeywordMemory(directory.getRoot(), "scope", 1000);
        memory.remember("name", 100);
        assertTrue(memory.remembered(List.of("name"), 99).isEmpty());
        assertTrue(memory.remembered(List.of("name"), 1100).isEmpty());
        assertTrue(new SourceKeywordMemory(directory.getRoot(), "scope", 0).remembered(List.of("name"), 101).isEmpty());
        Files.write(new File(directory.getRoot(), "source-keywords-v1.json").toPath(),
                "corrupt".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(memory.remembered(List.of("name"), 101).isEmpty());
        memory.remember("new", 200);
        assertEquals(List.of("new"), memory.remembered(List.of("new"), 201));
    }
}
