/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.ui.screen.bill

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.auto.App
import net.ankio.auto.R
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.service.BillNotification
import net.ankio.auto.service.YiMuSentinelCoordinator
import net.ankio.auto.ui.screen.billeditor.rememberBillSettings
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.analysis.CategoryTrace
import org.ezbook.server.analysis.DuplicateDetector
import org.ezbook.server.analysis.toDedupCandidate
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.DuplicateResolution
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.DuplicateSnapshot
import org.ezbook.server.ledger.yimu.MergeAudit
import org.ezbook.server.ledger.yimu.belongsToEndpoint
import org.ezbook.server.ledger.yimu.toDisplayBill
import org.ezbook.server.tools.runCatchingExceptCancel
import java.util.concurrent.TimeUnit

enum class BufferFilter(val label: Int) {
    ALL(R.string.data_filter_all), PENDING_REVIEW(R.string.buffer_reviews),
    UNCOMMITTED(R.string.buffer_uncommitted), COMMITTED(R.string.buffer_committed),
}

enum class BufferStatus(val label: Int) {
    UNCOMMITTED(R.string.buffer_waiting), FAILED(R.string.buffer_retry_pending), COMMITTED(R.string.buffer_committed),
    CATEGORY(R.string.buffer_category), DUPLICATE(R.string.buffer_duplicate),
    APPLIED(R.string.buffer_applied), IGNORED(R.string.buffer_ignored), REVIEWED(R.string.buffer_reviewed),
}

data class ReviewPatch(
    val localBillId: Long = 0,
    val appDataId: Long = 0,
    val recommended: String = "",
    val changes: List<String> = emptyList(),
    val suggestedBill: BillInfoModel? = null,
    val categoryTrace: CategoryTrace? = null,
    val mergeAudit: MergeAudit? = null,
)

/** 单条复核的修正与记忆选择。这里只存独立草稿，不改变列表投影或数据库记录。 */
class ReviewEdits(
    val bill: BillInfoModel,
    val rememberCategory: Boolean,
    val rememberAsset: Boolean = false,
    val fieldsChanged: Boolean = true,
)

private val reviewGson = Gson()

/** 溯源字段独立解析，旧记录或缺失快照不影响原有复核操作。 */
internal fun ExternalBillModel.reviewPatch(): ReviewPatch? = runCatching {
    val patch = JsonParser.parseString(suggestedPatchJson).asJsonObject
    fun id(name: String) = patch[name]?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull() ?: 0L
    val audit = patch["mergeAudit"]?.takeIf { it.isJsonObject }?.asJsonObject?.takeIf {
        it["winnerSnapshot"]?.isJsonObject == true && it["loserSnapshot"]?.isJsonObject == true
    }?.let { runCatching { reviewGson.fromJson(it, MergeAudit::class.java) }.getOrNull() }
    ReviewPatch(
        id("localBillId"), id("appDataId"), patch["recommended"]?.asString.orEmpty(),
        buildList {
            fun change(before: String, after: String?) {
                if (!after.isNullOrBlank() && before != after) add(if (before.isBlank()) after else "$before → $after")
            }
            fun categoryPath(parent: String, child: String) =
                listOf(parent, child).filter(String::isNotBlank).joinToString(" - ")
            change(bookName, patch["book"]?.asString)
            change(categoryPath(category, subCategory),
                categoryPath(patch["category"]?.asString ?: category, patch["sub_category"]?.asString ?: subCategory))
            change(account, patch["account"]?.asString)
            change(type, patch["type"]?.asString)
            patch["tags"]?.asJsonArray?.forEach { add("+ ${it.asString}") }
        },
        suggestedBill = if (reviewState == "pending") copy(
            category = patch["category"]?.asString ?: category,
            subCategory = patch["sub_category"]?.asString ?: subCategory,
            bookName = patch["book"]?.asString ?: bookName,
            type = patch["type"]?.asString ?: type,
            account = patch["account"]?.asString ?: account,
        ).toDisplayBill() else null,
        categoryTrace = runCatching { reviewGson.fromJson(patch["categoryTrace"], CategoryTrace::class.java) }.getOrNull(),
        mergeAudit = audit,
    )
}.getOrNull()

