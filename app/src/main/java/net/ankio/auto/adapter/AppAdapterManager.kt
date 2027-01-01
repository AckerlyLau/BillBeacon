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

package net.ankio.auto.adapter

import android.content.Intent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.AssetsAPI
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.BookNameAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.service.BillNotification
import net.ankio.auto.service.YiMuSentinelCoordinator
import net.ankio.auto.utils.AppForegroundTracker
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.utils.SystemUtils
import org.ezbook.server.agent.LocalLedgerMcpAdapter
import org.ezbook.server.agent.McpLedgerAdapter
import org.ezbook.server.agent.UriLedgerMcpAdapter
import org.ezbook.server.agent.YiMuMcpLedgerAdapter
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.BillAction
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.currency.CurrencyService
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.baseAmountOrNull
import org.ezbook.server.ledger.DuplicateResolution
import org.ezbook.server.ledger.yimu.DuplicateSnapshot
import org.ezbook.server.ledger.ExternalLedger
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.UriLauncher
import org.ezbook.server.ledger.local.AutoAdapter
import org.ezbook.server.ledger.qianji.QianJiAdapter
import org.ezbook.server.ledger.xiaoxin.XiaoXinAdapter
import org.ezbook.server.ledger.yimu.YiMuAdapter
import org.ezbook.server.ledger.yiyu.YiYuAdapter
import java.util.concurrent.ConcurrentHashMap

object AppAdapterManager {
    // 批次快照可能包含正在实时同步的账单。远端写入与本地状态提交必须在同一临界区内。
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()

    private val ledgers = listOf(
        AutoAdapter(BuildConfig.APPLICATION_ID), QianJiAdapter(), YiYuAdapter(), YiMuAdapter(PrefManager::yimuConfig), XiaoXinAdapter()
    )
    private val adapters = ledgers.map(::Bridge)

    private fun currentLedger(): ExternalLedger {
        val selected = PrefManager.bookApp
        return ledgers.firstOrNull { it.pkg == selected } ?: ledgers.first()
    }

    /** 本地存整笔账单，钱迹 URI 支持 flag。其余账本的写接口不支持这两位。 */
    fun supportsBillFlags(): Boolean = when (currentLedger()) {
        is AutoAdapter, is QianJiAdapter -> true
        else -> false
    }

    /** 与普通记账复用同一批协议实现。提案和每次实际确认分别读取当前选择。 */
    fun agentLedger(): McpLedgerAdapter {
        return when (val ledger = currentLedger()) {
            is YiMuAdapter -> YiMuMcpLedgerAdapter(PrefManager.yimuConfig())
            is AutoAdapter -> LocalLedgerMcpAdapter()
            else -> UriLedgerMcpAdapter(ledger, syncOptions(), launcher(ledger) {
                PrefManager.bookApp == ledger.pkg
            })
        }
    }

    private fun launcher(
        ledger: ExternalLedger,
        blocked: () -> Unit = {},
        current: suspend () -> Boolean,
    ) = UriLauncher { uri ->
        withContext(Dispatchers.Main.immediate) {
            when {
                !current() -> false
                !AppForegroundTracker.isForeground() && !PrefManager.allowBackgroundUriLaunch -> {
                    blocked()
                    false
                }
                else -> SystemUtils.startActivityIfResolvable(
                    Intent(Intent.ACTION_VIEW, uri).setPackage(ledger.pkg), ledger.name,
                )
            }
        }
    }

    fun adapterList(): List<IAppAdapter> = adapters

    private fun adapterFor(pkg: String) = adapters.firstOrNull { it.pkg == pkg } ?: adapters.first()

    fun adapter(): IAppAdapter = adapterFor(PrefManager.bookApp)

    /** 在批次入队时固定目标。只记录一木的路由信息，不保留令牌。 */
    internal class BatchTarget {
        private val pkg = PrefManager.bookApp
        private val adapter = adapterFor(pkg)
        private val endpoint = PrefManager.yimuMcpUrl
        private val generation = PrefManager.yimuEndpointChangedAt
        private val enabled = PrefManager.yimuMcpEnabled
        private val silentWrite = PrefManager.yimuMcpSilentWrite
        private val fallbackUri = PrefManager.yimuMcpFallbackUri

