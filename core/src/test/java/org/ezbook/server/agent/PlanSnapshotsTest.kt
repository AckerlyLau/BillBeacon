/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.qianji.QianJiAdapter
import org.ezbook.server.ledger.yimu.FakeYiMuMcpServer
import org.ezbook.server.log.redactSensitiveFields
import org.ezbook.server.testing.CoreTestBase
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanSnapshotsTest : CoreTestBase() {
    private val secret = "test-private-fragment"
    private fun clean(text: String) = redactSensitiveFields(text, false, listOf(secret))
    private val rules by lazy { RuleChangeExecutor(db) }
    private var adapter: McpLedgerAdapter = LocalLedgerMcpAdapter()
    private val writer by lazy { LedgerWriteExecutor(db) { adapter } }

    private suspend fun propose(vararg ops: JsonObject) =
        RuleChangeValidator(db).propose("调整规则", ops.toList())

    private fun save(plan: RuleChangePlan, selected: Set<Int> = setOf(1), applied: AppliedChanges? = null) =
        PlanSnapshots.encodeRule(plan, selected, applied, false, ::clean)

    @Test fun restoresSelectedIconChangesAndUsesTheAuditForLaterUndo() = runBlocking<Unit> {
        db.seedDirectory()
        val categories = db.categoryDao().all().filter { it.remoteBookId == "A" }.take(2)
        val customIcon = "https://icons.example.invalid/old.webp"
        db.categoryDao().updateIcon(categories.last().id, customIcon)
        val plan = propose(*categories.map {
            obj("type" to "UPDATE_CATEGORY_ICON", "id" to it.id, "iconKey" to "coffee")
        }.toTypedArray())
        val raw = save(plan, setOf(2))
        assertFalse(customIcon in raw)
        val restored = PlanSnapshots.restoreRule(raw)
        assertFalse(restored.expired)
        assertEquals(setOf(2), restored.selected)
        assertNull(restored.applied)
        assertTrue(rules.history().isEmpty())
        val applied = rules.apply(restored.plan, restored.selected)
        val saved = save(restored.plan, restored.selected, applied)
        assertFalse(customIcon in saved)
        val confirmed = PlanSnapshots.restoreRule(saved)
        assertFalse(confirmed.expired)
        assertFalse(confirmed.undone)
        assertEquals(applied.auditId, confirmed.applied?.auditId)
        assertEquals(plan.appliedSummary(setOf(2)), confirmed.appliedSummary)
        assertEquals("external", confirmed.plan.changes.last().categoryIcon?.before)
        assertEquals("builtin:cate_icon_coffee", confirmed.plan.changes.last().categoryIcon?.after)
        assertTrue(confirmed.plan.mutations.isEmpty())
        assertTrue(requireNotNull(confirmed.applied).corrections.isEmpty())
        val resaved = save(confirmed.plan, confirmed.selected, confirmed.applied)
        rules.rollback(applied.auditId)
        assertTrue(PlanSnapshots.restoreRule(resaved).undone)
        assertEquals(customIcon, db.categoryDao().all().single { it.id == categories.last().id }.icon)
        val missing = JsonParser.parseString(saved).asJsonObject.apply { addProperty("auditId", 999L) }
        assertTrue(PlanSnapshots.restoreRule(missing.toString()).expired)
    }

    @Test fun hiddenCloudScriptChangeExpiresAnOtherwiseValidToggleWithoutSavingCode() = runBlocking<Unit> {
        val dao = db.ruleDao()
        val id = dao.insert(RuleModel().apply {
            app = "com.example.test"
            name = "消费"
            type = "NOTICE"
            creator = "system"
            js = "function oldHandler() {}"
            struct = "old_struct_private"
        })
        val toggle = obj("type" to "TOGGLE_RECOGNITION_RULE", "id" to id, "enabled" to false)
        val original = propose(toggle)
        val raw = save(original)
        assertFalse("oldHandler" in raw || "old_struct_private" in raw || "mutations" in raw)
        assertFalse(PlanSnapshots.restoreRule(raw).expired)
        val row = dao.byIds(listOf(id.toInt())).single()
        row.js = "function newHandler() {}"
        dao.update(row)
        assertEquals(original.changes, propose(toggle).changes)
        val expired = PlanSnapshots.restoreRule(raw)
        assertTrue(expired.expired)
        assertEquals(original.changes, expired.plan.changes)
        assertTrue(PlanSnapshots.restoreRule(save(expired.plan)).expired)
        val error = runCatching { rules.apply(expired.plan, expired.selected) }.exceptionOrNull()
        assertTrue(error is RuleValidationError)
        assertTrue(dao.byIds(listOf(id.toInt())).single().enabled)
        assertTrue(rules.history().isEmpty())
    }

    @Test fun creationCannotBecomeAnUpdateWhileTheSessionIsClosed() = runBlocking<Unit> {
        db.seedDirectory()
        val plan = propose(mapOp())
        val raw = save(plan)
        val ready = PlanSnapshots.restoreRule(raw)
        assertFalse(ready.expired)
        rules.apply(ready.plan, ready.selected)
        assertNotNull(propose(mapOp()).changes.single().before)
        val stale = PlanSnapshots.restoreRule(raw)
        assertTrue(stale.expired)
        assertNull(stale.plan.changes.single().before)
        assertEquals(1, rules.history().size)
    }

    @Test fun revalidatesTheOriginalRuleFormsAfterAndroidJsonRoundTrip() = runBlocking<Unit> {
        db.seedDirectory()
        val validator = RuleChangeValidator(db, DryRunEvaluator(hostJs))
        val category = createRule().apply {
            getAsJsonArray("conditions").add(obj("type" to "moneyRange", "minAmount" to 10.0))
        }
        val recognition = obj("type" to "CREATE_LOCAL_RULE", "rule" to obj(
            "app" to "com.example.bus", "type" to "NOTICE", "name" to "出行", "action" to "record",
            "regex" to "车费([0-9]+)元", "money" to "$1", "testData" to "车费12元",
        ))
        val draft = validator.propose("调整分类和识别", listOf(category, recognition))
        val stored = JSONObject(save(draft, setOf(1, 2))).toString()
        assertFalse("get(data)" in stored || "indexOf(" in stored || "jsPre" in stored)
        val restored = PlanSnapshots.restoreRule(stored, validator)
        assertFalse(restored.expired)
        assertEquals(draft.changes, restored.plan.changes)
        assertTrue(db.ruleDao().queryApps().isEmpty())
        val executor = RuleChangeExecutor(db, validator)
        val applied = executor.apply(restored.plan, restored.selected)
        val confirmed = PlanSnapshots.restoreRule(save(restored.plan, restored.selected, applied))
        assertEquals("12", confirmed.plan.changes.last().impact.recognition?.extracted?.get("money"))
        assertEquals(1, db.categoryRuleDao().loadEnabled().size)
        assertEquals(1, db.ruleDao().queryApps().size)
        executor.rollback(applied.auditId)
        assertTrue(db.ruleDao().queryApps().isEmpty())
        assertTrue(db.categoryRuleDao().loadEnabled().isEmpty())
    }

    @Test fun redactedNestedInputPreservesRecognitionPreviewButCannotBeApplied() = runBlocking<Unit> {
        val rule = obj("type" to "CREATE_LOCAL_RULE", "rule" to obj(
            "app" to "com.example.receipt", "type" to "NOTICE", "name" to "付款", "action" to "record",
            "billType" to "Expend", "regex" to "在(.+)支付([0-9]+)元", "money" to "$2",
            "shopName" to "$1", "testData" to "在${secret}支付15元",
        ))
        val plan = RuleChangeValidator(db, DryRunEvaluator(hostJs)).propose("消费规则", listOf(rule))
        val raw = save(plan)
        assertFalse(secret in raw || "get(data)" in raw || "systemRuleName" in raw)
        val restored = PlanSnapshots.restoreRule(raw)
        assertTrue(restored.expired)
        assertTrue(restored.plan.mutations.isEmpty())
        val result = requireNotNull(restored.plan.changes.single().impact.recognition)
        assertEquals(true, result.targetMatched)
        assertEquals("***", result.extracted["shopName"])
        assertEquals("15", result.extracted["money"])
        assertTrue(db.ruleDao().queryApps().isEmpty())
    }

    private val add = obj("action" to "add_bill", "category" to "餐饮 - 午餐",
        "amount" to 10, "type" to "expense", "remark" to "示例午餐", "tags" to listOf("一人食"))
    private fun delete(id: Long) = obj("action" to "delete_bill", "id" to id)
    private suspend fun writes(vararg operations: JsonObject) = requireNotNull(
        AgentToolRegistry(db) { adapter }.call(PROPOSE_WRITES, obj(
            "summary" to "核对账单", "operations" to operations.toList())).writePlan
    )
    private fun saveWrites(
        plan: LedgerWritePlan, selected: Set<Int>, states: Map<Int, LedgerWriteStatus> = emptyMap(),
    ) = PlanSnapshots.encodeWrites(plan, selected, states, ::clean)
    private suspend fun bill() = db.billInfoDao().insert(BillInfoModel(
        type = BillType.Expend, money = 12.0, time = 1_700_000_000_123, state = BillState.Synced,
        remark = "示例支出", shopName = "private_merchant",
    ))
    private suspend fun rows() = db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE)

    @Test fun partialBatchRetainsExactAddTimeWithoutReplayingOrRestoringUndoTokens() = runBlocking<Unit> {
        val id = bill()
        val plan = writes(delete(id), add)
        val operation = requireNotNull(plan.items.last().preview).operation as LedgerOperation.Add
        val time = operation.bills.single().time
        val done = writer.execute(plan, setOf(0))
        assertTrue(done.getValue(0).canUndo)
        val raw = saveWrites(plan, setOf(0, 1), done)
        assertFalse(listOf("canUndo", "private_merchant", "UndoToken", "BillInfoModel", "syncedAt").any { it in raw })
        val restored = PlanSnapshots.restoreWrites(JSONObject(raw).toString())
        assertEquals(setOf(1), restored.selected)
        assertTrue(restored.states.getValue(0).done)
        assertFalse(restored.states.getValue(0).canUndo)
        assertFalse(writer.undo(restored.plan, 0).undone)
        assertTrue(rows().isEmpty())
        val reopened = PlanSnapshots.restoreWrites(saveWrites(restored.plan, restored.selected, restored.states))
        val changed = mutableListOf<Int>()
        val result = writer.execute(reopened.plan, setOf(0, 1)) { index, _ -> changed.add(index) }
        assertEquals(listOf(1), changed)
        assertTrue(result.getValue(1).done)
        assertEquals(time, rows().single().time)
        assertEquals("餐饮 - 午餐", rows().single().cateName)
        val readOnly = PlanSnapshots.restoreWrites(saveWrites(reopened.plan, setOf(0, 1), result))
        assertTrue(readOnly.selected.isEmpty())
        assertTrue(readOnly.states.values.none { it.canUndo })
        writer.execute(readOnly.plan, setOf(0, 1))
        assertEquals(1, rows().size)
    }

    @Test fun allSelectedInitialValuesAreCheckedBeforeTheFirstWrite() = runBlocking<Unit> {
        val id = bill()
        val saved = saveWrites(writes(add, delete(id)), setOf(0, 1))
        val restored = PlanSnapshots.restoreWrites(saved)
        val dao = db.billInfoDao()
        val old = requireNotNull(dao.queryId(id))
        // 预览只到分钟。相同显示时间也要比较实际毫秒值。
        dao.update(old.copy(time = old.time + 1))
        val changes = mutableMapOf<Int, LedgerWriteStatus>()
        writer.execute(restored.plan, restored.selected) { index, status -> changes[index] = status }
        val failure = changes.getValue(1)
        assertFalse(failure.done || failure.retryable)
        assertTrue("变动" in failure.message)
        assertEquals(id, rows().single().id)
        assertTrue(writer.execute(restored.plan, setOf(0)).getValue(0).done)
        assertEquals(2, rows().size)
    }

    @Test fun aChangedOperationCannotUseAnUnchangedInitialBillToAuthorizeADifferentEdit() = runBlocking<Unit> {
        val id = bill()
        val patch = obj("action" to "update_bill", "id" to id, "remark" to "已确认")
        val raw = JSONObject(saveWrites(writes(patch), setOf(0)))
        raw.getJSONArray("items").getJSONObject(0).getJSONObject("operation")
            .getJSONObject("args").put("remark", "未确认")
        val restored = PlanSnapshots.restoreWrites(raw.toString())
        val status = writer.execute(restored.plan, restored.selected).getValue(0)
        assertFalse(status.retryable || status.done)
        assertEquals("示例支出", rows().single().remark)
    }

    @Test fun changedLedgerOrRedactedParametersCannotRun() = runBlocking<Unit> {
        val local = PlanSnapshots.restoreWrites(saveWrites(writes(add), setOf(0)))
        FakeYiMuMcpServer().use { server ->
            adapter = YiMuMcpLedgerAdapter(server.config())
            val failed = writer.execute(local.plan, local.selected).getValue(0)
            assertFalse(failed.retryable || failed.done)
            assertTrue("切换" in failed.message)
            assertTrue(server.methods.isEmpty())
        }
        adapter = LocalLedgerMcpAdapter()
        val input = add.deepCopy().apply { addProperty("remark", "备注 $secret") }
        val status = LedgerWriteStatus("https://example.invalid/?token=sample-private", retryable = true)
        val raw = saveWrites(writes(input), setOf(0), mapOf(0 to status))
        assertFalse(secret in raw || "sample-private" in raw || "canUndo" in raw)
        val redacted = PlanSnapshots.restoreWrites(raw)
        assertEquals(setOf(0), redacted.selected)
        val rejected = writer.execute(redacted.plan, redacted.selected).getValue(0)
        assertFalse(rejected.done || rejected.retryable)
        assertTrue("脱敏" in rejected.message)
        assertTrue(rows().isEmpty())
    }

    @Test fun yimuReadsOnlyOnConfirmationAndRejectsChangedRowsWithoutRepeatingSuccessfulWrites() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            adapter = YiMuMcpLedgerAdapter(server.config())
            var amount = 30.0
            server.respond = { name, args ->
                if (name == "query_bills") obj("bills" to listOf(obj(
                    "bill_id" to args["ids"].asJsonArray.single(), "time" to "2026-01-03 11:33",
                    "type" to "expense", "amount" to amount, "category" to "午餐",
                ))).toString() else null
            }
            val update = obj("action" to "update_bill", "args" to obj("id" to 45, "remark" to "新备注"))
            val plan = writes(add, delete(44), update)
            val first = writer.execute(plan, setOf(0))
            assertTrue(first.getValue(0).canUndo)
            val raw = saveWrites(plan, setOf(0, 1), first)
            assertFalse(FakeYiMuMcpServer.SECRET in raw || "L1" in raw || "writeLogId" in raw)
            server.calls.clear()
            val restored = PlanSnapshots.restoreWrites(raw)
            assertTrue(server.calls.isEmpty())
            amount = 32.0
            val failed = writer.execute(restored.plan, setOf(0, 1)).getValue(1)
            assertFalse(failed.done || failed.retryable)
            assertEquals(listOf("query_bills"), server.calls.map { it.first })
            amount = 30.0
            val next = writer.execute(restored.plan, setOf(0, 1, 2))
            assertTrue(next.getValue(2).done)
            assertEquals(listOf("query_bills", "query_bills", "query_bills", "update_bill"), server.calls.map { it.first })
            assertEquals("新备注", server.last("update_bill")["remark"].asString)
        }
    }

    @Test fun temporaryReadFailureRemainsRetryableAcrossSessionsWithoutSendingAWrite() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            adapter = YiMuMcpLedgerAdapter(server.config())
            server.respond = { name, _ ->
                if (name == "query_bills") """{"bills":[{"bill_id":21,"time":"2026-01-01 09:00","type":"expense","amount":5}]}"""
                else null
            }
            val draft = writes(delete(21))
            val restored = PlanSnapshots.restoreWrites(saveWrites(draft, setOf(0)))
            val online = server.server.dispatcher
            server.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(503)
            }
            val first = writer.execute(restored.plan, restored.selected)
            assertTrue(first.getValue(0).retryable)
            assertEquals(0, server.count.get())
            val retry = PlanSnapshots.restoreWrites(saveWrites(restored.plan, restored.selected, first))
            server.server.dispatcher = online
            assertTrue(writer.execute(retry.plan, retry.selected).getValue(0).done)
            assertEquals(1, server.calls.count { it.first == "delete_bill" })
        }
    }

    @Test fun splitUriBatchRestoresOnlyTheRemainingItem() = runBlocking<Unit> {
        var launches = 0
        adapter = UriLedgerMcpAdapter(QianJiAdapter(), LedgerSyncOptions()) { launches++; true }
        val bill = add.deepCopy().apply { remove("action") }
        val plan = writes(obj("action" to "add_bills", "bills" to listOf(
            bill, bill.deepCopy().apply { addProperty("amount", 21) })))
        val first = writer.execute(plan, setOf(0))
        val restored = PlanSnapshots.restoreWrites(saveWrites(plan, setOf(1), first))
        assertEquals(1, launches)
        assertTrue(writer.execute(restored.plan, setOf(0, 1)).getValue(1).done)
        assertEquals(2, launches)
        assertEquals(listOf(10.0, 21.0), rows().map { it.money }.sorted())
    }
}
