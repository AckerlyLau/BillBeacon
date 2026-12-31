package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.projectAmount
import org.ezbook.server.tools.roundAmount
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.dao.LedgerLink
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.mcp.McpJsonRpc

internal const val ADJUST_ORIGIN = "strategy_a_adjust_origin"

internal fun BillInfoModel.localRow(): ExternalBillModel {
    val (category, child) = if (type == BillType.Income) cateName.trim() to "" else categoryPair()
    return ExternalBillModel(
        type = when (type) {
            BillType.Expend -> "expense"
            BillType.Income -> "income"
            BillType.Transfer -> "transfer"
            BillType.IncomeRefund -> "refund"
            BillType.ExpendRepayment -> "repayment"
            else -> type.name
        },
        time = time, money = money, fee = fee, bookName = bookName, category = category, subCategory = child,
        account = accountNameFrom, toAccount = accountNameTo, remark = remark, tagsJson = McpJsonRpc.gson.toJson(getTagList()),
        isExcluded = hasFlag(BillInfoModel.FLAG_NOT_COUNT),
        isNotBudget = hasFlag(BillInfoModel.FLAG_NOT_BUDGET),
        currency = currencyCode(),
    )
}

internal fun ExternalBillModel.path() = listOf(category, subCategory)
    .map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" - ")

internal fun ExternalBillModel.tags() = runCatching { tagNames() }.getOrDefault(emptyList())

internal data class CachedBill(
    val row: ExternalBillModel, val context: BillInfoModel?, val missingRate: Boolean = false,
    // 仅用于本次离线投影。摘要匹配不能授权编辑远端账单。
    val adjustmentTarget: String = row.remoteId,
) {
    fun matches(query: BillQuery): Boolean = with(row) {
        if (query.type != "all" && type != query.type ||
            query.minAmount?.let { money < it } == true || query.maxAmount?.let { money > it } == true ||
            query.category?.let { it != category && it != subCategory && it != path() } == true ||
            query.account?.let { it != account && it != toAccount } == true ||
            query.tag?.let { it !in tags() } == true
        ) return false
        val needle = query.keyword ?: return true
        return (listOf(remark, location, category, subCategory, path(), bookName, account, toAccount,
            context?.shopName.orEmpty(), context?.shopItem.orEmpty()) + tags()).any { it.contains(needle, true) }
    }
}

/** 批量读取关联，避免逐笔查询。过滤掉 0 号本地 ID，纯远端编辑不生成自动记账关联。 */
internal suspend fun AppDatabase.links(local: List<BillInfoModel>, remote: List<ExternalBillModel>, endpointChangedAt: Long = 0L): Set<LedgerLink> {
    val left = local.map { it.id }.chunked(400)
    val right = remote.map { it.remoteId }.filter { it.isNotBlank() }.distinct().chunked(400)
    return buildSet {
        repeat(maxOf(left.size, right.size)) { i ->
            addAll(mcpWriteAuditDao().ledgerLinks(left.getOrNull(i).orEmpty(), right.getOrNull(i).orEmpty(), endpointChangedAt))
        }
    }
}

internal suspend fun AppDatabase.remoteContexts(rows: List<ExternalBillModel>, endpointChangedAt: Long) =
    rows.map { it.remoteId }.chunked(400)
        .flatMap { mcpWriteAuditDao().contexts(it, endpointChangedAt) }
        .distinctBy { it.remoteBillId }.associate { it.remoteBillId to it.local }

internal suspend fun AppDatabase.originRefunds(endpointChangedAt: Long) =
    refundMatchDao().byStatus("applied").filter {
        it.strategy == ADJUST_ORIGIN && (endpointChangedAt == 0L || it.createdAt > endpointChangedAt)
    }.groupBy { it.targetRemoteId }

