package net.ankio.auto.ui.screen.bill

import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.runBlocking
import net.ankio.auto.R
import net.ankio.auto.http.api.AssetsMapAPI
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.CategoryRuleAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.field
import net.ankio.auto.ui.page.BillPage
import net.ankio.auto.ui.screen.billeditor.BillEditorTags
import net.ankio.auto.ui.screen.common.BillRowTags
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class LinkedBillPageTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()
    private lateinit var ledger: LedgerTestServer
    private val row = BillInfoModel(time = System.currentTimeMillis(), money = 23.0, cateName = "餐饮",
        state = BillState.Synced, type = BillType.Expend)

    @Before fun prepare() {
        ToastUtils.init(app)
        ledger = LedgerTestServer(license)
        ledger.rows = """[{"id":"remote1","time":${row.time},"type":"expense","amount":41.75,"remark":"revised"}]"""
        runBlocking {
            row.id = BillAPI.put(row)
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = row.id,
                remoteBillId = "remote1", action = "add_bill"))
            db.externalBillDao().insert(ExternalBillModel(source = "yimu_mcp", remoteId = "remote1",
                type = "expense", money = 23.0, origin = "self_written"))
        }
    }

    private val remoteRow = SemanticsMatcher("remote bill") {
        it.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.TestTag) { "" }.startsWith("bill_row_-")
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(6000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun page() {
        val page = BillPage()
        compose.setContent { page.Render(null) }
        await { compose.onAllNodes(remoteRow).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(BillTags.CLEAR).assertDoesNotExist()
        compose.onNodeWithTag(BillRowTags.row(row.id)).assertDoesNotExist()
    }

    @Test fun linkedSourcesAndBothMemoryChoicesSurviveARejectedRemoteWriteUntilRetry() {
        PrefManager.featureAssetManage = true
        PrefManager.rememberCategory = false
        PrefManager.autoAssetMapping = false
        val sources = drive {
            val ids = listOf("第一条通知", "同笔短信", "第二条关联通知").map { original ->
                db.dataDao().insert(AppDataModel().apply { data = original; time = row.time })
            }
            val parent = row.copy(appDataId = ids[0], shopName = "早餐铺", rawAccountNameFrom = "付款账户")
            db.billInfoDao().update(parent)
            db.billInfoDao().insert(parent.copy(id = 0L, groupId = parent.id, appDataId = ids[1]))
            val other = db.billInfoDao().insert(row.copy(id = 0L, appDataId = ids[2]))
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = other, remoteBillId = "remote1"))
            ids
        }
        ledger.rows = """[{"id":"remote1","type":"expense","amount":41.75,"time":${row.time},"category":"早点","account":"储蓄卡"}]"""
        ledger.reply = """{"success":false,"message":"分类「早点」不存在"}"""
        page()
        compose.onNode(remoteRow).performClick()
        await { compose.onAllNodesWithTag("be:sources").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("be:sources").performScrollTo().performClick()
        await { compose.onAllNodesWithTag("source:raw:${sources.first()}").fetchSemanticsNodes().isNotEmpty() }
        sources.zip(listOf("第一条通知", "同笔短信", "第二条关联通知")).forEach { (id, text) ->
            compose.onNodeWithTag("source:raw:$id").assertTextEquals(text)
        }
        compose.field(BillEditorTags.REMARK).performScrollTo().performTextReplacement("更正备注")
        for (tag in listOf(BillEditorTags.REMEMBER_CATEGORY, BillEditorTags.REMEMBER_ASSET)) {
            compose.onNodeWithTag(tag).performScrollTo().performClick()
        }
        val save = compose.onNodeWithTag(BillEditorTags.SAVE)
        save.assertIsDisplayed().performClick()
        await { ShadowToast.getTextOfLatestToast() == "分类「早点」不存在" }
        assertTrue(drive { CategoryRuleAPI.list().isEmpty() && AssetsMapAPI.getByName("付款账户") == null })
        assertFalse(PrefManager.rememberCategory || PrefManager.autoAssetMapping)
        ledger.reply = """{"success":true}"""
        save.assertIsDisplayed().performClick()
        await { drive { AssetsMapAPI.getByName("付款账户")?.mapName == "储蓄卡" } && ledger.tools.size == 6 }
        val rule = drive { CategoryRuleAPI.list().single().element }
        assertTrue("早餐铺" in rule && "早点" in rule)
        assertTrue(PrefManager.rememberCategory && PrefManager.autoAssetMapping)
        assertEquals(listOf("query_bills", "query_bills", "update_bill", "query_bills", "update_bill", "query_bills"), ledger.tools)
    }

    @Test fun linkedBillUsesLiveRemoteDataAndEditsOnlyTheRemoteBill() {
        PrefManager.featureAssetManage = true
        PrefManager.rememberCategory = true
        PrefManager.autoAssetMapping = true
        row.shopName = "示例早餐铺"
        row.rawAccountNameFrom = "识别卡号"
        drive { db.billInfoDao().update(row) }
        ledger.rows = """[{"id":"remote1","type":"expense","amount":47,"time":${row.time},"tags":["current"],"category":"new","account":"储蓄卡"}]"""
        page()
        compose.onNode(remoteRow).performClick()
        await { compose.onAllNodesWithTag(BillEditorTags.SAVE).fetchSemanticsNodes().isNotEmpty() }
        compose.field(BillEditorTags.REMARK).performTextReplacement("updated")
        compose.onNodeWithTag(BillEditorTags.SAVE).assertIsDisplayed().performClick()
        await { ledger.tools.size >= 4 }
        assertEquals(listOf("query_bills", "query_bills", "update_bill", "query_bills"), ledger.tools)
        val args = com.google.gson.JsonParser.parseString(ledger.updated).asJsonObject
        assertEquals("remote1", args["id"].asString)
        // 金额与最新镜像一致，只应补丁修改备注；不能把本地历史的 23 元写回。
        assertFalse(args.has("amount"))
        assertEquals(47.0, drive { db.externalBillDao().find("yimu_mcp", "remote1")!!.money }, 0.0)
        assertEquals("updated", args["remark"].asString)
        assertFalse(args.has("tags") || args.has("category") || args.has("account"))
        assertEquals(row, drive { BillAPI.get(row.id) })
        assertTrue(drive { CategoryRuleAPI.list().isEmpty() && AssetsMapAPI.getByName(row.rawAccountNameFrom) == null })
        assertTrue(PrefManager.rememberCategory && PrefManager.autoAssetMapping)
    }

    @Test fun changingEndpointInvalidatesAnOpenEditorWithoutAddressingTheNewServer() {
        page()
        compose.onNode(remoteRow).performClick()
        await { compose.onAllNodesWithTag(BillEditorTags.SAVE).fetchSemanticsNodes().isNotEmpty() }
        compose.field(BillEditorTags.REMARK).performTextReplacement("更正")
        PrefManager.yimuMcpUrl = license.url("/other").toString()
        compose.onNodeWithTag(BillEditorTags.SAVE).performClick()
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.yimu_edit_changed) }
        assertEquals(listOf("query_bills"), ledger.tools)
        assertEquals(row, drive { BillAPI.get(row.id) })
    }

    @Test fun concurrentRemotePriceChangeIsNotOverwrittenByARemarkOnlyEdit() {
        page()
        compose.onNode(remoteRow).performClick()
        await { compose.onAllNodesWithTag(BillEditorTags.SAVE).fetchSemanticsNodes().isNotEmpty() }
        ledger.rows = ledger.rows.replace("41.75", "69.75")
        drive {
            val dao = db.externalBillDao()
            dao.update(dao.find("yimu_mcp", "remote1")!!.copy(money = 69.75))
        }
        compose.field(BillEditorTags.REMARK).performTextReplacement("新备注")
        compose.onNodeWithTag(BillEditorTags.SAVE).performClick()
        await { ledger.tools.size >= 4 }
        val patch = com.google.gson.JsonParser.parseString(ledger.updated).asJsonObject
        assertEquals(setOf("id", "remark"), patch.keySet())
        assertEquals(69.75, drive { db.externalBillDao().find("yimu_mcp", "remote1")!!.money }, 0.0)
    }

    @Test fun remoteDeleteKeepsLocalHistory() = deleteRemote("""{"success":true,"bill_id":"remote1"}""")
    @Test fun remoteAlreadyDeletedKeepsHistory() = deleteRemote("""{"success":false,"message":"bill not found"}""")
    @Test fun refusedDeleteKeepsLinkAndMirror() = deleteRemote("""{"success":false,"message":"permission denied"}""", "permission denied")
    @Test fun bareNotFoundKeepsLinkAndMirror() = deleteRemote("""{"success":false,"message":"not found"}""", "not found")
    @Test fun wrongDeletedSnapshotKeepsLinkAndMirror() = deleteRemote(
        """{"success":true,"deleted":{"bill_id":"remote2"},"write_log_id":38}""",
        "一木回执与请求的账单不一致，请核对",
    )

    private fun deleteRemote(reply: String, error: String? = null) {
        PrefManager.confirmDeleteBill = false
        page()
        ledger.reply = reply
        compose.onNode(remoteRow).performTouchInput { longClick() }
        compose.onNodeWithText(app.getString(R.string.yimu_remote_only_delete)).assertExists()
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
        val deleted = error == null
        if (error == null) {
            await { ledger.tools.size == 3 && compose.onAllNodes(remoteRow).fetchSemanticsNodes().isEmpty() }
        } else {
            await { ShadowToast.getTextOfLatestToast() == error }
            compose.onNode(remoteRow).assertExists()
        }
        assertEquals(1, ledger.tools.count { it == "delete_bill" })
        assertTrue("remote1" in ledger.updated)
        assertEquals(row, drive { BillAPI.get(row.id) })
        assertEquals(deleted, drive { db.mcpWriteAuditDao().activeForBill(row.id).isEmpty() })
        assertEquals(deleted, drive { db.externalBillDao().find("yimu_mcp", "remote1") == null })
        assertNull(shadowOf(app).nextStartedActivity)
    }
}
