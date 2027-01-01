package org.ezbook.server.ledger.yimu

import org.ezbook.server.analysis.CategoryTrace
import org.ezbook.server.analysis.BillMerger
import org.ezbook.server.analysis.DedupCandidate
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
import org.ezbook.server.tools.minute
import org.ezbook.server.tools.localDate

internal fun ExternalBillModel.duplicateLocalId() = reviewPayload().localBillId?.takeIf { it > 0 }

internal fun ExternalBillModel.reviewSourceId() = reviewPayload().appDataId

internal suspend fun pendingDuplicate(localId: Long, endpointChangedAt: Long) = Db.get().externalBillDao().pending().any {
    it.belongsToEndpoint(endpointChangedAt) && it.reviewStatus == ReviewState.DUPLICATE && it.duplicateLocalId() == localId
}

internal suspend fun duplicateWindow() = SettingUtils.autoGroupTimeThreshold().coerceAtLeast(0) * 1000L

// 信用卡还款在另一个渠道可能记为转账。两者均要求核对两侧账户，不能与普通收支配对。
internal fun String.isAccountTransfer() = this == "transfer" || this == "repayment"
internal fun String.sameYiMuDirection(other: String) =
    this == other || isAccountTransfer() && other.isAccountTransfer()

// 一木的账本与卡尾号冲突交给融合策略裁决。
internal fun DedupCandidate.inPaymentWindow(other: DedupCandidate, span: Long) =
    time > 0 && other.time > 0 && abs(time - other.time) <= span &&
        DuplicateDetector.sameAmountAndCurrency(this, other)

// 一木省略本位币，空币种不能拿去匹配同额的外币交易。
private fun DedupCandidate.matchesYiMu(other: DedupCandidate, span: Long) =
    direction.sameYiMuDirection(other.direction) && inPaymentWindow(other, span)

// 保留单可能只剩远端关联而没有镜像，删掉另一笔之前仍须确认它匹配展示的本地单。
internal suspend fun ExternalBillModel.matchesLinkedBill(local: BillInfoModel): Boolean {
    val base = SettingUtils.baseCurrency()
    val expected = local.toDedupCandidate(base) ?: return false
    val span = DuplicateDetector.matchWindow(duplicateWindow(), local)
    return toDedupCandidate(base)?.matchesYiMu(expected, span) == true
}

// 延长的短信时间窗用于跨渠道互补。远端已有同渠道来源时，沿用本地的同笔交易判断，
// 不能仅凭卡号和金额相同把独立的下一笔消费也标为已同步。
internal fun List<BillContext>.acceptsSource(bill: BillInfoModel, base: String, span: Long) = none { (_, prior) ->
    prior.id != bill.id && DuplicateDetector.sharesSource(prior, bill) &&
        !DuplicateDetector.isDuplicate(prior, bill, base, span)
}

// 候选筛选与持锁落库都检查本地归属。已有一木关联可以接收不同渠道的补充来源。
internal suspend fun List<BillContext>.acceptsDraft(
    parent: BillInfoModel, sources: List<BillInfoModel>, endpointChangedAt: Long,
): Boolean {
    val db = Db.get()
    if (db.mcpWriteAuditDao().activeForBill(parent.id).isNotEmpty() ||
        pendingDuplicate(parent.id, endpointChangedAt)) return false
    val base = SettingUtils.baseCurrency()
    val window = duplicateWindow()
    for (source in sources) {
        if (source.id != parent.id && source.groupId != parent.id) continue
        if (source.isChild() && db.refundMatchDao().hasActiveLink(source.id, "")) return false
        if (!acceptsSource(source, base, DuplicateDetector.matchWindow(window, source))) return false
    }
    return true
}

/** 同一次拉取中有多笔同额交易时，先为存疑单保留最近的合格目标，避免时间升序抢占。
 * 只预选，不写库。正式融合仍在账单锁内重新校验全部来源与退款状态。
 */
