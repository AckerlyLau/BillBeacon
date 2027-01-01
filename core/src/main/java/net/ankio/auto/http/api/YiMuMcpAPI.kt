package net.ankio.auto.http.api

import kotlinx.coroutines.CancellationException
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.DuplicateResolution
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.UriLauncher
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.AutoMergeSummary
import org.ezbook.server.ledger.yimu.BillQuery
import org.ezbook.server.ledger.yimu.DuplicateSnapshot
import org.ezbook.server.ledger.yimu.ReviewState
import org.ezbook.server.ledger.yimu.YiMuAdapter
import org.ezbook.server.ledger.yimu.YiMuBillLocks
import org.ezbook.server.ledger.yimu.YiMuBillPuller
import org.ezbook.server.ledger.yimu.YiMuCatalogSyncer
import org.ezbook.server.ledger.yimu.YiMuConnection
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.YiMuMcpConfigParser
import org.ezbook.server.ledger.yimu.YiMuMergeLevel
import org.ezbook.server.ledger.yimu.YiMuRemoteBills
import org.ezbook.server.ledger.yimu.YiMuReviewPipeline
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import org.ezbook.server.ledger.yimu.belongsToEndpoint
import org.ezbook.server.ledger.yimu.duplicateLocalId
import org.ezbook.server.ledger.yimu.mergePendingDuplicates
import org.ezbook.server.ledger.yimu.reconcileUncertainMirror
import org.ezbook.server.ledger.yimu.reviewMergedSources
import org.ezbook.server.ledger.yimu.reviewStatus
import org.ezbook.server.log.ServerLog
import org.ezbook.server.refund.RefundCandidateFinder
import org.ezbook.server.refund.RefundExecutor
import org.ezbook.server.refund.RefundMatchTool
import org.ezbook.server.refund.saveSelection
import org.ezbook.server.refund.selectionFingerprint
import org.ezbook.server.tools.runCatchingExceptCancel

object YiMuMcpAPI {
    fun resetForTest() = YiMuConnection.resetForTest()

    suspend fun pullAndReview(config: YiMuMcpConfig, days: Int? = null) = call(config) { client ->
        val pipeline = YiMuReviewPipeline(client, config.reviewMode, config.mergeLevel, config.silentWrite)
        YiMuBillPuller(client, pipeline).pullAndReview(days)
    }

    /** 只查当前连接的本地镜像。暂时找不到或已失效时，仍把存疑单留给用户确认。 */
    suspend fun reconcileUncertain(config: YiMuMcpConfig, localId: Long): Boolean =
        config.enabled && localId > 0 && runCatchingExceptCancel {
            reconcileUncertainMirror(localId, config.endpointChangedAt)
        }.getOrDefault(false)

    suspend fun reviewMerged(config: YiMuMcpConfig, localId: Long) {
        if (config.mergeLevel == YiMuMergeLevel.OFF.value) return
        if (!config.enabled || !config.silentWrite) {
            reviewMergedSources(localId, config.mergeLevel, null, mode = config.reviewMode, endpointChangedAt = config.endpointChangedAt)
        } else {
            call(config) { YiMuReviewPipeline(it, config.reviewMode, config.mergeLevel).afterMerge(localId) }
        }
    }

    suspend fun autoMergeDuplicates(config: YiMuMcpConfig): AutoMergeSummary = mergePendingDuplicates(config)

    suspend fun mirroredBills(start: Long, end: Long, limit: Int = -1, offset: Int = 0) =
        Db.get().externalBillDao().ledgerRange(start, end, limit, offset)

    suspend fun pendingReviews(endpointChangedAt: Long = 0L) =
        Db.get().externalBillDao().pending().filter { it.belongsToEndpoint(endpointChangedAt) }
    suspend fun applyReview(config: YiMuMcpConfig, id: Long, categoryOverride: String? = null) = call(config) {
        YiMuReviewPipeline(it).applyReviewSuggestion(id, categoryOverride)
    }
    suspend fun ignoreReview(id: Long) = YiMuReviewPipeline.ignoreReview(id)

    suspend fun bufferReviews(sinceMillis: Long, endpointChangedAt: Long = 0L): List<ExternalBillModel> =
        Db.get().externalBillDao().bufferReviews(sinceMillis).filter { it.belongsToEndpoint(endpointChangedAt) }

