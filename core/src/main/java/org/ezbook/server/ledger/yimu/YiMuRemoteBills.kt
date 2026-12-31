package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.currency.CurrencyService
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.DuplicateResolution
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.UriLauncher
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.log.ServerLog
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.BillExportSignal

/** 用户作出选择时看到的两侧内容。传入独立副本，避免草稿编辑改变授权对象。 */
class DuplicateSnapshot(remote: ExternalBillModel, local: BillInfoModel?, linkedRemoteIds: Collection<String> = emptyList()) {
    internal val remote = remote.copy()
    internal val local = local?.copy()
    internal val deleteTargets = if (local == null) setOf(remote.remoteId) else linkedRemoteIds.toSet() + remote.remoteId
    val hasOtherRemote get() = deleteTargets.size > 1
}

private fun ExternalBillModel.sameReview(other: ExternalBillModel) =
    copy(syncedAt = 0, fingerprint = "", tagsJson = "[]") == other.copy(syncedAt = 0, fingerprint = "", tagsJson = "[]") &&
        tagNames().toSet() == other.tagNames().toSet()

private fun ExternalBillModel.sameDecision(other: ExternalBillModel) =
    id == other.id && source == other.source && remoteId == other.remoteId &&
        reviewState == other.reviewState && suggestedPatchJson == other.suggestedPatchJson

/** 展示 ID 永不参与写入。直接编辑/删除只改变远端投影，缓冲区历史保持原样。 */
internal class YiMuRemoteBills(private val config: YiMuMcpConfig) {
    private val db get() = Db.get()
    private val mirrors get() = db.externalBillDao()
    private val links get() = db.mcpWriteAuditDao()

    private fun failed(message: String) = LedgerSyncResult.failed(message, LedgerChannel.MCP)
    private fun success(remoteId: String) = LedgerSyncResult(true, LedgerChannel.MCP, remoteId)

    private suspend fun attempt(action: suspend () -> LedgerSyncResult): LedgerSyncResult = try {
        action()
    } catch (e: CancellationException) {
        throw e
    } catch (e: McpException) {
        ServerLog.w("YiMuRemoteBills failed ${e.diagnostic()} failure=${e.toolFailure}")
        failed(e.message ?: "一木操作失败，请重试")
    } catch (_: SecurityException) {
        ServerLog.w("YiMuRemoteBills failed kind=AUTH")
        failed("请检查一木 MCP 地址及回环限制")
    } catch (_: Exception) {
        ServerLog.w("YiMuRemoteBills failed kind=UNAVAILABLE")
        failed("一木账单操作失败，请刷新后重试")
    }

    private fun BillInfoModel.editInput(): BillInput = with(standaloneRefund(config)) {
        if (type != BillType.Income && type != BillType.Expend) {
            throw McpException(McpException.Kind.TOOL, "转账或还款不支持原位修改，请在一木中处理")
        }
        require(money > 0 && money.isFinite())
        asInput()
    }

