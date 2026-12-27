package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import com.google.gson.JsonParser
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.analysis.DuplicateDetector
import org.ezbook.server.analysis.toDedupCandidate
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.tools.runCatchingExceptCancel

class YiMuReviewPipeline(
    private val client: YiMuMcpClient,
    private val mode: String = "suggest",
    private val analyze: (suspend (ExternalBillModel) -> ReviewSuggestion)? = null,
) {
    companion object {
        @Volatile var onPending: ((ExternalBillModel) -> Unit)? = null

        // 分类建议结案后仍允许缓冲区回看原始来源，不再保留可执行字段。
        internal fun sourceOnly(id: Long?) = if (id == null) "" else args("appDataId" to id).toString()

        suspend fun ignoreReview(externalBillId: Long) = reviewGate.withLock {
            val db = Db.get()
            db.withTransaction {
                val dao = db.externalBillDao()
                val row = requireNotNull(dao.byId(externalBillId))
                require(row.source == "yimu_mcp" && row.reviewState in listOf("pending", "duplicate_suspected"))
                val source = if (row.reviewState == "pending") row.reviewSourceId() else null
                dao.update(row.copy(reviewState = "ignored", suggestedPatchJson = sourceOnly(source)))
                YiMuSyncBatch.mirrorChanged(row.remoteId)
            }
        }
    }

    /** 同一个远端 ID 的复核只创建一次；已处理的单仍可静默认领迟到的本地来源。 */
    suspend fun process(remote: ExternalBillModel, queryStarted: Long = Long.MAX_VALUE): ExternalBillModel? {
        require(remote.source == "yimu_mcp" && remote.remoteId.isNotBlank())
        val db = Db.get()
        val dao = db.externalBillDao()
        val row = reviewGate.withLock {
            if (YiMuSyncBatch.stale(remote.remoteId)) return null
            val old = dao.find(remote.source, remote.remoteId)
            val merged = remote.mergeRemote(old, queryStarted) ?: return null
            if (old?.reviewState == "duplicate_suspected") {
                dao.upsert(merged)
                return null
            }
            // 自动认领不等于本机新增。后续独立的微信/短信父单仍能提供互补信息。
            val links = db.mcpWriteAuditDao().activeForRemote(remote.remoteId)
            if (links.any { it.action != "link" } || old?.origin == "self_written" || YiMuSelfWrites.consume(remote)) {
                dao.upsert(merged.copy(origin = "self_written"))
                return null
            }
            val duplicate = findDuplicateLocal(merged, links.mapTo(mutableSetOf()) { it.localBillId })
            if (duplicate != null) {
                val saved = reconcilePair(client, merged, duplicate, "sentinel", mode, analyze)
                return if (old?.reviewState in setOf("applied", "ignored")) null else saved
            }
            if (links.isNotEmpty() || old?.origin == "external_auto" || old?.reviewState in setOf("pending", "ignored", "applied")) {
                dao.upsert(merged)
                return null
            }
            merged.copy(origin = "external_auto")
        }

        // 单独分类可能需要 AI。释放查重互斥，完成后再核对分析期间新来的本地来源。
        val suggestion = analyze?.invoke(row) ?: reviewRules(row)
        return reviewGate.withLock {
            if (YiMuSyncBatch.stale(row.remoteId) || db.mcpWriteAuditDao().wasAdded(row.remoteId)) return null
            val latest = dao.find(row.source, row.remoteId)
            if (latest != null && (latest.origin != "history" || latest.reviewState != "none" ||
                    latest.refundedAmount != row.refundedAmount)) return null
            val duplicate = findDuplicateLocal(row)
            if (duplicate != null) return reconcilePair(client, row, duplicate, "sentinel", mode, analyze)
            val patch = suggestion.changes(row)
            val saved = db.withTransaction {
                if (patch.size() > 0) saveReview(row, "pending", patch)
                else row.copy(id = dao.upsert(row))
            }
            if (mode == "auto_apply" && saved.reviewState == "pending" && suggestion.confidence >= 0.85) {
                val current: ExternalBillModel?
                try {
                    runCatchingExceptCancel { applySuggestion(saved.id, null) }
                } finally {
                    current = withContext(NonCancellable) { dao.byId(saved.id)?.also { notifyReview(it) } }
                }
                current
            } else saved.also { notifyReview(it) }
        }
    }

    /** 新的子来源只能补全已有匹配。绝不重新提交先前失败的新增，也不改动用户已裁决的账单。 */
    internal suspend fun afterMerge(id: Long): Unit = reviewGate.withLock {
        if (mode != "auto_apply") return
        val db = Db.get()
        val local = db.billInfoDao().queryId(id)?.takeIf { it.auto && !it.isChild() } ?: return
        val dao = db.externalBillDao()
        val link = db.mcpWriteAuditDao().activeForBill(id).firstOrNull()
        val old = if (link != null) dao.find("yimu_mcp", link.remoteBillId)
            else dao.pending().firstOrNull { it.duplicateLocalId() == id }
        if (old == null || old.origin == "self_written" || old.reviewState in setOf("ignored", "applied")) return
        if (old.reviewState == "duplicate_suspected" && old.duplicateLocalId() != id) return
        val start = System.currentTimeMillis()
        val row = client.readOne(old.remoteId).mergeRemote(old, start) ?: return
        val source = local.toDedupCandidate(SettingUtils.baseCurrency()) ?: return
        val other = row.toDedupCandidate() ?: return
        val window = DuplicateDetector.matchWindow(SettingUtils.autoGroupTimeThreshold() * 1000L, local)
        if (DuplicateDetector.isPotentialDuplicate(source, other, window) && dao.byId(old.id) == old) {
            reconcilePair(client, row, local, "merged", mode, analyze)
        }
    }

    suspend fun applyReviewSuggestion(externalBillId: Long, categoryOverride: String? = null) =
        reviewGate.withLock { applySuggestion(externalBillId, categoryOverride) }

    private suspend fun applySuggestion(externalBillId: Long, categoryOverride: String?) {
        val dao = Db.get().externalBillDao()
        var row = requireNotNull(dao.byId(externalBillId))
        require(row.reviewState == "pending" && row.origin == "external_auto" && row.source == "yimu_mcp")
        val changes = JsonParser.parseString(row.suggestedPatchJson).asJsonObject
        val sourceId = changes.remove("appDataId")?.asLong
        val tags = changes.remove("tags")?.asJsonArray?.map { it.asString }.orEmpty()
        if (categoryOverride != null) {
            val parent = categoryOverride.substringBefore(" - ").trim()
            val child = categoryOverride.substringAfter(" - ", "").trim()
            require(parent.isNotBlank())
            changes.remove("category")
            changes.remove("sub_category")
            if (parent != row.category || changes.has("type")) changes.addProperty("category", parent)
            if (child != row.subCategory) changes.addProperty("sub_category", child)
        }
        if (changes.size() == 0 && tags.isEmpty()) {
            dao.update(row.copy(reviewState = "applied", suggestedPatchJson = sourceOnly(sourceId)))
            YiMuSyncBatch.mirrorChanged(row.remoteId)
            return
        }
        fun field(name: String) = changes.get(name)?.asString
        if (changes.size() > 0) {
            val patch = BillPatch(type = field("type"), category = field("category"), subCategory = field("sub_category"),
                book = field("book"), account = field("account"))
            val after = row.copy(
                type = patch.type ?: row.type, category = patch.category ?: row.category,
                subCategory = patch.subCategory ?: row.subCategory, bookName = patch.book ?: row.bookName,
                account = patch.account ?: row.account,
                suggestedPatchJson = if (tags.isEmpty()) sourceOnly(sourceId) else args("tags" to tags, "appDataId" to sourceId).toString(),
                reviewState = if (tags.isEmpty()) "applied" else "pending",
            ).withFingerprint()
            client.updateBill(row.remoteId, patch, 0, after)
            row = after
        }
        if (tags.isNotEmpty()) {
            val after = row.copy(tagsJson = McpJsonRpc.gson.toJson((row.tagNames() + tags).distinct()),
                reviewState = "applied", suggestedPatchJson = sourceOnly(sourceId))
            client.setBillTags(listOf(row.remoteId), tags, emptyList(), true, 0, after)
        }
    }
}
