package org.ezbook.server.ledger.yimu

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.analysis.DuplicateDetector
import org.ezbook.server.analysis.toDedupCandidate
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.Db
import org.ezbook.server.db.dao.BillContext
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.runCatchingExceptCancel
import kotlin.math.abs

internal fun ExternalBillModel.duplicateLocalId(): Long? = runCatching {
    JsonParser.parseString(suggestedPatchJson).asJsonObject["localBillId"].asLong.takeIf { it > 0 }
}.getOrNull()

internal fun ExternalBillModel.reviewSourceId(): Long? = runCatching {
    JsonParser.parseString(suggestedPatchJson).asJsonObject["appDataId"]?.asLong
}.getOrNull()

internal suspend fun pendingDuplicate(localId: Long) = Db.get().externalBillDao().pending().any {
    it.reviewState == "duplicate_suspected" && it.duplicateLocalId() == localId
}

private suspend fun window() = SettingUtils.autoGroupTimeThreshold().coerceAtLeast(0) * 1000L

// 延长的短信时间窗用于跨渠道互补。远端已有同渠道来源时，沿用本地的同笔交易判断，
// 不能仅凭卡号和金额相同把独立的下一笔消费也标为已同步。
private fun List<BillContext>.acceptsSource(bill: BillInfoModel, base: String, span: Long) = none { (_, prior) ->
    prior.id != bill.id && DuplicateDetector.sharesSource(prior, bill) &&
        !DuplicateDetector.isDuplicate(prior, bill, base, span)
}

internal suspend fun findDuplicateLocal(remote: ExternalBillModel, linked: Set<Long> = emptySet()): BillInfoModel? {
    val candidate = remote.toDedupCandidate() ?: return null
    val span = window()
    val base = SettingUtils.baseCurrency()
    val search = maxOf(span, DuplicateDetector.SMS_WINDOW)
    val db = Db.get()
    val sources = if (linked.isEmpty()) emptyList() else db.mcpWriteAuditDao().contexts(listOf(remote.remoteId))
    return db.billInfoDao().getBillsByTimeRange(remote.time - search, remote.time + search)
        .filter { bill ->
            if (bill.id in linked || (bill.type == BillType.IncomeRefund &&
                bill.extendData.isNotBlank())) return@filter false
            val local = bill.toDedupCandidate(base) ?: return@filter false
            val limit = DuplicateDetector.matchWindow(span, bill)
            DuplicateDetector.isPotentialDuplicate(candidate, local, limit) && sources.acceptsSource(bill, base, limit)
        }.minByOrNull { abs(it.time - remote.time) }
}

internal fun duplicateResult() = LedgerSyncResult(
    false, LedgerChannel.MCP, duplicateSuspected = true, reason = "检测到疑似重复账单，请在账单缓冲区复核",
)

