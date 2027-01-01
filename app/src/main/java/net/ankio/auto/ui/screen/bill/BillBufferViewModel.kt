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
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.service.BillNotification
import net.ankio.auto.ui.utils.ToastUtils
import org.ezbook.server.ledger.DuplicateResolution
import org.ezbook.server.refund.RefundDecision
import org.ezbook.server.tools.runCatchingExceptCancel

class BillBufferViewModel(initialFilter: BufferFilter = BufferFilter.ALL) : ViewModel() {
    var days by mutableStateOf(BufferRepository.retentionDays); private set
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
    val selectable get() = visible.filter { it.batchable }
    val chosen get() = selectable.filter { it.key in selected }

    fun reload() {
        if (busy) return
        loading?.cancel()
        loading = viewModelScope.launch { refresh() }
    }

    private suspend fun refresh() {
        days = BufferRepository.retentionDays
        val endpoint = BufferRepository.endpoint
        if (loadedEndpoint != endpoint) clearSnapshot()
        val result = runCatchingExceptCancel { BufferRepository.load(days, endpoint) }
        currentCoroutineContext().ensureActive()
        if (endpoint != BufferRepository.endpoint) {
            clearSnapshot()
            failed = true
            return
        }
        failed = result.isFailure
        val next = result.getOrElse { return }
        // 同 ID 的金额、来源或关联变化后必须重新选择，不能把旧勾选转给新内容。
        val previous = chosen.associateBy { it.key }
        entries = next
        loadedEndpoint = endpoint
        selected = selectable.filter { it.matches(previous[it.key]) }.mapTo(mutableSetOf()) { it.key }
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
        BufferRepository.setRetention(value)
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
        if (busy || !multi || !row.batchable) return
        selected = if (row.key in selected) selected - row.key else selected + row.key
    }

    fun toggleAll() {
        if (busy || !multi) return
        val keys = selectable.map { it.key }.toSet()
        selected = if (selected == keys) emptySet() else keys
    }

    fun autoMergeDuplicates() {
        if (busy || multi || duplicateCount == 0) return
        if (!BufferRepository.yiMuSelected) {
            ToastUtils.warn(R.string.buffer_merge_yimu_only)
            return
        }
        processAndRefresh {
            val result = runCatchingExceptCancel { BufferRepository.merge() }.getOrNull()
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

    fun verifyRefund(row: BufferEntry.Local, decision: RefundDecision) {
        val pending = row.refund ?: return
        if (busy || multi || !pending.needsVerification) return
        if (loadedEndpoint != BufferRepository.endpoint || !row.matches(entries.find { it.key == row.key })) {
            ToastUtils.warn(R.string.sync_changed)
            reload()
            return
        }
        if (!BufferRepository.yiMuSelected) {
            ToastUtils.warn(R.string.refund_verify_switch)
            return
        }
        processAndRefresh {
            val resolved = runCatchingExceptCancel { BufferRepository.verify(pending, decision) }.getOrDefault(false)
            if (!resolved) ToastUtils.warn(R.string.refund_verify_changed)
            else ToastUtils.success(when {
                decision == RefundDecision.POSTED -> R.string.refund_verify_settled
                pending.draft == null -> R.string.refund_verify_released
                else -> R.string.refund_verify_can_retry
            })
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
        if (loadedEndpoint != BufferRepository.endpoint || targets.any { !it.matches(current[it.key]) }) {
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
                val result = BufferRepository.process(entry, reject, resolution, changes)
                if (!result.success) failures += result.reason.ifBlank { autoApp.getString(R.string.buffer_action_failed) }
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
}