    /** 本地已入账的记录再次编辑后仍可能保留远端关联。批量取出对比页需要确认的范围。 */
    suspend fun duplicateLinks(reviews: List<ExternalBillModel>, endpointChangedAt: Long): Map<Long, List<String>> {
        val ids = reviews.filter { it.reviewStatus == ReviewState.DUPLICATE }.mapNotNull { it.duplicateLocalId() }
        return ids.distinct().chunked(400).flatMap {
            Db.get().mcpWriteAuditDao().ledgerLinks(it, emptyList(), endpointChangedAt)
        }.groupBy({ it.localBillId }, { it.remoteBillId })
    }

    suspend fun linkedLocalBills(remoteId: String, endpointChangedAt: Long = 0L): List<BillInfoModel> =
        Db.get().mcpWriteAuditDao().contexts(listOf(remoteId), endpointChangedAt).map { it.local }

    /** 用户确认可能同时涉及一木原单与本地已同步的另一笔。先固定父单，再一次认领所有目标。 */
    private suspend fun withDuplicate(
        config: YiMuMcpConfig, id: Long, snapshot: DuplicateSnapshot?, action: suspend () -> LedgerSyncResult,
    ): LedgerSyncResult = YiMuSyncBatch.run {
        val db = Db.get()
        val row = db.externalBillDao().byId(id) ?: return@run LedgerSyncResult.failed("复核已变更，请刷新")
        val localId = row.duplicateLocalId() ?: 0L
        YiMuBillLocks.run(localId) {
            val ids = buildSet {
                add(row.remoteId)
                snapshot?.let { addAll(it.deleteTargets) }
                if (localId > 0) db.mcpWriteAuditDao().activeForBill(localId, config.endpointChangedAt).forEach {
                    add(it.remoteBillId)
                }
            }
            YiMuBillLocks.run(remoteIds = ids) {
                if (db.externalBillDao().byId(id) != row) LedgerSyncResult.failed("复核已变更，请刷新")
                else action()
            }
        }
    }

    /** 仅忽略提示，离线可用，不据此确认一木关联。 */
    suspend fun ignoreDuplicate(
        config: YiMuMcpConfig, externalBillId: Long, snapshot: DuplicateSnapshot,
        options: LedgerSyncOptions = LedgerSyncOptions(),
    ): LedgerSyncResult = withDuplicate(config, externalBillId, snapshot) {
        YiMuRemoteBills(config).ignore(externalBillId, snapshot, options)
    }

    suspend fun resolveDuplicate(
        config: YiMuMcpConfig, externalBillId: Long, resolution: DuplicateResolution,
        options: LedgerSyncOptions = LedgerSyncOptions(), editedBill: BillInfoModel? = null,
        snapshot: DuplicateSnapshot? = null, prepareForSync: ((BillInfoModel) -> BillInfoModel)? = null,
        launcher: UriLauncher = UriLauncher { false },
    ): LedgerSyncResult = withDuplicate(config, externalBillId, snapshot) {
        YiMuRemoteBills(config).resolve(externalBillId, resolution, options, editedBill, snapshot, prepareForSync, launcher)
    }

    private suspend fun withRemote(
        remoteId: String, localBillId: Long, action: suspend () -> LedgerSyncResult,
    ): LedgerSyncResult = YiMuBillLocks.run(localBillId, listOf(remoteId)) {
        if (YiMuSyncBatch.stale(remoteId) || YiMuSyncBatch.detached(localBillId)) {
            LedgerSyncResult.failed("账单已变更，请刷新后重试")
        } else action()
    }

    suspend fun updateRemoteBill(
        config: YiMuMcpConfig, remoteId: String, editedBill: BillInfoModel, initialTags: List<String>, localBillId: Long = 0L,
        initialBill: BillInfoModel? = null, assetEnabled: Boolean = true,
    ): LedgerSyncResult = withRemote(remoteId, localBillId) {
        YiMuRemoteBills(config).update(remoteId, BillAPI.snapshot(editedBill), initialTags, localBillId,
            initialBill?.let(BillAPI::snapshot), assetEnabled)
    }

