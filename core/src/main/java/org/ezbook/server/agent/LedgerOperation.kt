/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.BillInput
import org.ezbook.server.ledger.yimu.BillPatch
import org.ezbook.server.ledger.yimu.minute
import org.ezbook.server.ledger.yimu.parseTime
import org.ezbook.server.ledger.yimu.path
import org.ezbook.server.ledger.yimu.tags
import org.ezbook.server.ledger.yimu.withFingerprint
import org.ezbook.server.tools.CategoryPath

internal val ledgerActions = listOf("add_bill", "add_bills", "add_transfer", "update_bill",
    "set_bill_tags", "delete_bill", "undo_write")

/** 解析后不再使用模型给出的 JSON。预览、确认和写请求共用同一份有类型的操作。 */
sealed class LedgerOperation private constructor(val action: String, val ids: List<String> = emptyList()) {
    internal class Add(val bills: List<BillInput>, batch: Boolean) : LedgerOperation(if (batch) "add_bills" else "add_bill")
    internal class Transfer(val from: String, val to: String, val amount: Double, val fee: Double, val time: Long, val remark: String) :
        LedgerOperation("add_transfer")
    internal class Update(id: String, val patch: BillPatch) : LedgerOperation("update_bill", listOf(id))
    internal class Tags(ids: List<String>, val add: List<String>, val remove: List<String>, val create: Boolean) :
        LedgerOperation("set_bill_tags", ids)
    internal class Delete(id: String) : LedgerOperation("delete_bill", listOf(id))
    internal class Undo(val logId: String) : LedgerOperation("undo_write")

    internal fun edited(old: ExternalBillModel): ExternalBillModel = when (this) {
        is Update -> with(patch) {
            if (old.type !in directions || (type ?: old.type) == "income" && !subCategory.isNullOrEmpty()) invalid("type")
            old.copy(type = type ?: old.type, money = amount ?: old.money, time = time ?: old.time,
                category = category ?: old.category, subCategory = subCategory ?: if (category != null) "" else old.subCategory,
                account = account ?: old.account, bookName = book ?: old.bookName, remark = remark ?: old.remark,
                isExcluded = excluded ?: old.isExcluded, isReimburse = reimburse ?: old.isReimburse,
                tagsJson = tags?.let { json.toJson(it) } ?: old.tagsJson)
        }
        is Tags -> old.copy(tagsJson = json.toJson((old.tags() + add).distinct() - remove.toSet()))
        else -> invalid("action")
    }.withFingerprint()
}

private fun JsonObject.text(name: String) = string(name)?.trim()?.also {
    if (it.length > 500 || it.any(Char::isISOControl)) invalid(name)
}
private fun JsonObject.required(name: String) = text(name)?.takeIf(String::isNotEmpty) ?: invalid(name)
private fun JsonObject.decimal(name: String, positive: Boolean = true): Double? = get(name)?.let {
    if (!it.isJsonPrimitive || !it.asJsonPrimitive.isNumber) invalid(name)
    it.asString.toDoubleOrNull()?.takeIf { n -> n.isFinite() && (n > 0 || !positive && n == 0.0) } ?: invalid(name)
}
private fun JsonElement.idText(): String {
    if (!isJsonPrimitive || asJsonPrimitive.isBoolean) invalid("id")
    return asString.trim().takeIf { ledgerId.matches(it) && it.any(Char::isLetterOrDigit) } ?: invalid("id")
}
private fun JsonObject.id() = get("id")?.idText() ?: invalid("id")
private fun JsonObject.array(name: String, max: Int = 50) = get(name)?.let {
    if (!it.isJsonArray || it.asJsonArray.size() > max) invalid(name)
    it.asJsonArray
}
private fun JsonObject.tags(name: String) = array(name)?.map {
    if (!it.isJsonPrimitive || !it.asJsonPrimitive.isString) invalid(name)
    it.asString.trim().takeIf { s -> s.length in 1..100 && ',' !in s && !s.any(Char::isISOControl) } ?: invalid(name)
}?.distinct()