    suspend fun update(
        remoteId: String, bill: BillInfoModel, tags: List<String>, localId: Long,
        initial: BillInfoModel?, assetEnabled: Boolean,
    ) = attempt {
        require(remoteId.isNotBlank() && localId >= 0)
        val client = YiMuConnection.client(config)
        val old = if (initial == null) {
            client.originalForUpdate(remoteId).copy(tagsJson = McpJsonRpc.gson.toJson(tags))
        } else {
            // 保存前精确回读；查询缺单不等于写接口确认删除，不能据此解除本地关联。
            val live = client.readOne(remoteId)
            val cached = mirrors.find("yimu_mcp", remoteId)?.takeIf { it.belongsToEndpoint(config.endpointChangedAt) }
            live.mergeRemote(cached, endpointChangedAt = config.endpointChangedAt) ?: changedBill()
        }
        if (old.type !in setOf("expense", "income")) return@attempt failed("请在一木中编辑转账或还款记录")
        // 远端编辑器展示的是一木原币净额。仅本地新建/提交的账单需要按汇率投影。
        val draft = bill.editInput()
        val input = if (initial == null) draft else client.editorInput(
            initial.editInput().copy(tags = tags), draft, old, assetEnabled,
        )
        try {
            client.updateLinkedBill(remoteId, localId, input, assetEnabled, original = old, amountIsNet = true)
        } catch (e: McpException) {
            if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) throw e
            removeRemote(remoteId, config.endpointChangedAt)
            return@attempt LedgerSyncResult(false, LedgerChannel.MCP, remoteMissing = true, reason = "一木账单已删除，请刷新")
        }
        success(remoteId)
    }

    suspend fun delete(remoteId: String, localId: Long) = attempt {
        require(remoteId.isNotBlank() && localId >= 0)
        deleteConfirmed(YiMuConnection.client(config), remoteId, localId)
        success(remoteId)
    }

    private suspend fun deleteConfirmed(client: YiMuMcpClient, remoteId: String, localId: Long = 0L) {
        try {
            client.deleteBill(remoteId, localId)
        } catch (e: McpException) {
            if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) throw e
            withContext(NonCancellable) {
                YiMuEndpoint.checkCurrent(config.endpointChangedAt)
                removeRemote(remoteId, config.endpointChangedAt)
            }
        }
    }

    /** 删除前一次性检查整组。每次一木确认只清该笔镜像与关联，整组成功后才能删除本地来源。 */
    private suspend fun discardBoth(
        row: ExternalBillModel, local: BillInfoModel?, options: LedgerSyncOptions, snapshot: DuplicateSnapshot?,
    ): LedgerSyncResult {
        val endpoint = config.endpointChangedAt
        val bills = db.billInfoDao()
        if (local != null && local.groupId != -1L) changedBill()
        val localId = row.duplicateLocalId()
        val children = local?.let { bills.queryGroup(it.id) }.orEmpty()
        suspend fun linkedIds() = local?.let {
            links.activeForBill(it.id, endpoint).map { link -> link.remoteBillId }
        }.orEmpty().toMutableSet()
        val remainingLinks = linkedIds()
        val targets = linkedSetOf(row.remoteId) + remainingLinks
        // 比较完整编号集合，不能把确认期间新增或替换的关联单一起删掉。
        if (snapshot != null && targets != snapshot.deleteTargets) changedBill()

        suspend fun checkCurrent(checkReview: Boolean) {
            if (options.isCurrent?.invoke() == false) changedBill()
            YiMuEndpoint.checkCurrent(endpoint)
            if (checkReview) {
                val current = mirrors.byId(row.id) ?: changedBill()
                if (!current.belongsToEndpoint(endpoint) || !current.sameReview(row)) changedBill()
            }
            if (localId?.let { bills.queryId(it) } != local || linkedIds() != remainingLinks) changedBill()
            if (local != null && bills.queryGroup(local.id) != children) changedBill()
        }
        suspend fun checkRefund(id: String) {
            val cached = mirrors.find("yimu_mcp", id)?.takeIf { it.belongsToEndpoint(endpoint) }
            if ((cached?.refundedAmount ?: 0.0) > 0 || db.refundMatchDao().hasActiveLink(0, id, endpoint)) {
                throw McpException(McpException.Kind.TOOL, "账单已关联退款，无法全部删除，请在一木中核对")
            }
        }
        db.withTransaction {
            checkCurrent(checkReview = true)
            targets.forEach { checkRefund(it) }
        }
        val client = YiMuConnection.client(config)
        // 先核对整组的实时退款，再开始第一笔不可逆删除。
        val missing = mutableSetOf<String>()
        for (id in targets) {
            val current = client.reviewTargetOrNull(id)
            if (current == null) {
                missing += id
            } else if (current.refundedAmount > 0) {
                throw McpException(McpException.Kind.TOOL, "账单已关联退款，无法全部删除，请在一木中核对")
            }
        }
        for (id in targets) {
            // 首笔确认后原复核行已经消失，后续只能依赖尚未删除的关联与原本地快照。
            val first = id == row.remoteId
            suspend fun ready(): Boolean {
                checkCurrent(checkReview = first)
                if (first) targets.forEach { checkRefund(it) } else checkRefund(id)
                return true
            }
            if (id in missing) {
                db.withTransaction {
                    ready()
                    removeRemote(id, endpoint)
                }
            } else deleteConfirmed(client.forSync(::ready), id)
            remainingLinks.remove(id)
        }
        withContext(NonCancellable) {
            db.withTransaction {
                checkCurrent(checkReview = false)
                // 同批其他请求等待期间，早先确认的镜像可能被在途查询再次写入。
                for (id in targets) {
                    if (mirrors.find("yimu_mcp", id)?.belongsToEndpoint(endpoint) == true) mirrors.delete("yimu_mcp", id)
                    YiMuSyncBatch.mirrorChanged(id)
                }
                if (local != null) {
                    if (bills.deleteId(local.id) != 1) changedBill()
                    bills.deleteGroup(local.id)
                    for (bill in children + local) {
                        links.deleteForBill(bill.id)
                        YiMuSyncBatch.invalidate(bill.id)
                    }
                }
            }
        }
        return success(row.remoteId)
    }

    private fun BillInfoModel.withEdits(edit: BillInfoModel?) = if (edit == null) this else copy(
        cateName = edit.cateName, bookName = edit.bookName, accountNameFrom = edit.accountNameFrom, remark = edit.remark,
    )

    /** 只从展示时的原值判断是否修改，不把后来刷新的一木字段当作用户编辑。 */
    private fun ExternalBillModel.correction(edit: BillInfoModel?, assetEnabled: Boolean): BillInput? {
        if (edit == null) return null
        val before = toDisplayBill()
        val edited = before.withEdits(edit)
        if (before == edited) return null
        if (type !in setOf("expense", "income")) throw McpException(
            McpException.Kind.TOOL, "转账或还款不支持原位修改，请在一木中处理",
        )
        val (parent, child) = when {
            edited.cateName.isBlank() || edited.cateName == before.cateName -> category to subCategory
            edited.type == BillType.Income -> edited.cateName to ""
            else -> edited.categoryPair()
        }
        val original = asInput()
        return original.copy(
            category = parent, subCategory = child, book = edited.bookName.ifBlank { bookName },
            account = edited.accountNameFrom.takeIf { assetEnabled && it.isNotBlank() } ?: account,
            remark = edited.remark,
        ).takeUnless { it == original }
    }

    /** 确认前只有精确在线查询能证明原单仍在。发生变化时更新待复核内容，保留原处理入口。 */
    private suspend fun verified(client: YiMuMcpClient, row: ExternalBillModel): ExternalBillModel {
        val live = client.reviewTarget(row.remoteId)
        val latest = live.mergeRemote(row, endpointChangedAt = config.endpointChangedAt) ?: changedBill()
        // 未完成的退款会让普通刷新保留旧镜像，不能据此确认可操作。
        if (latest === row) changedBill()
        if (!latest.sameReview(row) || live.refundedAmount != row.refundedAmount) {
            db.withTransaction {
                if (mirrors.byId(row.id)?.sameReview(row) == true) mirrors.update(latest)
            }
            changedBill()
        }
        if (mirrors.byId(row.id)?.sameReview(row) != true) changedBill()
        return latest
    }

    suspend fun ignore(id: Long, snapshot: DuplicateSnapshot, options: LedgerSyncOptions) = attempt {
        db.withTransaction {
            YiMuEndpoint.checkCurrent(config.endpointChangedAt)
            val row = mirrors.byId(id) ?: changedBill()
            val localId = row.duplicateLocalId()
            if (options.isCurrent?.invoke() == false || !row.belongsToEndpoint(config.endpointChangedAt) ||
                row.source != "yimu_mcp" || row.reviewStatus != ReviewState.DUPLICATE ||
                !row.sameDecision(snapshot.remote) || localId?.let { db.billInfoDao().queryId(it) } != snapshot.local
            ) changedBill()
            val data = row.reviewPayload().evidence().copy(ignoredLocalBillId = localId)
            mirrors.update(row.withReviewData(data, ReviewState.IGNORED))
            YiMuSyncBatch.mirrorChanged(row.remoteId)
            success(row.remoteId)
        }
    }

    suspend fun resolve(
        id: Long, resolution: DuplicateResolution, options: LedgerSyncOptions, editedBill: BillInfoModel?,
        snapshot: DuplicateSnapshot?, prepareForSync: ((BillInfoModel) -> BillInfoModel)?, launcher: UriLauncher,
    ) = attempt {
        val row = mirrors.byId(id)?.takeIf {
            it.belongsToEndpoint(config.endpointChangedAt) && it.source == "yimu_mcp" &&
                it.reviewStatus == ReviewState.DUPLICATE && it.remoteId.isNotBlank()
        } ?: return@attempt failed("该复核项已处理或不存在")
        val localId = row.duplicateLocalId()
        val local = localId?.let { db.billInfoDao().queryId(it) }
        YiMuEndpoint.checkCurrent(config.endpointChangedAt)
        val shown = snapshot?.remote ?: row
        if (snapshot != null && (!shown.belongsToEndpoint(config.endpointChangedAt) ||
                !row.sameDecision(shown) || local != snapshot.local)) changedBill()
        if (!row.sameReview(shown)) changedBill()

        // 写回的汇率属于本次版本，先修复待提交父单，再创建编辑副本。
        val usesLocal = resolution == DuplicateResolution.KEEP_BOTH || resolution == DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL
        if (usesLocal && local != null && local.state != BillState.Synced &&
            !CurrencyService.ensureRate(local, SettingUtils.baseCurrency())
        ) return@attempt failed(CurrencyService.MISSING_RATE)
        val decision = Resolution(row, localId, local, options, editedBill, resolution)
        when (resolution) {
            DuplicateResolution.KEEP_REMOTE -> decision.keepRemote()
            DuplicateResolution.KEEP_BOTH -> decision.keepBoth(prepareForSync, launcher)
            DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL -> decision.updateWithLocal()
            DuplicateResolution.DISCARD_BOTH -> discardBoth(row, local, options, snapshot)
        }
    }

    /** 一次决议只持有本次展示的快照和副本。各分支共用写前核验和同一套归档事务。 */
    private inner class Resolution(
        val row: ExternalBillModel,
        val localId: Long?,
        val local: BillInfoModel?,
        val options: LedgerSyncOptions,
        val editedBill: BillInfoModel?,
        val resolution: DuplicateResolution,
    ) {
        private val commit = local != null && local.state != BillState.Synced
        private val remote = row.remoteId
        private val selected = when (resolution) {
            DuplicateResolution.KEEP_BOTH, DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL -> local?.withEdits(editedBill)
            else -> local
        }
        private val correction = if (resolution == DuplicateResolution.KEEP_REMOTE)
            row.correction(editedBill, options.featureAssetManage) else null

        private suspend fun current() = options.isCurrent?.invoke() != false &&
            mirrors.byId(row.id)?.let { it.sameDecision(row) && it.belongsToEndpoint(config.endpointChangedAt) &&
                (correction == null || it.sameReview(row)) } == true &&
            localId?.let { db.billInfoDao().queryId(it) } == local
        private suspend fun correct(
            target: ExternalBillModel, input: BillInput? = target.correction(editedBill, options.featureAssetManage),
        ) {
            if (input == null) return
            val checked = YiMuConnection.client(config).forSync(::current)
            checked.reviewWrite(target.remoteId) {
                checked.updateLinkedBill(target.remoteId, 0, input, options.featureAssetManage, target)
            }
        }

        suspend fun keepRemote(): LedgerSyncResult {
            val confirmed = verified(YiMuConnection.client(config), row)
            if (!current()) changedBill()
            correct(confirmed, correction)
            return archive(success(remote))
        }

        suspend fun keepBoth(prepareForSync: ((BillInfoModel) -> BillInfoModel)?, launcher: UriLauncher): LedgerSyncResult {
            if (!commit) {
                val own = local?.let { links.activeForBill(it.id, config.endpointChangedAt).firstOrNull()?.remoteBillId }
                if (selected != local && own != null) correct(YiMuConnection.client(config).originalForUpdate(own))
                return archive(success(own ?: remote))
            }
            // 用户明确确认了新增。只用 MCP，不把调起 URI 当作复核成功。
            val source = requireNotNull(selected)
            val send = prepareForSync?.invoke(source) ?: source.copy().apply {
                if (!options.featureFee) fee = 0.0
                if (!options.featureAssetManage) {
                    accountNameFrom = ""
                    accountNameTo = ""
                    if (type == BillType.Transfer) type = BillType.Expend
                }
            }
            val result = YiMuAdapter { config.copy(silentWrite = true, fallbackUri = false) }.syncBill(
                send, options.copy(skipDuplicateCheck = true, isCurrent = ::current,
                    receiptIdFilter = ReceiptIdFilter(source)), launcher,
            )
            return if (result.success) archive(result) else result
        }

        suspend fun updateWithLocal(): LedgerSyncResult {
            if (local == null || selected == null) return failed("本地账单不存在，无法更新一木")
            val client = YiMuConnection.client(config).forSync(::current, ReceiptIdFilter(local))
            val existing = links.activeForBill(local.id, config.endpointChangedAt).firstOrNull()?.remoteBillId
            if (existing != null && existing != remote) return removeDuplicate(client, existing, local)
            val confirmed = verified(client, row)
            val input = selected.editInput().forTarget(selected, confirmed, SettingUtils.baseCurrency())
            val desired = input.copy(tags = (confirmed.tagNames() + input.tags).distinct())
            client.reviewWrite(remote) {
                client.updateLinkedBill(remote, local.id, desired, options.featureAssetManage, confirmed)
            }
            return archive(success(remote))
        }

        private suspend fun removeDuplicate(
            client: YiMuMcpClient, existing: String, local: BillInfoModel,
        ): LedgerSyncResult {
            // 哨兵撞上两笔已分别存在的一木账单。先确定要保留的原单仍在，再仅移除冗余单。
            if (commit || links.wasAdded(remote, config.endpointChangedAt)) changedBill()
            val previous = mirrors.find("yimu_mcp", existing)?.takeIf { it.belongsToEndpoint(config.endpointChangedAt) }
            val retained = if (previous != null) verified(client, previous)
                else client.readOne(existing).mergeRemote(null, endpointChangedAt = config.endpointChangedAt) ?: changedBill()
            if (!retained.matchesLinkedBill(local) || retained.refundedAmount > 0 ||
                db.refundMatchDao().hasActiveLink(0, existing, config.endpointChangedAt)
            ) changedBill()
            // 有修正时先核实待删单，再改保留单。删除前最后一次回读不能被其他请求隔开。
            if (selected != local) {
                verified(client, row)
                correct(retained)
            }
            val target = verified(client, row)
            if (target.refundedAmount > 0 || db.refundMatchDao().hasActiveLink(0, remote, config.endpointChangedAt) ||
                links.wasAdded(remote, config.endpointChangedAt) ||
                links.activeForBill(local.id, config.endpointChangedAt).none { it.remoteBillId == existing }
            ) changedBill()
            client.forSync { current() && mirrors.byId(row.id)?.sameReview(row) == true }.deleteBill(remote)
            withContext(NonCancellable) {
                db.withTransaction {
                    val winner = if (selected == local) retained else mirrors.find("yimu_mcp", existing) ?: retained
                    mirrors.upsert(winner.archiveResolution(row, local, selected, resolution))
                    YiMuSyncBatch.mirrorChanged(existing)
                }
            }
            return success(existing)
        }

        private suspend fun archive(result: LedgerSyncResult): LedgerSyncResult {
            val applied = resolution == DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL
            val archived = withContext(NonCancellable) {
                db.withTransaction {
                    if (options.isCurrent?.invoke() == false) return@withTransaction false
                    YiMuEndpoint.checkCurrent(config.endpointChangedAt)
                    val latest = mirrors.byId(row.id) ?: return@withTransaction false
                    if (!latest.sameDecision(row) || !latest.belongsToEndpoint(config.endpointChangedAt) ||
                        localId?.let { db.billInfoDao().queryId(it) } != local
                    ) return@withTransaction false
                    if (local != null && (commit || applied) && resolution != DuplicateResolution.KEEP_BOTH) {
                        // 保留或更新已有原单只建立关联，不能在下一次拉取时被误判为本机新增。
                        linkBill(local.id, remote, "link", config.endpointChangedAt)
                    }
                    if (local != null && commit) {
                        val final = if (resolution == DuplicateResolution.KEEP_REMOTE) local else requireNotNull(selected)
                        if (final != local) db.billInfoDao().update(final)
                        db.billInfoDao().updateStatus(local.id, BillState.Synced)
                    }
                    mirrors.update(latest.archiveResolution(row, local, selected, resolution))
                    YiMuSyncBatch.mirrorChanged(remote)
                    true
                }
            }
            if (!archived) return failed("账单已变更，请刷新后核对")
            if (commit) BillExportSignal.notifyCommitted()
            return result
        }
    }
}
