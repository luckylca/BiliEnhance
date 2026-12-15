package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ReviewBodyPolicyTest {

    @Test
    public void shortBodiesPassThroughUnchanged() {
        assertEquals("A short review.", ReviewBodyPolicy.preview("A short review."));
        assertFalse(ReviewBodyPolicy.isTruncated("A short review."));
    }

    @Test
    public void newlinesAndRepeatedSpacesCollapse() {
        assertEquals("one two three",
                ReviewBodyPolicy.normalise("one\n\ntwo   three"));
        assertEquals("one two", ReviewBodyPolicy.normalise("  one \r\n two  "));
    }

    @Test
    public void tabsAreTreatedAsSpace() {
        assertEquals("a b", ReviewBodyPolicy.normalise("a\tb"));
    }

    @Test
    public void theDeviceSampleIsTruncated() {
        // The measured row: 3117 characters, seven paragraphs, one TextView filling the list.
        StringBuilder body = new StringBuilder();
        for (int index = 0; index < 40; index++) {
            body.append("Right off of the gate we get introduced to this crystal thing.\n\n");
        }
        assertTrue(ReviewBodyPolicy.isTruncated(body.toString()));
        String preview = ReviewBodyPolicy.preview(body.toString());
        assertTrue(preview.length() <= ReviewBodyPolicy.PREVIEW_CHARS
                + ReviewBodyPolicy.ELLIPSIS.length());
        assertTrue(preview.endsWith(ReviewBodyPolicy.ELLIPSIS));
    }

    @Test
    public void truncationNeverSplitsAWord() {
        StringBuilder body = new StringBuilder();
        while (body.length() < 400) body.append("word ");
        String preview = ReviewBodyPolicy.preview(body.toString());
        String withoutEllipsis = preview.substring(0,
                preview.length() - ReviewBodyPolicy.ELLIPSIS.length());
        assertFalse(withoutEllipsis.endsWith("wor"));
        assertTrue(withoutEllipsis.endsWith("word"));
    }

    @Test
    public void aBodyExactlyAtTheLimitIsNotTruncated() {
        StringBuilder body = new StringBuilder();
        while (body.length() < ReviewBodyPolicy.PREVIEW_CHARS) body.append('x');
        body.setLength(ReviewBodyPolicy.PREVIEW_CHARS);
        assertFalse(ReviewBodyPolicy.isTruncated(body.toString()));
        assertEquals(ReviewBodyPolicy.PREVIEW_CHARS,
                ReviewBodyPolicy.preview(body.toString()).length());
    }

    @Test
    public void oneCharacterOverTheLimitIsTruncated() {
        StringBuilder body = new StringBuilder();
        while (body.length() < ReviewBodyPolicy.PREVIEW_CHARS + 1) body.append('x');
        assertTrue(ReviewBodyPolicy.isTruncated(body.toString()));
    }

    @Test
    public void nullAndBlankAreEmptyRatherThanACrash() {
        assertEquals("", ReviewBodyPolicy.preview(null));
        assertEquals("", ReviewBodyPolicy.preview("   \n\n  "));
        assertFalse(ReviewBodyPolicy.isTruncated(null));
        assertEquals("", ReviewBodyPolicy.normalise(null));
    }

    @Test
    public void thePreviewIsAlwaysASingleLine() {
        String preview = ReviewBodyPolicy.preview("line one\nline two\nline three");
        assertFalse(preview.contains("\n"));
        assertEquals("line one line two line three", preview);
    }
}
