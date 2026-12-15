package io.github.luckylca.bilienhance.data.media;
import org.junit.Test;
import static org.junit.Assert.*;
public final class VideoViewportTest {
    @Test public void halfScreenUsesOfficialVideoRectInsteadOfTheWholeActivitySurface() {
        assertArrayEquals(new int[]{0, 0, 1680, 945}, VideoViewport.fitRect(1680, 2397,
                0, 0, 1680, 945, 1920, 1080));
    }
    @Test public void fullScreenCentersInsideOfficialVideoRect() {
        assertArrayEquals(new int[]{0, 787, 1680, 945}, VideoViewport.fitRect(1680, 2520,
                0, 0, 1680, 2520, 1920, 1080));
    }
    @Test public void emptyOfficialRectMustWaitForLayout() {
        assertNull(VideoViewport.fitRect(1680, 2520, 0, 0, 0, 0, 1920, 1080));
    }
    @Test public void fullscreenAncestorScaleDoesNotStretchTheVideo() {
        assertArrayEquals(new int[]{1680, 354}, VideoViewport.fitTransformed(1680, 945,
                1680, 2520, 1920, 1080));
    }
    @Test public void untransformedSurfaceKeepsTheSameViewport() {
        assertArrayEquals(new int[]{1680, 945}, VideoViewport.fitTransformed(1680, 2520,
                1680, 2520, 1920, 1080));
    }
    @Test public void verticalFullscreenLetterboxesLandscapeVideo() {
        assertArrayEquals(new int[]{1680, 945}, VideoViewport.fit(1680, 2520, 1920, 1080));
    }
    @Test public void halfScreenKeepsTheExistingAspect() {
        assertArrayEquals(new int[]{1680, 945}, VideoViewport.fit(1680, 945, 1920, 1080));
    }
    @Test public void rotatedFullscreenUsesTheNewBounds() {
        assertArrayEquals(new int[]{2520, 1418}, VideoViewport.fit(2520, 1680, 1920, 1080));
    }
    @Test public void portraitVideoFitsWithoutCropping() {
        assertArrayEquals(new int[]{532, 945}, VideoViewport.fit(1680, 945, 1080, 1920));
    }
    @Test public void layoutWithoutDimensionsMustWait() {
        assertNull(VideoViewport.fit(0, 1000, 1920, 1080));
        assertNull(VideoViewport.fit(1000, 1000, 0, 1080));
    }
}
