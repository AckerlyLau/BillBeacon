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
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.BillExportSignal
import org.ezbook.server.tools.projectAmount
import org.ezbook.server.tools.roundAmount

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
        failed(e.message ?: "一木操作失败，请重试")
    } catch (_: SecurityException) {
        failed("请检查一木 MCP 地址及回环限制")
    } catch (_: Exception) {
        failed("一木账单操作失败，请刷新后重试")
    }

    private suspend fun input(bill: BillInfoModel, original: ExternalBillModel? = null): BillInput {
        if (bill.type !in listOf(BillType.Income, BillType.Expend)) {
            throw McpException(McpException.Kind.TOOL, "转账或还款不支持原位修改，请在一木中处理")
        }
        // 一木仅回传币种代码。原币种和净额都没改时只提交其他差量，无须也不能假设汇率。
        val base = SettingUtils.baseCurrency()
        val amount = projectAmount(bill.money, bill.currency, base)
            ?: original?.takeIf { it.currency.isNotEmpty() && it.currency == bill.currency }
                ?.let { (it.money - it.appliedReduction()).roundAmount() }
                ?.takeIf { it == bill.money }
            ?: bill.takeIf { CurrencyService.ensureRate(it, base, persist = false) }
                ?.let { projectAmount(it.money, it.currency, base) }
            ?: throw McpException(McpException.Kind.TOOL, CurrencyService.MISSING_RATE)
        require(amount > 0 && amount.isFinite())
        return bill.asInput(splitIncome = true).copy(amount = amount)
    }

    suspend fun update(remoteId: String, bill: BillInfoModel, tags: List<String>, localId: Long) = attempt {
        require(remoteId.isNotBlank() && localId >= 0)
        val client = YiMuConnection.client(config)
        val old = client.originalForUpdate(remoteId)
        if (old.type !in setOf("expense", "income")) return@attempt failed("请在一木中编辑转账或还款记录")
        val input = input(bill, old)
        try {
            client.updateLinkedBill(remoteId, localId, input, assetEnabled = true,
                original = old.copy(tagsJson = McpJsonRpc.gson.toJson(tags)), amountIsNet = true)
        } catch (e: McpException) {
            if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) throw e
            removeRemote(remoteId)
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
            removeRemote(remoteId)
        }
        success(remoteId)
    }

    private fun BillInfoModel.withEdits(edit: BillInfoModel?) = if (edit == null) this else copy(
        cateName = edit.cateName, bookName = edit.bookName, accountNameFrom = edit.accountNameFrom, remark = edit.remark,
    )

    suspend fun resolve(
        id: Long, resolution: DuplicateResolution, options: LedgerSyncOptions, editedBill: BillInfoModel?,
        launcher: UriLauncher,
    ) = attempt {
        val row = mirrors.byId(id)?.takeIf {
            it.source == "yimu_mcp" && it.reviewState == "duplicate_suspected" && it.remoteId.isNotBlank()
        } ?: return@attempt failed("该复核项已处理或不存在")
        val local = row.duplicateLocalId()?.let { db.billInfoDao().queryId(it) }
        val remote = row.remoteId
        val commit = local != null && local.state != BillState.Synced
        // 先修复待提交父单，再创建编辑副本。写回的汇率属于本次版本，不能误判为并发修改。
        if (commit && resolution != DuplicateResolution.KEEP_REMOTE &&
            !CurrencyService.ensureRate(local, SettingUtils.baseCurrency())
        ) return@attempt failed(CurrencyService.MISSING_RATE)
        val selected = local?.withEdits(editedBill)
        suspend fun current() = options.isCurrent?.invoke() != false &&
            mirrors.byId(id)?.suggestedPatchJson == row.suggestedPatchJson &&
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
            } else edited.categoryPair()
            val input = target.asInput().copy(category = category, subCategory = subCategory,
                book = edited.bookName, account = edited.accountNameFrom, remark = edited.remark)
            YiMuConnection.client(config).forSync(::current).updateLinkedBill(target.remoteId, 0, input, true, target)
        }
        val result = when (resolution) {
            DuplicateResolution.KEEP_REMOTE -> {
                correct(row)
                success(remote)
            }
            DuplicateResolution.KEEP_BOTH -> {
                if (!commit) {
                    val own = local?.let { links.activeForBill(it.id).firstOrNull()?.remoteBillId }
                    if (selected != local && own != null) correct(YiMuConnection.client(config).originalForUpdate(own))
                    success(own ?: remote)
                }
                // 用户明确确认了新增。与手动远端编辑相同，只用 MCP，不把调起 URI 当作复核成功。
                else YiMuAdapter { config.copy(silentWrite = true, fallbackUri = false) }.syncBill(
                    requireNotNull(selected), options.copy(skipDuplicateCheck = true, isCurrent = ::current), launcher,
                )
            }
            DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL -> {
                if (local == null) return@attempt failed("本地账单不存在，无法更新一木")
                val input = input(requireNotNull(selected))
                val client = YiMuConnection.client(config).forSync(::current, ReceiptIdFilter(local))
                val existing = links.activeForBill(local.id).firstOrNull()?.remoteBillId
                if (existing != null && existing != remote) {
                    // 哨兵撞上两笔已分别存在的一木账单。先确定要保留的原单仍在，再仅移除冗余单。
                    if (commit || links.wasAdded(remote)) return@attempt failed("关联已变化，请先核对一木账单")
                    val retained = client.readOne(existing).mergeRemote(mirrors.find("yimu_mcp", existing)) ?: changedBill()
                    if (selected != local) correct(retained)
                    client.deleteBill(remote)
                    withContext(NonCancellable) {
                        db.withTransaction {
                            val winner = if (selected == local) retained else mirrors.find("yimu_mcp", existing) ?: retained
                            mirrors.upsert(winner.archiveResolution(row, local, selected, resolution))
                            YiMuSyncBatch.mirrorChanged(existing)
                        }
                    }
                    return@attempt success(existing)
                }
                val desired = if (editedBill == null) input else input.copy(tags = (row.tagNames() + input.tags).distinct())
                client.updateLinkedBill(remote, local.id, desired, true, row)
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
                if (commit && db.billInfoDao().queryId(local.id) != local) return@withTransaction false
                if (local != null && (commit || applied) && resolution != DuplicateResolution.KEEP_BOTH) {
                    linkBill(local.id, remote)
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
