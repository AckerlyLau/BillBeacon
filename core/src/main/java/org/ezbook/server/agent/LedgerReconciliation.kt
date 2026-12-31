package org.ezbook.server.agent

import androidx.room.withTransaction
import com.google.gson.JsonObject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.ezbook.server.analysis.resolveBookName
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.dao.LedgerLink
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.baseAmountOrNull
import org.ezbook.server.ledger.mcp.invalidResponse
import org.ezbook.server.ledger.yimu.ReviewState
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import org.ezbook.server.ledger.yimu.belongsToEndpoint
import org.ezbook.server.ledger.yimu.links
import org.ezbook.server.ledger.yimu.localRow
import org.ezbook.server.ledger.yimu.minute
import org.ezbook.server.ledger.yimu.originRefunds
import org.ezbook.server.ledger.yimu.path
import org.ezbook.server.ledger.yimu.remoteContexts
import org.ezbook.server.ledger.yimu.reviewStatus
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.roundAmount

private data class Snapshot(
    val local: List<BillInfoModel>,
    val links: Set<LedgerLink>,
    val contexts: Map<String, BillInfoModel>,
    val reviews: Map<String, ExternalBillModel>,
    val adjusted: Map<String, Double>,
    val fullyRefunded: Set<String>,
)

internal suspend fun AppDatabase.defaultLedgerBook(): String {
    val books = bookNameDao().load().mapTo(linkedSetOf()) { it.name }
    return resolveBookName(DefaultData.DEFAULT_BOOK_NAME, books, SettingUtils.bookName())
}

private suspend fun AppDatabase.snapshot(window: Window, online: List<ExternalBillModel>?, endpointChangedAt: Long): Snapshot =
    withTransaction {
        val book = window.period.book
        val defaultBook = if (book == null) null else defaultLedgerBook()
        val local = billInfoDao().getBillsByTimeRange(window.start, window.end)
            .filter { book == null || it.bookName == book ||
                book == defaultBook && it.bookName == DefaultData.DEFAULT_BOOK_NAME }
        val links = links(local, online.orEmpty(), endpointChangedAt)
        // 查询期间若发生过改写或删除，本轮便不能断言远端缺单。
        if (online != null && (online.any { YiMuSyncBatch.stale(it.remoteId) } ||
                local.any { YiMuSyncBatch.detached(it.id) } || links.any { YiMuSyncBatch.stale(it.remoteBillId) })
        ) invalidResponse()
        val ids = online.orEmpty().map { it.remoteId }.chunked(400)
        val contexts = remoteContexts(online.orEmpty(), endpointChangedAt)
        val mirrors = if (online == null) externalBillDao().range(window.start, window.end)
            .filter { it.source == YIMU && (book == null || it.bookName == book) }
        else ids.flatMap { externalBillDao().findRemote(it) }
        val reviews = mirrors.filter {
            it.belongsToEndpoint(endpointChangedAt) && it.reviewStatus?.awaitingReview == true
        }
            .associateBy { it.remoteId }
        val refunds = if (online == null) emptyMap() else originRefunds(endpointChangedAt)
        Snapshot(local, links, contexts, reviews,
            refunds.mapValues { (_, items) -> items.sumOf { it.refundAmount } },
            refunds.filterValues { items -> items.any { it.matchType == "full" } }.keys)
    }

private fun ExternalBillModel.uncategorized() =
    category.trim() in setOf("", "其他", "其它", "未分类") && subCategory.isBlank()

private fun ExternalBillModel.example(local: BillInfoModel? = null) = obj(
    "time" to minute(time), "amount" to money, "type" to type, "book" to bookName,
    "account" to account, "toAccount" to toAccount, "remark" to remark,
    "category" to path(), "shopName" to local?.shopName, "shopItem" to local?.shopItem,
)

