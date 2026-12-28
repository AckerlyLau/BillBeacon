package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpHttpClient

abstract class YiMuWrites internal constructor(
    private val transport: McpHttpClient,
    private val isCurrent: (suspend () -> Boolean)?,
    private val filter: ReceiptIdFilter?,
) {
    private companion object {
        private val receiptFormat = Regex("[A-Za-z0-9_.-]{1,128}")
        private val textFields = listOf("remark", "account", "from_account", "to_account",
            "book", "category", "sub_category")
    }

    suspend fun addBill(bill: BillInput, localBillId: Long = 0) =
        write("add_bill", bill.params(), localBillId)

    suspend fun addBills(bills: List<BillInput>, localBillId: Long = 0): WriteResult {
        require(bills.size in 1..50)
        return write("add_bills", args("bills" to bills.map { it.params() }, "create_tags" to true), localBillId)
    }

    @Suppress("UNUSED_PARAMETER") // 保留调用签名，协议不支持账本、还款和预算标志。
    suspend fun addTransfer(
        fromAccount: String, toAccount: String, amount: Double, fee: Double, time: Long, remark: String,
        localBillId: Long = 0, bookName: String = "", repayment: Boolean = false, notBudget: Boolean = false,
    ) = write("add_transfer", args(
        "from_account" to fromAccount, "to_account" to toAccount, "amount" to amount, "fee" to fee,
        "time" to minute(time), "remark" to remark,
    ), localBillId)

    suspend fun updateBill(id: String, patch: BillPatch, localBillId: Long = 0) =
        updateBill(id, patch, localBillId, null)

    internal suspend fun updateBill(
        id: String, patch: BillPatch, localBillId: Long, mirror: ExternalBillModel?,
    ): WriteResult {
        val params = with(patch) {
            args(
                "id" to mcpId(id), "type" to type, "amount" to amount, "time" to time?.let(::minute),
                "category" to category, "sub_category" to subCategory, "account" to account, "book" to book,
                "remark" to remark,
                "tags" to tags?.cleanTags(), "create_tags" to createTags,
            )
        }
        require(id.isNotBlank() && params.keySet().any { it != "id" && it != "create_tags" })
        // 通用补丁可携带本地标记。一木没有写这些标记，不能让调用方的预览覆盖镜像。
        val saved = if (mirror != null && (patch.excluded != null || patch.reimburse != null)) {
            Db.get().externalBillDao().find("yimu_mcp", id)?.let { old ->
                mirror.copy(isExcluded = old.isExcluded, isReimburse = old.isReimburse)
            }
        } else mirror
        return write("update_bill", params, localBillId, mirror = saved)
    }

    suspend fun setBillTags(
        ids: List<String>, add: List<String> = emptyList(), remove: List<String> = emptyList(),
        createTags: Boolean = true, localBillId: Long = 0,
    ) = setBillTags(ids, add, remove, createTags, localBillId, null)

    internal suspend fun setBillTags(
        ids: List<String>, add: List<String>, remove: List<String>, createTags: Boolean,
        localBillId: Long, mirror: ExternalBillModel?,
    ): WriteResult {
        require(ids.size in 1..100 && ids.none(String::isBlank))
        val additions = add.cleanTags()
        val removals = remove.cleanTags()
        require(additions.isNotEmpty() || removals.isNotEmpty())
        return write("set_bill_tags", args(
            "ids" to ids.map(::mcpId), "add" to additions, "remove" to removals, "create_tags" to createTags,
        ), localBillId, mirror = mirror)
    }

    suspend fun deleteBill(id: String, localBillId: Long = 0): WriteResult {
        require(id.isNotBlank())
        return write("delete_bill", args("id" to mcpId(id)), localBillId)
    }

    suspend fun undoWrite(writeLogId: String): WriteResult {
        require(trustedId(writeLogId, emptyList()))
        return write("undo_write", args("id" to mcpId(writeLogId)), 0)
    }

    /** 关联和撤销只接受可信编号，排除服务端回显的凭据与账单正文。 */
    internal fun trustedId(value: String, inputs: List<JsonElement>): Boolean {
        if (!receiptFormat.matches(value) || value.none(Char::isLetterOrDigit) ||
            value.lowercase() in setOf("null", "undefined", "true", "false", "nan", "infinity") ||
            value.contains("authorization", true) ||
            value.contains("bearer", true) || transport.redact(value) != value || filter?.echoesText(value) == true) {
            return false
        }
        return inputs.none { bill ->
            textFields.any { ReceiptIdFilter.echoes(value, bill.str(it)) } ||
                listOf("tags", "add", "remove").any { key ->
                    bill.field(key)?.takeIf { it.isJsonArray }?.asJsonArray
                        ?.any { it.isJsonPrimitive && ReceiptIdFilter.echoes(value, it.asString) } == true
                }
        }
    }

    private fun ExternalBillModel.withReportedDetails(result: JsonElement?): ExternalBillModel {
        if (result?.isJsonObject != true) return this
        val details = result.bill()
        return copy(
            isExcluded = details.isExcluded, isNotBudget = details.isNotBudget, isReimburse = details.isReimburse,
            location = transport.redact(details.location), refundedAmount = details.refundedAmount,
            currency = transport.redact(details.currency),
        )
    }

    private suspend fun write(
        action: String, params: JsonObject, localBillId: Long, mirror: ExternalBillModel? = null,
    ): WriteResult {
        val proof = YiMuWriteTarget(params, action)
        val data = transport.callChecked(action, params, beforeSend = {
            if (isCurrent?.invoke() == false) {
                throw McpException(McpException.Kind.TOOL, "账单已变更，请刷新后重试")
            }
            currentCoroutineContext().ensureActive()
        }, verifyTarget = proof::check)
        // 只有上层持有撤销前快照。这里不删除或改写任何本地记录。
        if (action == "undo_write") {
            return WriteResult(proof.remoteIds.filter { trustedId(it, emptyList()) })
        }
        val inputs = when (action) {
            "add_bills" -> params.items("bills")
            "add_bill", "add_transfer" -> listOf(params)
            else -> emptyList()
        }
        val ids = proof.remoteIds
        if (inputs.isNotEmpty() && (ids.size != inputs.size || ids.any { !trustedId(it, inputs) })) {
            throw McpException(McpException.Kind.PROTOCOL, "一木未返回有效账单编号，请确认后重试")
        }

        // 只在收到确认后短事务写镜像和关联。更新退款原单和打标签不建立退款单到原消费的关联。
        val db = Db.get()
        withContext(NonCancellable) {
            db.withTransaction {
                val dao = db.externalBillDao()
                if (mirror != null) dao.upsert(mirror)
                for ((index, id) in ids.withIndex()) {
                    val input = inputs.getOrNull(index)
                    if (input != null) {
                        // 以实际发送的参数创建镜像。只读信息仅能来自一木返回的对应账单。
                        val result = if (action == "add_bills") {
                            data.field("bills", "results")?.takeIf { it.isJsonArray }?.asJsonArray?.elementAtOrNull(index)
                        } else data
                        val confirmed = result?.field("after", "bill") ?: result
                        val row = input.bill().withReportedDetails(confirmed)
                        val transfer = action == "add_transfer"
                        val type = if (!transfer) row.type else if (confirmed?.str("type") == "repayment") "repayment" else "transfer"
                        val book = if (transfer) transport.redact(confirmed?.str("book", "book_name").orEmpty()) else row.bookName
                        dao.upsert(row.copy(remoteId = id, origin = "self_written", type = type, bookName = book).withFingerprint())
                        linkBill(localBillId, id, action)
                    } else if (action == "delete_bill") {
                        removeRemote(id)
                    }
                    YiMuSyncBatch.mirrorChanged(id)
                }
            }
        }
        val receipt = proof.writeLogId.takeIf { trustedId(it, inputs.ifEmpty { listOf(params) }) }
        return WriteResult(ids, receipt.orEmpty())
    }
}

/** 兼容旧表结构，只记录真实的本地与远端账单关联。调用方在短事务内执行。 */
internal suspend fun linkBill(localId: Long, remoteId: String, action: String = "add_bill") {
    if (localId <= 0 || remoteId.isBlank()) return
    val dao = Db.get().mcpWriteAuditDao()
    if (dao.activeForBill(localId).any { it.remoteBillId == remoteId }) return
    dao.insert(McpWriteAuditModel(
        localBillId = localId, remoteBillId = remoteId, action = action, createdAt = System.currentTimeMillis(),
    ))
}

internal suspend fun removeRemote(remoteId: String) {
    val db = Db.get()
    db.withTransaction {
        val links = db.mcpWriteAuditDao()
        links.activeForRemote(remoteId).forEach { YiMuSyncBatch.invalidate(it.localBillId) }
        links.deleteForRemote(remoteId)
        db.externalBillDao().delete("yimu_mcp", remoteId)
        YiMuSyncBatch.mirrorChanged(remoteId)
    }
}