private fun JsonObject.timeMillis() = get("time")?.let {
    if (!it.isJsonPrimitive) invalid("time")
    parseTime(it.asString)?.takeIf { time -> time in 1L..253402300799999L } ?: invalid("time")
}
private fun JsonObject.patch(): BillPatch {
    val type = text("type")?.also { if (it !in directions) invalid("type") }
    val path = text("category")?.ifBlank { null }?.let {
        // 部分更新可省略方向。此时只认显式分隔符，保留收入名中的普通连字符。
        if (type == null && " - " !in it) it to "" else CategoryPath.split(it, type == "income")
    }
    val parent = path?.first
    if (parent?.isEmpty() == true || type != null && parent == null) invalid("category")
    val child = text("sub_category") ?: path?.second
    if (type == "income" && !child.isNullOrEmpty()) invalid("sub_category")
    if (has("create_tags") && !has("tags")) invalid("tags")
    return BillPatch(type, decimal("amount"), timeMillis(), parent, child,
        text("account")?.ifBlank { null }, text("book")?.ifBlank { null },
        text("remark"), flag("is_excluded"), flag("is_reimburse"), tags("tags"), flag("create_tags"))
}
private val billFields = arrayOf("type", "amount", "time", "category", "sub_category", "account", "book",
    "remark", "tags", "is_excluded")
private fun JsonObject.input(): BillInput {
    fields(*billFields)
    val p = patch()
    return BillInput(p.type ?: invalid("type"), p.amount ?: invalid("amount"), p.time ?: System.currentTimeMillis(),
        p.category ?: invalid("category"), p.subCategory.orEmpty(), p.account.orEmpty(), p.book.orEmpty(),
        p.remark.orEmpty(), p.tags.orEmpty(), p.excluded ?: false)
}

internal fun JsonObject.operations(): List<LedgerOperation> {
    fields("summary", "operations")
    val ops = array("operations", 20)?.takeIf { it.size() > 0 } ?: invalid("operations")
    val seen = mutableSetOf<String>()
    return ops.map { element ->
        if (!element.isJsonObject) invalid("operations")
        val op = element.asJsonObject
        val action = op.required("action")
        val args = if (op.has("args")) {
            op.fields("action", "args")
            op["args"].takeIf { it.isJsonObject }?.asJsonObject ?: invalid("args")
        } else op.deepCopy().apply { remove("action") }
        val command = with(args) {
            when (action) {
                "add_bill" -> LedgerOperation.Add(listOf(input()), false)
                "add_bills" -> {
                    fields("bills")
                    val bills = array("bills")?.takeIf { it.size() > 0 } ?: invalid("bills")
                    LedgerOperation.Add(bills.map { if (it.isJsonObject) it.asJsonObject.input() else invalid("bills") }, true)
                }
                "add_transfer" -> {
                    fields("from_account", "to_account", "amount", "fee", "time", "remark")
                    val from = required("from_account")
                    val to = required("to_account")
                    if (from == to) invalid("to_account")
                    LedgerOperation.Transfer(from, to, decimal("amount") ?: invalid("amount"),
                        decimal("fee", false) ?: 0.0, timeMillis() ?: System.currentTimeMillis(), text("remark").orEmpty())
                }
                "update_bill" -> {
                    fields("id", *billFields, "create_tags", "is_reimburse")
                    if (size() < 2) invalid("update_bill")
                    LedgerOperation.Update(id(), patch().also { if (it == BillPatch()) invalid("update_bill") })
                }
                "set_bill_tags" -> {
                    fields("ids", "add", "remove", "create_tags")
                    val ids = array("ids", 100)?.map { it.idText() }?.takeIf { it.isNotEmpty() } ?: invalid("ids")
                    val add = tags("add").orEmpty()
                    val remove = tags("remove").orEmpty()
                    if (add.isEmpty() && remove.isEmpty() || add.any { it in remove }) invalid("tags")
                    LedgerOperation.Tags(ids, add, remove, flag("create_tags") ?: true)
                }
                "delete_bill" -> { fields("id"); LedgerOperation.Delete(id()) }
                "undo_write" -> { fields("id"); LedgerOperation.Undo(id()) }
                else -> throw RuleValidationError("action", ledgerActions)
            }
        }
        if (command.ids.any { !seen.add("bill:$it") } ||
            command is LedgerOperation.Undo && !seen.add("log:${command.logId}")) invalid("duplicate_target")
        command
    }
}

