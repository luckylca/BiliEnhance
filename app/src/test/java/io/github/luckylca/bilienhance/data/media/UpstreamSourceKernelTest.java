package io.github.luckylca.bilienhance.data.media;

import me.him188.ani.app.domain.mediasource.BlockingKeywordSearchChain;
import me.him188.ani.app.domain.mediasource.MediaListFilters;
import me.him188.ani.app.domain.mediasource.MediaSourceEngineHelpers;
import me.him188.ani.app.domain.mediasource.UpstreamEpisodeParsing;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

/** Characterization vectors from upstream MediaListFiltersTest / KeywordSearchChainTest,
 * plus boundary cases that our former punctuation and row-index rules handled differently. */
public final class UpstreamSourceKernelTest {
    @Test public void upstreamNumberAndPunctuationVectors() {
        String[][] cases = {
                {"超元气三姐妹", "超元气三姐妹"}, {"中二病也要谈恋爱！", "中二病也要谈恋爱"},
                {"幸运星 OVA", "幸运星 OVA"}, {"幸运星 O V A", "幸运星 O V A"},
                {"五等份的花嫁", "五等份的花嫁"}, {"凡人修仙传 第三季", "凡人修仙传 第3季"},
                {"ソードアート・オンラインII", "ソードアート オンライン2"},
                {"Re：从零开始的异世界生活", "Re：从零开始的异世界生活"},
                {"Re:从零开始的异世界生活", "Re 从零开始的异世界生活"}
        };
        for (String[] row : cases) assertEquals(row[0], row[1],
                MediaListFilters.INSTANCE.removeSpecials(row[0], false, true, false));
    }

    @Test public void searchUsesUpstreamMarkersAndPreservesProtectedRePrefix() {
        assertEquals("铃芽之旅", MediaSourceEngineHelpers.INSTANCE.getSearchKeyword("剧场版 铃芽之旅", true, true));
        assertEquals("Re：从零开始的异世界生活", MediaSourceEngineHelpers.INSTANCE
                .getSearchKeyword("Re：从零开始的异世界生活 第二季", true, true));
        assertEquals("《我推的孩子》／第２季", MediaSourceEngineHelpers.INSTANCE
                .getSearchKeyword("《我推的孩子》／第２季", true, true));
    }

    @Test public void allPrimaryKeywordsContributeAndFallbackStopsAtFirstMatch() throws Exception {
        List<String> calls = new ArrayList<>();
        List<String> result = BlockingKeywordSearchChain.INSTANCE.run(List.of("A", "B"),
                List.of("C", "D", "E"), List.of(), rows -> rows.contains("D"), name -> {
                    calls.add(name);
                    return Set.of("A", "D").contains(name) ? List.of(name) : List.of();
                });
        assertEquals(List.of("A", "B", "C", "D"), calls);
        assertEquals(List.of("A", "D"), result);
    }

    @Test public void rememberedSuccessSkipsUnproductivePrimaryButMissRestartsTheChain() throws Exception {
        for (boolean success : new boolean[]{true, false}) {
            List<String> calls = new ArrayList<>();
            BlockingKeywordSearchChain.INSTANCE.run(List.of("A"), List.of("B", "C"), List.of("C"),
                    rows -> !rows.isEmpty(), name -> {
                        calls.add(name);
                        return success && name.equals("C") ? List.of(name) : List.of();
                    });
            assertEquals(success ? List.of("C") : List.of("C", "A", "B"), calls);
        }
    }

    @Test public void wholeWorkVariantsAreEpisodeOneAndUnknownLabelsStayUnknown() {
        for (String label : List.of("HD高清国语版", "HD高清原声版", "正片", "1080P"))
            assertEquals(label, 1, UpstreamEpisodeParsing.INSTANCE.number(label, null), 0);
        for (String label : List.of("全集", "铃芽之旅（普通话版）", "剧场版01", "开始我们的冒险"))
            assertEquals(label, 0, UpstreamEpisodeParsing.INSTANCE.number(label, null), 0);
        assertEquals(73, UpstreamEpisodeParsing.INSTANCE.number("第73集", "73"), 0);
        assertEquals(12.5, UpstreamEpisodeParsing.INSTANCE.number("12.5", "12.5"), 0);
        assertEquals(0, UpstreamEpisodeParsing.INSTANCE.number("12.3", "12.3"), 0);
    }

    @Test public void fallbackNamesFollowUpstreamSeriesRulesAcrossRenamedAndNumberedSeasons() {
        assertEquals(List.of("出包王女 第二季", "出包王女", "To LOVEる -とらぶる-"),
                me.him188.ani.app.domain.media.fetch.FallbackSearchKeywordsKt.computeFallbackSearchKeywords(
                        List.of("更多 出包王女", "もっとTo LOVEる -とらぶる-", "Motto To Love-Ru: Trouble", "出包王女 第二季"),
                        List.of("To LOVEる -とらぶる-", "出包王女")));
        assertTrue(me.him188.ani.app.domain.media.fetch.FallbackSearchKeywordsKt.computeFallbackSearchKeywords(
                List.of("伪物语"), List.of("化物语", "猫物语 黑")).isEmpty());
        assertTrue(me.him188.ani.app.domain.media.fetch.FallbackSearchKeywordsKt.computeFallbackSearchKeywords(
                List.of("K RETURN OF KINGS"), List.of("K")).isEmpty());
    }
}
