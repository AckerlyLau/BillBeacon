/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.billeditor

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import net.ankio.auto.R
import net.ankio.auto.http.api.AssetsMapAPI
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.CategoryRuleAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.dialog.BillEditorDialog
import net.ankio.auto.ui.screen.categoryselect.CategorySelectorTags
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.CurrencyModel
import org.ezbook.server.ledger.yimu.RemoteBillRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class BillEditorFlagsTest : AppServerTestBase() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val bill = BillInfoModel(type = BillType.Expend, money = 18.0, time = 1_700_000_000_000L,
        cateName = "餐饮 - 午餐", bookName = "示例账本")
    private var saved: BillInfoModel? = null

    @Before fun prepare() {
        // 弹窗关闭后仍保留 Activity 的 Compose 根，才能等待消失并重新打开。
        compose.setContent { }
        ToastUtils.init(app)
        PrefManager.bookApp = app.packageName
        PrefManager.manualSync = true
        PrefManager.rememberCategory = false
        PrefManager.autoAssetMapping = false
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun present(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun await(condition: () -> Boolean) = compose.waitUntil(6000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun open(row: BillInfoModel = bill, remote: RemoteBillRef? = null) {
        compose.runOnUiThread { BillEditorDialog.showLedgerBill(compose.activity, row, remote) { saved = it } }
        await { present(BillEditorTags.SAVE) }
    }

    @Test fun explicitSaveClearsOnlyTheUncertainFlag() {
        bill.flag = BillInfoModel.FLAG_NOT_COUNT or BillInfoModel.FLAG_UNCERTAIN
        bill.id = drive { BillAPI.put(bill) }
        open()
        node(BillEditorTags.UNCERTAIN).assertIsDisplayed()
        node(BillEditorTags.SAVE).performClick()
        await { saved != null }
        val confirmed = drive { BillAPI.get(bill.id) }!!
        assertEquals(BillState.Edited, confirmed.state)
        assertEquals(BillInfoModel.FLAG_NOT_COUNT, confirmed.flag)
        assertEquals(confirmed.flag, saved!!.flag)
    }

    @Test fun staleUncertainEditorCannotReplaceANewerConfirmedSource() {
        bill.flag = BillInfoModel.FLAG_UNCERTAIN
        bill.id = drive { BillAPI.put(bill) }
        val settled = bill.copy(type = BillType.Transfer, flag = 0, cateName = "")
        drive { BillAPI.put(settled) }
        assertEquals(0L, drive { BillAPI.put(bill.copy(state = BillState.Edited)) })
        assertEquals(settled, drive { BillAPI.get(bill.id) })
    }

    @Test fun lateParentSavedThroughDialogKeepsItsRuleTraceAndDoesNotLearnMappings() {
        PrefManager.featureAssetManage = true
        PrefManager.rememberCategory = true
        PrefManager.autoAssetMapping = true
        val initial = bill.copy(cateName = "其他").also { it.id = drive { BillAPI.put(it) } }
        val dialog = compose.runOnUiThread {
            BillEditorDialog(compose.activity).setBillInfo(initial).setOnConfirm { saved = it }.also { it.show() }
        }
        await { present(BillEditorTags.SAVE) }
        val parent = initial.copy(
            cateName = "餐饮", categoryTrace = """{"method":"rule","result":"餐饮"}""",
            shopName = "示例食堂", rawAccountNameFrom = "卡尾1234", accountNameFrom = "储蓄卡",
        )
        assertEquals(initial.id, drive { BillAPI.put(parent) })
        compose.runOnUiThread { dialog.setBillInfo(parent) }
        node(BillEditorTags.SAVE).performClick()
        await { saved != null && !present(BillEditorTags.SAVE) }
        val stored = drive { requireNotNull(BillAPI.get(initial.id)) }
        assertEquals(parent.copy(state = BillState.Edited), stored)
        assertTrue(drive { CategoryRuleAPI.list().isEmpty() })
        assertNull(drive { AssetsMapAPI.getByName(parent.rawAccountNameFrom) })
    }

    @Test fun localNoteOnlySaveUsesOneSnapshotAndKeepsCurrencyAndTagsWithoutLearning() {
        PrefManager.featureAssetManage = true
        PrefManager.rememberCategory = true
        PrefManager.autoAssetMapping = true
        val initial = bill.copy(
            shopName = "示例早餐铺", rawAccountNameFrom = "识别卡号", accountNameFrom = "储蓄卡",
            currency = CurrencyModel("USD", "CNY", 7.25).toJson(),
        ).apply { setTagList(listOf("午餐", "出差")) }
        val state = BillEditorState(initial, BillEditorFeatures(multiCurrency = true), true, true)
        state.edit { remark = "已核对" }
        val shown = state.bill
        compose.runOnUiThread {
            BillEditorSaveController.save(state, initial, emptyList()) { saved = it }
            BillEditorSaveController.save(state, initial, emptyList()) { error("不应重复提交") }
        }
        await { saved != null && !state.saving }
        val persisted = drive { requireNotNull(BillAPI.get(requireNotNull(saved).id)) }
        assertEquals("已核对", persisted.remark)
        assertEquals(initial.currency, persisted.currency)
        assertEquals(initial.tags, persisted.tags)
        assertEquals(0L, shown.id)
        assertEquals(initial.state, shown.state)
        assertEquals(BillState.Edited, persisted.state)
        assertTrue(drive { CategoryRuleAPI.list().isEmpty() && AssetsMapAPI.getByName(initial.rawAccountNameFrom) == null })
        assertTrue(PrefManager.rememberCategory && PrefManager.autoAssetMapping)
    }

    @Test fun bothFlagsAreEditableWithHiddenBadgesAndPersistThroughSaveAndReopen() {
        PrefManager.billFlagNotCount = false
        PrefManager.billFlagNotBudget = false
        assertFalse(PrefManager.billFlagNotCount || PrefManager.billFlagNotBudget)
        open()
        for (tag in listOf(BillEditorTags.NOT_COUNT, BillEditorTags.NOT_BUDGET)) {
            node(tag).performScrollTo().assertIsOff().performClick()
            node(tag).assertIsOn()
        }
        node(BillEditorTags.SAVE).performClick()
        await { saved != null && !present(BillEditorTags.SAVE) }
        val row = drive { BillAPI.get(requireNotNull(saved).id)!! }
        assertEquals(BillInfoModel.FLAG_NOT_COUNT or BillInfoModel.FLAG_NOT_BUDGET, row.flag)
        assertEquals(0, bill.flag)
        assertFalse(PrefManager.billFlagNotCount || PrefManager.billFlagNotBudget)
        open(row)
        node(BillEditorTags.NOT_COUNT).assertIsOn()
        node(BillEditorTags.NOT_BUDGET).assertIsOn().performSemanticsAction(SemanticsActions.OnClick)
        node(BillEditorTags.CANCEL).performClick()
        assertEquals(row.flag, drive { BillAPI.get(row.id)!!.flag })
    }

    @Test fun qianJiReceivesSelectedAndClearedBitsEvenWithLegacyPreferencesOff() {
        val pkg = "com.mutangtech.qianji"
        PrefManager.bookApp = pkg
        PrefManager.allowBackgroundUriLaunch = true
        val component = ComponentName(pkg, "test.QianJi")
        shadowOf(app.packageManager).apply {
            addActivityIfNotPresent(component)
            addIntentFilterForActivity(component, IntentFilter(Intent.ACTION_VIEW).apply {
                addDataScheme("qianji")
                addCategory(Intent.CATEGORY_DEFAULT)
            })
        }
        open()
        node(BillEditorTags.NOT_COUNT).performSemanticsAction(SemanticsActions.OnClick)
        node(BillEditorTags.NOT_BUDGET).performSemanticsAction(SemanticsActions.OnClick)
        node(BillEditorTags.SAVE).performClick()
        await { saved != null }
        val row = drive { BillAPI.get(requireNotNull(saved).id)!! }
        assertTrue(drive { BillTool.syncBill(row).success })
        assertEquals("3", shadowOf(app).nextStartedActivity.data!!.getQueryParameter("flag"))
        val cleared = row.copy(flag = 0, state = BillState.Edited)
        drive { BillAPI.put(cleared) }
        assertTrue(drive { BillTool.syncBill(cleared).success })
        assertEquals("0", shadowOf(app).nextStartedActivity.data!!.getQueryParameter("flag"))
        assertEquals(0, drive { BillAPI.get(cleared.id)!!.flag })
    }

    @Test fun yiMuNewAndBufferedDraftsNeverOfferLocalOnlySwitches() {
        PrefManager.bookApp = "com.wangc.bill"
        PrefManager.billFlagNotCount = true
        PrefManager.billFlagNotBudget = true
        for (enabled in listOf(false, true)) {
            PrefManager.yimuMcpEnabled = enabled
            val draft = bill.copy(flag = BillInfoModel.FLAG_NOT_BUDGET)
            if (enabled) draft.id = drive { BillAPI.put(draft) }
            open(draft)
            node(BillEditorTags.NOT_COUNT).assertDoesNotExist()
            node(BillEditorTags.NOT_BUDGET).assertDoesNotExist()
            node(BillEditorTags.REMOTE_INFO).assertDoesNotExist()
            node(BillEditorTags.CANCEL).performClick()
            await { !present(BillEditorTags.SAVE) }
        }
        assertTrue(PrefManager.billFlagNotCount && PrefManager.billFlagNotBudget)
        assertNull(saved)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xxhdpi")
    fun remoteStatusComesFromTheLinkedRecordAndHasNoActions() {
        PrefManager.bookApp = "com.wangc.bill"
        val ref = RemoteBillRef("remote", listOf("示例"), type = "expense", isExcluded = true,
            isNotBudget = false, isReimburse = true, refundedAmount = 6.25, location = "示例东区")
        open(bill.copy(id = -3, currency = "USD"), ref)
        node(BillEditorTags.NOT_COUNT).assertDoesNotExist()
        node(BillEditorTags.NOT_BUDGET).assertDoesNotExist()
        node(BillEditorTags.REMOTE_INFO).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.editor_yimu_hint)).assertExists()
        for ((tag, value) in listOf(
            BillEditorTags.EXCLUDED to app.getString(R.string.review_yes),
            BillEditorTags.OUTSIDE_BUDGET to app.getString(R.string.review_no),
            BillEditorTags.REIMBURSE to app.getString(R.string.review_yes),
            BillEditorTags.REFUNDED to "${BillTool.formatAmount(6.25)} USD",
            BillEditorTags.LOCATION to "示例东区",
        )) node(tag).performScrollTo().assertIsDisplayed().assertTextContains(value).assertHasNoClickAction()
        node(BillEditorTags.CANCEL).performClick()
        assertNull(saved)
        assertEquals(0, drive { db.externalBillDao().count() })
    }

    @Test fun selectorOpensAtTheCurrentChildAndOnlyChangesDirectionOnConfirmation() {
        val ids = drive {
            db.bookNameDao().insertOrReplace(BookNameModel().apply { name = bill.bookName; remoteId = "B" })
            suspend fun add(label: String, key: String, parent: String = "-1", direction: BillType = BillType.Expend) =
                db.categoryDao().insert(CategoryModel().apply {
                    name = label
                    remoteBookId = "B"
                    remoteId = key
                    remoteParentId = parent
                    type = direction
                })
            add("餐饮", "p")
            listOf(add("午餐", "sub", "p"), add("工资", "pay", direction = BillType.Income))
        }
        open()
        node(BillEditorTags.CATEGORY).performScrollTo().performClick()
        val child = CategorySelectorTags.child(ids.first())
        await { present(child) }
        node(child).assertIsSelected()
        node(CategorySelectorTags.type("Income")).performClick()
        val income = CategorySelectorTags.parent(ids.last())
        await { present(income) }
        node(child).assertDoesNotExist()
        node(BillEditorTags.main(BillType.Expend)).assertIsSelected()
        node(income).performClick()
        await { !present(CategorySelectorTags.SEARCH) }
        node(BillEditorTags.main(BillType.Income)).assertIsSelected()
        node(BillEditorTags.CATEGORY).assertTextContains("工资")
        node(BillEditorTags.CANCEL).performClick()
        assertEquals(BillType.Expend, bill.type)
        assertEquals("餐饮 - 午餐", bill.cateName)
        assertNull(saved)
    }
}
