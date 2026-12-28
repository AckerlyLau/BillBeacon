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
import org.ezbook.server.tools.projectAmount

/** 用户作出选择时看到的两侧内容。传入独立副本，避免草稿编辑改变授权对象。 */
class DuplicateSnapshot(remote: ExternalBillModel, local: BillInfoModel?) {
    internal val remote = remote.copy()
    internal val local = local?.copy()
}

private fun ExternalBillModel.sameReview(other: ExternalBillModel) =
    copy(syncedAt = 0, fingerprint = "", tagsJson = "[]") == other.copy(syncedAt = 0, fingerprint = "", tagsJson = "[]") &&
        tagNames().toSet() == other.tagNames().toSet()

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

    private fun BillInfoModel.editInput(): BillInput {
        if (type != BillType.Income && type != BillType.Expend) {
            throw McpException(McpException.Kind.TOOL, "转账或还款不支持原位修改，请在一木中处理")
        }
        require(money > 0 && money.isFinite())
        return asInput()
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
        try {
            YiMuConnection.client(config).deleteBill(remoteId, localId)
        } catch (e: McpException) {
            if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) throw e
            removeRemote(remoteId, config.endpointChangedAt)
        }
        success(remoteId)
    }

    private fun BillInfoModel.withEdits(edit: BillInfoModel?) = if (edit == null) this else copy(
        cateName = edit.cateName, bookName = edit.bookName, accountNameFrom = edit.accountNameFrom, remark = edit.remark,
    )

    /** 确认前只有精确在线查询能证明原单仍在。发生变化时更新待复核内容，保留原处理入口。 */
    private suspend fun verified(client: YiMuMcpClient, row: ExternalBillModel): ExternalBillModel {
        val live = client.readOne(row.remoteId)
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

    suspend fun resolve(
        id: Long, resolution: DuplicateResolution, options: LedgerSyncOptions, editedBill: BillInfoModel?,
        snapshot: DuplicateSnapshot?, prepareForSync: ((BillInfoModel) -> BillInfoModel)?, launcher: UriLauncher,
    ) = attempt {
        val row = mirrors.byId(id)?.takeIf {
            it.belongsToEndpoint(config.endpointChangedAt) && it.source == "yimu_mcp" &&
                it.reviewState == "duplicate_suspected" && it.remoteId.isNotBlank()
        } ?: return@attempt failed("该复核项已处理或不存在")
        val local = row.duplicateLocalId()?.let { db.billInfoDao().queryId(it) }
        if (snapshot != null && (!row.sameReview(snapshot.remote) || local != snapshot.local)) changedBill()
        val remote = row.remoteId
        val commit = local != null && local.state != BillState.Synced
        // 先修复待提交父单，再创建编辑副本。写回的汇率属于本次版本，不能误判为并发修改。
        if (commit && resolution != DuplicateResolution.KEEP_REMOTE &&
            !CurrencyService.ensureRate(local, SettingUtils.baseCurrency())
        ) return@attempt failed(CurrencyService.MISSING_RATE)
        val selected = local?.withEdits(editedBill)
        suspend fun current() = options.isCurrent?.invoke() != false &&
            mirrors.byId(id)?.let { it.remoteId == remote && it.reviewState == row.reviewState &&
                it.suggestedPatchJson == row.suggestedPatchJson && it.belongsToEndpoint(config.endpointChangedAt) } == true &&
            (local == null || db.billInfoDao().queryId(local.id) == local)
        suspend fun correct(target: ExternalBillModel) {
            val before = target.toDisplayBill()
            val edited = before.withEdits(editedBill)
            if (before == edited) return
            if (target.type !in setOf("expense", "income")) throw McpException(
                McpException.Kind.TOOL, "转账或还款不支持原位修改，请在一木中处理",
            )
            val (category, subCategory) = if (edited.cateName == before.cateName) {
                target.category to target.subCategory
            } else if (edited.type == BillType.Income) edited.cateName to "" else edited.categoryPair()
            val input = target.asInput().copy(category = category, subCategory = subCategory,
                book = edited.bookName, account = edited.accountNameFrom, remark = edited.remark)
            YiMuConnection.client(config).forSync(::current).updateLinkedBill(target.remoteId, 0, input, options.featureAssetManage, target)
        }
        val result = when (resolution) {
            DuplicateResolution.KEEP_REMOTE -> {
                val confirmed = verified(YiMuConnection.client(config), row)
                if (!current()) changedBill()
                correct(confirmed)
                success(remote)
            }
            DuplicateResolution.KEEP_BOTH -> {
                if (!commit) {
                    val own = local?.let { links.activeForBill(it.id, config.endpointChangedAt).firstOrNull()?.remoteBillId }
                    if (selected != local && own != null) correct(YiMuConnection.client(config).originalForUpdate(own))
                    success(own ?: remote)
                }
                // 用户明确确认了新增。与手动远端编辑相同，只用 MCP，不把调起 URI 当作复核成功。
                else {
                    val source = requireNotNull(selected)
                    val send = prepareForSync?.invoke(source) ?: source.copy().apply {
                        if (!options.featureFee) fee = 0.0
                        if (!options.featureAssetManage) {
                            accountNameFrom = ""
                            accountNameTo = ""
                            if (type == BillType.Transfer) type = BillType.Expend
                        }
                    }
                    YiMuAdapter { config.copy(silentWrite = true, fallbackUri = false) }.syncBill(
                        send, options.copy(skipDuplicateCheck = true, isCurrent = ::current,
                            receiptIdFilter = ReceiptIdFilter(source)), launcher,
                    )
                }
            }
            DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL -> {
                if (local == null) return@attempt failed("本地账单不存在，无法更新一木")
                requireNotNull(selected)
                val client = YiMuConnection.client(config).forSync(::current, ReceiptIdFilter(local))
                val existing = links.activeForBill(local.id, config.endpointChangedAt).firstOrNull()?.remoteBillId
                if (existing != null && existing != remote) {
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
                    client.forSync { current() && mirrors.byId(id)?.sameReview(row) == true }.deleteBill(remote)
                    withContext(NonCancellable) {
                        db.withTransaction {
                            val winner = if (selected == local) retained else mirrors.find("yimu_mcp", existing) ?: retained
                            mirrors.upsert(winner.archiveResolution(row, local, selected, resolution))
                            YiMuSyncBatch.mirrorChanged(existing)
                        }
                    }
                    return@attempt success(existing)
                }
                val amount = projectAmount(selected.money, selected.currency, SettingUtils.baseCurrency())
                    ?: return@attempt failed(CurrencyService.MISSING_RATE)
                val input = selected.editInput()
                val desired = input.copy(amount = amount, tags = (row.tagNames() + input.tags).distinct())
                client.updateLinkedBill(remote, local.id, desired, options.featureAssetManage, row)
                success(remote)
            }
        }
        if (!result.success) return@attempt result
        val applied = resolution == DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL
        val archived = withContext(NonCancellable) {
            db.withTransaction {
                val latest = mirrors.byId(id) ?: return@withTransaction false
                if (latest.reviewState != "duplicate_suspected" ||
                    latest.suggestedPatchJson != row.suggestedPatchJson) return@withTransaction false
                if (local != null && db.billInfoDao().queryId(local.id) != local) return@withTransaction false
                if (resolution == DuplicateResolution.KEEP_REMOTE && editedBill == null && !latest.sameReview(row))
                    return@withTransaction false
                if (local != null && (commit || applied) && resolution != DuplicateResolution.KEEP_BOTH) {
                    linkBill(local.id, remote, endpointChangedAt = config.endpointChangedAt)
                }
                if (commit) {
                    val final = if (resolution == DuplicateResolution.KEEP_REMOTE) local else requireNotNull(selected)
                    if (final != local) db.billInfoDao().update(final)
                    db.billInfoDao().updateStatus(local.id, BillState.Synced)
                }
                mirrors.update(latest.archiveResolution(row, local, selected, resolution))
                YiMuSyncBatch.mirrorChanged(remote)
                true
            }
        }
        if (!archived) return@attempt failed("账单已变更，请刷新后核对")
        if (commit) BillExportSignal.notifyCommitted()
        result
    }
}
