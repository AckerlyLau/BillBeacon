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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.service.BillNotification
import net.ankio.auto.ui.models.OrderGroup
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.yimu.LedgerBillView
import org.ezbook.server.ledger.yimu.RemoteBillRef
import org.ezbook.server.ledger.yimu.ReviewState
import org.ezbook.server.ledger.yimu.YiMuLedgerReader
import org.ezbook.server.ledger.yimu.reviewStatus
import org.ezbook.server.tools.runCatchingExceptCancel
import java.util.Calendar

data class PendingBill(val bill: BillInfoModel, val duplicate: Boolean)

/** 用于界面状态隔离。即使 A → B → A，旧链接也不能复用。 */
data class BillSource(
    val bookApp: String = "",
    val bidirectional: Boolean = false,
    val endpoint: String = "",
    val endpointChangedAt: Long = 0L,
)

interface BillRepository {
    val source: BillSource get() = BillSource(bidirectional = capabilities.isBidirectionalMcp)
    suspend fun submit(bill: BillInfoModel): LedgerSyncResult = BillTool.syncBill(bill)
    val capabilities: LedgerCapabilities get() = LedgerCapabilities()
    suspend fun uncommitted(): List<PendingBill> = emptyList()
    /** year/month 为空表示全部时间 */
    suspend fun grouped(states: List<String>, year: Int?, month: Int?, keyword: String): List<OrderGroup>
    suspend fun ledgerView(states: List<String>, year: Int?, month: Int?, keyword: String) =
        LedgerBillView(grouped(states, year, month, keyword))
    suspend fun removeRemote(link: RemoteBillRef): LedgerSyncResult = LedgerSyncResult(false)
    suspend fun remove(id: Long)
    suspend fun clear()

    object Default : BillRepository {
        override val capabilities get() = AppAdapterManager.adapter().capabilities
        override val source: BillSource
            get() {
                val pkg = PrefManager.bookApp
                if (!capabilities.isBidirectionalMcp) return BillSource(pkg)
                val config = PrefManager.yimuConfig()
                return BillSource(pkg, true, config.endpoint, config.endpointChangedAt)
            }

        override suspend fun uncommitted(): List<PendingBill> {
            val bills = BillAPI.uncommitted()
            if (bills.isEmpty()) return emptyList()
            val duplicates = YiMuMcpAPI.pendingReviews(PrefManager.yimuConfig().endpointChangedAt).filter { it.reviewStatus == ReviewState.DUPLICATE }
                .mapNotNull { it.reviewPatch()?.localBillId }.toSet()
            return bills.map { PendingBill(it, it.id in duplicates) }
        }

        override suspend fun grouped(states: List<String>, year: Int?, month: Int?, keyword: String) =
            ledgerView(states, year, month, keyword).groups

        override suspend fun ledgerView(states: List<String>, year: Int?, month: Int?, keyword: String) =
            if (capabilities.isBidirectionalMcp) {
                YiMuLedgerReader(PrefManager.yimuConfig()).listGrouped(states, year, month, keyword)
            } else LedgerBillView(BillAPI.listGrouped(states.toMutableList(), year, month, keyword))

        suspend fun recent(): LedgerBillView {
            if (capabilities.isBidirectionalMcp) return YiMuLedgerReader(PrefManager.yimuConfig()).recent()
            val cal = Calendar.getInstance()
            return ledgerView(billStates(null), cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, "")
        }

        override suspend fun removeRemote(link: RemoteBillRef): LedgerSyncResult {
            val config = PrefManager.yimuConfig()
            if (!capabilities.supportsDirectRemoteEdit || link.endpointChangedAt != config.endpointChangedAt) {
                return LedgerSyncResult.failed(autoApp.getString(R.string.yimu_delete_unavailable))
            }
            val result = YiMuMcpAPI.deleteRemoteBill(config, link.remoteId, link.localBillId)
            if (result.success && runCatchingExceptCancel { YiMuMcpAPI.pendingReviews(config.endpointChangedAt).isEmpty() }.getOrDefault(false)) {
                BillNotification.cancelReview(autoApp)
            }
            return result
        }