sealed class BufferEntry(
    val key: String, val displayBill: BillInfoModel, val appDataId: Long, val status: BufferStatus,
) {
    val time get() = displayBill.time
    val filter get() = when (status) {
        BufferStatus.UNCOMMITTED, BufferStatus.FAILED -> BufferFilter.UNCOMMITTED
        BufferStatus.DUPLICATE, BufferStatus.CATEGORY -> BufferFilter.PENDING_REVIEW
        else -> BufferFilter.COMMITTED
    }
    val actionable get() = filter != BufferFilter.COMMITTED

    // onResume 会重建投影，只有底层数据发生变化才需要用户重新确认。
    internal fun matches(current: BufferEntry?): Boolean {
        if (current == null || key != current.key || status != current.status) return false
        return when (this) {
            is Local -> current is Local && bill == current.bill
            is CategoryReview -> current is CategoryReview && external == current.external
            is DuplicateReview -> current is DuplicateReview && external == current.external &&
                local == current.local && linkedTargets == current.linkedTargets
        }
    }

    class Local(val bill: BillInfoModel) : BufferEntry("local:${bill.id}", bill, bill.appDataId, when (bill.state) {
        BillState.Synced -> BufferStatus.COMMITTED
        BillState.Wait2Edit -> BufferStatus.UNCOMMITTED
        BillState.Edited -> BufferStatus.FAILED
    })

    open class CategoryReview(val external: ExternalBillModel, val suggestedPatch: ReviewPatch) :
        BufferEntry("review:${external.id}", external.toDisplayBill(), suggestedPatch.appDataId, when (external.reviewState) {
            "ignored" -> BufferStatus.IGNORED
            "applied" -> BufferStatus.APPLIED
            "reviewed" -> BufferStatus.REVIEWED
            else -> BufferStatus.CATEGORY
        })

    /** 合并解决的是重复问题，仍可能有一条独立的分类建议需要处理。 */
    class Merged(external: ExternalBillModel, patch: ReviewPatch, val audit: MergeAudit) :
        CategoryReview(external, patch)

    class DuplicateReview(
        val external: ExternalBillModel, val local: BillInfoModel?, val recommendedSide: String, sourceId: Long,
        val categoryTrace: CategoryTrace? = null, linkedRemoteIds: List<String> = emptyList(),
    ) : BufferEntry("review:${external.id}", external.toDisplayBill(), sourceId, BufferStatus.DUPLICATE) {
        internal val linkedTargets = linkedRemoteIds.toSet()
        val snapshot = DuplicateSnapshot(external, local, linkedRemoteIds)
        val recommendation get() = if (local != null && recommendedSide == "local")
            DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL else DuplicateResolution.KEEP_REMOTE
    }
}

internal suspend fun loadBuffer(
    since: Long, endpoint: Long = PrefManager.yimuEndpointChangedAt,
): List<BufferEntry> {
    val locals = BillAPI.bufferBills(since).getOrThrow().associateBy { it.id }
    val folded = mutableSetOf<Long>()
    val entries = mutableListOf<BufferEntry>()
    val reviews = YiMuMcpAPI.bufferReviews(since, endpoint)
    val links = YiMuMcpAPI.duplicateLinks(reviews, endpoint)
    for (row in reviews) {
        val patch = row.reviewPatch() ?: ReviewPatch()
        if (row.reviewState == "duplicate_suspected") {
            val id = patch.localBillId
            val local = locals[id] ?: if (id > 0) BillAPI.bufferSource(id) else null
            if (local != null) folded += id
            val remoteInfo = row.toDedupCandidate(PrefManager.baseCurrency)
            val localInfo = local?.toDedupCandidate(PrefManager.baseCurrency)
            val side = when {
                local == null -> "remote"
                remoteInfo != null && localInfo != null -> DuplicateDetector.recommendSide(remoteInfo, localInfo)
                else -> patch.recommended
            }
            entries += BufferEntry.DuplicateReview(row, local, side, patch.appDataId, patch.categoryTrace, links[id].orEmpty())
        } else if (patch.mergeAudit != null) {
            folded += patch.mergeAudit.localBillId
            entries += BufferEntry.Merged(row, patch, patch.mergeAudit)
        } else entries += BufferEntry.CategoryReview(row, patch)
    }
    locals.values.filterNot { it.id in folded }.mapTo(entries) { BufferEntry.Local(it) }
    return entries.sortedByDescending { it.time }
}

