package net.ankio.auto.ui.screen.home.home.cards.status

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import net.ankio.auto.ui.screen.common.ledgerAmount
import net.ankio.auto.ui.screen.home.home.cards.month.MonthlyCardContent
import net.ankio.auto.ui.screen.home.home.cards.month.MonthlyCardTags
import net.ankio.auto.ui.screen.home.home.cards.month.expenseShare
import net.ankio.auto.ui.screen.home.home.cards.month.monthlyMoney
import net.ankio.theme.AppSettings
import net.ankio.theme.AutoTheme
import net.ankio.theme.ThemeMode
import net.ankio.theme.DesignPalette
import org.ezbook.server.constant.BillType
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 首页状态卡 + 本月卡（设计稿样式） */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StatusCardColorsScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun dotIsGreenWhenRunningOrangeWhenInactive() {
        assertEquals(DesignPalette.light.success, statusDotColor(true, DesignPalette.light))
        assertEquals(DesignPalette.dark.warning, statusDotColor(false, DesignPalette.dark))
    }

    @Test fun statusPrecedence() {
        assertEquals(HomeStatus.RUNNING, homeStatus(isActive = true, missingOverlay = false))
        assertEquals(HomeStatus.MISSING_PERMISSION, homeStatus(isActive = true, missingOverlay = true))
        assertEquals(HomeStatus.INACTIVE, homeStatus(isActive = false, missingOverlay = true))
    }

    @Test fun missingOverlayWarnsAndFixes() {
        var fixed = 0
        compose.setContent {
            AutoTheme(AppSettings(ThemeMode.LIGHT, 0)) {
                StatusCardContent(true, "2.6.0", false, "v2026.03", "2026-03-16", "Stable",
                    onCheckAppUpdate = {}, onCheckRuleUpdate = {}, missingOverlay = true, onFix = { fixed++ })
            }
        }
        compose.onNodeWithText("Permission missing").assertExists()
        compose.onNodeWithText("Overlay permission missing · tap to fix").assertExists()
        compose.onNodeWithTag(StatusCardTags.STATUS).performClick()
        assertEquals(1, fixed)
    }

    @Test fun versionRowsCheckUpdates() {
        val events = mutableListOf<String>()
        compose.setContent {
            AutoTheme(AppSettings(ThemeMode.LIGHT, 0)) {
                StatusCardContent(true, "2.6.0", false, "v2026.03", "2026-03-16", "Stable",
                    onCheckAppUpdate = { events += "app" }, onCheckRuleUpdate = { events += "rule" })
            }
        }
        compose.onNodeWithTag(StatusCardTags.APP).assertDoesNotExist()
        compose.onNodeWithTag(StatusCardTags.DETAILS).performClick()
        compose.onNodeWithText("Rules v2026.03").assertExists()
        compose.onNodeWithText("2026-03-16").assertExists()
        compose.onNodeWithTag(StatusCardTags.APP).performClick()
        compose.onNodeWithTag(StatusCardTags.RULE).performClick()
        assertEquals(listOf("app", "rule"), events)
        compose.onNodeWithTag(StatusCardTags.DETAILS).performClick()
        compose.onNodeWithTag(StatusCardTags.RULE).assertDoesNotExist()
    }

    @Config(qualifiers = "zh-rCN-w320dp-h680dp")
    @Test fun missingRuleVersionOffersUpdateWithoutShowingSentinels() {
        val version = mutableStateOf("none")
        var checked = 0
        compose.setContent {
            AutoTheme(AppSettings(ThemeMode.LIGHT, 0)) {
                StatusCardContent(true, "1.0", false, version.value, "none", "Stable",
                    onCheckAppUpdate = {}, onCheckRuleUpdate = { checked++ })
            }
        }
        compose.onNodeWithTag(StatusCardTags.DETAILS).performClick()
        for (value in listOf("none", "")) {
            compose.runOnIdle { version.value = value }
            compose.onNodeWithText("none", substring = true).assertDoesNotExist()
            compose.onNodeWithText("尚未获取 · 点此检查更新").performClick()
        }
        assertEquals(2, checked)
        compose.runOnIdle { version.value = "v2026.03" }
        compose.onNodeWithText("规则版本 v2026.03").assertExists()
        compose.onNodeWithText("none", substring = true).assertDoesNotExist()
    }

    @Test fun monthlyCardShowsBigExpenseAndPills() {
        val events = mutableListOf<String>()
        compose.setContent {
            AutoTheme(AppSettings(ThemeMode.DARK, 0)) {
                MonthlyCardContent("8.00", "3.50", "4.50", showAiButton = false, showSyncButton = true,
                    onTogglePrivacy = { events += "privacy" }, onNavigateToAiSummary = { events += "ai" },
                    onNavigateToStatistics = { events += "stats" }, onSyncBills = { events += "sync" })
            }
        }
        compose.onNodeWithText("¥3.50").assertExists()
        compose.onAllNodesWithTag(MonthlyCardTags.AI).assertCountEquals(0)
        compose.onNodeWithTag(MonthlyCardTags.STATS).performClick()
        compose.onNodeWithTag(MonthlyCardTags.SYNC).performClick()
        compose.onNodeWithTag(MonthlyCardTags.CARD).performClick()
        assertEquals(listOf("stats", "sync", "privacy"), events)
    }

    @Test fun expenseRedKeepsIncomeConsistentAcrossOverviewAndLedger() {
        for (palette in listOf(DesignPalette.light, DesignPalette.dark)) {
            assertEquals(palette.success, palette.ledgerAmount(BillType.Income, false))
            assertEquals(palette.success, palette.ledgerAmount(BillType.Income, true))
            assertEquals(palette.text, palette.ledgerAmount(BillType.Expend, false))
            assertEquals(palette.danger, palette.ledgerAmount(BillType.Expend, true))
        }
    }

    @Test fun expenseShareUsesMonthTotalsAndOmitsUndefinedRatios() {
        assertEquals(0.25f, expenseShare(75.0, 25.0)!!, 0f)
        assertEquals(1f, expenseShare(0.0, 10.0)!!, 0f)
        assertEquals(0f, expenseShare(10.0, 0.0)!!, 0f)
        assertEquals(null, expenseShare(0.0, 0.0))
        assertEquals(null, expenseShare(10.0, -5.0))
        assertEquals(null, expenseShare(Double.NaN, 2.0))
        assertEquals("—", monthlyMoney("—"))
        assertEquals("****", monthlyMoney("****"))
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h680dp")
    fun monthlyShareRespectsPrivacyAndIncompleteCurrencyTotals() {
        val hidden = mutableStateOf(false)
        val incomplete = mutableStateOf(false)
        var summaryOpened = false
        compose.setContent {
            AutoTheme(AppSettings(ThemeMode.DARK, 0)) {
                MonthlyCardContent(
                    if (hidden.value) "****" else "75.00",
                    if (hidden.value) "****" else "25.00",
                    if (hidden.value) "****" else "50.00",
                    showAiButton = true, showSyncButton = true,
                    onTogglePrivacy = { hidden.value = !hidden.value },
                    onNavigateToAiSummary = { summaryOpened = true },
                    onNavigateToStatistics = {}, onSyncBills = {},
                    missingRates = incomplete.value,
                    spendingShare = 0.25f,
                )
            }
        }
        compose.onNodeWithText("25%").assertExists()
        compose.onNodeWithTag(MonthlyCardTags.AI).performClick()
        assertEquals(true, summaryOpened)
        compose.onNodeWithTag(MonthlyCardTags.CARD).performClick()
        compose.onNodeWithText("25%").assertDoesNotExist()
        compose.onNodeWithText("¥25.00").assertDoesNotExist()
        compose.onNodeWithText("金额已隐藏").assertExists()
        compose.runOnIdle { incomplete.value = true }
        compose.onNodeWithTag(MonthlyCardTags.CARD).performClick()
        compose.onNodeWithText("¥25.00").assertExists()
        compose.onNodeWithTag(MonthlyCardTags.SHARE, useUnmergedTree = true).assertDoesNotExist()
    }
}
