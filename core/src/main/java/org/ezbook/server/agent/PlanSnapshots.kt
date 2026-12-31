/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.CancellationException
import org.ezbook.server.db.Db
import org.ezbook.server.ledger.yimu.fingerprint

data class RestoredRule(
    val plan: RuleChangePlan, val selected: Set<Int>, val applied: AppliedChanges?,
    val undone: Boolean, val expired: Boolean, val appliedSummary: String,
)

data class RestoredWrites(
    val plan: LedgerWritePlan, val selected: Set<Int>, val states: Map<Int, LedgerWriteStatus>,
)

/** 会话只保存展示字段、结构化指令和比对指纹。执行对象、原始记录和撤销凭据均不进会话。 */
object PlanSnapshots {
    fun encodeRule(
        plan: RuleChangePlan, selected: Set<Int>, applied: AppliedChanges?, undone: Boolean, clean: (String) -> String,
    ): String {
        val changes = plan.changes.map { change ->
            val icon = change.categoryIcon ?: return@map change
            change.copy(categoryIcon = icon.copy(before = IconTask.CATEGORY.publicValue(icon.before)))
        }
        val card = obj(
            "version" to 1, "summary" to plan.summary, "changes" to changes, "selected" to selected,
            "auditId" to applied?.auditId, "appliedAt" to applied?.appliedAt, "undone" to undone,
            "appliedSummary" to applied?.let { plan.appliedSummary(selected) },
        ).cleaned(clean).asJsonObject
        if (applied == null && plan.mutations.isNotEmpty()) {
            val operations = JsonArray().apply {
                plan.mutations.forEach { add(JsonParser.parseString(it.input)) }
            }
            val safe = operations.cleaned(clean)
            // 脱敏占位符不能变成可执行的匹配条件。再次保存过期卡也不能使其复活。
            if (operations == safe && card.string("summary") == plan.summary) {
                card.add("operations", safe)
                card.addProperty("original", plan.original())
            }
        }
        return card.toString()
    }

    suspend fun restoreRule(raw: String): RestoredRule = restoreRule(raw, RuleChangeValidator())

    internal suspend fun restoreRule(raw: String, validator: RuleChangeValidator): RestoredRule {
        val card = card(raw)
        val summary = card.string("summary") ?: invalid("snapshot")
        // PlannedChange 仅包含确认卡的展示数据，不从会话还原 Mutation 或 RuleRow。
        val changes = json.fromJson(card["changes"], Array<PlannedChange>::class.java).toList()
        val selected = card.selection(changes.map { it.id })
        val display = RuleChangePlan(summary, changes, emptyList(), emptyList())
        val appliedSummary = card.string("appliedSummary").orEmpty()
        val undone = card.flag("undone") == true
        val expired = RestoredRule(display, selected, null, undone, true, appliedSummary)
        val auditId = card.integer("auditId")
        if (auditId != null) {
            val audit = Db.get().ruleChangeAuditDao().get(auditId) ?: return expired
            // 恢复备份后同号审计可能属于另一批操作。撤销状态则以当前数据库为准。
            if (audit.appliedAt != card.integer("appliedAt")) return expired
            val applied = AppliedChanges(auditId, emptyList(), audit.appliedAt)
            return RestoredRule(display, selected, applied, audit.undone, false, appliedSummary)
        }
        if (undone || !card.has("operations")) return expired
        val fresh = try {
            val inputs = card.getAsJsonArray("operations").map { it.asJsonObject }
            validator.propose(summary, inputs)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return expired
        }
        if (fresh.original() != card.string("original")) return expired
        return RestoredRule(fresh, selected, null, false, false, "")
    }