internal suspend fun preferredUncertainTargets(
    rows: List<ExternalBillModel>, queryStarted: Long, endpointChangedAt: Long,
): Map<Long, String> {
    if (rows.size < 2) return emptyMap()
    val db = Db.get()
    val span = duplicateWindow()
    val window = maxOf(span, DuplicateDetector.SMS_WINDOW)
    val drafts = db.billInfoDao().pendingBetween(rows.minOf { it.time } - window, rows.maxOf { it.time } + window + 1)
        .filter { it.isUncertain() && !BillMerger.isUserLocked(it) }
    if (drafts.isEmpty()) return emptyMap()

    val base = SettingUtils.baseCurrency()
    val competing = mutableSetOf<ExternalBillModel>()
    for (draft in drafts) {
        val local = draft.toDedupCandidate(base) ?: continue
        val limit = DuplicateDetector.matchWindow(span, draft)
        val matches = rows.filter { row ->
            if (abs(row.time - draft.time) > limit) return@filter false
            val remote = row.toDedupCandidate(base) ?: return@filter false
            DuplicateDetector.isPotentialDuplicate(local, remote, limit)
        }
        if (matches.size > 1) competing.addAll(matches)
    }
    val nearest = mutableMapOf<Long, Pair<Long, String>>()
    for (row in competing) {
        if (YiMuBillLocks.isRemoteLocked(row.remoteId) || YiMuSyncBatch.stale(row.remoteId)) continue
        val old = db.externalBillDao().find(row.source, row.remoteId)
        val merged = row.mergeRemote(old, queryStarted, endpointChangedAt) ?: continue
        if (merged.reviewStatus == ReviewState.DUPLICATE) continue
        val local = findDuplicateLocal(merged, endpointChangedAt = endpointChangedAt, uncertainOnly = true) ?: continue
        val gap = abs(merged.time - local.time)
        if (gap < (nearest[local.id]?.first ?: Long.MAX_VALUE)) nearest[local.id] = gap to row.remoteId
    }
    return nearest.mapValues { it.value.second }
}

internal suspend fun findDuplicateLocal(
    remote: ExternalBillModel, linked: Set<Long> = emptySet(), endpointChangedAt: Long = 0L,
    uncertainOnly: Boolean = false, uncertainTargets: Map<Long, String> = emptyMap(),
): BillInfoModel? {
    val base = SettingUtils.baseCurrency()
    val candidate = remote.toDedupCandidate(base) ?: return null
    val span = duplicateWindow()
    val search = maxOf(span, DuplicateDetector.SMS_WINDOW)
    val db = Db.get()
    val bills = db.billInfoDao().getBillsByTimeRange(remote.time - search, remote.time + search)
    if (uncertainOnly && bills.none { it.isUncertain() }) return null
    val sources = if (linked.isEmpty() && !uncertainOnly) emptyList()
        else db.mcpWriteAuditDao().contexts(listOf(remote.remoteId), endpointChangedAt)
    // 已有关联能确定交易身份。方向发生变化时优先核对这对，避免再认领一笔同额反向交易。
    if (!uncertainOnly && remote.reviewStatus?.closed != true) {
        for ((_, prior) in sources) {
            val known = prior.toDedupCandidate(base) ?: continue
            if (!known.direction.sameYiMuDirection(candidate.direction)) return prior
        }
    }
    val ignored = remote.reviewPayload().ignoredLocalBillId
    var conflict: BillInfoModel? = null
    for (bill in bills.sortedBy { abs(it.time - remote.time) }) {
        if (uncertainOnly && !bill.isUncertain()) continue
        if (bill.id == ignored || bill.id in linked || (bill.type == BillType.IncomeRefund && bill.extendData.isNotBlank())) continue
        val local = bill.toDedupCandidate(base) ?: continue
        val limit = DuplicateDetector.matchWindow(span, bill)
        if (bill.isUncertain()) {
            val preferred = uncertainTargets[bill.id]
            if (preferred != null && preferred != remote.remoteId) continue
            if (BillMerger.isUserLocked(bill) || !DuplicateDetector.isPotentialDuplicate(local, candidate, limit) ||
                db.refundMatchDao().hasActiveLink(bill.id, remote.remoteId, endpointChangedAt)
            ) continue
            val group = sourcesFor(bill, sources)
            val policy = YiMuFusionPolicy(remote, group, YiMuMergeLevel.OFF, SettingUtils.bookName())
            if (policy.isCandidate(base, span) && sources.acceptsDraft(bill, group, endpointChangedAt)) return bill
            // 不确定的单据不能成为下面的疑重兜底。
            continue
        }
        if (!candidate.matchesYiMu(local, limit) || !sources.acceptsSource(bill, base, limit)) continue
        if (endpointChangedAt > 0 && db.mcpWriteAuditDao().activeForBill(bill.id).let { links ->
                links.isNotEmpty() && links.none { it.createdAt > endpointChangedAt }
            }) continue
        if (bill.type != BillType.IncomeRefund && DuplicateDetector.samePayment(candidate, local)) return bill
        if (conflict == null) conflict = bill
    }
    return conflict
}

