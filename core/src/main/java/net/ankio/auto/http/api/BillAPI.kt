/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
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

package net.ankio.auto.http.api

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.ui.models.OrderGroup
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.refund.syncableDrafts
import org.ezbook.server.refund.RefundDetector
import org.ezbook.server.ledger.yimu.YiMuBillLocks
import org.ezbook.server.tools.BillExportSignal
import org.ezbook.server.analysis.AnalysisLedger
import org.ezbook.server.ledger.yimu.YiMuEndpoint
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import org.ezbook.server.analysis.StatisticsService
import org.ezbook.server.analysis.PeriodFigures
import org.ezbook.server.tools.roundAmount
import org.ezbook.server.ledger.LocalBillReader
import org.ezbook.server.ledger.totals

object BillAPI {
    private val dao get() = Db.get().billInfoDao()

    /** 失败不能伪装成空列表，框架异常也不能带入导出或同步日志。 */
    private suspend fun readBills(block: suspend () -> List<BillInfoModel>): Result<List<BillInfoModel>> =
        withContext(Dispatchers.IO) {
            try {
                Result.success(block())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Result.failure(IllegalStateException("Bill query failed"))
            }
        }

    suspend fun exportList(
        state: BillState, startTime: Long, endTime: Long
    ): Result<List<BillInfoModel>> = readBills {
        require(startTime < endTime)
        dao.exportByStateAndTimeRange(state, startTime, endTime)
    }

    /** 三种状态一起读取，避免导出过程中状态变化引起重复或漏记。 */
    suspend fun exportDaySnapshot(start: Long, end: Long): Result<List<BillInfoModel>> = readBills {
        require(start < end)
        val db = Db.get()
        db.withTransaction { db.billInfoDao().exportDaySnapshot(start, end) }
    }

    /** 保存和同步使用同一份金额精度，防止与 Room 回读结果产生伪差异。 */
    fun snapshot(bill: BillInfoModel): BillInfoModel =
        bill.copy(money = bill.money.roundAmount(), fee = bill.fee.roundAmount())

    suspend fun put(billInfoModel: BillInfoModel): Long = putChecked(billInfoModel) {}

    /** 只在写入成功的同一事务内核验并保存关联。回调只做本地操作，抛错时账单也一起回滚。 */
    internal suspend fun putChecked(
        billInfoModel: BillInfoModel,
        afterWrite: suspend (Long) -> Unit,
    ): Long = coreCall(0L) {
        if (billInfoModel.id < 0) return@coreCall 0L
        val bill = snapshot(billInfoModel)
        if (!bill.money.isFinite() || bill.money <= 0 || !bill.fee.isFinite()) return@coreCall 0L
        val db = Db.get()
        val id = db.withTransaction {
            val bills = db.billInfoDao()
            if (bill.state == BillState.Edited && bill.isUncertain()) {
                // 用户确认前，迟到的确定来源可能已消解这张草稿，不能覆盖或二次提交。
                if (bill.auto) return@withTransaction 0L
                if (bill.id > 0) {
                    val current = bills.queryId(bill.id) ?: return@withTransaction 0L
                    if (current.state != BillState.Wait2Edit || !current.isUncertain()) return@withTransaction 0L
                }
                bill.setFlag(BillInfoModel.FLAG_UNCERTAIN, false)
            }
            val savedId = if (bill.id == 0L) bills.insert(bill)
            else if (bills.update(bill) == 1) bill.id else 0L
            if (savedId > 0) afterWrite(savedId)
            savedId
        }
        if (id > 0) BillExportSignal.notifyCommitted()
        id
    }

    suspend fun remove(id: Long) {
        check(removeConfirmed(id)) { "Bill deletion failed" }
    }

    suspend fun removeConfirmed(id: Long): Boolean = delete(id, null)

    suspend fun removeIfCurrent(expected: BillInfoModel): Boolean =
        if (RefundDetector.isRefundSignal(expected)) YiMuBillLocks.run(expected.id) { delete(expected.id, expected) }
        else delete(expected.id, expected)

    suspend fun removeIfCurrent(expected: BillInfoModel, children: List<BillInfoModel>): Boolean =
        delete(expected.id, expected, children)

    private suspend fun delete(
        id: Long, expected: BillInfoModel?, children: List<BillInfoModel>? = null,
    ): Boolean = coreCall(false) {
        if (id <= 0) return@coreCall false
        val db = Db.get()
        val removed = db.withTransaction {
            val bills = db.billInfoDao()
            if (expected != null && bills.queryId(id) != expected) return@withTransaction null
            val group = bills.queryGroup(id)
            if (children != null && group.sortedBy { it.id } != children.sortedBy { it.id }) return@withTransaction null
            if (db.refundMatchDao().unfinishedForBill(id)) return@withTransaction null
            if (bills.deleteId(id) != 1) return@withTransaction null
            bills.deleteGroup(id)
            group
        } ?: return@coreCall false
        YiMuSyncBatch.invalidate(id)
        removed.forEach { YiMuSyncBatch.invalidate(it.id) }
        BillExportSignal.notifyCommitted()
        true
    }