        fun isCurrent() = PrefManager.bookApp == pkg && (pkg != YiMuSentinelCoordinator.PACKAGE ||
            endpoint == PrefManager.yimuMcpUrl && generation == PrefManager.yimuEndpointChangedAt &&
            enabled == PrefManager.yimuMcpEnabled && silentWrite == PrefManager.yimuMcpSilentWrite &&
            fallbackUri == PrefManager.yimuMcpFallbackUri)

        suspend fun syncBill(bill: BillInfoModel) = adapter.syncBill(bill, BillTool::prepareBillForSync, this)
    }

    /** 本地结案无需连接一木，但等待复核锁期间切换端点后不能再处理旧记录。 */
    suspend fun ignoreDuplicate(id: Long, snapshot: DuplicateSnapshot): LedgerSyncResult {
        val config = PrefManager.yimuConfig()
        val options = LedgerSyncOptions(isCurrent = { PrefManager.yimuEndpointChangedAt == config.endpointChangedAt })
        return YiMuMcpAPI.ignoreDuplicate(config, id, snapshot, options)
    }

    suspend fun resolveDuplicate(
        id: Long, choice: DuplicateResolution, editedBill: BillInfoModel? = null, snapshot: DuplicateSnapshot? = null,
    ): LedgerSyncResult {
        if (!adapter().capabilities.isBidirectionalMcp) {
            return LedgerSyncResult.failed(autoApp.getString(R.string.buffer_unavailable))
        }
        val config = PrefManager.yimuConfig()
        val options = syncOptions().copy(isCurrent = {
            PrefManager.usesYiMuLedger() && PrefManager.yimuEndpointChangedAt == config.endpointChangedAt
        })
        if (choice == DuplicateResolution.DISCARD_BOTH) {
            return YiMuMcpAPI.resolveDuplicate(config, id, choice, options, snapshot = snapshot)
        }
        return YiMuMcpAPI.resolveDuplicate(config, id, choice, options, editedBill, snapshot,
            prepareForSync = { BillTool.prepareBillForSync(it, options.featureFee, options.featureAssetManage) })
    }

    private class Bridge(private val ledger: ExternalLedger) : IAppAdapter {
        override val capabilities get() = ledger.capabilities
        override val pkg get() = ledger.pkg
        override val name get() = ledger.name
        override val icon get() = ledger.icon
        override val link get() = ledger.link
        override val desc get() = ledger.desc
        override fun sleep() = ledger.sleepMs
        override fun features() = ledger.features
        override fun supportSyncAssets() = ledger.capabilities.supportsCatalogSync

        override suspend fun syncAssets() = ledger.syncCatalog()

        override suspend fun syncWaitBills(billAction: BillAction, bookName: String) =
            ledger.queryPendingBills(billAction, bookName)

        // 同一笔、同一版本的实时保存和批量同步共享一次写入结果。完成后移除，允许用户再次保存。
        private val pending = ConcurrentHashMap<BillInfoModel, Deferred<LedgerSyncResult>>()

        override suspend fun syncBill(
            billInfoModel: BillInfoModel,
            prepare: (BillInfoModel) -> BillInfoModel,
        ): LedgerSyncResult = syncBill(billInfoModel, prepare, null)

        suspend fun syncBill(
            billInfoModel: BillInfoModel,
            prepare: (BillInfoModel) -> BillInfoModel,
            target: BatchTarget?,
        ): LedgerSyncResult {
            val source = BillAPI.snapshot(billInfoModel)
            if (source.id <= 0L || ledger !is YiMuAdapter) return submit(billInfoModel, source, prepare, target)
            // 入队可能会把 Wait2Edit 改为 Edited，键必须是独立且不再变动的快照。
            val key = source.copy(state = BillState.Edited, syncError = "")
            currentCoroutineContext().ensureActive()
            // 每个等待者独立取消，底层请求由同步队列持有。
            val attempt = syncScope.async(YiMuMcpAPI.syncBatchContext(), start = CoroutineStart.LAZY) {
                YiMuMcpAPI.withSyncBatch { submit(billInfoModel, source, prepare, target) }
            }
            val running = pending.putIfAbsent(key, attempt)
            if (running != null) {
                attempt.cancel()
                return running.await().also {
                    // 首个提交者可能已补齐汇率，同版本的等待者也接收对应快照。
                    if (source.currency.isNotBlank() && billInfoModel.currency == source.currency) {
                        val saved = BillAPI.get(source.id)
                        val comparable = saved?.copy(state = source.state, syncError = source.syncError)
                        if (comparable != null && comparable.sameAfterRateRepair(source)) {
                            billInfoModel.currency = comparable.currency
                        }
                    }
                    if (it.success) {
                        billInfoModel.setFlag(BillInfoModel.FLAG_UNCERTAIN, false)
                        billInfoModel.state = BillState.Synced
                        billInfoModel.syncError = ""
                    }
                }
            }
            attempt.invokeOnCompletion { pending.remove(key, attempt) }
            attempt.start()
            return attempt.await()
        }

