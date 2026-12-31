package org.ezbook.server.refund

import com.google.gson.JsonParser
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.RefundMatchMetadata
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.db.model.metadata
import org.ezbook.server.ledger.yimu.YiMuEndpoint
import org.ezbook.server.ledger.yimu.belongsToEndpoint
import org.ezbook.server.ledger.yimu.fingerprint
import org.ezbook.server.settings.SettingUtils

/** 与 sameVersion 一致，包括累计退款，但排除镜像行号、拉取时间和复核状态。 */
internal fun ExternalBillModel.selectionFingerprint() = fingerprint(
    remoteId, type, money, refundedAmount, time, currency.trim().uppercase(),
)

internal val RefundMatchModel.hasSelection get() = metadata.selection != null

internal fun RefundMatchModel.matchesProof(target: ExternalBillModel): Boolean {
    val proof = metadata.selection ?: return false
    // v2/v3 旧草稿的币种需在落账前另外复验。
    val expected = with(target) {
        when (proof.version) {
            4 -> selectionFingerprint()
            3 -> fingerprint(remoteId, type, money, refundedAmount, time)
            2 -> {
                val tags = JsonParser.parseString(tagsJson).asJsonArray.map { it.asString }.toSortedSet()
                fingerprint(source, remoteId, bookName, type, money, refundedAmount, category, subCategory,
                    account, toAccount, fee, remark, tags, time, isExcluded, isReimburse)
            }
            else -> return false
        }
    }
    return proof.fingerprint == expected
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
    val proof = RefundMatchMetadata.Selection(currentVersion)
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
            check(it.targetRemoteId == target.remoteId && it.refundAmount == bill.money && it.metadata.selection == proof)
        }
    } else {
        // 手选可改选同号或另一目标。复用当前已确认来源的草稿，其余建议作废。
        val current = previous.firstOrNull {
            it.status == "suggested" && it.hasSelection && (boundary == 0L || it.createdAt > boundary)
        }
        RefundMatchModel(id = current?.id ?: 0, targetRemoteId = target.remoteId, refundAmount = bill.money,
            reason = RefundMatchMetadata(selection = proof).encode(), createdAt = current?.createdAt ?: now, status = "suggested")
    }
    for (old in previous) {
        if (old.id != selected.id && old.status in setOf("suggested", "failed")) {
            check(matches.update(old.copy(status = "superseded", updatedAt = now)) == 1)
        }
    }
    val row = selected.copy(localBillId = bill.id, updatedAt = now)
    if (row.id == 0L) check(matches.insert(row) > 0) else check(matches.update(row) == 1)
}