class BillBufferViewModel(initialFilter: BufferFilter = BufferFilter.ALL) : ViewModel() {
    var days by mutableStateOf(PrefManager.localBillCacheDays); private set
    var filter by mutableStateOf(initialFilter); private set
    var entries by mutableStateOf(emptyList<BufferEntry>()); private set
    var multi by mutableStateOf(false); private set
    var selected by mutableStateOf(emptySet<String>()); private set
    var busy by mutableStateOf(false); private set
    var failed by mutableStateOf(false); private set
    private var loading: Job? = null
    private var loadedEndpoint: Long? = null
    // 自动合并会处理整个待复核队列，仅在能看到该队列的筛选下开放。
    val duplicateCount get() = when (filter) {
        BufferFilter.ALL, BufferFilter.PENDING_REVIEW -> entries.count { it is BufferEntry.DuplicateReview }
        BufferFilter.UNCOMMITTED, BufferFilter.COMMITTED -> 0
    }
    val visible get() = entries.filter { filter == BufferFilter.ALL || it.filter == filter }
    val selectable get() = visible.filter { it.actionable }
    val chosen get() = selectable.filter { it.key in selected }

    fun reload() {
        if (busy) return
        loading?.cancel()
        loading = viewModelScope.launch { refresh() }
    }

    private suspend fun refresh() {
        days = PrefManager.localBillCacheDays
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(days.toLong())
        val endpoint = PrefManager.yimuEndpointChangedAt
        if (loadedEndpoint != endpoint) clearSnapshot()
        val result = runCatchingExceptCancel { withContext(Dispatchers.IO) { loadBuffer(cutoff, endpoint) } }
        currentCoroutineContext().ensureActive()
        if (endpoint != PrefManager.yimuEndpointChangedAt) {
            clearSnapshot()
            failed = true
            return
        }
        failed = result.isFailure
        entries = result.getOrElse { return }
        loadedEndpoint = endpoint
        selected = selected.intersect(selectable.map { it.key }.toSet())
        // 完整查询包含跨保留期的全部待复核项。折叠的本地草稿仍要按真实同步队列核对。
        if (entries.none { it.filter == BufferFilter.PENDING_REVIEW }) BillNotification.cancelReview(autoApp)
        BillNotification.cancelPendingSyncIfEmpty(autoApp)
    }

    private fun clearSnapshot() {
        entries = emptyList()
        selected = emptySet()
        loadedEndpoint = null
    }

    fun setRetention(value: Int) {
        if (busy || days == value) return
        PrefManager.localBillCacheDays = value
        App.pruneBillCache()
        reload()
    }

    fun show(value: BufferFilter) {
        if (busy) return
        filter = value
        selected = emptySet()
    }

    fun toggleMulti() {
        if (busy) return
        multi = !multi
        selected = emptySet()
    }

    fun toggle(row: BufferEntry) {
        if (busy || !multi || !row.actionable) return
        selected = if (row.key in selected) selected - row.key else selected + row.key
    }

    fun toggleAll() {
        if (busy || !multi) return
        val keys = selectable.map { it.key }.toSet()
        selected = if (selected == keys) emptySet() else keys
    }

    fun autoMergeDuplicates() {
        if (busy || multi || duplicateCount == 0) return
        if (PrefManager.bookApp != YiMuSentinelCoordinator.PACKAGE) {
            ToastUtils.warn(R.string.buffer_merge_yimu_only)
            return
        }
        processAndRefresh {
            val result = runCatchingExceptCancel {
                withContext(Dispatchers.IO) { YiMuMcpAPI.autoMergeDuplicates(PrefManager.yimuConfig()) }
            }.getOrNull()
            when {
                result == null -> ToastUtils.warn(R.string.buffer_action_failed)
                result.failed > 0 -> ToastUtils.warn(autoApp.getString(R.string.buffer_merge_failed,
                    result.merged, result.remaining, result.failed))
                result.merged == 0 -> ToastUtils.info(R.string.buffer_merge_empty)
                result.remaining > 0 -> ToastUtils.info(autoApp.getString(R.string.buffer_merge_remaining,
                    result.merged, result.remaining))
                else -> ToastUtils.success(autoApp.getString(R.string.buffer_merge_complete, result.merged))
            }
        }
    }