/** 双向账本离线投影仅用一木镜像。策略 A 的镜像保留原值供退款校验，展示时还原净额。 */
internal suspend fun AppDatabase.remoteRows(start: Long, end: Long, endpointChangedAt: Long = 0L): List<CachedBill> = withTransaction {
    val adjustments = originRefunds(endpointChangedAt)
    val rows = externalBillDao().ledgerRange(start, end).filter { it.belongsToEndpoint(endpointChangedAt) }
    val contexts = remoteContexts(rows, endpointChangedAt)
    rows.mapNotNull { row ->
        val refunds = adjustments[row.remoteId].orEmpty()
        if (refunds.any { it.matchType == "full" }) return@mapNotNull null
        val net = if (refunds.isEmpty()) row else row.copy(money = (row.money - refunds.sumOf { it.refundAmount }).roundAmount())
        if (net.money <= 0) null else CachedBill(net, contexts[row.remoteId])
    }
}

/** 本地仅补充镜像未覆盖的记录。先去重再按账本和检索条件过滤，避免旧版重新出现。 */
internal suspend fun AppDatabase.offlineRows(start: Long, end: Long, endpointChangedAt: Long = 0L): List<CachedBill> = withTransaction {
    val local = billInfoDao().getBillsByTimeRange(start, end)
    val mirrors = externalBillDao().ledgerRange(start, end).filter { it.belongsToEndpoint(endpointChangedAt) }
    val byId = local.associateBy { it.id }
    val applied = refundMatchDao().byStatus("applied").filter { endpointChangedAt == 0L || it.createdAt > endpointChangedAt }
    val origins = buildMap {
        for (match in applied) match.originDigest?.let { put(match.targetRemoteId, it) }
    }
    val visible = mirrors.mapTo(hashSetOf()) { it.remoteId }
    val missing = origins.keys - visible
    val active = (links(local, mirrors, endpointChangedAt) + missing.chunked(400).flatMap {
        mcpWriteAuditDao().ledgerLinks(emptyList(), it, endpointChangedAt)
    }).filter { it.remoteBillId.isNotBlank() }
    val linked = active.associate { it.remoteBillId to it.localBillId }
    // 一木账单改到窗口外后也不能重复使用本地旧日期。
    val moved = (active.map { it.remoteBillId } + missing).distinct().filterNot { it in visible }.chunked(400)
        .flatMap { externalBillDao().cachedIds(it, endpointChangedAt) }.toSet()
    val covered = active.filter { it.remoteBillId in visible || it.remoteBillId in moved }.map { it.localBillId }.toSet()
    val adjusted = applied.filter { it.strategy == ADJUST_ORIGIN }
    val adjustments = adjusted.groupBy { it.targetRemoteId }
    val replaced = adjusted.mapTo(hashSetOf()) { it.localBillId }
    val receipts = active.associate { it.localBillId to it.remoteBillId }
    val base = SettingUtils.baseCurrency()

    // 先用原消费逐笔抵消无凭证的 URI 副本。全退的镜像也占一个名额；
    // 有明确关联的本地单只认自己的回执，不能占用另一笔同额镜像。
    // 一个目标只占一个位置。历史镜像没有原始摘要时只能按当前完整属性抵消，
    // 不能同时用已打标的新身份和原身份吃掉两笔不同消费。
    val exact = mirrors.filter { it.remoteId !in linked && it.remoteId !in origins }
        .groupingBy { it.identity() }.eachCount().toMutableMap()
    val proven = mutableMapOf<String, ArrayDeque<String>>()
    for ((target, digest) in origins) {
        if (target !in linked) proven.getOrPut(digest) { ArrayDeque() }.addLast(target)
    }
    val gross = mirrors.mapTo(mutableListOf()) { CachedBill(it, byId[linked[it.remoteId]]) }
    for (bill in local) {
        if (bill.id in covered || bill.id in replaced) continue
        val amount = projectAmount(bill.money, bill.currency, base)
        // 与一木实际写入的本位币金额一起换算币种，避免给折算后的副本保留原币标签而重复记账。
        val original = bill.localRow()
        val row = if (amount == null) original else original.copy(money = amount, currency = base)
        val receipt = receipts[bill.id]
        var target = receipt?.takeIf { it in adjustments }
        if (receipt == null && bill.state == BillState.Synced && amount != null) {
            val key = row.identity()
            val copies = exact[key] ?: 0
            if (copies > 0) {
                exact[key] = copies - 1
                continue
            }
            if (proven.isNotEmpty() && row.type == "expense") {
                val origin = proven[row.consumptionDigest()]?.removeFirstOrNull()
                if (origin in visible || origin in moved) continue
                target = origin?.takeIf { it in adjustments }
            }
        }
        // 镜像逐出时，原单回执或完整身份相同的本地行只投影一次，仍属于原消费日期。
        val projected = if (receipt != null && target != null) row.copy(remoteId = target) else row
        gross.add(CachedBill(projected, bill, amount == null, target.orEmpty()))
    }
    // 只在去重后冲减一次。策略 B 已另有收入，不能再扣 refundedAmount。
    val entries = gross.mapNotNull { cached ->
        val refunds = adjustments[cached.adjustmentTarget] ?: return@mapNotNull cached
        if (refunds.any { it.matchType == "full" }) return@mapNotNull null
        if (cached.missingRate) return@mapNotNull cached
        val net = (cached.row.money - refunds.sumOf { it.refundAmount }).roundAmount()
        if (net > 0) cached.copy(row = cached.row.copy(money = net)) else null
    }
    entries.sortedByDescending { it.row.time }
}

