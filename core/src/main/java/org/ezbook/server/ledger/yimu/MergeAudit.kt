package org.ezbook.server.ledger.yimu

import org.ezbook.server.db.model.BillInfoModel

/** 保存在复核记录上，来源单过期或被覆盖后仍能解释这次决策。 */
data class MergeAudit(
    val kind: String,
    val mergeMode: String,
    val winnerSide: String,
    val localBillId: Long,
    val winnerSnapshot: BillInfoModel,
    val loserSnapshot: BillInfoModel,
)
