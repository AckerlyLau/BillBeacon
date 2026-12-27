/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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

    @Test fun nativeLinkOpensOnlyTheWebTargetAndWideBlocksScrollTogether() {
        val opened = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) { opened.add(uri) }
        }
        val content = """
            [详情](https://example.org/details)

            [拒绝](javascript:bad)

            | 分类 | 日期 | 账户 | 金额 |
            | :--- | :---: | --- | ---: |
            | 午餐 | 12-01 | 现金 | 18元 |
            | 交通 | 12-02 | 现金 | 12元 |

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

        fun layout(text: String): TextLayoutResult {
            val results = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            return results.single()
        }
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
