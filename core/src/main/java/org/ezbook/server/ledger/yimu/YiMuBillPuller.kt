package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.analysis.DuplicateDetector
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.mcp.invalidResponse
import org.ezbook.server.log.ServerLog
import org.ezbook.server.tools.localDate
import org.ezbook.server.tools.roundAmount
import org.ezbook.server.tools.runCatchingExceptCancel
import java.util.concurrent.TimeUnit

private const val OVERLAP_MS = 5 * 60_000L

/** 仅策略 A 的已执行部分退款改变一木原单金额。策略 B 另记收入。 */
internal suspend fun ExternalBillModel.appliedReduction(endpointChangedAt: Long = 0L): Double =
    if (refundedAmount > 0) Db.get().refundMatchDao().adjustments(remoteId, endpointChangedAt).sumOf { it.refundAmount }.roundAmount()
    else 0.0

/** 余额计算始终使用原始总额。一木的金额已经扣除了策略 A 的部分冲减。 */
internal suspend fun ExternalBillModel.mergeRemote(
    old: ExternalBillModel?, queryStarted: Long = Long.MAX_VALUE, endpointChangedAt: Long = 0L,
): ExternalBillModel? {
    val refunds = Db.get().refundMatchDao().activeForTargets(listOf(remoteId), endpointChangedAt)
    return mergeSnapshot(old, queryStarted, endpointChangedAt, refunds)
}

/** 单笔与月度批量读共享还原逻辑。refunds 已按远端 ID、端点和有效状态过滤。 */
internal fun ExternalBillModel.mergeSnapshot(
    old: ExternalBillModel?, queryStarted: Long, endpointChangedAt: Long, refunds: List<RefundMatchModel>,
): ExternalBillModel? {
    if (old == null || !old.belongsToEndpoint(endpointChangedAt)) {
        // 完成退款后意外丢失了镜像。只有新返回的净额、累计已退额能相互印证才恢复。
        val applied = refunds.filter { it.status == "applied" }
        val latest = applied.maxByOrNull { it.updatedAt } ?: return this
        if (applied.any { it.matchType == "full" }) return null
        val gross = (money + applied.filter { it.strategy == ADJUST_ORIGIN }.sumOf { it.refundAmount }).roundAmount()
        val cumulative = (refundedAmount + applied.sumOf { it.refundAmount }).roundAmount()
        val balance = listOf(refundedAmount, cumulative).firstOrNull { latest.matchesBalance(gross, it) }
            ?: return null
        return copy(money = gross, refundedAmount = balance).withFingerprint()
    }
    // 查询与写回可以并发。跨过写入或删除的旧快照，以及未完成的冲减，不能覆盖原始总额。
    if (refunds.any { it.status != "applied" || it.updatedAt >= queryStarted }) return old
    val adjusted = if (old.refundedAmount > 0) refunds.filter {
        it.strategy == ADJUST_ORIGIN && it.matchType == "partial"
    }.sumOf { it.refundAmount }.roundAmount() else 0.0
    // 已排除跨写入的旧查询。远端手工上调、下调净额时均以最新净额还原原额。
    val gross = if (adjusted > 0) (money + adjusted).roundAmount() else money
    // 真实一木在 false/空值/本位币时省略字段，故以远端 query_bills 最新值为准。
    return copy(
        id = old.id, origin = old.origin, reviewState = old.reviewState, suggestedPatchJson = old.suggestedPatchJson,
        money = gross, refundedAmount = maxOf(old.refundedAmount, refundedAmount),
    ).withFingerprint()
}

/** 被动回读不靠接收时间或衍生指纹刷新整行。端点切换后同号账单仍须重新入库。 */
internal fun ExternalBillModel.changesMirror(previous: ExternalBillModel?, endpointChangedAt: Long): Boolean =
    previous == null || !previous.belongsToEndpoint(endpointChangedAt) ||
        copy(syncedAt = previous.syncedAt, fingerprint = previous.fingerprint) != previous

data class PullResult(val newBills: List<ExternalBillModel>, val processed: Int) {
    val pending get() = newBills.count { it.reviewStatus?.awaitingReview == true }
}

class YiMuBillPuller(
    private val client: YiMuMcpClient,
    private val pipeline: YiMuReviewPipeline = YiMuReviewPipeline(client),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private companion object { val pulling = Mutex() }

    suspend fun pullAndReview(days: Int? = null): PullResult = pulling.withLock {
        YiMuSyncBatch.run { pull(days) }
    }

    private suspend fun pull(days: Int?): PullResult {
        require(days == null || days in 1..90)
        val started = System.nanoTime()
        val state = Db.get().ledgerSyncStateDao()
        val end = now()
        val last = state.get()?.lastBillSyncTime ?: 0
        val firstPull = days == null && (last == 0L || last < client.endpointChangedAt)
        val start = if (days == null && !firstPull) minOf(last, end) - OVERLAP_MS
            else end - TimeUnit.DAYS.toMillis((days ?: 7).toLong())
        val queryStarted = System.currentTimeMillis()
        val window = client.queryWindow(BillQuery(
            startDate = localDate(start), endDate = localDate(end), includeExcluded = true,
        ))
        val rows = window.bills
        // 先校验全部页面，缺少时间的行无法判断归属，不能当作窗口外的旧单跳过。
        if (rows.any { it.remoteId.isBlank() || it.time <= 0 || it.type.isBlank() }) invalidResponse()
        val incoming = rows.filter { it.time in start..end }.distinctBy { it.remoteId }
        val incremental = days == null && !firstPull
        val uriMatches = if (incoming.isEmpty()) emptySet() else pipeline.matchUriWrites(incoming, firstPull, incremental)
        // 先保存已消费回执的镜像，再按时间进行可能被中断的分类和融合。
        val ordered = if (uriMatches.isEmpty()) incoming.sortedBy { it.time }
            else incoming.sortedWith(compareBy({ it.remoteId !in uriMatches }, { it.time }))
        val fresh = if (firstPull) {
            // 不把接入前的存量当成新单。回看窗口内也要区分已见的旧 ID 与稍后才到的交易。
            for (row in ordered) pipeline.cacheHistory(row, queryStarted, row.time >= end - OVERLAP_MS, uriMatches)
            // 整批镜像落地后再找距存疑单最近的原单，不触发历史回填、AI 或远端写入。
            if (ordered.isNotEmpty()) {
                val pulledIds = ordered.mapTo(mutableSetOf()) { it.remoteId }
                val span = maxOf(duplicateWindow(), DuplicateDetector.SMS_WINDOW)
                val drafts = Db.get().billInfoDao().pendingBetween(start - span, end + span + 1)
                for (local in drafts) {
                    if (local.isUncertain()) runCatchingExceptCancel {
                        reconcileUncertainMirror(local.id, client.endpointChangedAt, pulledIds)
                    }
                }
            }
            emptyList()
        } else {
            val targets = preferredUncertainTargets(ordered, queryStarted, client.endpointChangedAt)
            ordered.mapNotNull { pipeline.process(it, queryStarted, incremental, uriMatches, targets) }
        }
        if (window.complete) state.billsSynced(end)
        val windowDays = TimeUnit.MILLISECONDS.toDays((end - start - 1).coerceAtLeast(0)) + 1
        return PullResult(fresh, incoming.size).also {
            ServerLog.i("YiMu pullAndReview windowDays=$windowDays windowMs=${end - start} fetched=${rows.size} " +
                "new=${fresh.size} pending=${it.pending} ms=${(System.nanoTime() - started) / 1_000_000}")
        }
    }
}
