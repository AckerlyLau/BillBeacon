package org.ezbook.server.refund

import org.ezbook.server.ledger.yimu.belongsToEndpoint
import org.ezbook.server.ledger.yimu.YiMuEndpoint
import com.google.gson.JsonParser
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.yimu.fingerprint
import org.ezbook.server.ledger.yimu.selectionReason
import org.ezbook.server.settings.SettingUtils

/** 与 sameVersion 一致，包括累计退款，但排除镜像行号、拉取时间和复核状态。 */
internal fun ExternalBillModel.selectionFingerprint() = fingerprint(
    remoteId, type, money, refundedAmount, time, currency.trim().uppercase(),
)

// 在建议理由前保存不可逆的来源标记，展示时只还原理由。
// 不占用回执号，未附着的后台建议（localBillId=0）本身不能授权同步。
private const val PREFIX = "selection-v4:"
private const val V3 = "selection-v3:"
private const val LEGACY = "selection-v2:"
internal fun selectionProof(version: String) = PREFIX + version + "|"

internal val RefundMatchModel.hasSelection get() =
    selectionReason.startsWith(PREFIX) || selectionReason.startsWith(V3) || selectionReason.startsWith(LEGACY)

internal fun RefundMatchModel.matchesProof(target: ExternalBillModel): Boolean {
    if (selectionReason.startsWith(V3)) {
        val prior = with(target) { fingerprint(remoteId, type, money, refundedAmount, time) }
        return selectionReason.startsWith("$V3$prior|")
    }
    if (!selectionReason.startsWith(LEGACY)) return selectionReason.startsWith(selectionProof(target.selectionFingerprint()))
    // 仅校验升级前待同步的旧凭据，避免已冲减、待补标签的退款在升级后无法续做。
    val previous = with(target) {
        val tags = JsonParser.parseString(tagsJson).asJsonArray.map { it.asString }.toSortedSet()
        fingerprint(source, remoteId, bookName, type, money, refundedAmount, category, subCategory,
            account, toAccount, fee, remark, tags, time, isExcluded, isReimburse)
    }
    return selectionReason.startsWith("$LEGACY$previous|")
}

internal fun RefundMatchModel.canReplace() =
    status in setOf("undone", "superseded", "suggested", "isolated", "failed") && writeLogIdsJson == "[]"

/** 由 putChecked 的同一事务执行。任何一项失配均连同本地账单一起回滚。 */
internal suspend fun saveSelection(
    bill: BillInfoModel, matchId: Long, version: String, previousAmount: Double? = null,
) {
    require(matchId >= 0 && bill.type == BillType.IncomeRefund && bill.extendData.isNotBlank())
    val db = Db.get()
    val matches = db.refundMatchDao()
    val audit = db.mcpWriteAuditDao()
    val target = checkNotNull(db.externalBillDao().find("yimu_mcp", bill.extendData))
    val boundary = YiMuEndpoint.lastChange()
    check(target.belongsToEndpoint(boundary) && target.eligible(bill, SettingUtils.baseCurrency()))
    check(!matches.hasUnfinishedRefund(target.remoteId, boundary) && audit.activeForBill(bill.id).isEmpty())
    val previous = matches.byLocalBill(bill.id)
    check(previous.all { it.canReplace() })
    val currentVersion = target.selectionFingerprint()
    val proof = selectionProof(currentVersion)
    if (previousAmount == null) {
        check(version == currentVersion)
    } else {
        // 重新打开草稿微调退款金额时，只能复用同一笔原单原有的有效选择。
        check(matchId == 0L && version.isEmpty() && previous.any {
            (boundary == 0L || it.createdAt > boundary) && it.status in setOf("suggested", "failed") && it.targetRemoteId == target.remoteId &&
                it.refundAmount == previousAmount && it.matchesProof(target)
        })
    }
    val now = System.currentTimeMillis()
    val selected = if (matchId > 0) {
        checkNotNull(matches.byId(matchId)).also {
            check(boundary == 0L || it.createdAt > boundary)
            check(it.status == "suggested" && it.writeLogIdsJson == "[]" && (it.localBillId == 0L || it.localBillId == bill.id))
            check(it.targetRemoteId == target.remoteId && it.refundAmount == bill.money && it.reason.startsWith(proof))
        }
    } else {
        // 手选可改选同号或另一目标。复用当前已确认来源的草稿，其余建议作废。
        val current = previous.firstOrNull {
            it.status == "suggested" && it.hasSelection && (boundary == 0L || it.createdAt > boundary)
        }
        RefundMatchModel(id = current?.id ?: 0, targetRemoteId = target.remoteId, refundAmount = bill.money,
            reason = proof, createdAt = current?.createdAt ?: now, status = "suggested")
    }
    for (old in previous) {
        if (old.id != selected.id && old.status in setOf("suggested", "failed")) {
            check(matches.update(old.copy(status = "superseded", updatedAt = now)) == 1)
        }
    }
    val row = selected.copy(localBillId = bill.id, updatedAt = now)
    if (row.id == 0L) check(matches.insert(row) > 0) else check(matches.update(row) == 1)
}