    suspend fun deleteRemoteBill(
        config: YiMuMcpConfig, remoteId: String, localBillId: Long = 0L,
    ): LedgerSyncResult = withRemote(remoteId, localBillId) {
        YiMuRemoteBills(config).delete(remoteId, localBillId)
    }

    suspend fun refundCandidates(bill: BillInfoModel, config: YiMuMcpConfig, manual: Boolean = true): List<ExternalBillModel> {
        val client = if (config.enabled) runCatchingExceptCancel { YiMuConnection.client(config) }.getOrNull() else null
        return RefundCandidateFinder(client, config.endpointChangedAt).find(bill, manual)
    }

    suspend fun matchRefund(bill: BillInfoModel, config: YiMuMcpConfig) = YiMuSyncBatch.run {
        RefundMatchTool().match(bill, refundCandidates(bill, config, manual = false), config)
    }

    /** 重新打开草稿只读取已选原单，不能从镜像重新签发选择凭据。 */
    suspend fun refundOrigin(remoteId: String, endpointChangedAt: Long) =
        Db.get().externalBillDao().find("yimu_mcp", remoteId)?.takeIf { it.belongsToEndpoint(endpointChangedAt) }

    fun refundFingerprint(row: ExternalBillModel): String = row.selectionFingerprint()

    suspend fun saveRefundDraft(
        bill: BillInfoModel, matchId: Long, selectionFingerprint: String = "", previousAmount: Double? = null,
    ): Long {
        val draft = BillAPI.snapshot(bill)
        return BillAPI.putChecked(draft) { id ->
            saveSelection(draft.copy(id = id), matchId, selectionFingerprint, previousAmount)
        }.also { if (it > 0) YiMuSyncBatch.invalidate(it) }
    }

    /** 批次从排队开始观察解绑，避免旧快照在关联消失后被当成新账单。 */
    suspend fun syncBatchContext(): kotlin.coroutines.CoroutineContext =
        kotlin.coroutines.coroutineContext[YiMuSyncBatch] ?: kotlin.coroutines.EmptyCoroutineContext

    suspend fun <T> withSyncBatch(block: suspend () -> T) = YiMuSyncBatch.run(block = block)

    suspend fun executeRefund(
        bill: BillInfoModel, config: YiMuMcpConfig, options: LedgerSyncOptions = LedgerSyncOptions(),
        launcher: UriLauncher = UriLauncher { false },
    ) = RefundExecutor(config, options.isCurrent).execute(bill) {
        YiMuAdapter { config }.syncBill(bill.copy(extendData = ""), options, launcher)
    }

    fun parseConfig(text: String) = YiMuMcpConfigParser.parse(text)

    /** 试连不替换已保存配置的会话，也不写能力、游标或失败状态。 */
    suspend fun probe(config: YiMuMcpConfig): LedgerCapabilities {
        val client = try { YiMuMcpClient(config) } catch (_: SecurityException) {
            throw McpException(McpException.Kind.AUTH, "请检查一木 MCP 地址及回环限制")
        }
        try {
            client.ping()
            return client.probeCapabilities(persist = false)
        } catch (failure: McpException) {
            ServerLog.w("YiMuMcpAPI.call failed ${failure.diagnostic()} operation=probe")
            throw failure
        }
    }

    suspend fun syncCatalog(config: YiMuMcpConfig) = call(config) { YiMuCatalogSyncer(it).sync() }
    suspend fun queryBills(config: YiMuMcpConfig, query: BillQuery) = call(config) { it.queryAllBills(query) }
    private suspend fun <T> call(
        config: YiMuMcpConfig, action: suspend (YiMuMcpClient) -> T,
    ): T = try {
        action(YiMuConnection.client(config))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val safe = when (e) {
            is McpException -> e
            is SecurityException -> McpException(McpException.Kind.AUTH, "请检查一木 MCP 地址及回环限制")
            else -> McpException(McpException.Kind.PROTOCOL, "一木 MCP 操作失败，请检查配置和数据")
        }
        ServerLog.w("YiMuMcpAPI.call failed ${safe.diagnostic()}")
        runCatchingExceptCancel {
            Db.get().ledgerSyncStateDao().recordFailure(safe.message.orEmpty(), System.currentTimeMillis())
        }
        throw safe
    }
}