        private suspend fun submit(
            billInfoModel: BillInfoModel, source: BillInfoModel, prepare: (BillInfoModel) -> BillInfoModel,
            target: BatchTarget?,
        ): LedgerSyncResult {
            return syncMutex.withLock {
                if (source.id > 0) {
                    val current = BillAPI.get(source.id) ?: return@withLock staleBill()
                    if (current.state == BillState.Synced &&
                        current.sameAfterRateRepair(source.copy(state = BillState.Synced, syncError = ""))) {
                        billInfoModel.currency = current.currency
                        billInfoModel.state = BillState.Synced
                        billInfoModel.syncError = ""
                        return@withLock LedgerSyncResult(success = true)
                    }
                    // 队列可能在等待另一笔写入。已删除、合并或编辑的旧版本不能再发出。
                    if (current != source || current.groupId != -1L) return@withLock staleBill()
                    if (current.state == BillState.Wait2Edit) {
                        if (!BillAPI.queueForSync(source)) return@withLock staleBill()
                        source.setFlag(BillInfoModel.FLAG_UNCERTAIN, false)
                        billInfoModel.flag = source.flag
                        source.state = BillState.Edited
                        billInfoModel.state = BillState.Edited
                    }
                }

                val result = try {
                    // 在裁剪发送副本前更新原始版本；isCurrent 和 confirmSync 核对同一份已落库快照。
                    val previous = source.currency
                    val ready = ensureCurrency(source)
                    if (billInfoModel.currency == previous) billInfoModel.currency = source.currency
                    when {
                        !ready -> LedgerSyncResult.failed(autoApp.getString(R.string.fx_rate_missing))
                        source.id > 0 && source.currency.isNotBlank() && BillAPI.get(source.id) != source -> staleBill()
                        // 等待锁或汇率时也可能换账本。只在发出前检查，成功回执仍按原单确认。
                        target?.isCurrent() == false -> return@withLock staleBill()
                        else -> sendBill(prepare(source), source, target)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    LedgerSyncResult.failed(autoApp.getString(R.string.buffer_submit_failed))
                }
                if (!result.success) {
                    val reason = when {
                        result.duplicateSuspected -> autoApp.getString(R.string.buffer_duplicate_hint)
                        result.channel == null && source.type == BillType.IncomeRefund && source.extendData.isNotBlank() ->
                            autoApp.getString(R.string.yimu_refund_pending_check)
                        else -> result.reason.ifBlank { autoApp.getString(R.string.buffer_submit_failed) }
                    }
                    if (source.id > 0 && BillAPI.get(source.id) == source) {
                        BillAPI.setSyncError(source.id, reason)
                        // 共享请求只提醒一次。URI 受限和疑重分别有自己的入口，过时的队列项不提醒。
                        val mcpFailure = result.channel == LedgerChannel.MCP ||
                            (result.channel == null && ledger is YiMuAdapter && PrefManager.yimuMcpEnabled)
                        if (mcpFailure && !result.duplicateSuspected) BillNotification.showSyncFailed(autoApp, reason)
                    }
                    billInfoModel.state = BillState.Edited
                    billInfoModel.syncError = reason
                    return@withLock result.copy(reason = reason)
                }
                if (source.id > 0 && !BillAPI.confirmSync(source)) return@withLock staleBill()
                billInfoModel.state = BillState.Synced
                billInfoModel.syncError = ""
                result
            }
        }

        private fun staleBill() = LedgerSyncResult.failed(autoApp.getString(R.string.sync_changed))

        /** 仅供已提交结果的幂等确认。不能放宽发送前的版本核验。 */
        private fun BillInfoModel.sameAfterRateRepair(expected: BillInfoModel): Boolean {
            if (this == expected) return true
            val base = PrefManager.baseCurrency
            return expected.baseAmountOrNull(base) == null && baseAmountOrNull(base) != null &&
                currencyCode().equals(expected.currencyCode(), true) && copy(currency = expected.currency) == expected
        }

        private suspend fun ensureCurrency(source: BillInfoModel): Boolean {
            if (source.id < 0 || source.currency.isBlank()) return true
            // 已选原消费的退款必须沿用原有的本币金额与选择核验，不能改写原单。
            if (ledger is YiMuAdapter && source.type == BillType.IncomeRefund && source.extendData.isNotBlank()) return true
            val base = PrefManager.baseCurrency
            if (source.baseAmountOrNull(base) != null) return true
            return PrefManager.featureMultiCurrency && CurrencyService.ensureRate(source, base) &&
                base == PrefManager.baseCurrency
        }

        private suspend fun sendBill(
            billInfoModel: BillInfoModel, source: BillInfoModel, target: BatchTarget?,
        ): LedgerSyncResult {
            val options = syncOptions(source, target)
            var rejected: LedgerSyncResult? = null
            val launch = launcher(ledger, blocked = {
                BillNotification.showPendingUriSync(autoApp)
                rejected = LedgerSyncResult.failed(autoApp.getString(R.string.pending_sync_reason), LedgerChannel.URI)
            }) {
                val valid = options.isCurrent?.invoke() != false
                if (!valid) rejected = staleBill()
                valid
            }
            val result = if (ledger is YiMuAdapter && billInfoModel.type == BillType.IncomeRefund) {
                YiMuMcpAPI.executeRefund(billInfoModel, PrefManager.yimuConfig(), options, launch)
            } else if (ledger is YiYuAdapter || ledger is QianJiAdapter && !options.featureMultiCurrency) {
                // 无原币参数的 URI 使用本位币金额，不能直接传外币数字。
                val base = if (ledger is QianJiAdapter) "CNY" else PrefManager.baseCurrency
                val outgoing = if (billInfoModel.currency.isBlank() || billInfoModel.currencyCode().equals(base, true)) {
                    billInfoModel
                } else {
                    val money = billInfoModel.baseAmountOrNull(base)
                    val fee = billInfoModel.copy(money = billInfoModel.fee).baseAmountOrNull(base)
                    if (money == null || fee == null) return LedgerSyncResult.failed(autoApp.getString(R.string.fx_rate_missing))
                    billInfoModel.copy(money = money, fee = fee, currency = "")
                }
                ledger.syncBill(outgoing, options, launch)
            } else ledger.syncBill(billInfoModel, options, launch)
            return rejected ?: result
        }
    }

    private fun syncOptions(source: BillInfoModel? = null, target: BatchTarget? = null) = LedgerSyncOptions(
        featureMultiBook = PrefManager.featureMultiBook,
        featureAssetManage = PrefManager.featureAssetManage,
        featureFee = PrefManager.featureFee,
        featureMultiCurrency = PrefManager.featureMultiCurrency,
        featureTag = PrefManager.featureTag,
        // 支持标记的协议也要收到显式的 0，才能清除之前选中的标记。旧显示偏好不影响写入。
        billFlagNotCount = true,
        billFlagNotBudget = true,
        showSuccessPopup = PrefManager.showSuccessPopup,
        bookCount = ::bookSize,
        isCreditAccount = ::isCreditAccount,
        receiptIdFilter = source?.let(::ReceiptIdFilter),
        isCurrent = if (source != null && source.id > 0) suspend {
            BillAPI.get(source.id) == source && target?.isCurrent() != false
        } else null,
    )

    suspend fun isCreditAccount(accountName: String): Boolean {
        val asset = AssetsAPI.getByName(accountName)
        return asset?.type == AssetsType.CREDIT
    }

    suspend fun bookSize(): Int = BookNameAPI.list().size
}