    // 完整比对旧值，包括未展示的脚本和图标。新值用编译结果，避免 JSONObject 将 10.0 写成 10 后误报。
    // 识别规则重新生成的函数名和时间会变，改用不含这些字段的结构化表单。
    private fun RuleChangePlan.original() = fingerprint(
        summary, mutations.map { it.type }, mutations.map { it.before },
        mutations.map { if (it.type.table == RuleTable.DATA_RULE) it.input else it.after },
    )

    fun encodeWrites(
        plan: LedgerWritePlan, selected: Set<Int>, states: Map<Int, LedgerWriteStatus>, clean: (String) -> String,
    ): String {
        val items = JsonArray()
        val writeStates = JsonArray()
        for (item in plan.items) {
            val status = plan.status[item.id] ?: states[item.id]
            val row = obj("id" to item.id, "action" to item.action, "detail" to item.detail).cleaned(clean).asJsonObject
            if (status == null || status.retryable && !status.done && !status.undone) {
                val saved = item.saved ?: item.preview?.save(plan.target)
                if (saved != null) {
                    val input = saved.input.cleaned(clean)
                    if (input == saved.input) {
                        row.add("operation", input)
                        row.addProperty("original", saved.original)
                    }
                }
            }
            items.add(row)
            if (status != null) writeStates.add(obj(
                "id" to item.id, "message" to clean(status.message), "done" to status.done,
                "undone" to status.undone, "retryable" to status.retryable,
            ))
        }
        return obj(
            "version" to 1, "summary" to clean(plan.summary), "ledgerName" to clean(plan.ledgerName),
            "target" to clean(plan.target), "items" to items, "selected" to selected, "writeStates" to writeStates,
        ).toString()
    }

    /** 恢复列表时不打开账本或发起网络请求。只有再次确认才会从已验证输入重建 WritePreview。 */
    fun restoreWrites(raw: String): RestoredWrites {
        val card = card(raw)
        val items = card.getAsJsonArray("items").map { element ->
            val row = element.asJsonObject
            val saved = row.string("original")?.let { SavedWrite(row.getAsJsonObject("operation"), it) }
            LedgerWriteItem(row.id(), row.string("action") ?: invalid("snapshot"),
                row.string("detail") ?: invalid("snapshot"), null, saved)
        }
        val plan = LedgerWritePlan(card.string("summary") ?: invalid("snapshot"),
            card.string("ledgerName") ?: invalid("snapshot"), items, card.string("target") ?: invalid("snapshot"))
        for (element in card.getAsJsonArray("writeStates")) {
            val row = element.asJsonObject
            val undone = row.flag("undone") == true
            val done = row.flag("done") == true || undone
            plan.status[row.id()] = LedgerWriteStatus(row.string("message").orEmpty(), done = done,
                undone = undone, retryable = !done && row.flag("retryable") == true)
        }
        val selected = card.selection(items.map { it.id }).filterTo(linkedSetOf()) { plan.status[it]?.retryable != false }
        return RestoredWrites(plan, selected, plan.status.toMap())
    }

    private fun card(raw: String): JsonObject {
        val card = JsonParser.parseString(raw).asJsonObject
        if (card.integer("version") != 1L) invalid("snapshot")
        return card
    }

    private fun JsonObject.id() = integer("id")?.toInt() ?: invalid("snapshot")

    private fun JsonObject.selection(ids: List<Int>): Set<Int> {
        if (ids.isEmpty() || ids.distinct().size != ids.size) invalid("snapshot")
        return getAsJsonArray("selected").map { it.asInt }.intersect(ids.toSet())
    }

    private fun JsonElement.cleaned(clean: (String) -> String): JsonElement = when {
        isJsonArray -> JsonArray().apply { for (value in this@cleaned.asJsonArray) add(value.cleaned(clean)) }
        isJsonObject -> JsonObject().apply {
            for ((key, value) in this@cleaned.asJsonObject.entrySet()) add(key, value.cleaned(clean))
        }
        isJsonPrimitive && asJsonPrimitive.isString -> JsonPrimitive(clean(asString))
        else -> this
    }
}
