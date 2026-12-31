package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.analysis.CategoryTrace
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.log.ServerLog
import org.ezbook.server.tools.runCatchingExceptCancel

class YiMuReviewPipeline(
    private val client: YiMuMcpClient,
    private val mode: String = "suggest",
    private val mergeLevel: String = "standard",
    private val allowWrite: Boolean = true,
    private val analyze: (suspend (ExternalBillModel) -> ReviewSuggestion)? = null,
) {
    private val endpointChangedAt get() = client.endpointChangedAt

    companion object {
        @Volatile var onPending: ((ExternalBillModel) -> Unit)? = null

        private const val BASELINE = """{"initialHistory":true}"""

        suspend fun ignoreReview(externalBillId: Long) = reviewGate.withLock {
            val db = Db.get()
            db.withTransaction {
                val dao = db.externalBillDao()
                // 旧分类卡打开期间可能新增了冲突。必须由冲突入口核对本地快照、归档关联草稿。
                val row = dao.byId(externalBillId) ?: changedBill()
                if (row.source != "yimu_mcp" || row.reviewState != "pending") changedBill()
                dao.update(row.copy(reviewState = "ignored", suggestedPatchJson = row.reviewData().evidence().toString()))
                YiMuSyncBatch.mirrorChanged(row.remoteId)
            }
        }
    }

    private fun ExternalBillModel.unreviewedHistory() = origin == "history" && reviewState == "none"

    private fun ExternalBillModel.skipReview(incremental: Boolean) =
        reviewState == "duplicate_suspected" || incremental && (reviewState != "none" || suggestedPatchJson == BASELINE)

    /** 与逐笔处理共用已见判断，避免已有归属的账单抢走另一笔新单的 URI 回执。 */
    internal suspend fun matchUriWrites(
        incoming: List<ExternalBillModel>, firstPull: Boolean, incremental: Boolean,
    ): Set<String> = reviewGate.withLock {
        YiMuSelfWrites.consumeBatch(incoming) { remote ->
            if (!remote.belongsToEndpoint(endpointChangedAt) || YiMuSyncBatch.stale(remote.remoteId)) return@consumeBatch false
            val db = Db.get()
            val old = db.externalBillDao().find(remote.source, remote.remoteId)?.takeIf { it.belongsToEndpoint(endpointChangedAt) }
            if (old != null) {
                if (old.origin == "self_written" || old.skipReview(incremental)) return@consumeBatch false
                if (firstPull && !old.unreviewedHistory()) return@consumeBatch false
            }
            db.mcpWriteAuditDao().activeForRemote(remote.remoteId, endpointChangedAt).none { it.action != "link" }
        }
    }

    /** 初次接入只同步镜像。普通账单页也会写 history，不能把单纯浏览当成哨兵已见。 */
    internal suspend fun cacheHistory(
        remote: ExternalBillModel, started: Long, overlapping: Boolean, uriMatches: Set<String>,
    ): Unit = reviewGate.withLock {
        val db = Db.get()
        db.withTransaction<Unit> {
            if (!remote.belongsToEndpoint(endpointChangedAt) || YiMuSyncBatch.stale(remote.remoteId)) return@withTransaction
            val dao = db.externalBillDao()
            val old = dao.find(remote.source, remote.remoteId)?.takeIf { it.belongsToEndpoint(endpointChangedAt) }
            val row = remote.mergeRemote(old, started, endpointChangedAt) ?: return@withTransaction
            dao.upsert(when {
                !row.unreviewedHistory() -> row
                db.mcpWriteAuditDao().activeForRemote(row.remoteId, endpointChangedAt).any { it.action != "link" } ||
                    row.remoteId in uriMatches -> row.copy(origin = "self_written")
                overlapping -> row.copy(suggestedPatchJson = BASELINE)
                else -> row
            })
        }
    }

    /** 同一个远端 ID 的复核只创建一次；已处理的单仍可静默认领迟到的本地来源。 */
    suspend fun process(
        remote: ExternalBillModel, queryStarted: Long = Long.MAX_VALUE, incremental: Boolean = false,
        uriMatches: Set<String>? = null,
    ): ExternalBillModel? {
        require(remote.source == "yimu_mcp" && remote.remoteId.isNotBlank())
        if (!remote.belongsToEndpoint(endpointChangedAt)) return null
        val db = Db.get()
        val dao = db.externalBillDao()
        val (row, before) = reviewGate.withLock {
            if (YiMuSyncBatch.stale(remote.remoteId)) return null
            val old = dao.find(remote.source, remote.remoteId)?.takeIf { it.belongsToEndpoint(endpointChangedAt) }
            val merged = remote.mergeRemote(old, queryStarted, endpointChangedAt) ?: return null
            // 自动增量的五分钟回看只补漏单，不重新分析已见 ID 或认领同金额的新来源。
            if (old?.skipReview(incremental) == true) {
                dao.upsert(merged)
                return null
            }
            // 自动认领不等于本机新增。后续独立的微信/短信父单仍能提供互补信息。
            val links = db.mcpWriteAuditDao().activeForRemote(remote.remoteId, endpointChangedAt)
            // 空集合也代表本批已经分配完毕，只有单条直调才即时消费回执。
            if (links.any { it.action != "link" } || old?.origin == "self_written" ||
                (uriMatches?.contains(remote.remoteId) ?: YiMuSelfWrites.consume(remote))
            ) {
                dao.upsert(merged.copy(origin = "self_written"))
                return null
            }
            val duplicate = findDuplicateLocal(merged, links.mapTo(mutableSetOf()) { it.localBillId }, endpointChangedAt)
            if (duplicate != null) {
                val saved = reconcilePair(client, merged, duplicate, "sentinel", mergeLevel, allowWrite, analyze, mode).row
                return if (old?.reviewState in setOf("applied", "ignored")) null else saved
            }
            if (links.isNotEmpty() || old?.origin == "external_auto" || old?.reviewState in setOf("pending", "ignored", "applied", "reviewed")) {
                dao.upsert(merged)
                return null
            }
            merged.copy(origin = "external_auto") to old
        }

        // 单独分类可能需要 AI。释放查重互斥，完成后再核对分析期间新来的本地来源。
        val suggestion = analyze?.invoke(row) ?: reviewRules(row)
        return reviewGate.withLock {
            if (endpointChangedAt < YiMuEndpoint.lastChange()) return null
            if (YiMuSyncBatch.stale(row.remoteId) || db.mcpWriteAuditDao().wasAdded(row.remoteId, endpointChangedAt)) return null
            val latest = dao.find(row.source, row.remoteId)?.takeIf { it.belongsToEndpoint(endpointChangedAt) }
            // AI 等待期间可能有账单页回读、编辑或删除。比较整份业务内容，不能仅比较退款额。
            if (latest == null && before != null) return null
            if (latest != null) {
                if (!latest.unreviewedHistory()) return null
                val unchanged = latest.copy(syncedAt = 0) == before?.copy(syncedAt = 0)
                val sameRemote = latest.copy(id = row.id, origin = row.origin, syncedAt = row.syncedAt) == row
                if (!unchanged && !sameRemote) return null
            }
            val duplicate = findDuplicateLocal(row, endpointChangedAt = endpointChangedAt)
            if (duplicate != null) return reconcilePair(client, row, duplicate, "sentinel", mergeLevel, allowWrite, analyze, mode).row
            val patch = suggestion.changes(row)
            val state = if (patch.size() == 0) "reviewed" else "pending"
            patch.add("categoryTrace", McpJsonRpc.gson.toJsonTree(suggestion.decision(row)))
            val saved = db.withTransaction { saveReview(row, state, patch) }
            if (allowWrite && suggestion.canApplySingle(mode) && saved.reviewState == "pending" && saved.refundedAmount <= 0 &&
                !db.refundMatchDao().hasActiveLink(0, saved.remoteId, endpointChangedAt)
            ) {
                val current: ExternalBillModel?
                try {
                    runCatchingExceptCancel { applySuggestion(saved.id, null) }.onFailure {
                        ServerLog.w("YiMu auto review failed " + ((it as? McpException)?.diagnostic() ?: "local"))
                    }
                } finally {
                    current = withContext(NonCancellable) { dao.byId(saved.id)?.also { notifyReview(it) } }
                }
                current
            } else saved.also { notifyReview(it) }
        }
    }

    /** 新的子来源只能补全已有匹配。绝不重新提交先前失败的新增，也不改动用户已裁决的账单。 */
    internal suspend fun afterMerge(id: Long) =
        reviewMergedSources(id, mergeLevel, client.takeIf { allowWrite }, analyze, mode, endpointChangedAt)

    suspend fun applyReviewSuggestion(externalBillId: Long, categoryOverride: String? = null) =
        reviewGate.withLock { applySuggestion(externalBillId, categoryOverride) }

    private suspend fun applySuggestion(externalBillId: Long, categoryOverride: String?) {
        val dao = Db.get().externalBillDao()
        val shown = requireNotNull(dao.byId(externalBillId))
        if (!shown.belongsToEndpoint(endpointChangedAt)) changedBill()
        require(shown.reviewState == "pending" && shown.origin == "external_auto" && shown.source == "yimu_mcp")
        YiMuEndpoint.checkCurrent(endpointChangedAt)
        val live = client.reviewTarget(shown.remoteId)
        YiMuEndpoint.checkCurrent(endpointChangedAt)
        var row = live.mergeRemote(shown, endpointChangedAt = endpointChangedAt) ?: changedBill()
        if (row === shown || dao.byId(shown.id) != shown) changedBill()

        val data = shown.reviewData()
        val metadata = data.evidence()
        val baseline = data.getAsJsonObject("baseline") ?: shown.reviewBaseline()
        val latest = row.reviewBaseline()
        val changes = args("type" to data["type"], "category" to data["category"],
            "sub_category" to data["sub_category"], "book" to data["book"], "account" to data["account"])
        val tags = data["tags"]?.asJsonArray?.map { it.asString }.orEmpty().cleanTags() - row.tagNames().toSet()
        val categoryKeys = listOf("type", "category", "sub_category")
        val income = (changes["type"] ?: baseline["type"]).asString == "income"
        if (categoryOverride != null) {
            val parent = if (income) categoryOverride.trim() else categoryOverride.substringBefore(" - ").trim()
            val child = if (income) "" else categoryOverride.substringAfter(" - ", "").trim()
            require(parent.isNotBlank())
            if (parent != (changes["category"] ?: baseline["category"]).asString ||
                child != (changes["sub_category"] ?: baseline["sub_category"]).asString) {
                val prior = shown.reviewTrace() ?: CategoryTrace(originalCategory = shown.path())
                val actual = listOf(parent, child).filter(String::isNotBlank).joinToString(" - ")
                metadata.add("categoryTrace", McpJsonRpc.gson.toJsonTree(prior.copy(method = "manual", result = actual)))
            }
            changes.addProperty("category", parent)
            changes.addProperty("sub_category", child)
        }

        // 方向和父子分类是同一项选择。只比较要写的字段，保留一木最新备注、账户和已有标签。
        var conflict = false
        for (keys in listOf(categoryKeys, listOf("book"), listOf("account"))) {
            if (keys.none(changes::has)) continue
            if (keys.any { latest[it] != baseline[it] && latest[it] != (changes[it] ?: baseline[it]) }) conflict = true
        }
        if (conflict || row.refundedAmount != shown.refundedAmount) {
            // 刷新待确认的原单与基线，不让这次点击授权覆盖手改结果。
            if (changes.has("sub_category") && !changes.has("category")) changes.add("category", baseline["category"])
            changes.entrySet().forEach { (key, value) -> metadata.add(key, value) }
            if (tags.isNotEmpty()) metadata.add("tags", McpJsonRpc.gson.toJsonTree(tags))
            metadata.add("baseline", latest)
            dao.update(row.withReviewData(metadata, "pending"))
            YiMuSyncBatch.mirrorChanged(row.remoteId)
            throw McpException(McpException.Kind.TOOL, "一木账单已手动修改，已刷新原单，请重新核对")
        }
        for (key in changes.keySet().toList()) {
            if (changes[key] == latest[key] && !(key == "category" && changes.has("type"))) changes.remove(key)
        }
        if (income) changes.remove("sub_category")
        if (changes.size() == 0 && tags.isEmpty()) {
            dao.update(row.withReviewData(metadata, "applied"))
            YiMuSyncBatch.mirrorChanged(row.remoteId)
            return
        }
        fun field(name: String) = changes.get(name)?.asString
        if (changes.size() > 0) {
            val patch = BillPatch(type = field("type"), category = field("category"), subCategory = field("sub_category"),
                book = field("book"), account = field("account"))
            val after = row.copy(
                type = patch.type ?: row.type, category = patch.category ?: row.category,
                subCategory = if (income && patch.category != null) "" else patch.subCategory ?: row.subCategory,
                bookName = patch.book ?: row.bookName,
                account = patch.account ?: row.account,
            ).withFingerprint().withReviewData(
                if (tags.isEmpty()) metadata else metadata.deepCopy().apply { add("tags", data["tags"]) },
                if (tags.isEmpty()) "applied" else "pending",
            )
            client.reviewWrite(row.remoteId) { client.updateBill(row.remoteId, patch, 0, after) }
            row = after
        }
        if (tags.isNotEmpty()) {
            val after = row.copy(tagsJson = McpJsonRpc.gson.toJson((row.tagNames() + tags).distinct()))
                .withFingerprint().withReviewData(metadata, "applied")
            try {
                client.reviewWrite(row.remoteId) { client.setBillTags(listOf(row.remoteId), tags, emptyList(), true, 0, after) }
            } catch (e: McpException) {
                if (changes.size() == 0) throw e
                val completed = if (changes.has("category") || changes.has("sub_category")) "分类已更新" else "账单已更新"
                throw McpException(e.kind, "$completed，标签未完成，请重试标签：${e.message}",
                    e.code, e.httpCode, e.ioFailure, e.toolFailure, safeToFallback = false)
            }
        }
    }
}
