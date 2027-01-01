package org.ezbook.server.refund

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.ezbook.server.ai.tools.CategoryTool
import org.ezbook.server.analysis.resolveBookByNameOrDefault
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.RefundMatchMetadata.Income
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.db.model.metadata
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.ledger.yimu.BillInput
import org.ezbook.server.ledger.yimu.BillPatch
import org.ezbook.server.ledger.yimu.WriteResult
import org.ezbook.server.ledger.yimu.YiMuBillLocks
import org.ezbook.server.ledger.yimu.YiMuConnection
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import org.ezbook.server.ledger.yimu.belongsToEndpoint
import org.ezbook.server.ledger.yimu.consumptionDigest
import org.ezbook.server.ledger.yimu.originDigest
import org.ezbook.server.ledger.yimu.sameVersion
import org.ezbook.server.ledger.yimu.tagNames
import org.ezbook.server.ledger.yimu.withFingerprint
import org.ezbook.server.ledger.yimu.withOrigin
import org.ezbook.server.log.ServerLog
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.roundAmount
import java.math.RoundingMode

class RefundExecutor(
    private val config: YiMuMcpConfig,
    private val isCurrent: (suspend () -> Boolean)? = null,
) {
    companion object {
        const val B = "strategy_b_tag_income"
        const val A = org.ezbook.server.ledger.yimu.ADJUST_ORIGIN
        internal const val UNVERIFIED_INCOME = "退款收入写入结果待核实，请在一木核对，勿重复入账"
        private const val DIFFERENT_CURRENCY = "原单和退款须为同一本位币，请核对币种后重新选择"
        private const val PREVIOUS_INCOME = "已有退款收入，沿用策略 B 保留原单"
        private const val DELETE_REFUSED = "一木拒绝删除原单，已回退策略 B"
        fun strategy(config: YiMuMcpConfig) = if (config.refundStrategy in listOf("strategy_a", A)) A else B
    }

    private val db get() = Db.get()
    private val matches get() = db.refundMatchDao()

    private fun failed(message: String) = LedgerSyncResult.failed(message, LedgerChannel.MCP)

    /** 无原单才走普通收入同步。已选择原单时，连接失败保留选择供重试，绝不换通道新增。 */
    suspend fun execute(
        bill: BillInfoModel,
        fallback: suspend () -> LedgerSyncResult = { LedgerSyncResult.failed("一木退款待同步") },
    ): LedgerSyncResult = YiMuBillLocks.run(bill.id, listOf(bill.extendData)) {
        executeLocked(bill, fallback)
    }

    private suspend fun executeLocked(
        bill: BillInfoModel, fallback: suspend () -> LedgerSyncResult,
    ): LedgerSyncResult {
        if (YiMuSyncBatch.detached(bill.id)) return failed("关联已变更，请核对后重新保存")
        val previous = if (bill.id > 0) matches.byLocalBill(bill.id) else emptyList()
        val boundary = config.endpointChangedAt
        previous.firstOrNull { it.status == "applied" }?.let {
            if (boundary > 0 && it.createdAt <= boundary) return failed("一木连接已更换，请核对已完成的退款")
            return if (it.targetRemoteId == bill.extendData && it.refundAmount == bill.money)
                LedgerSyncResult(true, LedgerChannel.MCP, it.targetRemoteId)
            else failed("该退款已经完成，请核对原单")
        }
        val ongoing = previous.firstOrNull { it.status == "confirmed" }
        if (bill.extendData.isBlank() && ongoing == null) {
            if (previous.any { it.status == "failed" && !it.canReplace() }) return failed("请先核对未完成的退款")
            // 未关联的退款是普通收入。统一由账本适配器按币种快照换算一次。
            return fallback()
        }
        val linkedIncome = db.mcpWriteAuditDao().activeForBill(bill.id, boundary).firstOrNull()
        if (ongoing?.needsIncomeCheck(linkedIncome != null) == true) return failed(UNVERIFIED_INCOME)
        val base = SettingUtils.baseCurrency()
        if (!config.enabled || !config.silentWrite) return failed("原单退款需要一木 MCP 静默写入，请开启后重试")
        val target = db.externalBillDao().find("yimu_mcp", bill.extendData)?.takeIf { it.belongsToEndpoint(boundary) }
            ?: return failed("未找到原消费，请刷新后重新选择")
        if (!RefundEligibility.acceptsCurrency(bill, target, base)) return failed(DIFFERENT_CURRENCY)
        val choice = ongoing ?: previous.firstOrNull { it.status in setOf("suggested", "failed") }
        if (choice != null && boundary > 0 && choice.createdAt <= boundary) {
            return failed("一木连接已更换，请重新选择原消费")
        }
        if (choice != null && (choice.targetRemoteId != target.remoteId || choice.refundAmount != bill.money ||
                choice.hasSelection && !choice.matchesProof(target))) {
            return failed("原单已变更，请核对后重新选择")
        }
        if (!RefundDetector.isRefundSignal(bill) || !target.eligible(bill, base)) return failed("原单不可退款或可退余额不足，请重新选择")
        if (linkedIncome != null && ongoing == null) return failed("已有退款收入，请核对原单")
        // 两份草稿可在首次提交前选中同一原单。拿到原单锁后重读全部退款，不能只查本笔草稿。
        suspend fun history() = matches.activeForTargets(listOf(target.remoteId), boundary)
        val active = history()
        if (active.any { it.id != ongoing?.id && it.status != "applied" }) return failed(UNVERIFIED_INCOME)
        val applied = active.filter { it.status == "applied" }
        if (!target.covers(bill.money, applied)) return failed("原单可退余额不足，请核对退款记录")
        val partial = bill.money + 0.005 < target.money - target.refundedAmount
        val adjusted = applied.filter { it.strategy == A }.sumOf { it.refundAmount }
        val expectedNet = (target.money - adjusted).roundAmount()
        val now = System.currentTimeMillis()
        val taggedOnly = choice?.metadata?.income == Income.READY && choice.strategy == B
        var match = (choice ?: RefundMatchModel(createdAt = now)).copy(
            localBillId = bill.id, targetRemoteId = target.remoteId, refundAmount = bill.money,
            strategy = if (taggedOnly) B else ongoing?.strategy ?: strategy(config), matchType = if (partial) "partial" else "full", updatedAt = now,
        )
        if (match.strategy == A && !partial && applied.any { it.strategy == B }) {
            match = match.copy(strategy = B, reason = match.metadata.withNote(PREVIOUS_INCOME).encode())
        }

        suspend fun stillCurrent() = isCurrent?.invoke() != false && SettingUtils.baseCurrency() == base &&
            history().filterNot { it.id == match.id } == applied &&
            (choice?.hasSelection != true || db.billInfoDao().queryId(bill.id)?.let {
                it.extendData == bill.extendData && it.money == bill.money && it.type == bill.type && it.currency == bill.currency
            } == true) && db.externalBillDao().find("yimu_mcp", bill.extendData)?.let {
                it.belongsToEndpoint(boundary) && it.sameVersion(target) && it.eligible(bill, base)
            } == true

        suspend fun save(state: String, error: String = "", step: Income? = null) {
            match = match.withIncome(step).copy(status = state, errorMessage = error, updatedAt = System.currentTimeMillis())
            if (match.id == 0L) match = match.copy(id = matches.insert(match))
            else check(matches.update(match) == 1)
        }

        // confirmed 仅表示已成功完成第一步。失败后按原策略续做，既不重复冲减，也不重复新增收入。
        val refund = bill.money.toBigDecimal().setScale(2, RoundingMode.HALF_UP)
        val net = (expectedNet.toBigDecimal() - refund).setScale(2, RoundingMode.HALF_UP).toDouble()
        val label = if (partial) config.partialRefundTag.ifBlank { "部分退款" } else config.refundDoneTag.ifBlank { "已退款" }
        var firstDone = ongoing != null || taggedOnly
        var verified = false
        var addingIncome = false
        return try {
            val connection = YiMuConnection.client(config)
            val remote = connection.readOne(target.remoteId)
            if (!RefundEligibility.acceptsCurrency(bill, remote, base)) return failed(DIFFERENT_CURRENCY)
            val amount = if (firstDone && match.strategy == A) net else expectedNet
            if (!remote.matchesSelection(target, amount, applied, base) || !stillCurrent()) {
                return failed("原单已变更，请核对后重新选择")
            }
            // 仅按本地累计冲减还原财务口径。原单备注、分类、账户和标签均沿用写前查询的新值。
            val original = listOf(remote.remark, remote.remark.take(100), remote.category, remote.subCategory,
                remote.bookName, remote.account, remote.toAccount)
            val client = connection.forSync(::stillCurrent, ReceiptIdFilter(bill, original))
            val unit = if (base == "CNY") "¥" else "$base "
            val annotated = if (firstDone) remote.remark else "${remote.remark} [部分退款$unit$refund]".trim()
            val tagged = McpJsonRpc.gson.toJson((remote.tagNames() + label.trim()).distinct())
            verified = true
            if (match.strategy == A && !partial) {
                try {
                    client.deleteBill(target.remoteId, bill.id)
                } catch (e: McpException) {
                    if (e.kind != McpException.Kind.TOOL || e.toolFailure != McpException.ToolFailure.OTHER) throw e
                    match = match.copy(strategy = B, reason = match.metadata.withNote(DELETE_REFUSED).encode())
                }
            }
            val removed = match.strategy == A && !partial
            if (!removed && !firstDone) {
                if (match.strategy == A) {
                    client.updateBill(target.remoteId, BillPatch(amount = net, remark = annotated), bill.id)
                } else {
                    tag(client, target, partial, bill.id)
                }
                firstDone = true
                withContext(NonCancellable) { save("confirmed", step = if (match.strategy == B) Income.READY else null) }
            }
            if (!removed) {
                if (match.strategy == A) tag(client, target, true, bill.id)
                else if (linkedIncome == null) {
                    val input = income(bill, remote)
                    // 非幂等新增先持久化待核实。取消、断连或本地回执落库失败时不得自动重发。
                    save("confirmed", UNVERIFIED_INCOME, Income.VERIFY)
                    addingIncome = true
                    client.addBill(input, bill.id)
                }
            }
            val digest = applied.firstNotNullOfOrNull { it.originDigest } ?: target.consumptionDigest()
            withContext(NonCancellable) {
                db.withTransaction {
                    if (!removed) {
                        val mirror = remote.copy(
                            id = target.id, origin = target.origin, reviewState = target.reviewState,
                            suggestedPatchJson = target.suggestedPatchJson, money = target.money,
                            refundedAmount = (target.refundedAmount + bill.money).roundAmount(),
                            remark = if (match.strategy == A) annotated else remote.remark, tagsJson = tagged,
                        )
                        check(db.externalBillDao().update(mirror.withFingerprint()) == 1)
                    }
                    val balance = (target.refundedAmount + bill.money).roundAmount()
                    match = match.withOrigin(digest, target.money, balance)
                    save("applied")
                    YiMuSyncBatch.mirrorChanged(target.remoteId)
                }
            }
            ServerLog.i("YiMu refund ok localBillId=${bill.id} strategy=${if (match.strategy == A) "A" else "B"}")
            LedgerSyncResult(true, LedgerChannel.MCP, target.remoteId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val rejected = e is McpException && (e.safeToFallback || e.kind == McpException.Kind.AUTH ||
                e.kind == McpException.Kind.TOOL && e.toolFailure != McpException.ToolFailure.TARGET_MISMATCH)
            if (addingIncome && !rejected) return failed(UNVERIFIED_INCOME)
            val error = (e as? McpException)?.message ?: "一木退款失败，请检查连接或原单后重试"
            if (verified) {
                val step = if (firstDone && match.strategy == B) Income.READY else null
                save(if (firstDone) "confirmed" else "failed", error, step)
            }
            ServerLog.w("YiMu refund failed localBillId=${bill.id} completedFirst=$firstDone")
            failed(error)
        }
    }

    /** 远端 amount 已扣 A，B 的退款收入不改变支出。累计退款可能只记录于本地。 */
    private fun ExternalBillModel.matchesSelection(
        target: ExternalBillModel, expectedNet: Double, applied: List<RefundMatchModel>, base: String,
    ): Boolean {
        if (isExcluded || money != expectedNet || applied.any { it.matchType == "full" }) return false
        val external = (target.refundedAmount - applied.sumOf { it.refundAmount }).roundAmount()
        if (external < 0 || refundedAmount != external && refundedAmount != target.refundedAmount.roundAmount()) return false
        return copy(money = target.money, refundedAmount = target.refundedAmount).sameVersion(target, base)
    }

    private suspend fun tag(client: YiMuMcpClient, target: ExternalBillModel, partial: Boolean, id: Long): WriteResult {
        val label = if (partial) config.partialRefundTag.ifBlank { "部分退款" } else config.refundDoneTag.ifBlank { "已退款" }
        return client.setBillTags(listOf(target.remoteId), add = listOf(label), createTags = true, localBillId = id)
    }

    private suspend fun income(bill: BillInfoModel, target: ExternalBillModel): BillInput {
        val book = target.bookName.ifBlank { resolveBookByNameOrDefault(bill.bookName).name }
        val books = db.bookNameDao().load()
        val bookId = books.find { it.name == book }?.remoteId ?: "".takeIf { books.isEmpty() }
        val categories = bookId?.let { db.categoryDao().loadByBookAndType(it, BillType.Income.name) }.orEmpty()
        // 一木的收入只有 category 字段，子类也须按完整路径作为一个名称发送。
        val category = CategoryTool.resolveCategoryPath(config.refundCategory, categories)
            ?: CategoryTool.fallbackCategory(CategoryTool.categoryPaths(categories)) ?: "其他"
        val summary = target.remark.ifBlank { target.category }.take(100)
        return BillInput("income", bill.money, bill.time, category, book = book,
            account = bill.accountNameFrom.ifBlank { bill.accountNameTo },
            notBudget = bill.hasFlag(BillInfoModel.FLAG_NOT_BUDGET),
            remark = "原消费退款: $summary (#${target.remoteId})", tags = listOf(config.refundTag.ifBlank { "退款" }))
    }
}