private fun ExternalBillModel.identity(): List<Any> {
    // 旧退款记录保存了这组字段的摘要。迁移默认值和本地默认 CNY 必须沿用原序列。
    val original = listOf(time, type, money, fee, bookName, category, subCategory, account, toAccount,
        remark, isExcluded, isReimburse, tags().toSortedSet())
    val code = currency.trim().uppercase().ifEmpty { "CNY" }
    if (!isNotBudget && location.isEmpty() && code == "CNY") return original
    return original + listOf(isNotBudget, location, code)
}

internal fun ExternalBillModel.consumptionDigest() = fingerprint(identity())

// 只有已经执行过的退款才能留下原消费身份。后续分次退款沿用首次摘要，显示时剥离内部元数据。
private const val ORIGIN = "origin-v1:"
internal val RefundMatchModel.originDigest: String?
    get() = reason.takeIf { it.startsWith(ORIGIN) }?.substringBefore('|')?.removePrefix(ORIGIN)
        ?.takeIf { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }

// 原镜像缺失时仅用摘要验证重算的总额和已退额，不保留任何写入回执或账单正文。
private const val BALANCE = "balance-v1:"
internal fun RefundMatchModel.withOrigin(digest: String, gross: Double, refunded: Double) = copy(
    reason = "$ORIGIN$digest|$BALANCE${fingerprint(gross, refunded)}|$reason",
)

internal fun RefundMatchModel.matchesBalance(gross: Double, refunded: Double) =
    selectionReason.startsWith("$BALANCE${fingerprint(gross, refunded)}|")

internal val RefundMatchModel.selectionReason get() = if (originDigest == null) reason else reason.substringAfter('|', "")

/** 只在求和时折算。镜像可能只有原币代码，缺少汇率也要保留明细、检索和去重所需的原值。 */
internal class CacheTotals(rows: List<CachedBill>, base: String) {
    val included: List<ExternalBillModel>
    val missing: Int

    init {
        val relevant = rows.filter { !it.row.isExcluded && it.row.type in setOf("expense", "income", "refund") }
        included = relevant.mapNotNull { cached ->
            if (cached.missingRate) return@mapNotNull null
            val row = cached.row
            val amount = projectAmount(row.money, row.currency, base) ?: return@mapNotNull null
            if (amount == row.money) row else row.copy(money = amount, currency = base)
        }
        missing = relevant.size - included.size
    }

    fun monthly(): Map<String, Double> = buildMap {
        put("income", included.sumOf { if (it.type == "income") it.money else 0.0 }.roundAmount())
        put("expense", included.sumOf { when (it.type) {
            "expense" -> it.money
            "refund" -> -it.money
            else -> 0.0
        } }.roundAmount())
        if (missing > 0) put("missingRateCount", missing.toDouble())
    }
}
