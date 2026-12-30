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
package net.ankio.auto.ui.screen.billmore

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import kotlinx.coroutines.runBlocking
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import net.ankio.auto.ui.screen.common.ListTags
import org.junit.Assert.assertTrue
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.ui.screen.common.BillRowPrefs
import net.ankio.auto.ui.screen.common.BillRowTags
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private fun bill(id: Long, money: Double = 1.0) = BillInfoModel().apply { this.id = id; this.money = money; cateName = "c" }
private val prefs = BillRowPrefs(false, "CNY", false, false, false, false, true)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BillMoreScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun replaceById() {
        val s = BillMoreState { listOf(bill(1), bill(2)) }
        runBlocking { s.refresh() }
        s.replace(bill(2, 9.0))
        assertEquals(listOf(1.0, 9.0), s.bills.map { it.money })
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp")
    fun clickEditsLongClickUngroups() {
        val refund = bill(1).apply {
            type = BillType.IncomeRefund
            cateName = "购物消费"
            remark = "商品退回"
            shopName = "便利店"
        }
        val unknown = bill(2).apply {
            cateName = ""
            shopName = "小吃店"
        }
        val s = BillMoreState { listOf(refund, unknown) }.also { runBlocking { it.refresh() } }
        val log = mutableListOf<String>()
        compose.setContent { TestTheme { BillMoreList(s, prefs, { log += "e${it.id}" }, { log += "u${it.id}" }) } }
        compose.onNodeWithText("合并明细 (2)").assertExists()
        compose.onNodeWithText("轻点编辑，长按拆分").assertExists()
        compose.onNodeWithTag("title:${BillRowTags.row(1)}", true).assertTextEquals("退款 · 购物消费")
        compose.onNodeWithTag("caption:${BillRowTags.row(1)}", true).assertTextEquals("商品退回 · 便利店")
        compose.onNodeWithTag("title:${BillRowTags.row(2)}", true).assertTextEquals("未分类")
        compose.onNodeWithTag("caption:${BillRowTags.row(2)}", true).assertTextEquals("小吃店")
        compose.onNodeWithTag(BillRowTags.row(2)).performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag(BillRowTags.row(1)).performSemanticsAction(SemanticsActions.OnLongClick)
        assertEquals(listOf("e2", "u1"), log)
    }

    /** 空态不应撑满底部弹窗 */
    @Test fun emptyStateIsCompact() {
        val s = BillMoreState { emptyList() }.also { runBlocking { it.refresh() } }
        compose.setContent { TestTheme { Column(Modifier.height(900.dp)) { BillMoreList(s, prefs, {}, {}) } } }
        val h = compose.onNodeWithTag(BILL_MORE_EMPTY).getUnclippedBoundsInRoot().height
        assertTrue("empty container height $h", h.value <= 160f)
    }
}
