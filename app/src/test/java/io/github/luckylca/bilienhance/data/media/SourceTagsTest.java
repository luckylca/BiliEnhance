package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;
import java.nio.charset.StandardCharsets;
import static org.junit.Assert.*;

public final class SourceTagsTest {
    @Test public void hlsAdTagIsReadFromSubscriptionMetadataAndCannotBeMutated() throws Exception {
        String source = "{\"mediaSources\":[{\"id\":\"haixing-dongman\",\"factoryId\":\"web-selector\",\"version\":2,"
                + "\"tags\":[\"hls-ads\",\"future-tag\"],\"arguments\":{\"name\":\"fixture\"}}]}";
        AnimekoDefaultMediaSources.SourceConfig config = AnimekoDefaultMediaSources.parseFeed("css1",
                source.getBytes(StandardCharsets.UTF_8)).get(0);
        assertTrue(config.tags.contains("hls-ads"));
        assertFalse(config.argumentsJson.contains("hls-ads"));
        assertEquals("animeko-source:css1:haixing-dongman", config.stableKey());
        assertThrows(UnsupportedOperationException.class, () -> config.tags.clear());
    }
}
