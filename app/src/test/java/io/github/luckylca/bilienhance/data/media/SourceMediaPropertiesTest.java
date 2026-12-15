package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;
import static org.junit.Assert.*;
import java.util.Arrays;

public final class SourceMediaPropertiesTest {
    @Test public void absentFieldsUseSelectorDefaults() {
        SourceMediaProperties value = SourceMediaProperties.fromArguments("{\"searchConfig\":{}}", "播放Ⅰ", "第1集");
        assertEquals("1080P", value.resolution);
        assertEquals(Arrays.asList("CHS"), value.languages);
        assertFalse(value.languageFromLabel);
    }
    @Test public void declaredDefaultsAreNotGuessedFromQualityInTheChannel() {
        SourceMediaProperties value = SourceMediaProperties.fromArguments(
                "{\"searchConfig\":{\"defaultResolution\":\"720P\",\"defaultSubtitleLanguage\":\"CHT\"}}", "4K", "第1集");
        assertEquals("720P", value.resolution);
        assertEquals(Arrays.asList("CHT"), value.languages);
    }
    @Test public void channelAndEpisodeLanguageLabelsOverrideDefaultAndCombine() {
        SourceMediaProperties value = SourceMediaProperties.fromArguments("{\"searchConfig\":{}}", "繁中", "01 [ENG]");
        assertEquals(Arrays.asList("CHT", "ENG"), value.languages);
        assertTrue(value.languageFromLabel);
    }
    @Test public void bilingualLabelsRetainBothLanguagesWithoutDuplicates() {
        assertEquals(Arrays.asList("CHS", "CHT", "JPN"), SourceMediaProperties.inferLanguages("简繁 简日 CHS"));
    }
    @Test public void wordsContainingLatinLanguageCodesDoNotBecomeSubtitleLabels() {
        assertTrue(SourceMediaProperties.inferLanguages("BIGBLUE CHSTEST ENGINES GB123 JPNEXT").isEmpty());
    }
    @Test public void traditionalChineseDoesNotBecomeSimplifiedByGenericChineseText() {
        assertEquals(Arrays.asList("CHT"), SourceMediaProperties.inferLanguages("繁體中文字幕"));
    }
    @Test public void storyWordsDoNotBecomeLanguageMarkers() {
        assertTrue(SourceMediaProperties.inferLanguages("简单的故事与繁星").isEmpty());
        assertEquals(Arrays.asList("CHS", "CHT"), SourceMediaProperties.inferLanguages("[简] [繁]"));
    }
    @Test public void malformedOrUnknownMetadataStaysUnknown() {
        SourceMediaProperties value = SourceMediaProperties.fromArguments("broken", "", "");
        assertEquals("", value.resolution); assertTrue(value.languages.isEmpty());
        value = SourceMediaProperties.fromArguments("{\"searchConfig\":{\"defaultResolution\":\"best\",\"defaultSubtitleLanguage\":\"other\"}}", "", "");
        assertEquals("", value.resolution); assertTrue(value.languages.isEmpty());
    }
}
