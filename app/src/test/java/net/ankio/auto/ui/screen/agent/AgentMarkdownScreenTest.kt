/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent
import androidx.compose.ui.unit.height

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.test.core.app.ApplicationProvider
import net.ankio.auto.R
import net.ankio.auto.testing.TestTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w340dp-h720dp-mdpi")
class AgentMarkdownScreenTest {
    @get:Rule val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun layout(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
        return results.single()
    }

    private fun assertFits(tag: String, vararg labels: String) {
        val block = compose.onNodeWithTag(tag).assertIsDisplayed()
        assertFalse(SemanticsProperties.HorizontalScrollAxisRange in block.fetchSemanticsNode().config)
        val bounds = block.getUnclippedBoundsInRoot()
        for (label in labels) {
            val cell = compose.onNodeWithText(label).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(label, cell.left >= bounds.left && cell.right <= bounds.right)
            val result = layout(label)
            assertEquals(label, 1, result.lineCount)
            assertFalse(label, result.isLineEllipsized(0) || result.didOverflowWidth)
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w390dp-h800dp-mdpi")
    fun shortComparisonTableRightAlignsNumbersAndFitsTheCard() {
        val text = """
            | 分类 | 上月 | 本月 | 环比 |
            | --- | --- | --- | --- |
            | 餐饮 | 420.00 | 504.00 | +20% |
            | 交通 | 180.00 | 144.00 | -20% |
        """.trimIndent()
        compose.setContent {
            TestTheme { AgentMarkdownText(text, modifier = Modifier.padding(horizontal = 24.dp)) }
        }
        assertFits("agent:table", "分类", "上月", "本月", "环比", "餐饮", "420.00", "504.00", "+20%")
        compose.onNodeWithTag("agent:table:hint").assertDoesNotExist()
        assertEquals(TextAlign.Start, layout("餐饮").layoutInput.style.textAlign)
        assertEquals(TextAlign.End, layout("504.00").layoutInput.style.textAlign)
        assertEquals(TextAlign.End, layout("-20%").layoutInput.style.textAlign)
    }

    @Test fun zeroBarsKeepGridInsideThePlotBelowTheLegend() {
        val data = """{"type":"bar","title":"本周零食","labels":["周一","周二","周三"],"values":[0,0,0],"unit":"元"}"""
        compose.setContent { TestTheme { AgentChartCard(data, true) } }
        val plot = compose.onNodeWithTag("agent:chart:plot").getUnclippedBoundsInRoot()
        for (i in 0..2) {
            val bar = compose.onNodeWithTag("agent:chart:bar:$i").getUnclippedBoundsInRoot()
            assertEquals(0.dp, bar.height)
            assertTrue(bar.bottom - plot.top >= 76.dp)
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w390dp-h800dp-night-mdpi")
    fun tableHintTracksActualScrollAsTheViewportChanges() {
        val width = mutableStateOf(360.dp)
        val table = """
            | 日期 | 账户 | 类型 | 金额 |
            | --- | --- | --- | ---: |
            | 2026-12-01 | 日常银行卡 | 转账 | 1,234.50 |
        """.trimIndent()
        compose.setContent {
            TestTheme { Box(Modifier.width(width.value)) { AgentMarkdownText(table) } }
        }
        val hint = compose.onNodeWithTag("agent:table:hint")
        hint.assertDoesNotExist()
        compose.runOnIdle { width.value = 160.dp }
        val block = compose.onNodeWithTag("agent:table")
        hint.assertIsDisplayed()
        val range = block.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(range.maxValue() > 0 && range.maxValue() < Int.MAX_VALUE.toFloat())
        block.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertTrue(range.value() > 0)
        compose.onNodeWithText("1,234.50").assertIsDisplayed()
        compose.runOnIdle { width.value = 360.dp }
        hint.assertDoesNotExist()
        block.assertWidthIsEqualTo(360.dp)
        assertFits("agent:table", "2026-12-01", "日常银行卡", "转账", "1,234.50")
    }

    @Test fun inlineCodeIsSmallerAndNeutralInBothTextAndTables() {
        val text = "条件为 `amount`\n\n| 字段 | 值 |\n| --- | --- |\n| `currency` | 元 |"
        compose.setContent { TestTheme { AgentMarkdownText(text) } }
        for (line in listOf("条件为 amount", "currency")) {
            val code = layout(line).layoutInput.text.spanStyles.single { it.item.fontFamily == FontFamily.Monospace }.item
            assertEquals(0.92.em, code.fontSize)
            assertTrue(code.background.alpha > 0 && code.background.alpha <= 0.1f)
            assertEquals(code.background.red, code.background.green, 0f)
            assertEquals(code.background.red, code.background.blue, 0f)
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h680dp-mdpi")
    fun fourWeeklyBarsFitTheCardAndLongerSeriesStillScroll() {
        val data = mutableStateOf(
            """{"type":"bar","unit":"元","labels":["第一周","第二周","第三周","第四周"],"values":[120,196,142,190]}"""
        )
        compose.setContent {
            TestTheme {
                Box(Modifier.padding(horizontal = 16.dp)) { AgentChartCard(data.value, true) }
            }
        }
        assertFits("agent:chart:plot", "第一周", "第二周", "第三周", "第四周", "120元", "142元", "190元")
        compose.runOnIdle {
            data.value = """{"type":"bar","unit":"元","labels":["周一","周二","周三","周四","周五","周六","周日"],"values":[120,196,142,190,152,80,99]}"""
        }
        val plot = compose.onNodeWithTag("agent:chart:plot")
        val range = plot.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(range.maxValue() > 0)
        plot.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertTrue(range.value() > 0)
        compose.onNodeWithText("99元").assertIsDisplayed()
    }

    @Test fun adjacentTableAndChartShareTheirSurfaceAndFollowTheActualPeak() {
        val report = """
            | 周次 | 金额 |
            | --- | ---: |
            | 周一 | 49.00 |
            | 周二 | 13.00 |
            | 周三 | 72.00 |

            ```chart
            {"type":"bar","labels":["周一","周二","周三"],"values":[49,13,72],"unit":"元"}
            ```
        """.trimIndent()
        compose.setContent { TestTheme { AgentMarkdownText(report) } }
        val table = compose.onNodeWithTag("agent:table").getUnclippedBoundsInRoot()
        val chart = compose.onNodeWithTag("agent:chart:bar").getUnclippedBoundsInRoot()
        assertEquals(table.bottom, chart.top)
        assertEquals(table.left, chart.left)
        assertEquals(table.right, chart.right)
        assertEquals(FontWeight.Bold, layout("72.00").layoutInput.style.fontWeight)
        assertEquals(FontWeight.Normal, layout("49.00").layoutInput.style.fontWeight)
        fun height(index: Int) = compose.onNodeWithTag("agent:chart:bar:$index").getUnclippedBoundsInRoot().height
        assertTrue(height(2) > height(0) && height(0) > height(1))
        compose.onNodeWithText("72元").assertIsDisplayed()
    }

    @Test fun nativeLinkOpensOnlyTheWebTargetAndWideBlocksScrollTogether() {
        val opened = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) { opened.add(uri) }
        }
        val content = """
            [详情](https://example.org/details)

            [拒绝](javascript:bad)

            | 分类 | 日期 | 账户 | 所属账本 | 交易说明 | 金额 |
            | :--- | :---: | --- | --- | --- | ---: |
            | 午餐 | 12-01 | 现金 | 家庭共同支出账本 | 周末聚餐的餐费和饮料 | 18元 |
            | 交通 | 12-02 | 现金 | 城市出行 | 单次车票 | 12元 |

            ```
            ${"1234567890".repeat(10)}
            ```
        """.trimIndent()
        compose.setContent {
            TestTheme {
                CompositionLocalProvider(LocalUriHandler provides handler) { AgentMarkdownText(content) }
            }
        }
        compose.onNodeWithText("详情").performTouchInput { click() }
        compose.onNodeWithText("[拒绝](javascript:bad)").performTouchInput { click() }
        assertEquals(listOf("https://example.org/details"), opened)

        compose.onNodeWithTag("agent:table:hint").assertIsDisplayed()
        assertEquals(FontWeight.Bold, layout("分类").layoutInput.style.fontWeight)
        assertEquals(TextAlign.Center, layout("日期").layoutInput.style.textAlign)
        assertEquals(TextAlign.End, layout("18元").layoutInput.style.textAlign)
        for (tag in listOf("agent:table", "agent:code")) {
            val node = compose.onNodeWithTag(tag).assertIsDisplayed()
            val range = node.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
            assertTrue(range.maxValue() > 0)
            node.performTouchInput { swipeLeft() }
            compose.waitForIdle()
            assertTrue(range.value() > 0)
        }
        val end = compose.onNodeWithText("金额").getUnclippedBoundsInRoot().left
        assertEquals(end, compose.onNodeWithText("18元").getUnclippedBoundsInRoot().left)
        assertEquals(end, compose.onNodeWithText("12元").getUnclippedBoundsInRoot().left)
    }

    @Test fun streamedChartReplacesPlaceholderAndRendersAllFourNativePlots() {
        val content = mutableStateOf("```chart\n{")
        compose.setContent { TestTheme { AgentMarkdownText(content.value) } }
        compose.onNodeWithTag("agent:chart:loading").assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.agent_chart_loading)).assertIsDisplayed()
        compose.runOnIdle { content.value += "\n```" }
        compose.onNodeWithText(app.getString(R.string.agent_chart_invalid)).assertIsDisplayed()

        fun draw(type: String, body: String) {
            val json = """{"type":"$type","labels":["12-01","12-02"],"unit":"元",$body}"""
            compose.runOnIdle { content.value = "```chart\n$json\n```" }
            val plot = compose.onNodeWithTag("agent:chart:$type").assertIsDisplayed()
            val pixels = plot.captureToImage().toPixelMap()
            var colored = 0
            for (x in 0 until pixels.width) for (y in 0 until pixels.height) {
                val pixel = pixels[x, y]
                if (pixel.alpha > .8f && pixel.blue - pixel.red > .15f) colored++
            }
            assertTrue("Expected a visible accent in $type", colored > 40)
            compose.onNodeWithText("12-01").assertIsDisplayed()
            compose.onNodeWithText("12-02").assertIsDisplayed()
        }
        val values = """"values":[10,30]"""
        draw("pie", values)
        compose.onNodeWithText("40元").assertIsDisplayed()
        compose.onNodeWithText("75.0%").assertIsDisplayed()
        draw("rank", values)
        assertTrue(compose.onNodeWithText("12-02").getUnclippedBoundsInRoot().top <
            compose.onNodeWithText("12-01").getUnclippedBoundsInRoot().top)
        draw("bar", values)
        compose.onNodeWithText(app.getString(R.string.agent_chart_peak, "12-02")).assertIsDisplayed()
        val series = """"series":[{"name":"收入","values":[10,30]},{"name":"支出","values":[6,4]}]"""
        draw("bar", series)
        draw("line", series)
        compose.onNodeWithText("收入").assertIsDisplayed()
        compose.onNodeWithText("支出").assertIsDisplayed()
        compose.onNodeWithText("10元").assertIsDisplayed()
        compose.onNodeWithText("4元").assertIsDisplayed()
        draw("line", """"values":[0,0]""")
    }
}