/** 与本地 autoGroup 无关。无时间戳时不能拿 Unix 纪元附近的账单作为查重证据。 */
internal suspend fun checkBeforeInsert(
    client: YiMuMcpClient, bill: BillInfoModel, config: YiMuMcpConfig, isCurrent: (suspend () -> Boolean)?,
): LedgerSyncResult? {
    if (bill.time <= 0) return null
    val db = Db.get()
    val dao = db.externalBillDao()
    // 宿主可能为发送而省略资产。查重仍需比对原单卡尾号。
    val source = db.billInfoDao().queryId(bill.id)
    val base = SettingUtils.baseCurrency()
    val local = (source ?: bill).toDedupCandidate(base) ?: return null
    val span = DuplicateDetector.matchWindow(window(), source ?: bill)
    val start = bill.time - span
    val end = bill.time + span
    val started = System.currentTimeMillis()
    val live = runCatchingExceptCancel {
        client.queryAllBills(BillQuery(startDate = localDate(start), endDate = localDate(end), includeExcluded = true))
    }.getOrNull()
    if (isCurrent?.invoke() == false) changedBill()
    // 只对时间窗内的同向候选恢复退款前原额，不能把退款后的净额当成另一笔消费。
    val candidates = (live ?: dao.ledgerRange(start, end))
        .filter { it.time in start..end && it.type == local.direction && it.remoteId.isNotBlank() }
        .sortedBy { abs(it.time - bill.time) }
    var matched: ExternalBillModel? = null
    for (item in candidates) {
        val row = if (live == null) item else item.mergeRemote(dao.find(item.source, item.remoteId), started)
        if (row == null) {
            val raw = item.toDedupCandidate() ?: continue
            if (DuplicateDetector.isPotentialDuplicate(raw, local, span)) changedBill()
            continue
        }
        val remote = row.toDedupCandidate() ?: continue
        if (DuplicateDetector.isPotentialDuplicate(remote, local, span)) {
            if (!db.mcpWriteAuditDao().contexts(listOf(row.remoteId)).acceptsSource(source ?: bill, base, span)) continue
            matched = row
            break
        }
    }
    val row = matched ?: return null
    if (YiMuSyncBatch.stale(row.remoteId) || db.mcpWriteAuditDao().activeForBill(bill.id).isNotEmpty()) changedBill()
    if (row.reviewState == "duplicate_suspected") {
        if (row.duplicateLocalId() == bill.id) return duplicateResult()
        throw McpException(McpException.Kind.TOOL, "一木账单已有其他待复核项，请先在账单缓冲区处理")
    }
    if (source == null || source.groupId != -1L || source != db.billInfoDao().queryId(bill.id)) changedBill()
    val mode = if (config.silentWrite && live != null) config.reviewMode else "suggest"
    val saved = reconcilePair(client, row, source, "pre_insert", mode)
    return if (saved.reviewState == "duplicate_suspected") duplicateResult()
        else LedgerSyncResult(true, LedgerChannel.MCP, saved.remoteId)
}

internal suspend fun saveDuplicate(
    remote: ExternalBillModel, bill: BillInfoModel, origin: String,
): ExternalBillModel {
    val local = requireNotNull(bill.toDedupCandidate(SettingUtils.baseCurrency()))
    val recommended = DuplicateDetector.recommendSide(requireNotNull(remote.toDedupCandidate()), local)
    val patch = args(
        "localBillId" to bill.id, "origin" to origin, "recommended" to recommended,
        "time" to minute(bill.time), "amount" to local.baseAmount, "type" to bill.type.name,
        "category" to bill.cateName, "book" to bill.bookName, "tags" to bill.getTagList(),
        "account" to bill.accountNameFrom.ifBlank { bill.accountNameTo }, "toAccount" to bill.accountNameTo,
        "remark" to bill.remark, "shopName" to bill.shopName, "shopItem" to bill.shopItem,
    )
    return saveReview(remote, "duplicate_suspected", patch)
}

/** 只能由调用者的 Room 事务调用。远端来源与本地识别来源分别保留，防止覆盖。 */
internal suspend fun saveReview(row: ExternalBillModel, state: String, patch: JsonObject): ExternalBillModel {
    val db = Db.get()
    // 哨兵的分类建议随后被写前查重提升为重复复核时，沿用首次采集的一木原文。
    val prior = if (row.reviewState == "pending") row.reviewSourceId()
        ?.let { db.dataDao().byId(it) }?.takeIf { it.app == "com.wangc.bill" } else null
    val source = prior ?: AppDataModel().apply {
        app = "com.wangc.bill"
        type = DataType.DATA
        time = row.time
        data = args("remoteId" to row.remoteId, "type" to row.type, "money" to row.money,
            "book" to row.bookName, "category" to row.category, "subCategory" to row.subCategory,
            "account" to row.account, "remark" to row.remark, "tags" to row.tags()).toString()
        match = true
    }
    source.rule = if (state == "duplicate_suspected") "一木·疑似重复" else "一木·分类复核"
    val sourceId = if (prior != null) {
        db.dataDao().update(source)
        prior.id
    } else db.dataDao().insert(source)
    patch.addProperty("appDataId", sourceId)
    val review = row.copy(origin = "external_auto", reviewState = state, suggestedPatchJson = patch.toString())
    return review.copy(id = db.externalBillDao().upsert(review))
}

internal suspend fun notifyReview(row: ExternalBillModel) {
    if (row.reviewState == "pending" || row.reviewState == "duplicate_suspected") {
        runCatchingExceptCancel { YiMuReviewPipeline.onPending?.invoke(row) }
    }
}
