package org.ezbook.server.ledger.yimu

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.ledger.mcp.invalidResponse
import org.ezbook.server.ledger.mcp.jsonBool
import org.ezbook.server.ledger.mcp.jsonInt

/** 写入只信任工具主结果和明确的账单字段，不从展示摘要或备注中提取凭据。 */
internal class YiMuWriteTarget(
    private val params: JsonObject,
    private val action: String,
) {
    companion object {
        fun verifier(params: JsonObject, action: String = "update_bill"): (JsonObject) -> Unit =
            { YiMuWriteTarget(params, action).check(it) }

        private val billKeys = setOf("billid", "remoteid", "remotebillid", "targetbillid", "targetid", "updatedid", "deletedid")
        private val lists = billKeys.mapTo(mutableSetOf("ids")) { it + "s" }
    }

    private fun strings(key: String) = params[key]?.asJsonArray?.map { it.asString }.orEmpty()
    // undo_write.id 是写入日志号，不能拿它核对账单或当作远端账单号返回。
    val targets = when {
        action == "undo_write" -> emptySet()
        params.has("id") -> setOf(params.str("id"))
        else -> strings("ids").toSet()
    }
    private val count = if (action == "add_bills") params.items("bills").size else targets.size.coerceAtLeast(1)
    private val operation = when (action) {
        "delete_bill" -> "deleted"
        "update_bill", "set_bill_tags" -> "updated"
        "undo_write" -> "undone"
        else -> "added"
    }
    var remoteIds = targets.toList()
        private set
    var writeLogId = ""
        private set

    fun check(root: JsonObject) {
        val parts = McpJsonRpc.envelopes(root)
        val groups = parts.flatMap { listOfNotNull(it["results"], it["data"], it["bills"]) }
            .filter { it.isJsonArray }.map { it.asJsonArray }
        val rows = groups.flatten().filter { it.isJsonObject }.flatMap { McpJsonRpc.envelopes(it.asJsonObject) }
        // 先核对目标，避免把针对别的账单的 NOT_FOUND 用来解除当前关联。
        if (targets.isNotEmpty()) for (obj in parts + rows) {
            obj.billId()?.let { if (it !in targets) mismatch() }
            for (ids in obj.idLists()) if (ids.size != targets.size || ids.toSet() != targets) mismatch()
            if (action == "set_bill_tags" || params.has("tags")) checkTags(obj.field("after"))
        }
        val confirmed = checkOutcome(root, parts, rows)
        // 没有唯一的可撤销日志号时，只确认原写入，不提供撤销凭证。
        val receipts = parts.flatMap { obj ->
            listOfNotNull(obj["write_log_id"], obj["writeLogId"]).filterNot { it.isJsonNull }
        }.map { if (it.isJsonPrimitive && !it.asJsonPrimitive.isBoolean) it.asString.trim() else "" }.distinct()
        if (action == "undo_write") {
            checkUndo(parts + rows, receipts, confirmed)
            return
        }
        writeLogId = receipts.singleOrNull().orEmpty()
        if (operation != "added") return

        val ids = parts.flatMap { it.idLists() }.toMutableList()
        for (group in groups) {
            val values = group.mapNotNull { row ->
                if (!row.isJsonObject) return@mapNotNull row.id()
                val nested = row.field("data")?.takeIf { it.isJsonObject }
                row.asJsonObject.billId() ?: nested?.asJsonObject?.billId() ?: row.field("id")?.id()
            }
            if (values.isNotEmpty()) ids.add(values)
        }
        for (part in parts) part.billId()?.let { ids.add(listOf(it)) }
        if (ids.isEmpty() && count == 1) {
            parts.lastOrNull { it.has("id") && !it.has("jsonrpc") }?.field("id")?.let { ids.add(listOf(it.id())) }
        }
        remoteIds = ids.firstOrNull() ?: unclear()
        if (ids.any { it != remoteIds } || remoteIds.size != count || remoteIds.distinct().size != count ||
            remoteIds.any(String::isBlank)) unclear()
    }

    private fun checkUndo(parts: List<JsonObject>, receipts: List<String>, confirmed: Boolean) {
        val logId = params.str("id")
        val undone = parts.mapNotNull { it.agreedId("undone_write_log_id", "undoneWriteLogId") }
        if (undone.ifEmpty { receipts }.any { it != logId }) mismatch()
        if (undone.isEmpty() && !confirmed) unclear()
        // 撤销的 id、target_id、after.id 可能属于日志。仅用明确标为账单的字段回读。
        remoteIds = parts.flatMap { obj ->
            val id = obj.agreedId("bill_id", "billId", "remote_bill_id", "remoteBillId")
            val ids = obj.field("bill_ids", "billIds", "remote_bill_ids", "remoteBillIds")
            listOfNotNull(id) + ids?.items().orEmpty().map { it.id() }
        }.distinct()
    }

    private fun checkOutcome(root: JsonObject, parts: List<JsonObject>, rows: List<JsonObject>): Boolean {
        val all = parts + rows
        var rejected = all.any(McpJsonRpc::isRejected)
        var success = false
        for ((index, obj) in all.withIndex()) {
            val expected = if (index < parts.size) count else 1
            val status = obj.str("status").lowercase()
            if (status in setOf("pending", "unconfirmed", "processing") || jsonInt(obj["code"]) == -32603) invalidResponse()
            if (status in McpJsonRpc.completed) success = true
            for ((name, value) in obj.entrySet()) {
                val key = McpJsonRpc.fieldKey(name)
                when (key) {
                    "pending", "unconfirmed", "needsreview" -> if (jsonBool(value) != false) invalidResponse()
                    "failedcount", "failurecount", "errorcount" -> if (jsonInt(value) != 0) invalidResponse()
                    "success", "ok", "committed", "applied", operation, operation + "count", "successcount" -> {
                        val n = jsonInt(value)
                        val counted = key.endsWith("count") || key == operation && n != null
                        val ok = if (counted) confirmedCount(n, expected) else jsonBool(value) ?: invalidResponse()
                        if (ok) success = true else rejected = true
                    }
                }
            }
        }
        val receipt = all.any { it.str("write_log_id", "writeLogId").isNotBlank() }
        if (!rejected) {
            // 标准 JSON-RPC 的空 result 也表示定向操作成功；明确的未知状态仍不可当成功。
            if (operation != "added" && !success && !receipt && parts.any { it.has("status") }) unclear()
            return success
        }
        McpJsonRpc.toolFailure(root, writing = true, parts = all, conflict = success || receipt, targets = targets)
    }

    // 批量操作按实际笔数确认。
    private fun confirmedCount(n: Int?, expected: Int): Boolean = when {
        n == expected -> true
        n == 0 -> false
        else -> invalidResponse()
    }

    private fun checkTags(after: JsonElement?) {
        if (after?.field("tags") == null) return
        val actual = after.bill().tagNames()
        if (params.has("tags") && actual.toSet() != strings("tags").cleanTags().toSet()) mismatch()
        if (!actual.containsAll(strings("add").cleanTags()) || strings("remove").cleanTags().any { it in actual }) mismatch()
    }

    private fun JsonObject.billId(): String? {
        val ids = entrySet().filter { McpJsonRpc.fieldKey(it.key) in billKeys && !it.value.isJsonNull }
            .map { it.value.id() }.toMutableSet()
        for (name in listOf("after", "bill")) {
            field(name)?.field("bill_id", "billId", "remote_id", "remoteId", "id")?.let { ids.add(it.id()) }
        }
        if (ids.size > 1) mismatch()
        return ids.singleOrNull()
    }

    private fun JsonObject.idLists() = entrySet().filter { McpJsonRpc.fieldKey(it.key) in lists }.map {
        if (!it.value.isJsonArray) unclear()
        it.value.asJsonArray.map { value -> value.id() }
    }

    private fun JsonElement.id() = takeIf { it.isJsonPrimitive && !it.asJsonPrimitive.isBoolean }?.asString?.trim() ?: unclear()
    private fun mismatch(): Nothing {
        val failure = McpException.ToolFailure.TARGET_MISMATCH
        throw McpException(McpException.Kind.TOOL, failure.message, toolFailure = failure)
    }
    private fun unclear(): Nothing = throw McpException(McpException.Kind.PROTOCOL, "一木未返回有效写入结果，请确认后重试")
}
