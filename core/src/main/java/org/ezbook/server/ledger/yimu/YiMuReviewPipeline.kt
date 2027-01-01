package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.ezbook.server.analysis.CategoryTrace
import org.ezbook.server.tools.CategoryPath
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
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

        private val BASELINE = ExternalReviewPayload(initialHistory = true).encode()

        private suspend fun <T> withReview(id: Long, block: suspend (ExternalBillModel) -> T): T {
            val dao = Db.get().externalBillDao()
            val shown = dao.byId(id) ?: changedBill()
            return YiMuBillLocks.run(remoteIds = listOf(shown.remoteId)) {
                if (dao.byId(id) != shown) changedBill()
                block(shown)
            }
        }

        suspend fun ignoreReview(externalBillId: Long) = withReview(externalBillId) { shown ->
            val db = Db.get()
            db.withTransaction {
                val dao = db.externalBillDao()
                // 旧分类卡打开期间可能新增了冲突。必须由冲突入口核对本地快照、归档关联草稿。
                val row = dao.byId(externalBillId) ?: changedBill()
                if (row != shown || row.source != "yimu_mcp" || row.reviewStatus != ReviewState.PENDING) changedBill()
                dao.update(row.copy(reviewState = ReviewState.IGNORED.value, suggestedPatchJson = row.reviewPayload().evidence().encode()))
                YiMuSyncBatch.mirrorChanged(row.remoteId)
            }
        }
    }

    private fun ExternalBillModel.unreviewedHistory() = billOrigin == ExternalBillOrigin.HISTORY && reviewStatus == ReviewState.NONE

    private fun ExternalBillModel.skipReview(incremental: Boolean) =
        reviewStatus == ReviewState.DUPLICATE || incremental && (reviewStatus != ReviewState.NONE || reviewPayload().initialHistory)

    /** 与逐笔处理共用已见判断，避免已有归属的账单抢走另一笔新单的 URI 回执。 */
    internal suspend fun matchUriWrites(
        incoming: List<ExternalBillModel>, firstPull: Boolean, incremental: Boolean,
    ): Set<String> =
        YiMuSelfWrites.consumeBatch(incoming) { remote ->
            if (!remote.belongsToEndpoint(endpointChangedAt) || YiMuSyncBatch.stale(remote.remoteId)) return@consumeBatch false
            val db = Db.get()
            val old = db.externalBillDao().find(remote.source, remote.remoteId)?.takeIf { it.belongsToEndpoint(endpointChangedAt) }
            if (old != null) {
                if (old.billOrigin == ExternalBillOrigin.SELF_WRITTEN || old.skipReview(incremental)) return@consumeBatch false
                if (firstPull && !old.unreviewedHistory()) return@consumeBatch false
            }
            db.mcpWriteAuditDao().activeForRemote(remote.remoteId, endpointChangedAt).none { it.action != "link" }
        }

    /** 初次接入只同步镜像。普通账单页也会写 history，不能把单纯浏览当成哨兵已见。 */
    internal suspend fun cacheHistory(
        remote: ExternalBillModel, started: Long, overlapping: Boolean, uriMatches: Set<String>,
    ): Unit = YiMuBillLocks.run(remoteIds = listOf(remote.remoteId)) {
        val db = Db.get()
        db.withTransaction<Unit> {
            if (endpointChangedAt < YiMuEndpoint.lastChange() || !remote.belongsToEndpoint(endpointChangedAt) ||
                YiMuSyncBatch.stale(remote.remoteId)
            ) return@withTransaction
            val dao = db.externalBillDao()
            val old = dao.find(remote.source, remote.remoteId)?.takeIf { it.belongsToEndpoint(endpointChangedAt) }
            val row = remote.mergeRemote(old, started, endpointChangedAt) ?: return@withTransaction
            val next = when {
                !row.unreviewedHistory() -> row
                db.mcpWriteAuditDao().activeForRemote(row.remoteId, endpointChangedAt).any { it.action != "link" } ||
                    row.remoteId in uriMatches -> row.copy(origin = ExternalBillOrigin.SELF_WRITTEN.value)
                overlapping -> row.copy(suggestedPatchJson = BASELINE)
                else -> row
            }
            if (next.changesMirror(old, endpointChangedAt)) dao.upsert(next)
        }
    }

    private data class Candidate(
        val row: ExternalBillModel,
        val before: ExternalBillModel?,
        val duplicate: BillInfoModel? = null,
        val seen: Boolean = false,
    )

    /** 同一个远端 ID 的复核只创建一次；已处理的单仍可静默认领迟到的本地来源。 */
    suspend fun process(
        remote: ExternalBillModel, queryStarted: Long = Long.MAX_VALUE, incremental: Boolean = false,
        uriMatches: Set<String>? = null, uncertainTargets: Map<Long, String> = emptyMap(),
    ): ExternalBillModel? = YiMuSyncBatch.run {
        require(remote.source == "yimu_mcp" && remote.remoteId.isNotBlank())
        if (!remote.belongsToEndpoint(endpointChangedAt)) return@run null
        val db = Db.get()
        val dao = db.externalBillDao()
        val (row, before, duplicate, seen) = db.withTransaction {
            if (YiMuBillLocks.isRemoteLocked(remote.remoteId) || YiMuSyncBatch.stale(remote.remoteId) ||
                endpointChangedAt < YiMuEndpoint.lastChange()
            ) return@withTransaction null
            val old = dao.find(remote.source, remote.remoteId)?.takeIf { it.belongsToEndpoint(endpointChangedAt) }
            val merged = remote.mergeRemote(old, queryStarted, endpointChangedAt) ?: return@withTransaction null
            // 已见 ID 不重做复核；只允许足以确认尚未处理的存疑草稿的来源挂靠。
            suspend fun existing(current: ExternalBillModel): Candidate? {
                if (current.changesMirror(old, endpointChangedAt)) dao.upsert(current)
                if (current.reviewStatus == ReviewState.DUPLICATE) return null
                val local = findDuplicateLocal(current, endpointChangedAt = endpointChangedAt, uncertainOnly = true,
                    uncertainTargets = uncertainTargets)
                    ?: return null
                return Candidate(current, old, local, seen = true)
            }
            if (old?.skipReview(incremental) == true) {
                return@withTransaction existing(merged)
            }
            // 自动认领不等于本机新增。后续独立的微信/短信父单仍能提供互补信息。
            val links = db.mcpWriteAuditDao().activeForRemote(remote.remoteId, endpointChangedAt)
            // 空集合也代表本批已经分配完毕，只有单条直调才即时消费回执。
            if (links.any { it.action != "link" } || old?.billOrigin == ExternalBillOrigin.SELF_WRITTEN ||
                (uriMatches?.contains(remote.remoteId) ?: YiMuSelfWrites.consume(remote))
            ) {
                return@withTransaction existing(merged.copy(origin = ExternalBillOrigin.SELF_WRITTEN.value))
            }
            val local = findDuplicateLocal(merged, links.mapTo(mutableSetOf()) { it.localBillId }, endpointChangedAt,
                uncertainTargets = uncertainTargets)
            if (local != null) return@withTransaction Candidate(merged, old, local,
                seen = local.isUncertain() && links.isNotEmpty())
            if (links.isNotEmpty() || old?.billOrigin == ExternalBillOrigin.EXTERNAL_AUTO ||
                old != null && old.reviewStatus != ReviewState.NONE) {
                if (merged.changesMirror(old, endpointChangedAt)) dao.upsert(merged)
                return@withTransaction null
            }
            Candidate(merged.copy(origin = ExternalBillOrigin.EXTERNAL_AUTO.value), old)
        } ?: return@run null

        suspend fun fuse(local: BillInfoModel): ExternalBillModel? {
            val saved = reconcilePair(client, row, local, "sentinel", mergeLevel, allowWrite, analyze, mode).row
            return saved.takeUnless { seen || before?.reviewStatus?.closed == true }
        }
        // 只有尚未分类的一木新收支继续走原本的单边复核。存疑单的字段不参与分类或写回。
        val reviewAlone = !seen && duplicate?.isUncertain() == true && row.unreviewedHistory() &&
            row.type in listOf("expense", "income") && row.category.isFallbackCategory()
        if (duplicate != null && !reviewAlone) return@run fuse(duplicate)

        // 分析期间不占用事务或写入目标，第二阶段在同一事务内核对镜像、迟到来源与复核状态。
        val suggestion = analyze?.invoke(row) ?: reviewRules(row)
        var late: BillInfoModel? = null
        val reviewed = db.withTransaction {
            if (YiMuBillLocks.isRemoteLocked(row.remoteId) || endpointChangedAt < YiMuEndpoint.lastChange() || db !== Db.get() ||
                YiMuSyncBatch.stale(row.remoteId) || db.mcpWriteAuditDao().wasAdded(row.remoteId, endpointChangedAt)
            ) return@withTransaction null
            val latest = dao.find(row.source, row.remoteId)?.takeIf { it.belongsToEndpoint(endpointChangedAt) }
            if (latest == null && before != null) return@withTransaction null
            if (latest != null) {
                if (!latest.unreviewedHistory()) return@withTransaction null
                val unchanged = latest.copy(syncedAt = 0) == before?.copy(syncedAt = 0)
                val sameRemote = latest.copy(id = row.id, origin = row.origin, syncedAt = row.syncedAt) == row
                if (!unchanged && !sameRemote) return@withTransaction null
            }
            late = findDuplicateLocal(row, endpointChangedAt = endpointChangedAt, uncertainTargets = uncertainTargets)
            if (late?.isUncertain() == false) return@withTransaction null
            val patch = suggestion.changes(row)
            val state = if (patch.hasChanges) ReviewState.PENDING else ReviewState.REVIEWED
            saveReview(row, state, patch.copy(categoryTrace = suggestion.decision(row)))
        } ?: return@run late?.let { fuse(it) }
        val saved = late?.let { confirmFromMirror(reviewed, it, endpointChangedAt).row } ?: reviewed
        if (!allowWrite || !suggestion.canApplySingle(mode) || saved.reviewStatus != ReviewState.PENDING) {
            notifyReview(saved)
            return@run saved
        }
        YiMuBillLocks.run(remoteIds = listOf(saved.remoteId)) {
            val current: ExternalBillModel?
            try {
                if (dao.byId(saved.id) == saved && saved.refundedAmount <= 0 &&
                    !db.refundMatchDao().hasActiveLink(0, saved.remoteId, endpointChangedAt)
                ) {
                    runCatchingExceptCancel { applySuggestion(saved, null) }.onFailure {
                        ServerLog.w("YiMu auto review failed " + ((it as? McpException)?.diagnostic() ?: "local"))
                    }
                }
            } finally {
                current = withContext(NonCancellable) { dao.byId(saved.id)?.also { notifyReview(it) } }
            }
            current
        }
    }

    /** 新的子来源只能补全已有匹配。绝不重新提交先前失败的新增，也不改动用户已裁决的账单。 */
    internal suspend fun afterMerge(id: Long) =
        reviewMergedSources(id, mergeLevel, client.takeIf { allowWrite }, analyze, mode, endpointChangedAt)

    suspend fun applyReviewSuggestion(externalBillId: Long, categoryOverride: String? = null) =
        withReview(externalBillId) { applySuggestion(it, categoryOverride) }

    private suspend fun applySuggestion(shown: ExternalBillModel, categoryOverride: String?) {
        val dao = Db.get().externalBillDao()
        if (!shown.belongsToEndpoint(endpointChangedAt)) changedBill()
        require(shown.reviewStatus == ReviewState.PENDING && shown.billOrigin == ExternalBillOrigin.EXTERNAL_AUTO && shown.source == "yimu_mcp")
        YiMuEndpoint.checkCurrent(endpointChangedAt)
        val live = client.reviewTarget(shown.remoteId)
        YiMuEndpoint.checkCurrent(endpointChangedAt)
        var row = live.mergeRemote(shown, endpointChangedAt = endpointChangedAt) ?: changedBill()
        if (row === shown || dao.byId(shown.id) != shown) changedBill()

        val data = shown.reviewPayload()
        var metadata = data.evidence()
        val baseline = data.baseline ?: shown.reviewFields()
        val latest = row.reviewFields()
        var changes = data.fields
        val tags = data.tags.cleanTags() - row.tagNames().toSet()
        val income = (changes.type ?: baseline.type) == "income"
        if (categoryOverride != null) {
            val (parent, child) = CategoryPath.split(categoryOverride, income)
            require(parent.isNotBlank())
            if (parent != (changes.category ?: baseline.category) || child != (changes.subCategory ?: baseline.subCategory)) {
                val prior = data.categoryTrace ?: CategoryTrace(originalCategory = shown.path())
                metadata = metadata.copy(categoryTrace = prior.copy(method = "manual", result = CategoryPath.join(parent, child)))
            }
            changes = changes.copy(category = parent, subCategory = child)
        }

        // 刷新待确认的原单与基线，不让这次点击授权覆盖手改结果。
        if (changes.conflicts(baseline, latest) || row.refundedAmount != shown.refundedAmount) {
            if (changes.subCategory != null && changes.category == null) changes = changes.copy(category = baseline.category)
            val refreshed = metadata.copy(fields = changes, tags = tags, baseline = latest)
            dao.update(row.withReviewData(refreshed, ReviewState.PENDING))
            YiMuSyncBatch.mirrorChanged(row.remoteId)
            throw McpException(McpException.Kind.TOOL, "一木账单已手动修改，已刷新原单，请重新核对")
        }
        val patch = changes.pendingPatch(latest, income)
        if (patch == BillPatch() && tags.isEmpty()) {
            dao.update(row.withReviewData(metadata, ReviewState.APPLIED))
            YiMuSyncBatch.mirrorChanged(row.remoteId)
            return
        }
        if (patch != BillPatch()) {
            val after = row.copy(
                type = patch.type ?: row.type, category = patch.category ?: row.category,
                subCategory = if (income && patch.category != null) "" else patch.subCategory ?: row.subCategory,
                bookName = patch.book ?: row.bookName,
                account = patch.account ?: row.account,
            ).withFingerprint().withReviewData(
                metadata.copy(tags = tags),
                if (tags.isEmpty()) ReviewState.APPLIED else ReviewState.PENDING,
            )
            client.reviewWrite(row.remoteId) { client.updateBill(row.remoteId, patch, 0, after) }
            row = after
        }
        if (tags.isNotEmpty()) {
            val after = row.copy(tagsJson = McpJsonRpc.gson.toJson((row.tagNames() + tags).distinct()))
                .withFingerprint().withReviewData(metadata, ReviewState.APPLIED)
            try {
                client.reviewWrite(row.remoteId) { client.setBillTags(listOf(row.remoteId), tags, emptyList(), true, 0, after) }
            } catch (e: McpException) {
                if (patch == BillPatch()) throw e
                val completed = if (patch.category != null || patch.subCategory != null) "分类已更新" else "账单已更新"
                throw McpException(e.kind, "$completed，标签未完成，请重试标签：${e.message}",
                    e.code, e.httpCode, e.ioFailure, e.toolFailure, safeToFallback = false)
            }
        }
    }
}
