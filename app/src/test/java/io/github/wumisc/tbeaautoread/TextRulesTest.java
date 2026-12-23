package io.github.wumisc.tbeaautoread;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

public class TextRulesTest {
    @Test
    public void extractsTitleFromMergedAnchorText() {
        assertEquals("别让市场机会在我们内部流失",
                TextRules.extractTitle("别让市场机会在我们内部流失\n新闻资讯 2026-12-22"));
        assertEquals("“电力天路”百亿绿电背后的担当",
                TextRules.extractTitle("“电力天路”百亿绿电背后的担当 新闻资讯 2026-12-22"));
        assertEquals("中疆物流公司获评2026年度Mysteel铝产业仓储物流优质服务商",
                TextRules.extractTitle("中疆物流公司获评2026年度Mysteel铝产业仓储物流优质服务商 集团公司新闻资讯 2026-12-22"));
    }

    @Test
    public void ignoresMetadataAndUiNoise() {
        assertFalse(TextRules.looksLikeTitle("新闻资讯 2026-12-22"));
        assertFalse(TextRules.looksLikeTitle("集团公司新闻资讯 2026-12-22"));
        assertFalse(TextRules.looksLikeTitle("我的未读"));
        assertFalse(TextRules.looksLikeTitle("2026-12-22"));
        assertFalse(TextRules.looksLikeTitle("阅读量 19924"));
        assertTrue(TextRules.looksLikeTitle("把平凡的事一件件做好，本身就不平凡"));
    }

    @Test
    public void stripsDateWithoutBreakingNumbersInsideTitle() {
        assertEquals("喜获8707万元大单！德缆公司在国铁集团年度中标额突破2.19亿元",
                TextRules.extractTitle("喜获8707万元大单！德缆公司在国铁集团年度中标额突破2.19亿元 新闻资讯 2026-12-21"));
        assertEquals("中疆物流公司获评2026年度Mysteel铝产业仓储物流优质服务商",
                TextRules.extractTitle("中疆物流公司获评2026年度Mysteel铝产业仓储物流优质服务商"));
    }

    @Test
    public void picksFirstUnprocessedTitle() {
        List<String> nodes = Arrays.asList(
                "我的未读",
                "新闻资讯 2026-12-22",
                "第一篇标题足够长\n新闻资讯 2026-12-21",
                "第二篇标题也足够长\n新闻资讯 2026-12-20"
        );
        assertEquals("第一篇标题足够长", TextRules.pickFirstUnreadTitle(nodes, Collections.emptySet()));
        HashSet<String> seen = new HashSet<>();
        seen.add(TextRules.normalizeTitleForCompare("第一篇标题足够长"));
        assertEquals("第二篇标题也足够长", TextRules.pickFirstUnreadTitle(nodes, seen));
        seen.add(TextRules.normalizeTitleForCompare("第二篇标题也足够长"));
        assertNull(TextRules.pickFirstUnreadTitle(nodes, seen));
    }

    @Test
    public void compareKeyIgnoresSpacesAndPunctuation() {
        assertEquals(TextRules.normalizeTitleForCompare("标题，测试！"),
                TextRules.normalizeTitleForCompare(" 标题 测试 "));
    }
}