private fun ExternalBillModel.fieldsForPreview() = linkedMapOf(
    "类型" to when (type) { "income" -> "收入"; "expense" -> "支出"; "transfer" -> "转账"; "repayment" -> "还款"; else -> type },
    "金额" to "$currency$money", "时间" to minute(time), "账本" to bookName,
    "分类" to path(), "账户" to account, "转入" to toAccount, "手续费" to fee.takeIf { it != 0.0 }?.toString().orEmpty(),
    "备注" to remark, "标签" to tags().joinToString("、"), "地点" to location,
    "不计收支" to if (isExcluded) "是" else "", "不计预算" to if (isNotBudget) "是" else "",
    "报销" to if (isReimburse) "是" else "",
)
private fun ExternalBillModel.describe() = fieldsForPreview().filterValues { it.isNotBlank() }
    .entries.joinToString(" · ") { "${it.key} ${it.value}" }

internal fun LedgerOperation.preview(before: List<ExternalBillModel>, log: String): String = when (this) {
    is LedgerOperation.Add -> bills.joinToString("\n") { b ->
        ExternalBillModel(type = b.type, money = b.amount, time = b.time, category = b.category,
            subCategory = b.subCategory, account = b.account, bookName = b.book, remark = b.remark,
            tagsJson = json.toJson(b.tags), isExcluded = b.excluded).describe()
    }
    is LedgerOperation.Transfer -> "$from → $to · 金额 $amount · 手续费 $fee · ${minute(time)} $remark"
    is LedgerOperation.Undo -> "写入记录 #$logId · ${log.ifBlank { "未获取到摘要，请核实记录编号" }}"
    is LedgerOperation.Delete -> before.single().let { "#${it.remoteId} · ${it.describe()}" }
    else -> before.joinToString("\n") { row ->
        val old = row.fieldsForPreview()
        val edits = edited(row).fieldsForPreview().filter { (key, next) -> old[key] != next }
        val changes = edits.entries.joinToString("\n") { (key, next) ->
            "$key  ${old[key].orEmpty().ifEmpty { "空" }} → ${next.ifEmpty { "空" }}"
        }
        "#${row.remoteId} · ${row.describe()}\n${changes.ifEmpty { "无变化" }}"
    }
}

/** 用已确认的精确时间和拆分后的单项重建工具参数。省略的时间不能在下次打开时变成“现在”。 */
internal fun LedgerOperation.sessionInput(): JsonObject {
    fun BillInput.fields() = obj(
        "type" to type, "amount" to amount, "time" to time, "category" to category,
        "sub_category" to subCategory, "account" to account, "book" to book, "remark" to remark,
        "tags" to tags, "is_excluded" to excluded,
    )
    val args = when (this) {
        is LedgerOperation.Add -> if (action == "add_bill") bills.single().fields()
            else obj("bills" to bills.map { it.fields() })
        is LedgerOperation.Transfer -> obj("from_account" to from, "to_account" to to,
            "amount" to amount, "time" to time, "fee" to fee, "remark" to remark)
        is LedgerOperation.Update -> with(patch) {
            obj("id" to ids.single(), "type" to type, "amount" to amount, "time" to time,
                "category" to category, "sub_category" to subCategory, "account" to account,
                "book" to book, "remark" to remark, "is_excluded" to excluded,
                "is_reimburse" to reimburse, "tags" to tags, "create_tags" to createTags)
        }
        is LedgerOperation.Tags -> obj("ids" to ids, "add" to add, "remove" to remove, "create_tags" to create)
        is LedgerOperation.Delete -> obj("id" to ids.single())
        is LedgerOperation.Undo -> obj("id" to logId)
    }
    return obj("action" to action, "args" to args)
}
