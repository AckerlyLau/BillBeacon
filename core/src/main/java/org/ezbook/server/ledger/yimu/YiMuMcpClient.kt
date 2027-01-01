/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import com.google.gson.JsonObject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.tools.CategoryPath
import org.ezbook.server.tools.fingerprint
import org.ezbook.server.tools.minute

class YiMuMcpClient private constructor(
    http: McpHttpClient,
    private val isCurrent: (suspend () -> Boolean)?,
    filter: ReceiptIdFilter? = null,
    internal val endpointChangedAt: Long = 0L,
    private val submissionId: Long = 0L,
) : YiMuRpcClient(http, filter, { YiMuEndpoint.checkCurrent(endpointChangedAt) }) {
    internal val ledgerSource = fingerprint(http.endpoint, endpointChangedAt)
    internal val mirrors = YiMuMirrorUpdater(endpointChangedAt)

    constructor(http: McpHttpClient) : this(http, null)

    /** 复用连接和会话，核对回调只绑定本次同步，不修改共享客户端。 */
    internal fun forSync(isCurrent: (suspend () -> Boolean)?) =
        if (isCurrent == null) this else YiMuMcpClient(http, isCurrent, endpointChangedAt = endpointChangedAt)

    internal fun forSync(isCurrent: (suspend () -> Boolean)?, filter: ReceiptIdFilter) =
        YiMuMcpClient(http, isCurrent, filter, endpointChangedAt)

    /** 仅适配器直接提交已有本地草稿时，允许单独确认旧连接已完成的写入。 */
    internal fun forSubmission(bill: BillInfoModel, options: LedgerSyncOptions) =
        YiMuMcpClient(http, options.isCurrent, options.receiptIdFilter ?: ReceiptIdFilter(bill), endpointChangedAt, bill.id)

    constructor(config: YiMuMcpConfig) : this(
        McpHttpClient(config.endpoint, config.token, config.loopbackOnly), null, endpointChangedAt = config.endpointChangedAt,
    )

    @Volatile
    var capabilities: LedgerCapabilities? = null
        private set

    suspend fun probeCapabilities(persist: Boolean = true): LedgerCapabilities {
        val result = fetchCapabilities()
        capabilities = result
        if (persist) mirrors.saveCapabilities(result)
        return result
    }

    internal suspend fun reviewTarget(id: String): ExternalBillModel {
        reviewTargetOrNull(id)?.let { return it }
        withContext(NonCancellable) {
            YiMuEndpoint.checkCurrent(endpointChangedAt)
            removeRemote(id, endpointChangedAt)
        }
        val missing = McpException.ToolFailure.NOT_FOUND
        throw McpException(McpException.Kind.TOOL, missing.message, toolFailure = missing)
    }

    internal suspend fun correctCategory(row: ExternalBillModel, path: String) {
        val income = row.type == "income"
        val (category, child) = CategoryPath.split(path, income)
        val sub = child.takeUnless { income }
        updateBill(row.remoteId, BillPatch(category = category, subCategory = sub), 0,
            row.copy(category = category, subCategory = sub.orEmpty()).withFingerprint())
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
                "category" to category?.ifBlank { null }, "sub_category" to subCategory,
                "account" to account?.ifBlank { null }, "book" to book?.ifBlank { null },
                "remark" to remark,
                "tags" to tags?.cleanTags(), "create_tags" to createTags,
            )
        }
        require(id.isNotBlank() && params.keySet().any { it != "id" && it != "create_tags" })
        // 通用补丁可携带本地标记。一木没有写这些标记，不能让调用方的预览覆盖镜像。
        val saved = if (mirror != null && (patch.excluded != null || patch.reimburse != null)) {
            mirrors.current(id)?.let { old ->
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

    private suspend fun write(
        action: String, params: JsonObject, localBillId: Long, mirror: ExternalBillModel? = null,
    ): WriteResult {
        val proof = YiMuWriteTarget(params, action)
        // 独立入口（如历史修正）也必须与编辑、复核、删除和退款串行操作同一张单。
        val logId = if (action == "undo_write") params.str("id") else ""
        return YiMuBillLocks.run(localBillId, proof.targets, logId) {
            val confirmed = sendWrite(action, params, proof) {
                if (isCurrent?.invoke() == false) {
                    throw McpException(McpException.Kind.TOOL, "账单已变更，请刷新后重试")
                }
                YiMuEndpoint.checkCurrent(endpointChangedAt)
                currentCoroutineContext().ensureActive()
            }
            mirrors.record(confirmed, localBillId, mirror, submission = submissionId > 0 && submissionId == localBillId)
            confirmed.result
        }
    }
}
