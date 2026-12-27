/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import org.junit.Assert.*
import org.junit.Test

class AgentMarkdownTest {
    private fun rich(text: String) = markdownInline(text, Color.Blue, Color.Gray)

    @Test fun inlineEmphasisAndLiteralCodeKeepOnlySafeWebLinksClickable() {
        val value = rich("**收入** *支出* ~~旧值~~ `**原文**` [详情](https://example.org/a) [帮助](http://example.org)")
        assertEquals("收入 支出 旧值 **原文** 详情 帮助", value.text)
        val styles = value.spanStyles.map { it.item }
        assertTrue(styles.any { it.fontWeight == FontWeight.Bold })
        assertTrue(styles.any { it.fontStyle == FontStyle.Italic })
        assertTrue(styles.any { it.textDecoration == TextDecoration.LineThrough })
        assertTrue(styles.any { it.fontFamily == FontFamily.Monospace })
        assertEquals(listOf("https://example.org/a", "http://example.org"),
            value.getLinkAnnotations(0, value.length).map { (it.item as LinkAnnotation.Url).url })
        for (url in listOf("javascript:alert(1)", "file:///cache", "intent://example", "https:opaque", "https://user@example.org")) {
            val invalid = rich("[拒绝]($url)")
            assertTrue(invalid.getLinkAnnotations(0, invalid.length).isEmpty())
        }
    }

    @Test fun incompleteMarkupRemainsReadableAndClosedSegmentsStillRender() {
        for (tail in listOf("**未完成", "*未完成", "~~未完成", "`未完成", "[详情](https://example.org")) {
            assertEquals("合计 $tail", rich("**合计** $tail").text)
        }
        assertEquals(MarkdownBlock.Code("**1**\n  2"), parseMarkdown("```text\n**1**\n  2").single())
        assertEquals(MarkdownBlock.Chart("{", false), parseMarkdown("```chart\n{").single())
        assertEquals(MarkdownBlock.Chart("{}", true), parseMarkdown("```chart\n{}\n```").single())
    }

    @Test fun blockBoundariesAndTableColumnsSurviveIncrementalRows() {
        val blocks = parseMarkdown("# 一\n## 二\n### 三\n- 支出\n2. 收入\n> 说明\n---\n```kt\n# 原样\n```\n合计")
        assertEquals(listOf(1, 2, 3), blocks.filterIsInstance<MarkdownBlock.Heading>().map { it.level })
        assertEquals(MarkdownBlock.ListItem("•", "支出"), blocks[3])
        assertEquals(MarkdownBlock.ListItem("2.", "收入"), blocks[4])
        assertEquals(MarkdownBlock.Quote("说明"), blocks[5])
        assertEquals(MarkdownBlock.Divider, blocks[6])
        assertEquals(MarkdownBlock.Code("# 原样"), blocks[7])
        assertEquals(MarkdownBlock.Paragraph("合计"), blocks[8])
        val heading = "| 项目 | 日期 | 金额 |\n| :--- | :---: | ---: |"
        val table = parseMarkdown("$heading\n早餐 | 周一 | 12\n午餐 | ").first() as MarkdownBlock.Table
        assertEquals(listOf(TextAlign.Start, TextAlign.Center, TextAlign.End), table.alignments)
        assertEquals(listOf(listOf("项目", "日期", "金额"), listOf("早餐", "周一", "12")), table.rows)
        assertTrue(parseMarkdown("甲 | 乙\n-- | 尚未完成").single() is MarkdownBlock.Paragraph)
    }

    @Test fun chartParsesIndependentValuesAndParallelSeriesWithoutInventingData() {
        for (type in listOf("pie", "bar", "line", "rank")) {
            val data = requireNotNull(parseChart(
                """{"type":"$type","title":"样本","labels":["餐饮","交通"],"values":[10.5,0],"unit":"元"}"""))
            assertEquals(type, data.type)
            assertEquals("样本", data.title)
            assertEquals("10.5元", data.amount(data.values.first()))
            assertEquals(listOf(10.5, 0.0), data.values)
        }
        for (type in listOf("bar", "line")) {
            val chart = requireNotNull(parseChart("""{"type":"$type","labels":["01","02"],"series":[
                {"name":"净额","values":[-3,5]},{"name":"收入","values":[10,12]}]}"""))
            assertEquals(listOf("净额", "收入"), chart.series.map { it.name })
            assertEquals(listOf(-3.0, 5.0), chart.values)
            assertEquals(listOf(10.0, 12.0), chart.series.last().values)
        }
    }

    @Test fun incompleteInvalidAndNonFiniteChartsDegradeAsAWhole() {
        val fields = """"type":"bar","labels":["一","二"]"""
        for (bad in listOf(
            "{", "null", """{"type":"unknown","labels":["一"],"values":[1]}""",
            """{"type":"pie","labels":["一","二"],"values":[3,-1]}""",
            """{"type":"rank","labels":["一"],"values":[0]}""",
            """{$fields,"values":[1]}""", """{$fields,"values":[null,2]}""",
            """{$fields,"values":[1,"NaN"]}""", """{$fields,"values":[1,1e400]}""",
            """{$fields,"series":[{"name":"收入","values":[10,20]},{"name":"支出","values":[1]}]}""",
        )) assertNull(parseChart(bad))
    }
}
