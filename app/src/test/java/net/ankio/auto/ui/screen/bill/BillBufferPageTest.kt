package net.ankio.auto.ui.screen.bill

import android.app.NotificationManager
import android.os.Bundle
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.google.gson.Gson
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.http.api.AssetsMapAPI
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.CategoryRuleAPI
import net.ankio.auto.service.BillNotification
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import net.ankio.auto.ui.nav.AppNavigator
import net.ankio.auto.ui.page.BillBufferPage
import net.ankio.auto.ui.page.BillPage
import net.ankio.auto.ui.page.DataPage
import net.ankio.auto.ui.screen.agent.AgentChatViewModel
import net.ankio.auto.ui.screen.agent.RefKind
import net.ankio.auto.ui.screen.billeditor.BillEditorTags
import net.ankio.auto.ui.screen.categoryselect.CategorySelectorTags
import net.ankio.auto.ui.screen.common.BillRowTags
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.screen.data.DataTags
import net.ankio.auto.ui.screen.sheet.SheetTags
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.analysis.CategoryTrace
import org.ezbook.server.analysis.SimilarBill
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.CurrencyModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.refund.RefundExecutor
import org.ezbook.server.ledger.DuplicateResolution
import org.ezbook.server.ledger.yimu.MergeAudit
import org.ezbook.server.ledger.yimu.toDisplayBill
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class BillBufferPageTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()
    private lateinit var server: LedgerTestServer
    private val now = System.currentTimeMillis()
    private var destination = 0
    private var payload: Bundle? = null
    private val nav = object : AppNavigator {
        override fun navigate(dest: Int, args: Bundle?) { destination = dest; payload = args }
        override fun back() = Unit
    }

    @Before fun setup() {
        ToastUtils.init(app)
        server = LedgerTestServer(license)
        server.queryById = { id ->
            """{"bills":[{"bill_id":"$id","time":$now,"type":"expense","amount":20,
                "category":"Other","remark":"Morning","tags":["Tag"]}]}"""
        }
        PrefManager.yimuMcpSilentWrite = true
        PrefManager.yimuMcpFallbackUri = false
        PrefManager.autoGroup = false
    }

    private fun bill(state: BillState, error: String = "", source: Long = 0, time: Long = now) = drive {
        val row = BillInfoModel(type = BillType.Expend, time = time, state = state, money = 20.0,
            shopName = "Cafe", shopItem = "Breakfast", cateName = "Food", appDataId = source, syncError = error)
        row.apply { id = BillAPI.put(row) }
    }

    private fun review(state: String = "pending", patch: String = """{"category":"Food"}""", remoteId: String = "R1") = drive {
        db.externalBillDao().insert(ExternalBillModel(source = "yimu_mcp", remoteId = remoteId,
            origin = "external_auto", reviewState = state, suggestedPatchJson = patch, time = now, type = "expense",
            remark = "Morning", money = 20.0, category = "Other", tagsJson = """["Tag"]"""))
    }

    private fun notices() = app.getSystemService(NotificationManager::class.java)
        .activeNotifications.map { it.id }.toSet()

    private fun postSyncNotices() {
        BillNotification.showPendingUriSync(app)
        BillNotification.showSyncFailed(app, "Offline")
        assertTrue(notices().containsAll(listOf(7204, 7205)))
    }

    private fun open(pending: Boolean = false) {
        val page = BillBufferPage()
        if (pending) page.arguments = BillBufferPage.pendingArgs()
        compose.setContent { page.Render(nav) }
    }

    private val buttonRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun detail(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)

    private fun assertMergedAmounts(key: String, both: Boolean) {
        for (side in listOf("winner", "loser")) {
            val layouts = mutableListOf<TextLayoutResult>()
            detail("amount:buffer:$key:$side").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            val line = layouts.single()
            assertEquals(!both && side == "loser", line.layoutInput.style.textDecoration == TextDecoration.LineThrough)
            assertFalse(line.isLineEllipsized(0))
            node("buffer:detail:$key:$side").assertHeightIsAtLeast(48.dp).assertHasClickAction()
        }
    }
    private fun visible(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun await(test: () -> Boolean) = compose.waitUntil(6000) {
        shadowOf(Looper.getMainLooper()).idle()
        test()
    }
    private fun click(tag: String) {
        await { visible(tag) }
        node(tag).performScrollTo().performClick()
    }

    private fun closeDetails() {
        node("buffer:detail:close").assertIsDisplayed().performClick()
        await { !visible("buffer:detail") }
    }

    private fun unverifiedRefund(orphan: Boolean = false): RefundMatchModel = drive {
        val created = maxOf(System.currentTimeMillis(), PrefManager.yimuEndpointChangedAt + 1)
        db.externalBillDao().insert(ExternalBillModel(source = "yimu_mcp", remoteId = "purchase",
            type = "expense", money = 88.0, time = now - 86_400_000, bookName = "日常", syncedAt = created))
        val draft = BillInfoModel(type = BillType.IncomeRefund, state = BillState.Edited, extendData = "purchase",
            money = 18.25, time = now, bookName = "日常", syncError = "回执缺失")
        val local = if (orphan) 444L else BillAPI.put(draft)
        val match = RefundMatchModel(localBillId = local, targetRemoteId = "purchase",
            status = "confirmed", strategy = RefundExecutor.B, matchType = "partial", refundAmount = draft.money,
            errorMessage = "一木本地 MCP 连接失败或超时", createdAt = created, updatedAt = created)
        match.copy(id = db.refundMatchDao().insert(match))
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp")
    fun pendingRefundCannotBeDiscardedOrBatchedAndOnlySettlesAfterConfirmation() {
        val row = unverifiedRefund()
        val local = drive { BillAPI.get(row.localBillId)!! }
        val key = "refund:${row.id}"
        open()
        await { visible("buffer:$key") }
        node("buffer:delete:$key").assertDoesNotExist()
        node("buffer:submit:$key").assertDoesNotExist()
        node("buffer:edit:$key").assertDoesNotExist()
        val stale = BufferEntry.Local(local)
        assertFalse(drive { BufferRepository.process(stale, true, null, null).success })
        assertFalse(drive { BufferRepository.isCurrentDraft(local) })
        node("buffer:multi").performClick()
        node("buffer:all").assertIsNotEnabled()
        node("buffer:select:$key").assertDoesNotExist()
        node("buffer:reject").assertIsNotEnabled()
        node("buffer:multi").performClick()
        val posted = "buffer:refund:posted:${row.id}"
        node(posted).assertHeightIsAtLeast(48.dp)
        click(posted)
        node(ConfirmTags.CANCEL).performClick()
        assertEquals(local, drive { BillAPI.get(local.id) })
        assertTrue(drive { BillAPI.sync().isEmpty() })
        click(posted)
        node(ConfirmTags.OK).performClick()
        await { visible("buffer:local:${local.id}") }
        assertEquals(local.copy(state = BillState.Synced, syncError = ""), drive { BillAPI.get(local.id) })
        assertEquals(18.25, drive { db.externalBillDao().find("yimu_mcp", "purchase")!!.refundedAmount }, 0.0)
        assertTrue(drive { db.mcpWriteAuditDao().list().isEmpty() })
        assertTrue(server.tools.isEmpty())
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h720dp-night")
    fun declaringMissingOnlyEnablesAnotherSyncAndDoesNotSendTheRefund() {
        val row = unverifiedRefund()
        open()
        val retry = "buffer:refund:retry:${row.id}"
        click(retry)
        node(ConfirmTags.CANCEL).performClick()
        assertTrue(drive { BillAPI.sync().isEmpty() })
        click(retry)
        node(ConfirmTags.OK).performClick()
        await { visible("buffer:submit:local:${row.localBillId}") }
        assertEquals(row.localBillId, drive { BillAPI.sync().single().id })
        assertEquals(0.0, drive { db.externalBillDao().find("yimu_mcp", "purchase")!!.refundedAmount }, 0.0)
        assertTrue(server.tools.isEmpty())
    }

    @Test fun orphanedRefundCanBeReleasedWithoutRecreatingTheDeletedBill() {
        val row = unverifiedRefund(orphan = true)
        open()
        val release = "buffer:refund:retry:${row.id}"
        await { visible(release) }
        node(release).assertTextEquals(app.getString(R.string.refund_verify_release))
        click(release)
        node(ConfirmTags.OK).performClick()
        await { !visible("buffer:refund:${row.id}") }
        assertFalse(drive { db.refundMatchDao().hasUnfinishedRefund(row.targetRemoteId) })
        assertTrue(drive { BillAPI.uncommitted().isEmpty() })
        assertTrue(server.tools.isEmpty())
    }

    @Test fun cloudRuleFollowedByMappingIsDistinctFromHistoricalMapping() {
        val trace = CategoryTrace(method = "cloud_rule", mappedFrom = "购物", mappedTo = "购物消费", result = "购物消费")
        val id = review("reviewed", Gson().toJson(mapOf("categoryTrace" to trace)))
        open()
        click("buffer:detail:review:$id")
        node("buffer:detail:method").assertTextEquals(app.getString(R.string.decision_cloud_mapped))
        compose.onNodeWithText("购物 → 购物消费").assertExists()
        assertTrue(server.tools.isEmpty())
    }

    @Test fun duplicateDetailShowsArbitrationEvidenceWithoutChangingEitherSide() {
        val trace = CategoryTrace(method = "ai", aiModel = "示例模型", originalCategory = "其他",
            localCategory = "正餐", yimuCategory = "咖啡", result = "咖啡", arbitration = true,
            similar = listOf(SimilarBill("12:30", 16.0, "日常账本", "北岸咖啡", "通知", "咖啡", 0.93)))
        val id = review("duplicate_suspected", Gson().toJson(mapOf("categoryTrace" to trace)))
        val before = drive { db.externalBillDao().byId(id)!! }
        open()
        click("buffer:detail:review:$id")
        node("buffer:detail:method").assertTextEquals(app.getString(R.string.decision_arbitration))
        compose.onNodeWithText(app.getString(R.string.decision_local_category, "正餐")).assertExists()
        compose.onNodeWithText(app.getString(R.string.decision_yimu_category, "咖啡")).assertExists()
        node("buffer:similar:0").performScrollTo().assertIsDisplayed()
        closeDetails()
        assertEquals(before, drive { db.externalBillDao().byId(id) })
        assertTrue(server.tools.isEmpty())
    }

    @Test fun failedAiReviewShowsTheSafeReasonWithoutInventingHistory() {
        val trace = CategoryTrace(originalCategory = "Food", result = "Food", reason = "http_401")
        val id = review("reviewed", Gson().toJson(mapOf("categoryTrace" to trace)))
        open()
        click("buffer:detail:review:$id")
        node("buffer:detail:method").assertTextEquals(app.getString(R.string.decision_fallback))
        compose.onNodeWithText(app.getString(R.string.ai_failure_auth), substring = true).assertExists()
        compose.onNodeWithText(app.getString(R.string.decision_similar)).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.decision_no_similar)).assertDoesNotExist()
        assertTrue(server.tools.isEmpty())
    }

    @Test fun reviewedMcpIsCommittedAndShowsOriginalFieldsAndMappingWithoutNetworkAccess() {
        val trace = CategoryTrace(method = "mapping", mappedFrom = "Breakfast", mappedTo = "Food", result = "Food")
        val id = review("reviewed", Gson().toJson(mapOf("categoryTrace" to trace)))
        val saved = drive { db.externalBillDao().byId(id)!! }
        val key = "review:$id"
        open()
        await { visible("buffer:detail:$key") }
        compose.onNodeWithText(app.getString(R.string.buffer_reviewed)).assertExists()
        click("buffer:filter:PENDING_REVIEW")
        node("buffer:$key").assertDoesNotExist()
        click("buffer:filter:COMMITTED")
        node("buffer:apply:$key").assertDoesNotExist()
        node("buffer:ignore:$key").assertDoesNotExist()
        click("buffer:detail:$key")
        node("buffer:detail:source").assertTextContains(app.getString(R.string.buffer_yimu), substring = true)
        node("buffer:detail:method").assertTextEquals(app.getString(R.string.decision_mapping))
        compose.onNodeWithText("Breakfast → Food").assertExists()
        click("buffer:detail:original")
        compose.onNodeWithText(app.getString(R.string.review_remote_id) + "  R1").assertExists()
        compose.onNodeWithText(app.getString(R.string.float_remark) + "  Morning").assertExists()
        closeDetails()
        node("buffer:multi").performClick()
        node("buffer:detail:$key").assertDoesNotExist()
        node("buffer:select:$key").assertDoesNotExist()
        node("buffer:all").assertIsNotEnabled()
        assertEquals(saved, drive { db.externalBillDao().byId(id) })
        assertTrue(server.tools.isEmpty())
    }

    @Test fun legacyLocalBillStillOpensItsOriginalMessageWithoutInventingAReason() {
        val source = drive { db.dataDao().insert(AppDataModel().apply {
            type = DataType.NOTICE
            this.app = "com.tencent.mm"
            data = "Sample payment"
            rule = "Sample recognition"
            time = now
        }) }
        val row = bill(BillState.Wait2Edit, source = source)
        open()
        click("buffer:detail:local:${row.id}")
        node("buffer:detail:method").assertTextEquals(app.getString(R.string.decision_unknown))
        await { compose.onAllNodesWithText(app.getString(R.string.review_match, "Sample recognition")).fetchSemanticsNodes().isNotEmpty() }
        node("buffer:detail:source").assertTextContains(app.getString(R.string.rule_app_wechat), substring = true)
            .assertTextContains(app.getString(R.string.data_type_notice), substring = true)
        click("buffer:detail:original")
        detail("buffer:detail:raw").assertTextEquals("Sample payment")
        closeDetails()
        assertEquals(row, drive { BillAPI.get(row.id) })
        assertTrue(server.tools.isEmpty())
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun mergedPairKeepsBothSourcesAndPendingDecisionInOneNarrowCard() {
        val gson = Gson()
        val sources = drive {
            listOf("Remote sample", "Local sample").map { raw ->
                db.dataDao().insert(AppDataModel().apply { data = raw; time = now })
            }
        }
        val local = bill(BillState.Synced, source = sources.last())
        val localTrace = CategoryTrace(method = "rule", rule = "商户包含早餐店", result = "早餐", recognitionModel = "Sample OCR")
        val localSnapshot = local.copy(cateName = "早餐", categoryTrace = gson.toJson(localTrace))
        val remoteTrace = CategoryTrace(method = "ai", aiModel = "Sample AI", originalCategory = "Other", result = "Food",
            similar = List(10) { SimilarBill("2026-01-12 08:00", 8.0, "主账", "早餐店 #$it", "示例渠道", "早餐", .87) })
        val winner = BillInfoModel(type = BillType.Expend, time = now, money = 20.0, state = BillState.Synced,
            cateName = "Other", remark = "Morning", appDataId = sources.first(), categoryTrace = gson.toJson(remoteTrace))
        val audit = MergeAudit("merged", "auto", "remote", local.id, winner, localSnapshot)
        val id = review(patch = gson.toJson(mapOf("appDataId" to sources.first(), "mergeAudit" to audit,
            "categoryTrace" to remoteTrace, "category" to "Food")))
        val key = "review:$id"
        val pair = drive { loadBuffer(0).single() as BufferEntry.Merged }
        assertEquals(BufferFilter.PENDING_REVIEW, pair.filter)
        assertEquals(audit, pair.audit)
        open()
        await { visible("buffer:apply:$key") }
        node("buffer:local:${local.id}").assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.buffer_auto_merged)).assertExists()
        detail("buffer:badge:$key:winner").assertTextEquals(app.getString(R.string.buffer_winner))
        detail("buffer:badge:$key:loser").assertTextEquals(app.getString(R.string.buffer_absorbed))
        detail("buffer:muted:$key:loser").assertExists()
        assertMergedAmounts(key, both = false)
        detail("title:buffer:$key:winner").assertTextEquals("Other")
        detail("caption:buffer:$key:winner").assertTextEquals("Morning")
        detail("title:buffer:$key:loser").assertTextEquals("早餐")
        detail("caption:buffer:$key:loser").assertTextEquals("Cafe · Breakfast")
        detail("buffer:notice:$key").assertTextContains("Other → Food", substring = true)
        click("buffer:detail:$key:winner")
        node("buffer:detail:method").assertTextEquals(app.getString(R.string.decision_ai))
        compose.onNodeWithText(app.getString(R.string.decision_model, "Sample AI")).assertExists()
        compose.onNodeWithText(app.getString(R.string.decision_reference, "Other")).assertExists()
        compose.onAllNodesWithText(app.getString(R.string.decision_similarity, 87), substring = true).assertCountEquals(10)
        node("buffer:similar:9").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("早餐店 #9", substring = true).assertIsDisplayed()
        click("buffer:detail:original")
        await { compose.onAllNodesWithTag("buffer:detail:raw", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        detail("buffer:detail:raw").assertTextEquals("Remote sample")
        closeDetails()
        click("buffer:detail:$key:loser")
        node("buffer:detail:method").assertTextEquals(app.getString(R.string.decision_rule))
        compose.onNodeWithText(localTrace.rule).assertExists()
        compose.onNodeWithText(app.getString(R.string.decision_result, "早餐")).assertExists()
        compose.onNodeWithText(app.getString(R.string.decision_recognition_model, "Sample OCR")).assertExists()
        node("buffer:similar:0").assertDoesNotExist()
        click("buffer:detail:original")
        await { compose.onAllNodesWithTag("buffer:detail:raw", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        detail("buffer:detail:raw").assertTextEquals("Local sample")
        closeDetails()

        node("buffer:multi").performClick()
        node("buffer:all").performClick()
        node("buffer:select:$key").assertIsOn()
        node("buffer:recommend").assertTextEquals(app.getString(R.string.buffer_process_selected, 1))
        node("buffer:detail:$key:winner").assertDoesNotExist()
        node("buffer:multi").performClick()
        node("buffer:ignore:$key").assertIsEnabled()
        assertTrue(server.tools.isEmpty())
        click("buffer:apply:$key")
        await { drive { db.externalBillDao().byId(id)?.reviewState == "applied" } && !visible("buffer:apply:$key") }
        val applied = drive { loadBuffer(0).single() as BufferEntry.Merged }
        assertEquals(BufferFilter.COMMITTED, applied.filter)
        assertEquals("Food", applied.audit.winnerSnapshot.cateName)
        assertEquals(localSnapshot, applied.audit.loserSnapshot)
        assertEquals(listOf("query_bills", "update_bill"), server.tools)
        assertFalse("categoryTrace" in server.updated || "mergeAudit" in server.updated || "Local sample" in server.updated)
        assertEquals(local, drive { BillAPI.get(local.id) })
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h680dp-xhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun fallbackSourceAndTagsKeepCurrencyJsonOffTheCardAndOutOfTheDialog() {
        val row = bill(BillState.Synced).copy(currency = CurrencyModel(code = "USD", rate = 7.0).toJson(),
            channel = "Card channel", ruleName = "Matching rule", accountNameFrom = "Wallet",
            tags = "Tag A,Tag B", bookName = "Home", remark = "Before work")
        drive { BillAPI.put(row) }
        open()
        val key = "local:${row.id}"
        await { visible("buffer:$key") }
        detail(BillRowTags.row(row.id)).assertHasNoClickAction()
        for (label in listOf("Food", "Home", "Tag A", "Tag B", "Card channel", "Matching rule")) {
            compose.onNodeWithText(label).assertExists()
        }
        // 窄屏上这条完整的商户和商品说明占满一行，账户应另起一行。
        val rowTag = BillRowTags.row(row.id)
        val inBill = hasAnyAncestor(hasTestTag(rowTag))
        val title = detail("title:$rowTag").assert(inBill).assertTextEquals("Food")
        val caption = detail("caption:$rowTag").assert(inBill).assertTextEquals("Before work · Cafe · Breakfast")
        val account = detail("account:$rowTag").assert(inBill).assertTextEquals("Wallet")
        assertTrue(title.getUnclippedBoundsInRoot().bottom <= caption.getUnclippedBoundsInRoot().top)
        assertTrue(caption.getUnclippedBoundsInRoot().bottom <= account.getUnclippedBoundsInRoot().top)
        detail(BillRowTags.icon(row.id)).assertWidthIsEqualTo(26.dp).assertHeightIsEqualTo(26.dp)
        val amount = "${BillTool.formatAmount(row.money)} USD"
        compose.onNodeWithText("-$amount").assertExists()
        click("buffer:source:$key")
        await { visible(SheetTags.NEGATIVE) }
        compose.onAllNodesWithText(amount, substring = true).assertCountEquals(2)
        compose.onAllNodesWithText("baseCurrency", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("timestamp", substring = true, useUnmergedTree = true).assertCountEquals(0)
        node(SheetTags.NEGATIVE).performClick()
        node(BillEditorTags.SAVE).assertDoesNotExist()
        assertEquals(row, drive { BillAPI.get(row.id) })
        assertTrue(server.tools.isEmpty())
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun touchingTheBillBodySelectsOnceAndNeverSubmitsOrEditsIt() {
        val row = bill(BillState.Wait2Edit)
        val key = "local:${row.id}"
        open()
        await { visible("buffer:$key") }
        node("buffer:multi").assert(buttonRole).performClick()
        node("buffer:approve").assertDoesNotExist()
        for (tag in listOf("buffer:recommend", "buffer:reject")) {
            node(tag).assert(buttonRole).assertIsNotEnabled()
        }
        val body = detail(BillRowTags.row(row.id))
        body.assertHasNoClickAction().performTouchInput { click(center) }
        node("buffer:select:$key").assertIsOn()
        node("buffer:recommend").assertIsEnabled().assertIsDisplayed().assertHeightIsEqualTo(32.dp)
            .assertTextEquals(app.getString(R.string.buffer_process_selected, 1))
        node("buffer:select:$key").performClick()
        node("buffer:select:$key").assertIsOff()
        node("buffer:multi").performClick()
        node("buffer:delete:$key").assert(buttonRole)
        node(BillEditorTags.SAVE).assertDoesNotExist()
        assertEquals(row, drive { BillAPI.get(row.id) })
        assertTrue(server.tools.isEmpty())
    }

    @Test @Config(qualifiers = "zh-rCN-w360dp-h800dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun committedActionsFit360dp() = checkCommittedActions(360, "来源", "AI 助手")

    @Test @Config(qualifiers = "zh-rCN-w390dp-h840dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun committedActionsFit390dp() = checkCommittedActions(390, "来源", "AI 助手")

    @Test @Config(qualifiers = "en-rUS-w360dp-h800dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun committedActionsFitEnglish360dp() = checkCommittedActions(360, "Source", "AI")

    @Test @Config(qualifiers = "en-rUS-w390dp-h840dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun committedActionsFitEnglish390dp() = checkCommittedActions(390, "Source", "AI")

    @Test @Config(qualifiers = "en-rUS-w360dp-h800dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun largeFontWrapsWholeButtonsWithoutClipping() = checkCommittedActions(360, "Source", "AI", fontScale = 1.8f)

    private fun checkCommittedActions(width: Int, sourceLabel: String, agentLabel: String, fontScale: Float = 1f) {
        val source = drive { db.dataDao().insert(AppDataModel().apply { data = "Sample"; time = now }) }
        val saved = bill(BillState.Synced, source = source)
        val key = "local:${saved.id}"
        val clicks = mutableListOf<String>()
        val actions = object : BufferActions {
            override fun data() = error("Unexpected data navigation")
            override fun edit(bill: BillInfoModel) = error("Unexpected edit")
            override fun source(entry: BufferEntry) { clicks += "source:${entry.key}" }
            override fun test(entry: BufferEntry) { clicks += "test:${entry.key}" }
            override fun create(entry: BufferEntry) { clicks += "create:${entry.key}" }
            override fun mapping() { clicks += "mapping" }
            override fun assistant(entry: BufferEntry) { clicks += "agent:${entry.key}" }
        }
        val vm = BillBufferViewModel()
        compose.setContent {
            TestTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    BillBufferScreen(vm, actions, onBack = {})
                }
            }
        }
        compose.runOnIdle { vm.reload() }
        await { visible("buffer:agent:$key") }
        val card = node("buffer:$key").assertWidthIsEqualTo((width - 32).dp).getUnclippedBoundsInRoot()
        val labels = mapOf(
            "source" to sourceLabel, "test" to app.getString(R.string.btn_test_rule),
            "create" to app.getString(R.string.btn_create_rule), "mapping" to app.getString(R.string.title_mapping),
            "agent" to agentLabel,
        )
        val bounds = labels.map { (action, label) ->
            val button = node("buffer:$action:$key")
            button.assert(buttonRole).assertIsEnabled().assertIsDisplayed().assertHasClickAction().assertTextEquals(label)
            val r = button.getUnclippedBoundsInRoot()
            assertTrue("$action $r outside $card", r.left >= card.left + 12.dp && r.right <= card.right - 12.dp)
            assertTrue("$action $r", r.top >= card.top && r.bottom <= card.bottom)
            button.assertHeightIsAtLeast(32.dp)
            if (fontScale == 1f) button.assertHeightIsEqualTo(32.dp)
            val layouts = mutableListOf<TextLayoutResult>()
            button.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            val text = layouts.single()
            assertEquals(1, text.lineCount)
            assertFalse("$action $r text=${text.size}, paragraph=${text.multiParagraph.width}x${text.multiParagraph.height}, " +
                "maxLines=${text.multiParagraph.didExceedMaxLines}, ellipsis=${text.isLineEllipsized(0)}",
                text.hasVisualOverflow || text.isLineEllipsized(0))
            button.performTouchInput { click(center) }
            r
        }
        if (fontScale == 1f) assertEquals("$bounds", 1, bounds.map { it.top }.distinct().size)
        else assertTrue("$bounds", bounds.last().top > bounds.first().top)
        // xxhdpi 下 1 像素是 1/3 dp，间距按实际像素精确比较。
        with(compose.density) {
            bounds.zipWithNext().forEach { (a, b) ->
                val gap = if (b.top == a.top) b.left - a.right else b.top - a.bottom
                assertEquals("$a vs $b", 6.dp.roundToPx(), gap.roundToPx())
            }
        }
        assertEquals(listOf("source:$key", "test:$key", "create:$key", "mapping", "agent:$key"), clicks)
        assertEquals(saved, drive { BillAPI.get(saved.id) })
        assertTrue(server.tools.isEmpty())
    }

    @Test fun committedSourceAndTuningAreAvailableWithoutMutatingHistoricalBill() {
        val source = drive { db.dataDao().insert(AppDataModel().apply { data = "Original notification"; time = now }) }
        val saved = bill(BillState.Synced, source = source)
        val key = "local:${saved.id}"
        open()
        await { visible("buffer:source:$key") }
        listOf("submit", "edit", "delete").forEach { node("buffer:$it:$key").assertDoesNotExist() }
        node("buffer:test:$key").assertExists()
        click("buffer:create:$key")
        await { destination == R.id.RuleEditV3Page }
        assertTrue("Original notification" in payload!!.getString("data").orEmpty())
        click("buffer:mapping:$key")
        assertEquals(R.id.mappingPage, destination)
        click("buffer:agent:$key")
        await { destination == R.id.aiAssistantChatPage }
        click("buffer:source:$key")
        await { compose.onAllNodesWithText("Original notification").fetchSemanticsNodes().isNotEmpty() }
        node(BillEditorTags.SAVE).assertDoesNotExist()
        assertEquals(saved, drive { BillAPI.get(saved.id) })
        assertTrue(server.tools.isEmpty())
    }

    @Test fun duplicateCardOpensTwoIdentifiableDraftReferencesWithoutSubmittingAnything() {
        val local = bill(BillState.Edited, source = 83561)
        val duplicate = review("duplicate_suspected",
            """{"localBillId":${local.id},"recommended":"local","appDataId":95402}""")
        val buffer = BillBufferPage()
        compose.setContent { buffer.Render(nav) }
        click("buffer:agent:review:$duplicate")
        await { destination == R.id.aiAssistantChatPage }
        assertNull(payload)
        val chat = compose.runOnIdle {
            ViewModelProvider(buffer.requireActivity())["ai_tab", AgentChatViewModel::class.java]
        }
        assertEquals(app.getString(R.string.entry_prompt_duplicate), chat.input)
        assertEquals(listOf(RefKind.BILL, RefKind.BILL), chat.references.map { it.kind })
        val (remoteRef, localRef) = chat.references
        assertTrue("remoteBillId=R1" in remoteRef.source && "externalBillId=$duplicate" in remoteRef.source)
        assertTrue("appDataId=95402" in remoteRef.source && "Morning" in remoteRef.text)
        assertTrue("localBillId=${local.id}" in localRef.source && "appDataId=83561" in localRef.source)
        assertTrue("Cafe" in localRef.text)
        assertTrue(chat.turns.isEmpty())
        assertEquals(0, license.requestCount)
        assertEquals(local, drive { BillAPI.get(local.id) })
        assertEquals("duplicate_suspected", drive { db.externalBillDao().byId(duplicate)?.reviewState })
    }

    @Test fun bufferAndDataNavigationWorksInBothDirections() {
        val buffer = BillBufferPage()
        val data = DataPage()
        val showData = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent { if (showData.value) data.Render(nav) else buffer.Render(nav) }
        node("buffer:data").assertContentDescriptionEquals(app.getString(R.string.buffer_data)).performClick()
        assertEquals(R.id.dataPage, destination)
        compose.runOnIdle { showData.value = true }
        node(DataTags.BUFFER).assertContentDescriptionEquals(app.getString(R.string.buffer_title)).performClick()
        assertEquals(R.id.billBufferPage, destination)
    }

    @Test fun uncertainDraftIsMarkedUntilExplicitBufferConfirmation() {
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        val waiting = bill(BillState.Wait2Edit)
        waiting.flag = BillInfoModel.FLAG_UNCERTAIN or BillInfoModel.FLAG_NOT_BUDGET
        drive { BillAPI.put(waiting) }
        open()
        val key = "local:${waiting.id}"
        await { visible("buffer:$key") }
        detail("buffer:status:$key").assertTextEquals(app.getString(R.string.uncertain_bill))
        assertEquals(waiting, drive { BillAPI.get(waiting.id) })
        node("buffer:multi").performClick()
        node("buffer:all").performClick()
        node("buffer:recommend").performClick()
        await { drive { BillAPI.get(waiting.id) }?.state == BillState.Synced }
        assertEquals(BillInfoModel.FLAG_NOT_BUDGET, drive { BillAPI.get(waiting.id) }!!.flag)
    }

    @Test fun selectedLocalRowsCanBeSubmittedAndCommittedRowsAreSkipped() {
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        val waiting = bill(BillState.Wait2Edit, time = now + 1000)
        val retry = bill(BillState.Edited, "Offline", time = now + 500)
        val saved = bill(BillState.Synced)
        open()
        await { visible("buffer:multi") && visible("buffer:local:${waiting.id}") }
        node("buffer:multi").performClick()
        node("buffer:all").performClick()
        node("buffer:select:local:${waiting.id}").assertIsOn()
        node("buffer:all").performClick()
        node("buffer:select:local:${waiting.id}").assertIsOff()
        node("buffer:all").performClick()
        node("buffer:recommend").assertTextEquals(app.getString(R.string.buffer_process_selected, 2)).performClick()
        await { drive { BillAPI.uncommitted().isEmpty() } }
        assertEquals(saved, drive { BillAPI.get(saved.id) })
        for (row in listOf(waiting, retry)) {
            assertEquals(row.copy(state = BillState.Synced, syncError = ""), drive { BillAPI.get(row.id) })
        }
        assertEquals(0, license.requestCount)
    }

    @Test fun batchRejectionRequiresConfirmationAndDoesNotTouchSyncedOrRemoteBills() {
        val pending = bill(BillState.Edited, time = 100L)
        val saved = bill(BillState.Synced)
        val id = review()
        postSyncNotices()
        BillNotification.showReview(app, duplicate = false)
        BillNotification.showResult(app, saved)
        open()
        await { visible("buffer:review:$id") }
        node("buffer:multi").performClick()
        node("buffer:all").performClick()
        node("buffer:reject").performClick()
        compose.onNodeWithText(app.getString(R.string.buffer_delete_count, 1) + "\n" +
            app.getString(R.string.buffer_ignore_count, 1)).assertExists()
        node(ConfirmTags.CANCEL).performClick()
        assertEquals(pending, drive { BillAPI.get(pending.id) })
        assertEquals("pending", drive { db.externalBillDao().byId(id)?.reviewState })
        assertEquals(setOf(7201, 7203, 7204, 7205), notices())
        node("buffer:reject").performClick()
        node(ConfirmTags.OK).performClick()
        await { drive { BillAPI.get(pending.id) == null && db.externalBillDao().byId(id)?.reviewState == "ignored" } }
        await { notices() == setOf(7201) }
        assertEquals(saved, drive { BillAPI.get(saved.id) })
        assertTrue(server.tools.isEmpty())
    }

    @Test fun batchIgnoreOnlyDismissesTheAlertWithoutConfirmingOrRewritingLocalBills() {
        val retry = bill(BillState.Edited, "duplicate")
        val draft = bill(BillState.Wait2Edit)
        val duplicate = review("duplicate_suspected", """{"localBillId":${retry.id}}""")
        val second = review("duplicate_suspected", """{"localBillId":${draft.id}}""", "R2")
        val category = review(remoteId = "R3")
        server.unavailable = true
        postSyncNotices()
        BillNotification.showReview(app, duplicate = true)
        open(pending = true)
        await { visible("buffer:review:$category") }
        node("buffer:multi").performClick()
        node("buffer:all").performClick()
        node("buffer:reject").assertTextEquals(app.getString(R.string.buffer_ignore_reviews)).performClick()
        compose.onNodeWithText(app.getString(R.string.buffer_ignore_count, 3)).assertExists()
        assertEquals(retry, drive { BillAPI.get(retry.id) })
        // 正在确认时镜像刷新了金额。忽略只结案，不得把旧金额写回。
        drive {
            val dao = db.externalBillDao()
            dao.update(dao.byId(duplicate)!!.copy(money = 35.0))
        }
        node(ConfirmTags.OK).performClick()
        await { notices() == setOf(7204, 7205) &&
            compose.onNodeWithText(app.getString(R.string.buffer_empty_reviews)).isDisplayed() }
        drive {
            for (id in listOf(duplicate, second, category)) {
                assertEquals("ignored", db.externalBillDao().byId(id)?.reviewState)
            }
            assertEquals(35.0, db.externalBillDao().byId(duplicate)!!.money, 0.0)
            for (row in listOf(retry, draft)) {
                assertEquals(row, BillAPI.get(row.id))
                assertTrue(db.mcpWriteAuditDao().activeForBill(row.id).isEmpty())
            }
            assertEquals(setOf(retry, draft), BillAPI.uncommitted().toSet())
            assertEquals(setOf(retry, draft), loadBuffer(0).filterIsInstance<BufferEntry.Local>().map { it.bill }.toSet())
        }
        assertTrue(server.tools.isEmpty())
        assertEquals(0, license.requestCount)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun batchIgnoreKeepsTheConflictIfTheCapturedBillChangedDuringConfirmation() {
        val local = bill(BillState.Edited)
        val id = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        open(pending = true)
        await { visible("buffer:review:$id") }
        node("buffer:multi").performClick()
        node("buffer:all").performClick()
        node("buffer:reject").performClick()
        val edited = local.copy(money = 31.0)
        drive { BillAPI.put(edited) }
        node(ConfirmTags.OK).performClick()
        await { visible("buffer:compare:review:$id") }
        assertEquals(edited, drive { BillAPI.get(local.id) })
        assertEquals("duplicate_suspected", drive { db.externalBillDao().byId(id)?.reviewState })
        assertEquals(0, license.requestCount)
    }

    @Test fun rejectingOneOfTwoOnlyAffectsThatSelectionAfterConfirmation() {
        val id = review()
        val local = bill(BillState.Wait2Edit, time = now - 1000)
        open()
        await { visible("buffer:review:$id") }
        node("buffer:multi").performClick()
        node("buffer:select:review:$id").performClick()
        node("buffer:reject").assertTextEquals(app.getString(R.string.buffer_ignore_reviews)).performClick()
        compose.onNodeWithText(app.getString(R.string.buffer_ignore_count, 1)).assertExists()
        node(ConfirmTags.CANCEL).performClick()
        assertEquals("pending", drive { db.externalBillDao().byId(id)?.reviewState })
        assertEquals(local, drive { BillAPI.get(local.id) })
        node("buffer:reject").performClick()
        node(ConfirmTags.OK).performClick()
        await { visible("buffer:source:review:$id") && drive { db.externalBillDao().byId(id)?.reviewState == "ignored" } }
        assertEquals(local, drive { BillAPI.get(local.id) })
        node("buffer:filter:UNCOMMITTED").performScrollTo().performClick()
        node("buffer:multi").performClick()
        node("buffer:all").performClick()
        node("buffer:reject").assertTextEquals(app.getString(R.string.delete)).performClick()
        compose.onNodeWithText(app.getString(R.string.buffer_delete_count, 1)).assertExists()
        node(ConfirmTags.CANCEL).performClick()
        assertEquals(local, drive { BillAPI.get(local.id) })
        node("buffer:reject").performClick()
        node(ConfirmTags.OK).performClick()
        await { drive { BillAPI.get(local.id) == null } }
        assertEquals("ignored", drive { db.externalBillDao().byId(id)?.reviewState })
        assertTrue(server.tools.isEmpty())
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowReviewDecisionsHaveSeparateTouchTargetsAndIgnoreNeverWrites() {
        val id = review()
        open(pending = true)
        await { visible("buffer:apply:review:$id") }
        val apply = node("buffer:apply:review:$id").performScrollTo().assertIsDisplayed()
        val ignore = node("buffer:ignore:review:$id").assertIsDisplayed()
        val right = apply.fetchSemanticsNode().touchBoundsInRoot
        val left = ignore.fetchSemanticsNode().touchBoundsInRoot
        val minSize = with(compose.density) { 48.dp.roundToPx() }
        for (bounds in listOf(left, right)) {
            assertTrue("$bounds", bounds.height >= minSize && bounds.width >= minSize)
        }
        assertEquals(left.top, right.top, 1f)
        assertTrue(left.right < right.left)
        assertTrue(node("buffer:correct:review:$id").fetchSemanticsNode().touchBoundsInRoot.bottom <= right.top)
        val card = node("buffer:review:$id")
        val origin = card.fetchSemanticsNode().boundsInRoot.topLeft
        card.performTouchInput { click((left.center + right.center) / 2f - origin) }
        compose.waitForIdle()
        assertEquals("pending", drive { db.externalBillDao().byId(id)?.reviewState })
        ignore.performTouchInput { click(center) }
        await { compose.onNodeWithText(app.getString(R.string.buffer_empty_reviews)).isDisplayed() }
        assertEquals("ignored", drive { db.externalBillDao().byId(id)?.reviewState })
        node("buffer:filter:UNCOMMITTED").performScrollTo().performClick()
        compose.onNodeWithText(app.getString(R.string.buffer_empty_records)).assertIsDisplayed()
        assertTrue(server.tools.isEmpty())
    }

    @Test fun syncedRecommendationStillRequiresConfirmationAndOnlyUpdatesTheChosenBill() {
        val saved = bill(BillState.Synced)
        val other = review(remoteId = "other")
        val target = review("duplicate_suspected", """{"localBillId":${saved.id},"recommended":"local"}""")
        open(pending = true)
        await { visible("buffer:review:$target") }
        node("buffer:multi").performClick()
        node("buffer:select:review:$target").performClick()
        node("buffer:recommend").assertTextEquals(app.getString(R.string.buffer_process_selected, 1)).performClick()
        compose.onNodeWithText(app.getString(R.string.buffer_duplicate_synced)).assertExists()
        node(ConfirmTags.CANCEL).performClick()
        assertTrue(server.tools.isEmpty())
        assertEquals("duplicate_suspected", drive { db.externalBillDao().byId(target)?.reviewState })
        node("buffer:recommend").performClick()
        node(ConfirmTags.OK).performClick()
        await { drive { db.externalBillDao().byId(target)?.reviewState == "applied" } }
        assertEquals(listOf("query_bills", "update_bill"), server.tools)
        assertEquals(listOf("Tag"), drive { db.externalBillDao().byId(target)!!.toDisplayBill().getTagList() })
        assertEquals("R1", drive { db.mcpWriteAuditDao().activeForBill(saved.id).single().remoteBillId })
        assertEquals("pending", drive { db.externalBillDao().byId(other)?.reviewState })
        assertEquals(saved, drive { BillAPI.get(saved.id) })
    }

    @Test fun notificationFilterShowsReviewsAndRoutesAcceptedCategoryToItsOriginalTarget() {
        val local = bill(BillState.Wait2Edit)
        val id = review()
        open(pending = true)
        await { visible("buffer:review:$id") }
        node("buffer:local:${local.id}").assertDoesNotExist()
        val remote = drive { db.externalBillDao().byId(id)!! }.toDisplayBill()
        detail(BillRowTags.row(remote.id)).assertHasNoClickAction()
        compose.onNodeWithText("Tag").assertExists()
        detail("buffer:notice:review:$id").assertTextContains("Other → Food", substring = true)
        node("buffer:apply:review:$id").assert(buttonRole)
        node("buffer:ignore:review:$id").assert(buttonRole)
        click("buffer:source:review:$id")
        await { compose.onAllNodesWithText("Morning", substring = true).fetchSemanticsNodes().size >= 2 }
        compose.onNodeWithText(app.getString(R.string.close)).performClick()
        await { compose.onAllNodesWithText(app.getString(R.string.close)).fetchSemanticsNodes().isEmpty() }
        node("buffer:apply:review:$id").performScrollTo().performTouchInput { click(center) }
        await { drive { db.externalBillDao().byId(id)?.reviewState == "applied" } }
        assertEquals(listOf("query_bills", "update_bill"), server.tools)
        assertTrue("R1" in server.updated && "Food" in server.updated)
        assertEquals(local, drive { BillAPI.get(local.id) })
    }

    @Test fun offlineInlineQueueCanExpandEditAndRetryAfterReconnect() {
        val row = bill(BillState.Edited, "Offline")
        postSyncNotices()
        server.unavailable = true
        val page = BillPage()
        compose.setContent { page.Render(nav) }
        await { visible("bill.retry") && visible("bill.submit:${row.id}") }
        compose.onNodeWithText("Offline").assertExists()
        detail(BillRowTags.pending(row.id)).assertHasNoClickAction()
        detail("buffer:notice:local:${row.id}").assertTextEquals("Offline")
        node("bill.pending.all").assert(buttonRole)
        node("bill.edit:${row.id}").assert(buttonRole)
        node("bill.submit:${row.id}").assert(buttonRole)
        click("bill.pending.toggle")
        node("bill.submit:${row.id}").assertDoesNotExist()
        click("bill.pending.toggle")
        click("bill.edit:${row.id}")
        await { node(BillEditorTags.CANCEL).isDisplayed() }
        node(BillEditorTags.CANCEL).assertIsDisplayed().performClick()
        await { !visible(BillEditorTags.SAVE) }
        assertEquals(row, drive { BillAPI.get(row.id) })
        server.unavailable = false
        server.reply = """{"success":true,"bill_id":"R2"}"""
        click("bill.submit:${row.id}")
        await { !visible("bill.pending.toggle") && !visible("bill.retry") }
        assertEquals(row.copy(state = BillState.Synced, syncError = ""), drive { BillAPI.get(row.id) })
        await { 7204 !in notices() && 7205 !in notices() }
        assertEquals(listOf("add_bill"), server.tools.filterNot { it == "query_bills" })
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    fun narrowCompareOpensFromBillBodyAndKeepsBothSidesAndAllActionsReachable() {
        val local = bill(BillState.Edited).copy(
            accountNameFrom = "Long account name", remark = "Captured morning transaction",
            tags = (1..10).joinToString(",") { "Breakfast tag $it" }, currency = CurrencyModel("USD").toJson(),
        )
        drive { BillAPI.put(local) }
        val id = review("duplicate_suspected", """{"localBillId":${local.id},"recommended":"local"}""")
        val external = drive { db.externalBillDao().byId(id)!! }
        val remoteId = external.toDisplayBill().id
        open()
        await { visible("buffer:review:$id") }
        click("buffer:detail:review:$id")
        node("buffer:detail:source").assertTextContains(app.getString(R.string.buffer_yimu), substring = true)
        closeDetails()
        click("buffer:detail:review:$id:local")
        node("buffer:detail:source").assertTextContains(app.getString(R.string.buffer_recognition), substring = true)
        closeDetails()
        node("buffer:confirm").assertDoesNotExist()
        detail(BillRowTags.row(remoteId)).assertHasNoClickAction().performTouchInput { click(center) }
        await { visible("buffer:compare:remote") }
        node("buffer:effect").assertIsDisplayed()
        val remote = hasAnyAncestor(hasTestTag("buffer:compare:remote"))
        val captured = hasAnyAncestor(hasTestTag("buffer:compare:local"))
        compose.onNode(remote and hasText("Other"), true).performScrollTo().assertIsDisplayed()
        compose.onNode(captured and hasText("Food"), true).performScrollTo().assertIsDisplayed()
        val localTag = BillRowTags.row(local.id)
        compose.onNode(remote and hasTestTag("title:${BillRowTags.row(remoteId)}"), true).assertTextEquals("Other")
        compose.onNode(captured and hasTestTag("title:$localTag"), true).assertTextEquals("Food")
        val lines = mutableListOf<TextLayoutResult>()
        compose.onNode(captured and hasTestTag("caption:$localTag"), true)
            .assertTextEquals("Captured morning transaction · Cafe · Breakfast")
            .performScrollTo().assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(lines)) }
        val caption = lines.single()
        assertFalse(caption.isLineEllipsized(caption.lineCount - 1))
        assertEquals(caption.layoutInput.text.length, caption.getLineEnd(caption.lineCount - 1))
        compose.onNode(captured and hasTestTag("account:$localTag"), true)
            .assertTextEquals("Long account name").performScrollTo().assertIsDisplayed()
        compose.onNode(captured and hasText("Breakfast tag 10"), true).performScrollTo().assertIsDisplayed()
        for ((choice, effect) in mapOf(
            DuplicateResolution.KEEP_REMOTE to R.string.buffer_effect_keep,
            DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL to R.string.buffer_effect_update,
            DuplicateResolution.KEEP_BOTH to R.string.buffer_effect_both,
            DuplicateResolution.DISCARD_BOTH to R.string.buffer_effect_delete_both,
        )) {
            node("buffer:resolve:$choice").performScrollTo().assertIsDisplayed().assertIsEnabled().assertHasClickAction().performClick()
            node("buffer:effect").assertIsDisplayed().assertTextEquals(app.getString(effect))
            val confirm = node("buffer:confirm").assertIsDisplayed().getUnclippedBoundsInRoot()
            val cancel = node("buffer:cancel").assertIsDisplayed().getUnclippedBoundsInRoot()
            assertEquals(cancel.height, confirm.height)
            assertTrue(cancel.right - cancel.left < confirm.right - confirm.left)
        }
        node("buffer:cancel").performClick()
        assertEquals(local, drive { BillAPI.get(local.id) })
        assertEquals(external, drive { db.externalBillDao().byId(id) })
        assertTrue(server.tools.isEmpty())
    }

    @Test fun recommendedBatchKeepsRejectedDuplicateAndCanRetryOnlyThatReview() {
        val local = bill(BillState.Edited, "duplicate")
        val pending = bill(BillState.Wait2Edit, time = now - 1000)
        val id = review("duplicate_suspected", """{"localBillId":${local.id},"recommended":"remote"}""")
        server.refuseWrite = true
        postSyncNotices()
        BillNotification.showReview(app, duplicate = true)
        open(pending = true)
        click("buffer:compare:review:$id")
        node("buffer:resolve:UPDATE_REMOTE_WITH_LOCAL").assertIsSelected()
        node("buffer:resolve:KEEP_REMOTE").assertIsNotSelected()
        node("buffer:resolve:KEEP_BOTH").assertIsNotSelected()
        compose.onNode(hasText("Morning", substring = true) and hasAnyAncestor(hasTestTag("buffer:compare:remote")), true).assertExists()
        compose.onNode(hasText("Cafe", substring = true) and hasAnyAncestor(hasTestTag("buffer:compare:local")), true).assertExists()
        detail(BillRowTags.row(local.id)).assertHasNoClickAction()
        click("buffer:resolve:UPDATE_REMOTE_WITH_LOCAL")
        assertTrue(server.tools.isEmpty())
        node("buffer:confirm").performClick()
        await { server.tools.size == 2 && visible("buffer:compare:review:$id") }
        assertEquals(local, drive { BillAPI.get(local.id) })
        assertEquals("duplicate_suspected", drive { db.externalBillDao().byId(id)?.reviewState })
        assertEquals(setOf(7203, 7204, 7205), notices())
        server.refuseWrite = false
        node("buffer:multi").performClick()
        node("buffer:all").performClick()
        node("buffer:recommend").performClick()
        await { drive { BillAPI.get(local.id)?.state == BillState.Synced } }
        assertEquals(listOf("query_bills", "update_bill", "query_bills", "update_bill"), server.tools)
        assertEquals(listOf("Tag"), drive { db.externalBillDao().byId(id)!!.toDisplayBill().getTagList() })
        assertEquals("applied", drive { db.externalBillDao().byId(id)?.reviewState })
        assertEquals(pending, drive { BillAPI.get(pending.id) })
        await { notices().none { it in 7203..7205 } }
    }

    @Test fun partialBatchClearsOnlyTheQueueThatActuallyEmptied() {
        val local = bill(BillState.Edited)
        drive { BillAPI.put(local.copy(shopName = "", shopItem = "", cateName = "")) }
        val duplicate = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        val category = review(remoteId = "R2")
        postSyncNotices()
        BillNotification.showReview(app, duplicate = false)
        server.refuseWrite = true
        open(pending = true)
        await { visible("buffer:review:$category") }
        node("buffer:multi").performClick()
        node("buffer:all").performClick()
        node("buffer:recommend").performClick()
        await { notices() == setOf(7203) }
        assertEquals("ignored", drive { db.externalBillDao().byId(duplicate)?.reviewState })
        assertEquals("pending", drive { db.externalBillDao().byId(category)?.reviewState })
        assertEquals(BillState.Synced, drive { BillAPI.get(local.id)?.state })
        node("buffer:filter:COMMITTED").performScrollTo().performClick()
        node("buffer:review:$category").assertDoesNotExist()
        assertEquals(setOf(7203), notices())
        node("buffer:filter:PENDING_REVIEW").performScrollTo().performClick()
        click("buffer:ignore:review:$category")
        await { 7203 !in notices() }
        assertEquals(listOf("query_bills", "update_bill", "query_bills"), server.tools)
    }

    @Test fun autoMergeCountsOlderReviewsBeyondTheFirstPageAndChecksTheSelectedApp() {
        drive {
            repeat(101) { index ->
                val time = now - TimeUnit.DAYS.toMillis(40) - TimeUnit.MINUTES.toMillis(index.toLong())
                val local = db.billInfoDao().insert(BillInfoModel(type = BillType.Expend, time = time,
                    state = BillState.Edited, money = 20.0, cateName = "Food"))
                db.externalBillDao().insert(ExternalBillModel(source = "yimu_mcp", remoteId = "R$index",
                    origin = "external_auto", reviewState = "duplicate_suspected", suggestedPatchJson = """{"localBillId":$local}""",
                    time = time, type = "expense", money = 20.0, category = "Other"))
            }
        }
        open()
        await { visible("buffer:auto_merge") }
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        node("buffer:auto_merge").assertTextEquals(app.getString(R.string.buffer_merge_candidates, 101)).performClick()
        assertEquals(app.getString(R.string.buffer_merge_yimu_only), ShadowToast.getTextOfLatestToast())
        assertEquals(101, drive { db.externalBillDao().pending().size })
        assertEquals(0, license.requestCount)
    }

    @Test fun autoMergeUsesTheWholeQueueOnceAndKeepsOnlyFailedPairsForRetry() {
        // 自动采纳的分类必须在当前账本中存在。
        drive {
            db.bookNameDao().insertOrReplace(BookNameModel().apply { name = "日常"; remoteId = "daily" })
            db.categoryDao().insert(CategoryModel().apply {
                remoteBookId = "daily"; remoteId = "food"; remoteParentId = "-1"
                name = "Food"; type = BillType.Expend
            })
        }
        val local = bill(BillState.Edited, "duplicate")
        val other = bill(BillState.Edited, "duplicate", time = now - 60_000)
        val first = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        val second = review("duplicate_suspected", """{"localBillId":${other.id}}""", "R2")
        val release = CountDownLatch(1)
        val queries = java.util.concurrent.CopyOnWriteArrayList<String>()
        server.queryById = { id ->
            queries.add(id)
            release.await(5, TimeUnit.SECONDS)
            if (id == "R1") """{"bills":[{"bill_id":"R1","time":$now,"type":"expense","amount":20,
                "category":"Other","remark":"Morning","tags":["Tag"]}]}""" else """{"bills":[]}"""
        }
        server.reply = """{"success":true,"bill_id":"R1"}"""
        postSyncNotices()
        BillNotification.showReview(app, duplicate = true)
        open(pending = true)
        val tag = "buffer:auto_merge"
        await { visible(tag) }
        val filterBounds = node("buffer:filter:PENDING_REVIEW").getUnclippedBoundsInRoot()
        val mergeBounds = node(tag).assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
        assertTrue("filters $filterBounds overlap merge $mergeBounds", mergeBounds.top >= filterBounds.bottom + 8.dp)
        node("buffer:multi").performClick()
        node(tag).assertDoesNotExist()
        node("buffer:multi").performClick()
        for (filter in listOf(BufferFilter.COMMITTED, BufferFilter.UNCOMMITTED)) {
            node("buffer:filter:$filter").performScrollTo().performClick()
            node(tag).assertDoesNotExist()
        }
        assertTrue(server.tools.isEmpty())
        node("buffer:filter:ALL").performScrollTo().performClick()
        node(tag).assert(buttonRole).assertTextEquals(app.getString(R.string.buffer_merge_candidates, 2))
        try {
            node(tag).performTouchInput { click(center) }
            await { "query_bills" in server.tools }
            node(tag).assertIsNotEnabled().performTouchInput { click() }
            node("buffer:multi").assertIsNotEnabled()
        } finally {
            release.countDown()
        }
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.buffer_merge_failed, 1, 1, 1) &&
            compose.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        node("buffer:filter:COMMITTED").performScrollTo().performClick()
        node("buffer:review:$first").assertExists()
        node(tag).assertDoesNotExist()
        node("buffer:filter:PENDING_REVIEW").performScrollTo().performClick()
        node("buffer:review:$second").assertExists()
        node(tag).assertTextEquals(app.getString(R.string.buffer_merge_candidates, 1)).assertIsEnabled()
        // 两笔候选各查询一次，仅实际写回的第一笔追加写前核验。
        assertEquals(3, server.tools.count { it == "query_bills" })
        assertEquals(listOf("update_bill"), server.tools.filterNot { it == "query_bills" })
        assertTrue("R1" in server.updated && "Food" in server.updated && "amount" !in server.updated)
        assertEquals(setOf(7203, 7204, 7205), notices())
        drive {
            assertEquals(BillState.Synced, BillAPI.get(local.id)?.state)
            assertEquals("R1", db.mcpWriteAuditDao().activeForBill(local.id).single().remoteBillId)
            assertEquals("duplicate_suspected", db.externalBillDao().byId(second)?.reviewState)
            assertEquals(other, BillAPI.get(other.id))
        }
        server.queryById = null
        server.rows = """[{"bill_id":"R2","time":${other.time},"type":"expense","amount":20,
            "category":"Food","remark":"Morning"}]"""
        node(tag).performClick()
        await { !visible(tag) && notices().isEmpty() }
        assertEquals(app.getString(R.string.buffer_merge_complete, 1), ShadowToast.getTextOfLatestToast())
        assertEquals("query_bills", server.tools.last())
        assertEquals(5, server.tools.size)
        assertEquals(BillState.Synced, drive { BillAPI.get(other.id)?.state })
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun changedLevelCanLinkWithoutSilentWritesAndLeavesCategoryReviewAlone() {
        PrefManager.yimuReviewMode = "auto_apply"
        PrefManager.yimuAutoMergeLevel = "off"
        PrefManager.yimuMcpSilentWrite = false
        val local = bill(BillState.Edited)
        val duplicate = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        val category = review(remoteId = "R2")
        postSyncNotices()
        BillNotification.showReview(app, duplicate = true)
        open(pending = true)
        val tag = "buffer:auto_merge"
        await { visible(tag) }
        node(tag).assertTextEquals(app.getString(R.string.buffer_merge_candidates, 1)).performClick()
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.buffer_merge_empty) &&
            compose.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(local, drive { BillAPI.get(local.id) })
        assertEquals(setOf(7203, 7204, 7205), notices())
        PrefManager.yimuAutoMergeLevel = "standard"
        node(tag).performClick()
        await { !visible(tag) && notices() == setOf(7203) }
        assertEquals("applied", drive { db.externalBillDao().byId(duplicate)?.reviewState })
        assertEquals("pending", drive { db.externalBillDao().byId(category)?.reviewState })
        assertEquals(BillState.Synced, drive { BillAPI.get(local.id)?.state })
        assertTrue(server.tools.isEmpty())
        assertEquals(0, license.requestCount)
    }

    @Test fun deletingLastEditedParentFromBillPageClearsSyncNoticesOnly() {
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        PrefManager.confirmDeleteBill = true
        val row = bill(BillState.Edited, "Offline")
        val waiting = bill(BillState.Wait2Edit, time = 1)
        review()
        BillNotification.showReview(app, duplicate = false)
        postSyncNotices()
        val page = BillPage()
        compose.setContent { page.Render(nav) }
        await { visible("bill.submit:${row.id}") }
        click("bill.pending.toggle")
        val tag = BillRowTags.row(row.id)
        await { visible(tag) }
        node(tag).performScrollTo().performTouchInput { longClick() }
        node(ConfirmTags.OK).performClick()
        await { notices() == setOf(7203) }
        assertNull(drive { BillAPI.get(row.id) })
        assertEquals(waiting, drive { BillAPI.get(waiting.id) })
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xxhdpi")
    fun clearingLocalLedgerRechecksSyncQueueAndPreservesResultNotice() {
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        val row = bill(BillState.Edited, "Offline", time = 100L)
        val hidden = bill(BillState.Wait2Edit, time = 1L)
        val saved = bill(BillState.Synced)
        BillNotification.showResult(app, saved)
        postSyncNotices()
        val page = BillPage()
        compose.setContent { page.Render(nav) }
        await { visible("bill.pending.toggle") && visible(BillRowTags.row(saved.id)) }
        node(BillRowTags.row(saved.id)).assertIsDisplayed()
        node("bill.pending.toggle").assertTextContains(app.getString(R.string.buffer_count, 2))
            .assertTextContains(app.getString(R.string.bill_pending_failed, 1))
        node("bill.submit:${row.id}").assertDoesNotExist()
        node(BillRowTags.row(hidden.id)).assertDoesNotExist()
        node(BillTags.chip(BillState.Synced.name)).performScrollTo().performClick()
        node(BillTags.CLEAR).performClick()
        compose.onNodeWithText(app.getString(R.string.bill_clear_local_title)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.bill_clear_local_scope) + "\n" +
            app.getString(R.string.bill_clear_local_pending, 2)).assertIsDisplayed()
        node(ConfirmTags.OK).assertTextEquals(app.getString(R.string.bill_clear_all))
        node(ConfirmTags.CANCEL).assertTextEquals(app.getString(R.string.btn_cancel)).performClick()
        for (bill in listOf(row, hidden, saved)) assertEquals(bill, drive { BillAPI.get(bill.id) })
        assertEquals(setOf(7201, 7204, 7205), notices())
        node(BillTags.CLEAR).performClick()
        node(ConfirmTags.OK).performClick()
        await { notices() == setOf(7201) }
        for (bill in listOf(row, hidden, saved)) assertNull(drive { BillAPI.get(bill.id) })
    }

    @Test fun unchangedResumeKeepsEditsButAChangedReviewCannotBeWritten() {
        val id = review()
        val vm = BillBufferViewModel()
        vm.reload()
        await { vm.entries.size == 1 }
        val row = vm.entries.single() as BufferEntry.CategoryReview
        val draft = row.displayBill.copy(cateName = "午餐")
        val edits = ReviewEdits(draft, rememberCategory = false)
        draft.cateName = "确认后的另一份草稿"
        vm.reload()
        await { vm.entries.singleOrNull() !== row && vm.entries.size == 1 }
        val editedElsewhere = row.external.copy(remark = "different")
        assertFalse(row.matches(BufferEntry.CategoryReview(editedElsewhere, row.suggestedPatch)))
        vm.process(listOf(row), edits = edits)
        await { !vm.busy && vm.entries.singleOrNull()?.status == BufferStatus.APPLIED }
        assertEquals(listOf("query_bills", "update_bill"), server.tools)
        assertEquals("午餐", drive { db.externalBillDao().byId(id)?.category })
    }

    @Test fun reloadKeepsOnlySelectionsWhoseContentsStillMatch() {
        val local = bill(BillState.Wait2Edit)
        val id = review()
        val vm = BillBufferViewModel()
        vm.reload()
        await { vm.entries.size == 2 }
        vm.toggleMulti()
        vm.toggleAll()
        val before = vm.entries
        assertEquals(2, vm.chosen.size)
        drive { db.billInfoDao().update(local.copy(money = 29.0)) }
        vm.reload()
        await { vm.entries !== before }
        assertEquals(setOf("review:$id"), vm.selected)
        assertEquals(29.0, vm.entries.filterIsInstance<BufferEntry.Local>().single().bill.money, 0.0)
        vm.process(before, reject = true)
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.sync_changed) }
        assertEquals(29.0, drive { BillAPI.get(local.id)!!.money }, 0.0)
        assertEquals("pending", drive { db.externalBillDao().byId(id)!!.reviewState })
        assertTrue(server.tools.isEmpty())
    }

    @Test fun failedRefreshRetainsRowsAndSelectionOnlyForTheSameEndpoint() {
        val id = review()
        val vm = BillBufferViewModel()
        vm.reload()
        await { vm.entries.size == 1 }
        vm.toggleMulti()
        vm.toggleAll()
        val rows = vm.entries
        val unavailable = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) = error("unavailable")
            }).build()
        Db.useForTest(unavailable)
        try {
            vm.reload()
            await { vm.failed }
            assertEquals(rows, vm.entries)
            assertEquals(setOf("review:$id"), vm.selected)
            PrefManager.yimuMcpUrl = license.url("/another").toString()
            vm.reload()
            await { vm.failed && vm.entries.isEmpty() }
            assertTrue(vm.selected.isEmpty())
        } finally {
            Db.useForTest(db)
            unavailable.close()
        }
    }

    @Test fun failedBufferLoadNeverClearsNotifications() {
        val row = bill(BillState.Edited)
        val category = review()
        BillNotification.showReview(app, duplicate = false)
        postSyncNotices()
        // 临时打开失败后恢复原库，通过页面重试核对两个队列仍在。
        val unavailable = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) = error("unavailable")
            }).build()
        Db.useForTest(unavailable)
        try {
            open()
            await { visible("buffer:retry") }
            assertEquals(setOf(7203, 7204, 7205), notices())
        } finally {
            Db.useForTest(db)
            unavailable.close()
        }
        node("buffer:retry").assert(buttonRole).performClick()
        await { !visible("buffer:retry") && visible("buffer:review:$category") }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("buffer:local:${row.id}"))
        node("buffer:local:${row.id}").assertIsDisplayed()
        assertEquals(setOf(7203, 7204, 7205), notices())
    }

    @Test @Config(qualifiers = "zh-rCN-w390dp-h840dp-xxhdpi")
    fun duplicateBeforeInsertOpensPendingRouteAndBlocksRepeatSubmission() {
        PrefManager.yimuAutoMergeLevel = "off"
        PrefManager.autoGroup = true
        val pending = bill(BillState.Wait2Edit)
        server.rows = """[{"bill_id":"R1","time":$now,"amount":20,"type":"expense","category":"Other"}]"""
        val page = BillPage()
        compose.setContent { page.Render(nav) }
        val remote = ExternalBillModel(remoteId = "R1").toDisplayBill()
        await { visible("bill.pending.toggle") && visible(BillRowTags.row(remote.id)) }
        node(BillRowTags.row(remote.id)).assertIsDisplayed()
        node("bill.submit:${pending.id}").assertDoesNotExist()
        click("bill.pending.toggle")
        click("bill.submit:${pending.id}")
        await { visible("bill.review:${pending.id}") }
        click("bill.pending.toggle")
        node("bill.pending.toggle").assertTextContains(app.getString(R.string.bill_pending_review, 1))
        click("bill.pending.toggle")
        click("bill.review:${pending.id}")
        assertEquals(R.id.billBufferPage, destination)
        assertEquals("pending_review", payload?.getString("filter"))
        val queued = drive { BillAPI.uncommitted().single() }
        assertTrue(queued.syncError.isNotBlank())
        assertTrue(drive { BillTool.syncBill(queued).duplicateSuspected })
        assertFalse("add_bill" in server.tools)
        val duplicate = drive { loadBuffer(0).single() as BufferEntry.DuplicateReview }
        assertEquals(queued.id, duplicate.local?.id)
        assertTrue(duplicate.appDataId > 0)
        assertEquals("com.wangc.bill", drive { db.dataDao().byId(duplicate.appDataId)?.app })
    }

    private fun correct(field: String, text: String) =
        compose.field("buffer:edit:$field").performScrollTo().performTextReplacement(text)

    @Test fun compareShowsOriginalMessagesAndAppliesTheCorrectedLocalBillOnlyOnConfirm() {
        PrefManager.featureAssetManage = true
        val sources = drive {
            listOf("短信原文", """{"title":"微信通知","content":"第一行\n第二行"}""", "另一条合并通知").mapIndexed { index, original ->
                db.dataDao().insert(AppDataModel().apply { data = original; time = now; rule = "来源规则$index" })
            }
        }
        val local = bill(BillState.Edited, source = sources.first()).copy(
            shopName = "豆浆摊", ruleName = "消费识别", rawAccountNameFrom = "尾号一号卡", accountNameFrom = "钱包")
        drive {
            BillAPI.put(local)
            sources.drop(1).forEach { appId ->
                db.billInfoDao().insert(local.copy(id = 0, groupId = local.id, appDataId = appId))
            }
        }
        val id = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        open(pending = true)
        click("buffer:compare:review:$id")
        assertEquals(sources.drop(1).toSet(), drive { BillAPI.getBillByGroup(local.id).map { it.appDataId }.toSet() })
        node("buffer:localSource").performScrollTo().assertIsDisplayed().performClick()
        node("buffer:localSource").assertTextEquals(app.getString(R.string.review_hide_sources))
        await { compose.onAllNodesWithText("另一条合并通知", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        detail("source:raw:${sources[0]}").assertTextEquals("短信原文")
        detail("source:raw:${sources[1]}").assertTextContains("第一行\n第二行", substring = true)
        detail("source:raw:${sources[2]}").assertTextEquals("另一条合并通知")
        sources.indices.forEach { compose.onNodeWithText("来源规则$it", substring = true).assertExists() }
        click("buffer:remoteSource")
        compose.onNodeWithText(app.getString(R.string.review_remote_id) + "  R1").assertExists()
        compose.onNodeWithText(app.getString(R.string.be_label_tags) + "  Tag").assertExists()
        click("buffer:resolve:UPDATE_REMOTE_WITH_LOCAL")
        click("buffer:adjust")
        correct("book", "家庭")
        correct("category", "餐饮 - 早点")
        correct("account", "早餐卡")
        correct("remark", "现场更正")
        click("buffer:remember:category")
        click("buffer:remember:asset")
        node("buffer:cancel").assertIsDisplayed()
        assertTrue(server.tools.isEmpty())
        assertTrue(drive { CategoryRuleAPI.list().isEmpty() && AssetsMapAPI.getByName("尾号一号卡") == null })
        node("buffer:confirm").assertIsDisplayed().performClick()
        await { drive { AssetsMapAPI.getByName("尾号一号卡")?.mapName == "早餐卡" } }
        assertEquals(listOf("query_bills", "update_bill"), server.tools)
        for (value in listOf("家庭", "餐饮", "早点", "早餐卡", "现场更正")) assertTrue(value in server.updated)
        val stored = drive { BillAPI.get(local.id)!! }
        assertEquals(BillState.Synced, stored.state)
        assertEquals(local.money, stored.money, 0.0)
        assertEquals("餐饮 - 早点", stored.cateName)
        assertEquals("现场更正", stored.remark)
        assertTrue(drive { BillAPI.getBillByGroup(local.id).filter { it.id != local.id }.size == 2 })
        val rule = drive { CategoryRuleAPI.list().single().element }
        for (value in listOf("豆浆摊", "家庭", "餐饮 - 早点")) assertTrue(value in rule)
    }

    @Test fun reviewSelectorHighlightsTheSuggestionAndOnlyEditsTheDraftUntilApply() {
        val id = review(patch = """{"category":"餐饮","sub_category":"早餐"}""")
        val children = drive {
            db.bookNameDao().insertOrReplace(BookNameModel().apply { name = "家庭"; remoteId = "D" })
            val dao = db.categoryDao()
            dao.insert(CategoryModel().apply {
                remoteBookId = "D"; remoteId = "food"; remoteParentId = "-1"
                name = "餐饮"; type = BillType.Expend
            })
            listOf("早餐", "午餐").map { label ->
                dao.insert(CategoryModel().apply {
                    remoteBookId = "D"; remoteId = label; remoteParentId = "food"
                    name = label; type = BillType.Expend
                })
            }
        }
        open(pending = true)
        click("buffer:correct:review:$id")
        click("buffer:pick:category")
        val first = CategorySelectorTags.child(children.first())
        await { visible(first) }
        node(first).assertIsSelected()
        node(CategorySelectorTags.type("Income")).assertDoesNotExist()
        node(CategorySelectorTags.child(children.last())).performClick()
        await { !visible(CategorySelectorTags.SEARCH) }
        compose.field("buffer:edit:category").assertTextContains("餐饮 - 午餐")
        assertTrue(server.tools.isEmpty())
        assertEquals("pending", drive { db.externalBillDao().byId(id)!!.reviewState })
        node("buffer:category:apply").performClick()
        await { drive { db.externalBillDao().byId(id)?.reviewState == "applied" } }
        assertEquals(listOf("query_bills", "update_bill"), server.tools)
        assertEquals("午餐", drive { db.externalBillDao().byId(id)!!.subCategory })
    }

    @Test fun correctedCategorySurvivesOnlySuccessfulWriteAndCreatesTheChosenRule() {
        val id = review()
        drive {
            val dao = db.externalBillDao()
            dao.update(dao.byId(id)!!.copy(remark = "豆浆店"))
        }
        open(pending = true)
        fun attempt() {
            click("buffer:correct:review:$id")
            node("buffer:effect").assertIsDisplayed().assertTextEquals(app.getString(R.string.buffer_effect_category))
            compose.field("buffer:edit:category").assertTextContains("Food")
            correct("category", "餐饮 - 早餐")
            click("buffer:remember:category")
            node("buffer:category:apply").assertIsDisplayed().performClick()
        }
        server.refuseWrite = true
        attempt()
        await { ShadowToast.getTextOfLatestToast() == "MCP HTTP 401" }
        assertEquals("pending", drive { db.externalBillDao().byId(id)?.reviewState })
        assertTrue(drive { CategoryRuleAPI.list().isEmpty() })
        server.refuseWrite = false
        await { visible("buffer:correct:review:$id") && !visible("buffer:category:apply") }
        attempt()
        await { drive { CategoryRuleAPI.list().isNotEmpty() } }
        assertEquals(listOf("query_bills", "update_bill", "query_bills", "update_bill"), server.tools)
        assertTrue("餐饮" in server.updated && "早餐" in server.updated)
        val stored = drive { db.externalBillDao().byId(id)!! }
        assertEquals("applied", stored.reviewState)
        assertEquals("早餐", stored.subCategory)
        val rule = drive { CategoryRuleAPI.list().single().element }
        assertTrue("豆浆店" in rule && "餐饮 - 早餐" in rule)
    }

    @Test fun disablingMcpBeforeConfirmDoesNotSilentlyDiscardTheCorrectedRemoteBill() {
        val local = bill(BillState.Edited)
        val id = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        open(pending = true)
        click("buffer:compare:review:$id")
        click("buffer:resolve:KEEP_REMOTE")
        click("buffer:adjust")
        correct("category", "饮食")
        click("buffer:remember:category")
        PrefManager.yimuMcpEnabled = false
        node("buffer:confirm").assertIsDisplayed().performClick()
        await { !visible("buffer:confirm") && ShadowToast.getTextOfLatestToast() != null }
        assertTrue(server.tools.isEmpty())
        assertEquals("duplicate_suspected", drive { db.externalBillDao().byId(id)?.reviewState })
        assertEquals(local, drive { BillAPI.get(local.id) })
        assertTrue(drive { CategoryRuleAPI.list().isEmpty() })
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xxhdpi")
    fun discardBothHidesEditsAndDeletesWithoutMappingOrCurrencyConversion() {
        PrefManager.featureAssetManage = true
        val local = bill(BillState.Edited).copy(
            currency = "USD", rawAccountNameFrom = "示例原账户", accountNameFrom = "钱包",
        )
        drive { BillAPI.put(local) }
        val id = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        open(pending = true)
        click("buffer:compare:review:$id")
        click("buffer:resolve:UPDATE_REMOTE_WITH_LOCAL")
        click("buffer:adjust")
        correct("category", "餐饮")
        correct("account", "示例银行卡")
        click("buffer:remember:category")
        click("buffer:remember:asset")
        val discard = node("buffer:resolve:DISCARD_BOTH")
        discard.performScrollTo().assertIsDisplayed().assertIsNotSelected().assertHeightIsAtLeast(48.dp)
            .assertTextEquals("两笔都不保留").performTouchInput { click(center) }
        discard.assertIsSelected()
        for (tag in listOf("adjust", "edit:category", "edit:account", "remember:category", "remember:asset")) {
            node("buffer:$tag").assertDoesNotExist()
        }
        node("buffer:effect").assertIsDisplayed().assertTextEquals(app.getString(R.string.buffer_effect_delete_both))
        assertEquals(0, license.requestCount)
        node("buffer:confirm").assertIsDisplayed().assertTextEquals("删除两笔").performTouchInput { click(center) }
        await { compose.onNodeWithText(app.getString(R.string.buffer_empty_reviews)).isDisplayed() }
        assertNull(drive { BillAPI.get(local.id) })
        assertNull(drive { db.externalBillDao().byId(id) })
        assertEquals(listOf("query_bills", "delete_bill"), server.tools)
        assertTrue("R1" in server.updated)
        assertTrue(drive { CategoryRuleAPI.list().isEmpty() && AssetsMapAPI.getByName("示例原账户") == null })
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun discardWithoutCaptureDeletesOnlyTheYiMuOriginal() {
        val local = bill(BillState.Edited)
        val id = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        drive { BillAPI.remove(local.id) }
        open(pending = true)
        click("buffer:compare:review:$id")
        node("buffer:compare:local").assertDoesNotExist()
        node("buffer:resolve:UPDATE_REMOTE_WITH_LOCAL").assertIsNotEnabled()
        node("buffer:resolve:KEEP_BOTH").assertIsNotEnabled()
        node("buffer:resolve:KEEP_REMOTE").assertIsSelected()
        click("buffer:resolve:DISCARD_BOTH")
        node("buffer:adjust").assertDoesNotExist()
        node("buffer:effect").assertIsDisplayed().assertTextEquals(app.getString(R.string.buffer_effect_delete_remote))
        node("buffer:confirm").assertTextEquals(app.getString(R.string.buffer_delete_remote)).performClick()
        await { compose.onNodeWithText(app.getString(R.string.buffer_empty_reviews)).isDisplayed() }
        assertNull(drive { db.externalBillDao().byId(id) })
        assertEquals(listOf("query_bills", "delete_bill"), server.tools)
        assertTrue("R1" in server.updated)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp-xhdpi")
    fun discardSyncedWarnsAboutAnotherYiMuBillAndPreservesBothOnRefusal() {
        val local = bill(BillState.Synced)
        val id = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        drive { db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = local.id, remoteBillId = "R2")) }
        server.reply = """{"success":false,"message":"拒绝删除"}"""
        open(pending = true)
        click("buffer:compare:review:$id")
        click("buffer:resolve:DISCARD_BOTH")
        node("buffer:effect").assertTextEquals(app.getString(R.string.buffer_effect_delete_linked))
        val selected = node("buffer:resolve:DISCARD_BOTH").assertIsSelected().fetchSemanticsNode()
        assertEquals(selected.size.height.toFloat(), selected.boundsInRoot.height, 1f)
        node("buffer:confirm").assertTextEquals(app.getString(R.string.buffer_delete_both)).performClick()
        await { ShadowToast.getTextOfLatestToast() == "拒绝删除" && visible("buffer:compare:review:$id") }
        assertEquals(listOf("query_bills", "query_bills", "delete_bill"), server.tools)
        assertTrue("R1" in server.updated)
        assertEquals(local, drive { BillAPI.get(local.id) })
        assertEquals("duplicate_suspected", drive { db.externalBillDao().byId(id)?.reviewState })
        assertEquals("R2", drive { db.mcpWriteAuditDao().activeForBill(local.id).single().remoteBillId })
        assertNull(shadowOf(app).nextStartedActivity)

        server.reply = """{"success":true}"""
        click("buffer:compare:review:$id")
        node("buffer:resolve:DISCARD_BOTH").assertIsNotSelected()
        click("buffer:resolve:DISCARD_BOTH")
        node("buffer:confirm").performClick()
        await { compose.onNodeWithText(app.getString(R.string.buffer_empty_reviews)).isDisplayed() }
        assertEquals(listOf("query_bills", "query_bills", "delete_bill",
            "query_bills", "query_bills", "delete_bill", "delete_bill"), server.tools)
        assertTrue("R2" in server.updated)
        assertNull(drive { BillAPI.get(local.id) })
        assertTrue(drive { db.mcpWriteAuditDao().activeForBill(local.id).isEmpty() })
    }

    @Test fun discardChecksLinkedBillsEvenAfterTheCaptureWasEditedAgain() {
        val local = bill(BillState.Synced)
        drive {
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = local.id, remoteBillId = "R2"))
            BillAPI.put(local.copy(state = BillState.Edited, remark = "核对后修改"))
        }
        val id = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        open(pending = true)
        click("buffer:compare:review:$id")
        click("buffer:resolve:DISCARD_BOTH")
        node("buffer:effect").assertIsDisplayed().assertTextEquals(app.getString(R.string.buffer_effect_delete_linked))
        assertTrue(server.tools.isEmpty())
        drive { db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = local.id, remoteBillId = "R3")) }
        node("buffer:confirm").assertIsDisplayed().performClick()
        await { ShadowToast.getTextOfLatestToast() == "账单已变更，请刷新后重试" }
        assertTrue(server.tools.isEmpty())
        assertEquals(BillState.Edited, drive { BillAPI.get(local.id)?.state })
        assertEquals("duplicate_suspected", drive { db.externalBillDao().byId(id)?.reviewState })
    }

    @Test fun keepRemoteAfterRevertingEditsStillNeedsConfirmationFromYiMu() {
        val local = bill(BillState.Edited)
        val id = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        open(pending = true)
        click("buffer:compare:review:$id")
        click("buffer:resolve:KEEP_REMOTE")
        click("buffer:adjust")
        correct("remark", "暂改")
        node("buffer:effect").assertTextEquals(app.getString(R.string.buffer_effect_correct))
        correct("remark", "Morning")
        node("buffer:effect").assertTextEquals(app.getString(R.string.buffer_effect_keep))
        PrefManager.yimuMcpEnabled = false
        node("buffer:confirm").performClick()
        await { !visible("buffer:confirm") && ShadowToast.getTextOfLatestToast() != null }
        assertEquals("duplicate_suspected", drive { db.externalBillDao().byId(id)?.reviewState })
        assertEquals(local, drive { BillAPI.get(local.id) })
        assertTrue(drive { db.mcpWriteAuditDao().activeForBill(local.id).isEmpty() })
        assertEquals("Morning", drive { db.externalBillDao().byId(id)?.remark })
        assertEquals(0, license.requestCount)
    }

    @Test fun keepRemoteEditsOnlyTheRemoteSideAndPreservesTheCapturedBill() {
        val local = bill(BillState.Edited)
        val id = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        open(pending = true)
        click("buffer:compare:review:$id")
        click("buffer:resolve:UPDATE_REMOTE_WITH_LOCAL")
        click("buffer:adjust")
        correct("category", "仅本地草稿")
        click("buffer:compare:detail:remote")
        node("buffer:detail:source").assertTextContains(app.getString(R.string.buffer_yimu), substring = true)
        closeDetails()
        click("buffer:compare:detail:local")
        node("buffer:detail:source").assertTextContains(app.getString(R.string.buffer_recognition), substring = true)
        closeDetails()
        node("buffer:resolve:UPDATE_REMOTE_WITH_LOCAL").assertIsSelected()
        compose.field("buffer:edit:category").assertTextContains("仅本地草稿")
        assertTrue(server.tools.isEmpty())
        click("buffer:resolve:KEEP_REMOTE")
        compose.field("buffer:edit:category").assertTextContains("Other")
        node("buffer:effect").assertTextEquals(app.getString(R.string.buffer_effect_keep))
        correct("remark", "修正远端")
        node("buffer:effect").assertTextEquals(app.getString(R.string.buffer_effect_correct))
        node("buffer:confirm").assertIsDisplayed().performClick()
        await { drive { BillAPI.get(local.id)?.state == BillState.Synced } }
        assertEquals(listOf("query_bills", "update_bill"), server.tools)
        assertTrue("修正远端" in server.updated && "仅本地草稿" !in server.updated)
        assertEquals(local.copy(state = BillState.Synced), drive { BillAPI.get(local.id) })
        val remote = drive { db.externalBillDao().byId(id)!! }
        assertEquals("修正远端", remote.remark)
        assertEquals("Other", remote.category)
        assertEquals(listOf("Tag"), remote.toDisplayBill().getTagList())
    }

    @Test fun keepBothCorrectsOnlyTheNewBill() {
        val local = bill(BillState.Edited)
        val id = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        server.reply = """{"success":true,"bill_id":"R2"}"""
        open(pending = true)
        click("buffer:compare:review:$id")
        click("buffer:resolve:KEEP_BOTH")
        click("buffer:adjust")
        correct("category", "点心")
        node("buffer:confirm").assertIsDisplayed().performClick()
        await { drive { BillAPI.get(local.id)?.state == BillState.Synced } }
        assertEquals(listOf("add_bill"), server.tools)
        assertTrue("点心" in server.updated)
        assertEquals("点心", drive { BillAPI.get(local.id)?.cateName })
        assertEquals("Other", drive { db.externalBillDao().byId(id)?.category })
        assertEquals("R2", drive { db.mcpWriteAuditDao().activeForBill(local.id).single().remoteBillId })
    }

    @Test fun keepRemoteDoesNotClaimAnAmountChangedAfterOpeningTheSheet() {
        val local = bill(BillState.Edited)
        val id = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        open(pending = true)
        click("buffer:compare:review:$id")
        click("buffer:resolve:KEEP_REMOTE")
        // 只有确实要把修改写回一木，才需在线核对远端金额。
        click("buffer:adjust")
        correct("remark", "更正备注")
        server.queryById = {
            """{"bills":[{"bill_id":"R1","time":$now,"amount":75,"type":"expense","category":"Other"}]}"""
        }
        node("buffer:confirm").performClick()
        await { drive { db.externalBillDao().byId(id)!!.money == 75.0 } }
        assertEquals(listOf("query_bills"), server.tools)
        assertEquals("duplicate_suspected", drive { db.externalBillDao().byId(id)!!.reviewState })
        assertEquals(local, drive { BillAPI.get(local.id) })
        assertTrue(drive { db.mcpWriteAuditDao().activeForBill(local.id).isEmpty() })
    }

    @Test fun disabledAssetManagementDoesNotPassAStaleAccountWhenKeepingBoth() {
        PrefManager.featureAssetManage = false
        val local = bill(BillState.Edited).copy(accountNameFrom = "旧账户", rawAccountNameFrom = "原始账户")
        drive { BillAPI.put(local) }
        val id = review("duplicate_suspected", """{"localBillId":${local.id}}""")
        server.reply = """{"success":true,"bill_id":"R2"}"""
        open(pending = true)
        click("buffer:compare:review:$id")
        click("buffer:resolve:KEEP_BOTH")
        click("buffer:adjust")
        node("buffer:edit:account").assertDoesNotExist()
        node("buffer:remember:asset").assertDoesNotExist()
        node("buffer:confirm").performClick()
        await { drive { BillAPI.get(local.id)?.state == BillState.Synced } }
        assertEquals(listOf("add_bill"), server.tools)
        assertFalse("account" in server.updated)
        assertEquals(local.accountNameFrom, drive { BillAPI.get(local.id)!!.accountNameFrom })
    }

    @Test fun bufferHidesReviewsFromPreviousEndpointWithoutDiscardingThem() {
        val id = review()
        PrefManager.yimuMcpUrl = license.url("/another").toString()
        assertTrue(drive { loadBuffer(0).isEmpty() })
        assertEquals("pending", drive { db.externalBillDao().byId(id)!!.reviewState })
        assertTrue(server.tools.isEmpty())
    }

    @Test fun keepRemoteArchivesDraftWithoutWriting() = resolve(DuplicateResolution.KEEP_REMOTE, "query_bills")
    @Test fun keepLocalUpdatesTheRemoteBill() = resolve(DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL, "query_bills", "update_bill")
    @Test fun keepBothCreatesOnlyOneAdditionalBill() = resolve(DuplicateResolution.KEEP_BOTH, "add_bill")

    private fun resolve(choice: DuplicateResolution, vararg tools: String) {
        val local = bill(BillState.Edited, "duplicate")
        val id = review("duplicate_suspected", """{"localBillId":${local.id},"recommended":"local"}""")
        if (choice == DuplicateResolution.KEEP_BOTH) server.reply = """{"success":true,"bill_id":"R2"}"""
        open()
        click("buffer:compare:review:$id")
        node("buffer:local:${local.id}").assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.buffer_best), substring = true).assertExists()
        click("buffer:resolve:$choice")
        node("buffer:resolve:$choice").assertIsSelected()
        assertTrue(server.tools.isEmpty())
        node("buffer:confirm").performClick()
        await { drive { BillAPI.get(local.id)?.state == BillState.Synced } }
        val expected = tools.toList()
        assertEquals(expected, server.tools)
        assertEquals("", drive { BillAPI.get(local.id)!!.syncError })
        assertEquals(if (choice == DuplicateResolution.KEEP_BOTH) "R2" else "R1",
            drive { db.mcpWriteAuditDao().activeForBill(local.id).single().remoteBillId })
        val key = "review:$id"
        await { visible("buffer:detail:$key:winner") }
        val pair = drive { loadBuffer(0).single() as BufferEntry.Merged }
        assertEquals(BufferFilter.COMMITTED, pair.filter)
        assertEquals("manual", pair.audit.mergeMode)
        assertEquals(if (choice == DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL) "local" else "remote", pair.audit.winnerSide)
        node("buffer:local:${local.id}").assertDoesNotExist()
        node("buffer:detail:$key:loser").assertExists()
        detail("buffer:muted:$key:winner").assertDoesNotExist()
        assertMergedAmounts(key, both = choice == DuplicateResolution.KEEP_BOTH)
        compose.onNodeWithText(app.getString(R.string.buffer_resolved)).assertExists()
        if (choice == DuplicateResolution.KEEP_BOTH) {
            compose.onAllNodesWithText(app.getString(R.string.buffer_kept_both), useUnmergedTree = true).assertCountEquals(2)
            detail("buffer:muted:$key:loser").assertDoesNotExist()
        } else {
            detail("buffer:muted:$key:loser").assertExists()
            if (choice == DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL) {
                detail("buffer:badge:$key:loser").assertTextEquals(app.getString(R.string.buffer_replaced))
                click("buffer:detail:$key:loser")
                click("buffer:detail:original")
                compose.onNodeWithText(app.getString(R.string.be_label_category) + "  Other").assertExists()
                closeDetails()
            }
        }
        assertEquals(expected, server.tools)
    }

    @Test fun expiredLocalHistoryStillParticipatesInPendingReviewAndRetentionIsConfigurable() {
        val old = bill(BillState.Synced, time = 10)
        val id = review("duplicate_suspected", """{"localBillId":${old.id},"recommended":"local"}""")
        assertEquals(old, drive { (loadBuffer(now - 1000).single() as BufferEntry.DuplicateReview).local })
        open()
        node("buffer:days").performClick()
        assertEquals(7, PrefManager.localBillCacheDays)
        await { visible("buffer:review:$id") }
        node("buffer:days").performClick()
        assertEquals(30, PrefManager.localBillCacheDays)
    }
}
