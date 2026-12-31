/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.ui.screen.bill

import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performScrollTo
import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.CompletableDeferred
import net.ankio.auto.testing.MainDispatcherRule
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.ui.models.OrderGroup
import net.ankio.auto.ui.screen.common.BillRow
import net.ankio.auto.ui.screen.common.BillRowPrefs
import net.ankio.auto.ui.screen.common.BillRowTags
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.theme.AnkioTheme
import net.ankio.theme.DesignTokens
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BillScreenTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val compose = createComposeRule()

    @Test fun rowHidesTheConfiguredDefaultAndLabelsOtherBooks() {
        val prefs = BillRowPrefs(true, "CNY", false, false, true, false, true, "个人账本")
        compose.setContent { TestTheme {
            androidx.compose.foundation.layout.Column {
                BillRow(bill(1).copy(bookName = "个人账本"), prefs = prefs)
                BillRow(bill(2).copy(bookName = "家庭账本"), prefs = prefs)
            }
        } }
        compose.onNodeWithText("个人账本", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("家庭账本", useUnmergedTree = true).assertIsDisplayed()
    }

    private fun layout(tag: String): TextLayoutResult {
        val result = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(result)) }
        return result.single()
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun compactRowKeepsCategoryAboveOneLineNoteWithVisibleAccountAndStatus() {
        val row = bill(7).apply {
            cateName = "餐饮 - 午餐"
            remark = "午休时在街角面馆和同事一起吃午餐"
            shopName = "街角面馆"
            shopItem = "牛肉面"
            auto = true
            state = BillState.Edited
        }
        val prefs = BillRowPrefs(true, "CNY", false, false, true, false, true)
        lateinit var design: DesignTokens
        compose.setContent { TestTheme {
            design = AnkioTheme.design
            BillRow(row, onClick = {}, onMore = {}, prefs = prefs)
        } }
        val tag = BillRowTags.row(row.id)
        val title = layout("title:$tag")
        val caption = layout("caption:$tag")
        val account = layout("account:$tag")
        assertEquals("餐饮 - 午餐", title.layoutInput.text.text)
        assertEquals(design.type.rowTitle.fontSize, title.layoutInput.style.fontSize)
        assertEquals(FontWeight.Bold, title.layoutInput.style.fontWeight)
        assertEquals(design.colors.text, title.layoutInput.style.color)
        assertFalse(title.isLineEllipsized(0))
        assertEquals("${row.remark} · 牛肉面", caption.layoutInput.text.text)
        assertTrue(caption.isLineEllipsized(0))
        assertEquals("微信", account.layoutInput.text.text)
        assertFalse(account.isLineEllipsized(0))
        for (sub in listOf(caption, account)) {
            assertEquals(1, sub.lineCount)
            assertEquals(design.type.rowSub.fontSize, sub.layoutInput.style.fontSize)
            assertEquals(design.colors.muted, sub.layoutInput.style.color)
        }
        fun bounds(key: String) = compose.onNodeWithTag("$key:$tag", true).fetchSemanticsNode().boundsInRoot
        fun marker(text: String) = compose.onNodeWithContentDescription(text, useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val note = bounds("caption")
        val wallet = bounds("account")
        assertTrue(bounds("title").bottom <= note.top)
        assertEquals(note.top, wallet.top, 1f)
        assertTrue(marker("自动").right < note.left && note.right < wallet.left)
        val pending = marker("待同步")
        assertTrue(wallet.right < pending.left && pending.right < bounds("amount").left)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun transferKeepsBothAccountsWhenTheCompactNoteHasToMoveAboveThem() {
        val row = bill(8, BillType.Transfer).apply {
            cateName = ""
            accountNameFrom = "招商储蓄卡"
            accountNameTo = "信用卡"
            remark = "提前还款"
            shopName = "  提前还款 "
            shopItem = "提前还款"
            state = BillState.Synced
        }
        val prefs = BillRowPrefs(true, "CNY", false, false, true, false, true)
        compose.setContent { TestTheme { BillRow(row, onMore = {}, prefs = prefs) } }
        val tag = BillRowTags.row(row.id)
        compose.onNodeWithTag("title:$tag", true).assertTextEquals("转账")
        val note = compose.onNodeWithTag("caption:$tag", true).assertTextEquals("提前还款")
        val account = layout("account:$tag")
        assertEquals("招商储蓄卡 → 信用卡", account.layoutInput.text.text)
        assertFalse(account.isLineEllipsized(0))
        assertTrue(note.fetchSemanticsNode().boundsInRoot.bottom <=
            compose.onNodeWithTag("account:$tag", true).fetchSemanticsNode().boundsInRoot.top)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortDetailFitsOnOneLineBelowRefundCategory() {
        val row = bill(8, BillType.IncomeRefund).apply {
            cateName = "购物消费"
            remark = "退货"
            shopName = "退货"
            shopItem = ""
        }
        val prefs = BillRowPrefs(true, "CNY", false, false, true, false, true)
        compose.setContent { TestTheme { BillRow(row, prefs = prefs, detailed = true) } }
        val tag = BillRowTags.row(row.id)
        compose.onNodeWithTag("title:$tag", true).assertTextEquals("退款 · 购物消费")
        val note = compose.onNodeWithTag("caption:$tag", true).assertTextEquals("退货").fetchSemanticsNode().boundsInRoot
        val account = compose.onNodeWithTag("account:$tag", true).assertTextEquals("微信").fetchSemanticsNode().boundsInRoot
        assertEquals(note.top, account.top, 1f)
        assertTrue(note.right < account.left)
    }

    @Test @Config(qualifiers = "w320dp-h680dp")
    fun latePendingRowsStayAboveVisibleHistory() {
        val history = (1L..12L).map { bill(it).apply { state = BillState.Synced } }
        val pending = CompletableDeferred<List<PendingBill>>()
        val repo = object : BillRepository by FakeBillRepository(listOf(OrderGroup("2026-03-05", history))) {
            override suspend fun uncommitted() = pending.await()
        }
        val vm = BillViewModel(repo).apply { reload() }
        val prefs = BillRowPrefs(true, "CNY", false, false, true, false, true)
        var opened = false
        compose.setContent { TestTheme { BillScreen(vm, null, {}, {}, {}, {}, prefs, onBuffer = { opened = true }) } }
        compose.onNodeWithTag(BillRowTags.row(1)).assertIsDisplayed()
        compose.runOnIdle { pending.complete(listOf(PendingBill(bill(13), false))) }
        compose.onNodeWithTag("bill.pending.toggle").assertIsDisplayed()
        compose.onNodeWithTag("bill.pending.all").assertIsDisplayed().performClick()
        assertTrue(opened)
        compose.onNodeWithTag(BillRowTags.row(1)).assertIsDisplayed()
        compose.onNodeWithTag("bill.submit:13").assertDoesNotExist()
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-xxhdpi")
    fun longForeignAmountRemainsReadableAlongsideMoreAction() {
        val row = bill(4, money = 123456789.01).apply {
            currency = "USD"
            remark = "A long merchant description on a narrow screen"
        }
        val prefs = BillRowPrefs(true, "CNY", false, false, true, false, true)
        var action = ""
        compose.setContent {
            TestTheme { BillRow(row, onClick = { action = "edit" }, onMore = { action = "more" }, prefs = prefs) }
        }
        val text = layout("amount:${BillRowTags.row(row.id)}")
        assertEquals("-123456789.01 USD", text.layoutInput.text.text)
        assertFalse(text.hasVisualOverflow || text.isLineEllipsized(0))
        compose.onNodeWithTag(BillRowTags.more(row.id)).assertIsDisplayed().performClick()
        assertEquals("more", action)
    }

    @Test fun editMoreDeleteSearchClear() {
        val repo = FakeBillRepository(listOf(OrderGroup("2026-03-05", listOf(bill(1), bill(2)))))
        val vm = BillViewModel(repo, searchDebounceMs = 0).apply { reload() }
        val events = mutableListOf<String>()
        val prefs = BillRowPrefs(assetManage = true, baseCurrency = "CNY", flagNotCount = false, flagNotBudget = false, showMore = true, multiCurrency = false, expenseRed = true)
        compose.setContent {
            TestTheme { BillScreen(vm, null, { events += "edit${it.id}" }, { events += "more${it.id}" }, { events += "month" }, { events += "sync" }, prefs) }
        }
        compose.onNodeWithTag(BillRowTags.row(1)).performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag(BillRowTags.more(2)).performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag(BillTags.SYNC).performClick()
        assertEquals(listOf("edit1", "more2", "sync"), events)
        compose.onNodeWithTag(BillRowTags.row(2)).performTouchInput { longClick() }
        assertEquals(2L, vm.pendingDelete?.id)
        vm.cancelDelete()
        compose.onNodeWithTag(BillTags.SEARCH).performClick()
        assertTrue(vm.searching)
        compose.onNodeWithTag(BillTags.CLEAR).performClick()
        assertTrue(vm.confirmClear)
        compose.onNodeWithTag(ConfirmTags.CANCEL).performClick()
        assertFalse(vm.confirmClear)
        assertFalse(repo.cleared)
        // 设计稿胶囊筛选：同步状态可切换
        compose.onNodeWithTag(BillTags.chip(org.ezbook.server.constant.BillState.Synced.name)).performClick()
        assertEquals(org.ezbook.server.constant.BillState.Synced, vm.state)
        compose.onNodeWithTag(BillTags.chip(org.ezbook.server.constant.BillState.Synced.name)).performClick()
        assertEquals(null, vm.state)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h680dp")
    fun openLedgerButtonStaysVisibleBesideScrollingFilters() {
        val vm = BillViewModel(FakeBillRepository()).apply { reload() }
        val prefs = BillRowPrefs(true, "CNY", false, false, true, false, true)
        var opened = 0
        compose.setContent { TestTheme {
            BillScreen(vm, null, {}, {}, {}, {}, prefs, onOpenLedger = { opened++ })
        } }
        val button = compose.onNodeWithTag(BillTags.OPEN_LEDGER)
        button.assertIsDisplayed().assertContentDescriptionEquals("打开记账软件")
        compose.onNodeWithTag(BillTags.chip("month")).assertIsDisplayed()
        compose.onNodeWithTag(BillTags.chip(BillState.Wait2Edit.name)).performScrollTo()
        button.performTouchInput { click() }
        assertEquals(1, opened)
    }
}