/** 迟到的存疑单只认领当前端点同一时间窗内的真实一木镜像，最近的有效原单优先。 */
internal suspend fun reconcileUncertainMirror(
    localId: Long, endpointChangedAt: Long, pulledIds: Set<String>? = null,
): Boolean = YiMuSyncBatch.run {
    val db = Db.get()
    val bill = db.billInfoDao().queryId(localId) ?: return@run false
    if (!bill.isUncertain() || bill.isChild() || BillMerger.isUserLocked(bill) || bill.time <= 0 ||
        endpointChangedAt < YiMuEndpoint.lastChange()) return@run false
    val base = SettingUtils.baseCurrency()
    val local = bill.toDedupCandidate(base) ?: return@run false
    val limit = DuplicateDetector.matchWindow(duplicateWindow(), bill)
    val rows = db.externalBillDao().ledgerRange(bill.time - limit, bill.time + limit)
    for (row in rows.sortedBy { abs(it.time - bill.time) }) {
        if (pulledIds != null && row.remoteId !in pulledIds) continue
        if (!row.belongsToEndpoint(endpointChangedAt) || row.remoteId.isBlank() ||
            row.reviewStatus == ReviewState.DUPLICATE || YiMuSyncBatch.stale(row.remoteId)) continue
        val remote = row.toDedupCandidate(base) ?: continue
        if (!DuplicateDetector.isPotentialDuplicate(local, remote, limit)) continue
        if (confirmFromMirror(row, bill, endpointChangedAt).linked) return@run true
    }
    false
}

internal suspend fun confirmFromMirror(row: ExternalBillModel, local: BillInfoModel, endpointChangedAt: Long) =
    reconcilePair(null, row, local, "mirror", YiMuMergeLevel.OFF.value, allowWrite = false,
        endpointChangedAt = endpointChangedAt)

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
    val span = DuplicateDetector.matchWindow(duplicateWindow(), source ?: bill)
    val start = bill.time - span
    val end = bill.time + span
    val started = System.currentTimeMillis()
    // 查询失败或窗口不完整不能证明远端没有该单，也不能用旧镜像认领本地父单。
    val live = client.queryAllBills(
        BillQuery(startDate = localDate(start), endDate = localDate(end), includeExcluded = true),
        requireComplete = true,
    )
    if (isCurrent?.invoke() == false) changedBill()
    // 只对时间窗内的同向候选恢复退款前原额，不能把退款后的净额当成另一笔消费。
    val candidates = live
        .filter { it.time in start..end && it.type.sameYiMuDirection(local.direction) && it.remoteId.isNotBlank() }
        .sortedBy { abs(it.time - bill.time) }
    var matched: ExternalBillModel? = null
    for (item in candidates) {
        val old = dao.find(item.source, item.remoteId)?.takeIf { it.belongsToEndpoint(config.endpointChangedAt) }
        val row = item.mergeRemote(old, started, config.endpointChangedAt)
        if (row == null) {
            val raw = item.toDedupCandidate(base) ?: continue
            if (raw.matchesYiMu(local, span)) changedBill()
            continue
        }
        val remote = row.toDedupCandidate(base) ?: continue
        if (!remote.matchesYiMu(local, span)) continue
        if (!db.mcpWriteAuditDao().contexts(listOf(row.remoteId), config.endpointChangedAt).acceptsSource(source ?: bill, base, span)) continue
        if (DuplicateDetector.samePayment(remote, local)) {
            matched = row
            break
        }
        if (matched == null) matched = row
    }
    val row = matched ?: return null
    if (YiMuSyncBatch.stale(row.remoteId) || db.mcpWriteAuditDao().activeForBill(bill.id, config.endpointChangedAt).isNotEmpty()) changedBill()
    if (row.reviewStatus == ReviewState.DUPLICATE) {
        if (row.duplicateLocalId() == bill.id) return duplicateResult()
        throw McpException(McpException.Kind.TOOL, "一木账单已有其他待复核项，请先在账单缓冲区处理")
    }
    if (source == null || source.groupId != -1L || source != db.billInfoDao().queryId(bill.id)) changedBill()
    val saved = reconcilePair(client, row, source, "pre_insert", config.mergeLevel,
        allowWrite = config.silentWrite, mode = config.reviewMode).row
    return if (saved.reviewStatus == ReviewState.DUPLICATE) duplicateResult()
        else LedgerSyncResult(true, LedgerChannel.MCP, saved.remoteId)
}