    suspend fun get(id: Long): BillInfoModel? = coreCall(null) { dao.queryId(id) }

    suspend fun linkedCategory(localId: Long): String? =
        coreCall(null) { Db.get().mcpWriteAuditDao().linkedCategory(localId, YiMuEndpoint.lastChange()) }

    suspend fun uncommitted(): List<BillInfoModel> = coreCall(emptyList()) { dao.loadUncommitted() }

    suspend fun bufferBills(sinceMillis: Long, limit: Int = -1, offset: Int = 0): Result<List<BillInfoModel>> =
        readBills { dao.loadBuffer(sinceMillis, limit, offset) }

    /** 查询出错要交给缓冲区保留上一份快照，不能当作本地原单已被删除。 */
    suspend fun bufferSource(id: Long): BillInfoModel? = dao.queryId(id)

    fun observeSynced(id: Long) = dao.observeSynced(id)

    suspend fun setSyncError(id: Long, error: String) = coreCall(Unit) { dao.updateSyncError(id, error) }

    suspend fun listGrouped(
        type: MutableList<String>, year: Int? = null, month: Int? = null, keyword: String = ""
    ): List<OrderGroup> = coreCall(emptyList()) {
        LocalBillReader.listGrouped(type, year, month, keyword)
    }

    suspend fun syncResult(): Result<List<BillInfoModel>> = readBills {
        val db = Db.get()
        db.withTransaction { db.syncableDrafts(YiMuEndpoint.lastChange()) }
    }

    suspend fun sync(): List<BillInfoModel> = syncResult().getOrThrow()

    /** 显式提交待编辑账单时先加入待同步队列，便于被系统限制的 URI 在前台重试。 */
    suspend fun queueForSync(expected: BillInfoModel): Boolean =
        expected.state == BillState.Wait2Edit && transitionIfCurrent(expected, BillState.Edited)

    /** 仅确认实际发出的那一版。回执到达时账单可能已被删除、合并或重新编辑。 */
    suspend fun confirmSync(expected: BillInfoModel): Boolean =
        expected.state == BillState.Edited && transitionIfCurrent(expected, BillState.Synced)

    private suspend fun transitionIfCurrent(expected: BillInfoModel, next: BillState): Boolean = coreCall(false) {
        val db = Db.get()
        val committed = db.withTransaction {
            val bills = db.billInfoDao()
            if (expected.groupId != -1L) return@withTransaction false
            val current = bills.queryId(expected.id)
            // 轻量关联与整组同步由一木融合事务一起提交，宿主随后确认相同版本可幂等成功。
            if (next == BillState.Synced && current == expected.copy(state = next, syncError = "")) return@withTransaction true
            if (current != expected) return@withTransaction false
            if (next == BillState.Edited && current.isUncertain()) {
                // 缓冲区直接点「提交」与打开编辑器保存一样，都代表本人已确认。
                current.setFlag(BillInfoModel.FLAG_UNCERTAIN, false)
                current.state = next
                return@withTransaction bills.update(current) == 1
            }
            bills.updateStatus(expected.id, next)
            true
        }
        if (committed) BillExportSignal.notifyCommitted()
        committed
    }

    suspend fun status(id: Long, sync: Boolean) = coreCall(Unit) {
        dao.updateStatus(id, if (sync) BillState.Synced else BillState.Edited)
        BillExportSignal.notifyCommitted()
    }

    suspend fun getBillByGroup(id: Long): List<BillInfoModel> = coreCall(emptyList()) { dao.queryGroup(id) }
    suspend fun clear() = coreCall(Unit) { dao.clear() }
    suspend fun edit(): List<BillInfoModel> = coreCall(emptyList()) { dao.loadWaitEdit() }
    suspend fun unGroup(id: Long) = coreCall(Unit) { dao.unGroup(id, YiMuEndpoint.lastChange()) }

    suspend fun range(startTime: Long = 0L, endTime: Long = System.currentTimeMillis()): List<BillInfoModel> =
        coreCall(emptyList()) { dao.getBillsByTimeRange(startTime, endTime) }

    suspend fun getMonthlyStats(year: Int, month: Int): Map<String, Double>? = coreCall(null) {
        LocalBillReader.monthlyStats(year, month)
    }

    suspend fun periodTotals(
        start: Long, end: Long, config: AnalysisLedger? = AnalysisLedger.provider(), base: String? = null,
    ): Map<String, Double>? = coreCall(null) {
        PeriodFigures.load(start, end, base, config).totals()
    }

    suspend fun summary(
        startTime: Long, endTime: Long, period: String,
        config: AnalysisLedger? = AnalysisLedger.provider(), base: String? = null,
    ): Map<String, Any?>? =
        coreCall(null) { StatisticsService.buildSummaryForWebView(startTime, endTime, period, config, base) }
}