        override suspend fun remove(id: Long) {
            check(BillAPI.removeConfirmed(id))
            BillNotification.cancelPendingSyncIfEmpty(autoApp)
        }

        override suspend fun clear() {
            BillAPI.clear()
            BillNotification.cancelPendingSyncIfEmpty(autoApp)
        }
    }
}

/** null = 全部状态 */
fun billStates(state: BillState?): List<String> =
    state?.let { listOf(it.name) } ?: listOf(BillState.Synced.name, BillState.Edited.name, BillState.Wait2Edit.name)

fun monthLabel(year: Int, month: Int) = "%d-%02d".format(year, month)

/** 本地删除一条账单，空分组一并移除 */
fun removeBill(groups: List<OrderGroup>, id: Long): List<OrderGroup> =
    groups.map { it.copy(bills = it.bills.filterNot { b -> b.id == id }) }.filter { it.bills.isNotEmpty() }

fun replaceBill(groups: List<OrderGroup>, bill: BillInfoModel): List<OrderGroup> =
    groups.map { g -> g.copy(bills = g.bills.map { if (it.id == bill.id) bill else it }) }

class BillViewModel(
    private val repo: BillRepository = BillRepository.Default,
    private val confirmDelete: () -> Boolean = { true },
    now: Calendar = Calendar.getInstance(),
    private val searchDebounceMs: Long = 300,
    private val onError: (String) -> Unit = {},
) : ViewModel() {
    private var ledger by mutableStateOf(LedgerBillView(emptyList()))
    val groups get() = ledger.groups
    val degraded get() = ledger.degraded
    var source by mutableStateOf(repo.source); private set
    val bidirectional get() = source.bidirectional
    private data class Filter(val month: Pair<Int, Int>?, val state: BillState?, val keyword: String)
    private var filter: Filter? = null
    val boundedWindow get() = bidirectional && month == null
    var pending by mutableStateOf(emptyList<PendingBill>()); private set
    var submitting by mutableStateOf<Long?>(null); private set

    fun canEdit(bill: BillInfoModel): Boolean {
        val current = repo.capabilities
        if (repo.source != source) return false
        return if (bidirectional) !degraded && current.supportsDirectRemoteEdit && linkFor(bill) != null
        else bill.id > 0
    }
    fun linkFor(bill: BillInfoModel) = ledger.remoteLinks[bill.id]
    var loaded by mutableStateOf(false); private set
    /** null 表示全部时间 */
    var month by mutableStateOf<Pair<Int, Int>?>(now.get(Calendar.YEAR) to now.get(Calendar.MONTH) + 1); private set
    var state by mutableStateOf<BillState?>(null); private set
    var keyword by mutableStateOf(""); private set
    var searching by mutableStateOf(false); private set
    var pendingDelete by mutableStateOf<BillInfoModel?>(null); private set
    private var deleteLink: RemoteBillRef? = null
    val deletingRemote get() = pendingDelete != null && deleteLink != null
    private var deleting = false
    var confirmClear by mutableStateOf(false); private set

    private var loadJob: Job? = null
    private var pendingJob: Job? = null

    fun submit(bill: BillInfoModel) {
        if (submitting != null || bill.state == BillState.Synced) return
        submitting = bill.id
        viewModelScope.launch {
            try {
                val result = runCatchingExceptCancel { repo.submit(bill.copy()) }.getOrNull()
                if (result?.success != true) {
                    onError(result?.reason.orEmpty().ifBlank { autoApp.getString(R.string.buffer_submit_failed) })
                }
                reload()
            } finally {
                submitting = null
            }
        }
    }

    fun reload(debounce: Boolean = false) {
        loadJob?.cancel()
        val current = repo.source
        val switched = source != current
        if (switched) {
            source = current
            state = null
            pending = emptyList()
            cancelDelete()
            cancelClear()
        }
        val query = Filter(month, state, keyword)
        if (switched || query != filter) {
            filter = query
            ledger = LedgerBillView(emptyList())
            loaded = false
        }
        if (!debounce || switched) {
            pendingJob?.cancel()
            pendingJob = viewModelScope.launch {
                val rows = runCatchingExceptCancel { repo.uncommitted() }.getOrNull() ?: return@launch
                ensureActive()
                if (current == repo.source) pending = rows
            }
        }
        loadJob = viewModelScope.launch {
            if (debounce) delay(searchDebounceMs)
            val states = billStates(if (current.bidirectional) BillState.Synced else query.state)
            val result = runCatchingExceptCancel {
                repo.ledgerView(states, query.month?.first, query.month?.second, query.keyword)
            }.getOrNull()
            ensureActive()
            if (current != repo.source) return@launch
            ledger = when {
                result == null -> ledger.copy(degraded = current.bidirectional)
                result.degraded && result.groups.isEmpty() && groups.isNotEmpty() -> ledger.copy(degraded = true)
                else -> result
            }
            loaded = true
        }
    }

    fun selectMonth(year: Int, month: Int) { this.month = year to month; reload() }
    fun selectAllTime() { month = null; reload() }
    fun selectState(s: BillState?) { state = s; reload() }

    fun openSearch() { searching = true }
    fun closeSearch() { searching = false; keyword = ""; reload() }
    fun search(text: String) { keyword = text; reload(debounce = true) }

    // 草稿保存后，重新按当前筛选查询才能重算所属日、顺序和可见性。
    fun updated(@Suppress("UNUSED_PARAMETER") bill: BillInfoModel) = reload()

    private fun removed(id: Long) {
        ledger = ledger.copy(groups = removeBill(groups, id), remoteLinks = ledger.remoteLinks - id)
    }

    fun requestDelete(bill: BillInfoModel) {
        if (deleting || pendingDelete != null || !canEdit(bill)) return
        deleteLink = linkFor(bill)
        pendingDelete = bill.copy()
        if (!bidirectional && !confirmDelete()) confirmDeletePending()
    }

    fun cancelDelete() {
        pendingDelete = null
        deleteLink = null
    }

    fun confirmDeletePending() {
        val bill = pendingDelete ?: return
        val link = deleteLink
        cancelDelete()
        if (!canEdit(bill) || link != linkFor(bill)) return
        deleting = true
        val origin = source
        viewModelScope.launch {
            val previousLoad = loadJob
            try {
                if (link != null) {
                    val result = repo.removeRemote(link)
                    if (!result.success) {
                        onError(result.reason.ifBlank { autoApp.getString(R.string.yimu_delete_failed) })
                        return@launch
                    }
                } else {
                    cancelLoads()
                    repo.remove(bill.id)
                }
                if (source == origin && repo.source == origin) {
                    removed(bill.id)
                    if (link == null) pending = pending.filterNot { it.bill.id == bill.id }
                }
                // 删除期间可能已切换筛选或账本，重新查询当前条件，不能让旧快照回填。
                if (link != null || previousLoad !== loadJob || source != repo.source) reload()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onError(autoApp.getString(R.string.yimu_delete_failed))
            } finally {
                deleting = false
            }
        }
    }

    private fun cancelLoads() {
        loadJob?.cancel()
        pendingJob?.cancel()
    }

    fun requestClear() { if (!bidirectional) confirmClear = true }
    fun cancelClear() { confirmClear = false }
    fun clearAll() {
        confirmClear = false
        if (!bidirectional && source == repo.source) viewModelScope.launch {
            cancelLoads()
            repo.clear()
            ledger = LedgerBillView(emptyList())
            pending = emptyList()
            reload()
        }
    }
}