/** 每组仅保留少量样本，计数覆盖完整窗口。取数失败时不生成任何依赖远端缺失的结论。 */
internal suspend fun AppDatabase.reconcile(
    window: Window, returned: List<ExternalBillModel>?, evaluator: DryRunEvaluator, privacy: AgentPrivacy,
    config: YiMuMcpConfig,
): String {
    // 有些服务端返回的范围更宽。只巡检范围内的账单，但已返回的编号仍能证明原单存在。
    val online = returned?.filter(window::includes)
    val snapshot = snapshot(window, online, config.endpointChangedAt)
    val base = SettingUtils.baseCurrency()
    fun BillInfoModel.localExample() = localRow().example(this).also { item ->
        val amount = baseAmountOrNull(base)
        if (amount != null) item.addProperty("amount", amount)
        else {
            item.remove("amount")
            item.addProperty("missingRate", true)
        }
    }
    val byLocal = snapshot.links.groupBy { it.localBillId }
    val linked = snapshot.links.map { it.remoteBillId }.toSet()
    val remote = returned.orEmpty().associateBy { it.remoteId }
    val summary = JsonObject()
    val missingRateCount = snapshot.local.count { it.baseAmountOrNull(base) == null }
    if (missingRateCount > 0) summary.addProperty("missingRateCount", missingRateCount)
    val groups = linkedMapOf<String, List<JsonObject>>()
    var truncated = false
    fun <T> report(name: String, rows: List<T>, describe: (T) -> JsonObject) {
        summary.addProperty(name, rows.size)
        groups[name] = rows.take(10).map(describe)
        if (rows.size > 10) truncated = true
    }
    val unsynced = snapshot.local.filter { it.state != BillState.Synced }
    report("unsyncedLocal", unsynced) { bill ->
        bill.localExample().apply {
            addProperty("state", bill.state.name)
        }
    }
    val reviews = snapshot.reviews
    summary.addProperty("pending", reviews.values.count { it.reviewStatus == ReviewState.PENDING })
    summary.addProperty("duplicate_suspected", reviews.values.count { it.reviewStatus == ReviewState.DUPLICATE })
    report("pendingReviews", reviews.values.toList()) { row ->
        (remote[row.remoteId] ?: row).example().apply { addProperty("reviewState", row.reviewState) }
    }

    var rulesAvailable = false
    if (online == null) {
        val uncategorized = cached(window, config).filter { it.row.uncategorized() && it.row.type in directions }
        report("misclassifiedCandidates", uncategorized) {
            it.row.example(it.context).apply {
                if (it.missingRate) remove("amount")
                addProperty("reason", "uncategorized")
            }
        }
    } else {
        // 仅把有明确目标的已同步父单列为待核对。过期的识别上下文不能把已关联的一木账单变成自记账单。
        val missing = snapshot.local.filter { bill ->
            val targets = byLocal[bill.id].orEmpty()
            bill.state == BillState.Synced && targets.isNotEmpty() &&
                targets.none { it.remoteBillId in remote || it.remoteBillId in snapshot.fullyRefunded }
        }
        report("missingInYiMu", missing) { it.localExample() }
        val drifted = online.mapNotNull { row ->
            val local = snapshot.contexts[row.remoteId] ?: return@mapNotNull null
            // 策略 A 在一木冲减原消费，本地仍为毛额；策略 B 单列退款收入，不参与冲减。
            val amount = local.baseAmountOrNull(base)?.let {
                (it - (snapshot.adjusted[row.remoteId] ?: 0.0)).roundAmount()
            }
            if (amount != null && amount != row.money || local.localRow().path() != row.path())
                Triple(local, row, amount) else null
        }
        report("drifted", drifted) { (local, row, amount) ->
            row.example(local).apply {
                amount?.let { addProperty("localAmount", it) }
                addProperty("localCategory", local.cateName)
            }
        }
        val only = online.filter { it.remoteId !in linked }
        report("yimuOnly", only) { row ->
            row.example().apply { reviews[row.remoteId]?.let { addProperty("reviewState", it.reviewState) } }
        }
        val rows = online.filter { it.type in directions }
        val samples = rows.map { it.sample(snapshot.contexts[it.remoteId] ?: BillInfoModel()) }
        val predictions = try {
            evaluator.predictions(this, samples).also { rulesAvailable = true }
        } catch (_: RuleValidationError) {
            // 旧脚本有语法错误时仍可核对金额、关联和空分类，不把未知结果视为命中。
            emptyList()
        }
        val suspects = rows.indices.filter { i ->
            rows[i].uncategorized() || predictions.getOrNull(i)?.let { it != rows[i].path() } == true
        }
        report("misclassifiedCandidates", suspects) { i ->
            val row = rows[i]
            row.example(snapshot.contexts[row.remoteId]).apply {
                addProperty("currentCategory", row.path())
                addProperty("ruleCategory", predictions.getOrNull(i))
                addProperty("reason", if (row.uncategorized()) "uncategorized" else "rule_mismatch")
            }
        }
    }
    currentCoroutineContext().ensureActive()
    return privacy.result(obj("period" to window.dates(), "book" to window.period.book,
        "source" to if (online != null) YIMU else "local_cache", "degraded" to (online == null),
        "yimuOnline" to (online != null), "rulesEvaluated" to rulesAvailable,
        "summary" to summary, "truncated" to truncated), groups)
}
