package org.ezbook.server.ledger.yimu

import org.ezbook.server.constant.YiMuBillType
import android.os.SystemClock
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import kotlin.math.abs
import org.ezbook.server.tools.fingerprint

/** URI 没有远端 ID。每次调起只抵消一张在时间、金额、方向上相符的新单。 */
object YiMuSelfWrites {
    private const val WINDOW_MS = 180_000L

    // 两次内容相同的 URI 也是两张独立回执，按实例消费。
    private class Receipt(val key: String, val type: String, val amount: Double, val time: Long, val until: Long) {
        fun match(bill: ExternalBillModel): Match? {
            val delta = abs(time - bill.time)
            return if (type == bill.type && abs(amount - bill.money) <= 0.005 && delta <= WINDOW_MS) {
                Match(this, bill.remoteId, key == bill.fingerprint, delta)
            } else null
        }
    }

    private class Match(val receipt: Receipt, val remoteId: String, val exact: Boolean, val delta: Long)
    private val recent = mutableListOf<Receipt>()

    @Synchronized internal fun reset() = recent.clear()

    @Synchronized
    internal fun remember(bill: BillInfoModel, transferType: String?, now: Long = SystemClock.elapsedRealtime()) {
        recent.removeAll { it.until <= now }
        val type = transferType ?: YiMuBillType.direction(bill.type)?.code ?: return
        val account = if (transferType != null) bill.accountNameFrom else bill.accountNameFrom.ifBlank { bill.accountNameTo }
        val to = if (transferType != null) bill.accountNameTo else ""
        val key = fingerprint(bill.bookName, type, bill.money, bill.time / 60_000, account, to, bill.remark)
        recent += Receipt(key, type, bill.money, bill.time, now + WINDOW_MS)
    }

    @Synchronized
    fun contains(fingerprint: String, now: Long = SystemClock.elapsedRealtime()) =
        recent.any { it.key == fingerprint && it.until > now }

    /** 只为可能命中的新单核查镜像与写入关联。查询期间不持有回执锁，也不使用后来新增的回执。 */
    internal suspend fun consumeBatch(
        incoming: List<ExternalBillModel>,
        eligible: suspend (ExternalBillModel) -> Boolean,
    ): Set<String> {
        val receipts = synchronized(this) {
            val now = SystemClock.elapsedRealtime()
            recent.removeAll { it.until <= now }
            if (recent.isEmpty()) return emptySet()
            recent.toList()
        }
        val matches = mutableListOf<Match>()
        for (bill in incoming) {
            val options = receipts.mapNotNull { it.match(bill) }
            if (options.isNotEmpty() && eligible(bill)) matches.addAll(options)
        }
        return claim(matches, SystemClock.elapsedRealtime())
    }

    @Synchronized
    internal fun consume(bill: ExternalBillModel, now: Long = SystemClock.elapsedRealtime()): Boolean =
        claim(recent.mapNotNull { it.match(bill) }, now).isNotEmpty()

    // 整批先分配精确指纹，再按时间差由近及远。回执和远端 ID 都只能用一次。
    @Synchronized
    private fun claim(matches: List<Match>, now: Long): Set<String> {
        recent.removeAll { it.until <= now }
        if (matches.isEmpty()) return emptySet()
        val ordered = matches.sortedWith(compareByDescending<Match> { it.exact }.thenBy { it.delta }.thenBy { it.remoteId })
        return buildSet {
            for (match in ordered) {
                if (match.remoteId !in this && recent.remove(match.receipt)) add(match.remoteId)
            }
        }
    }
}