    /** 单笔和批量共用一条执行路径。只处理用户确认时可操作的记录，逐笔保留失败项。 */
    fun process(
        rows: List<BufferEntry>, reject: Boolean = false, resolution: DuplicateResolution? = null,
        edits: ReviewEdits? = null,
    ) {
        if (busy) return
        val current = entries.associateBy { it.key }
        val targets = rows.filter { it.actionable }.distinctBy { it.key }
        if (loadedEndpoint != PrefManager.yimuEndpointChangedAt || targets.any { !it.matches(current[it.key]) }) {
            ToastUtils.warn(R.string.sync_changed)
            reload()
            return
        }
        val discardBoth = resolution == DuplicateResolution.DISCARD_BOTH
        if (discardBoth && (reject || targets.singleOrNull() !is BufferEntry.DuplicateReview)) return
        val changes = if (discardBoth) null else edits
        if (targets.isEmpty() || changes != null && (reject || targets.size != 1)) return
        processAndRefresh {
            val failures = mutableListOf<String>()
            for (entry in targets) {
                val result = runCatchingExceptCancel { apply(entry, reject, resolution, changes) }
                    .getOrElse {
                        LedgerSyncResult.failed((it as? McpException)?.message ?: autoApp.getString(R.string.buffer_unavailable))
                    }
                if (!result.success) failures += result.reason.ifBlank { autoApp.getString(R.string.buffer_action_failed) }
                else if (changes != null) rememberBillSettings(changes.bill, changes.rememberCategory,
                    changes.rememberAsset && PrefManager.featureAssetManage)
            }
            failures.firstOrNull()?.let { reason ->
                ToastUtils.warn(if (targets.size == 1) reason else
                    autoApp.getString(R.string.buffer_batch_failure_reason, failures.size, reason))
            }
            selected = emptySet()
            multi = false
        }
    }

    /** 在全队列刷新完成前保持互斥，避免旧卡片或旧计数再次触发处理。 */
    private fun processAndRefresh(action: suspend () -> Unit) {
        busy = true
        loading?.cancel()
        viewModelScope.launch {
            try {
                action()
                refresh()
            } finally {
                busy = false
            }
        }
    }

    private suspend fun apply(
        entry: BufferEntry, reject: Boolean, resolution: DuplicateResolution?, edits: ReviewEdits?,
    ): LedgerSyncResult {
        return when (entry) {
            is BufferEntry.Local -> if (reject) LedgerSyncResult(BillAPI.removeIfCurrent(entry.bill))
                else BillTool.syncBill(entry.bill.copy())
            is BufferEntry.CategoryReview -> {
                val config = PrefManager.yimuConfig()
                if (!entry.external.belongsToEndpoint(config.endpointChangedAt)) {
                    return LedgerSyncResult.failed(autoApp.getString(R.string.yimu_edit_changed))
                }
                if (reject) YiMuMcpAPI.ignoreReview(entry.external.id)
                else {
                    if (!PrefManager.usesYiMuLedger()) return LedgerSyncResult.failed(autoApp.getString(R.string.buffer_unavailable))
                    YiMuMcpAPI.applyReview(config, entry.external.id,
                        categoryOverride = edits?.bill?.cateName)
                }
                LedgerSyncResult(true)
            }
            is BufferEntry.DuplicateReview -> if (reject) {
                AppAdapterManager.ignoreDuplicate(entry.external.id, entry.snapshot)
            } else AppAdapterManager.resolveDuplicate(
                entry.external.id, resolution ?: entry.recommendation,
                editedBill = edits?.takeIf { it.fieldsChanged }?.bill, snapshot = entry.snapshot,
            )
        }
    }
}