internal suspend fun saveDuplicate(
    remote: ExternalBillModel, bill: BillInfoModel, origin: String, trace: CategoryTrace? = null,
): ExternalBillModel {
    val base = SettingUtils.baseCurrency()
    val local = requireNotNull(bill.toDedupCandidate(base))
    val recommended = DuplicateDetector.recommendSide(requireNotNull(remote.toDedupCandidate(base)), local)
    val patch = ExternalReviewPayload(
        localBillId = bill.id, matchingSource = origin, recommended = recommended,
        originalLocal = bill.localSnapshot(), time = minute(bill.time), amount = local.baseAmount,
        fields = ReviewFields(
            type = bill.type.name, category = bill.cateName, book = bill.bookName,
            account = bill.accountNameFrom.ifBlank { bill.accountNameTo },
        ),
        tags = bill.getTagList(), toAccount = bill.accountNameTo,
        remark = bill.remark, shopName = bill.shopName, shopItem = bill.shopItem,
    )
    return saveReview(remote, ReviewState.DUPLICATE, patch, trace)
}

/** 只能由调用者的 Room 事务调用。远端来源与本地识别来源分别保留，防止覆盖。 */
internal suspend fun reviewSource(row: ExternalBillModel, state: ReviewState): Long {
    val db = Db.get()
    // 复核升级到疑重、自动合并或用户确认时，沿用首次采集的一木原文。
    val prior = row.reviewSourceId()?.let { db.dataDao().byId(it) }?.takeIf { it.app == "com.wangc.bill" }
    val source = prior ?: AppDataModel().apply {
        app = "com.wangc.bill"
        type = DataType.DATA
        time = row.time
        data = args("remoteId" to row.remoteId, "type" to row.type, "money" to row.money,
            "book" to row.bookName, "category" to row.category, "subCategory" to row.subCategory,
            "account" to row.account, "toAccount" to row.toAccount, "remark" to row.remark, "tags" to row.tags(),
            "location" to row.location, "time" to row.time, "currency" to row.currency).toString()
        match = true
    }
    source.rule = if (state == ReviewState.DUPLICATE) "一木·疑似重复" else "一木·分类复核"
    if (prior == null) return db.dataDao().insert(source)
    db.dataDao().update(source)
    return prior.id
}

internal suspend fun saveReview(
    row: ExternalBillModel, state: ReviewState, patch: ExternalReviewPayload, decision: CategoryTrace? = null,
): ExternalBillModel {
    val sourceId = reviewSource(row, state)
    val payload = when (state) {
        ReviewState.PENDING -> patch.copy(baseline = row.reviewFields())
        ReviewState.DUPLICATE -> {
            // 更新原单和标签可能分两次成功，保留首次复核时的原始账单。
            val trace = row.reviewTrace() ?: CategoryTrace(originalCategory = row.path(), result = row.path())
            patch.copy(categoryTrace = decision ?: trace, originalRemote = row.remoteSnapshot(trace, sourceId))
        }
        else -> patch
    }
    val review = row.copy(origin = ExternalBillOrigin.EXTERNAL_AUTO.value, reviewState = state.value,
        suggestedPatchJson = payload.copy(appDataId = sourceId).encode())
    return review.copy(id = Db.get().externalBillDao().upsert(review))
}

internal suspend fun notifyReview(row: ExternalBillModel) {
    if (row.reviewStatus?.awaitingReview == true) {
        runCatchingExceptCancel { YiMuReviewPipeline.onPending?.invoke(row) }
    }
}
