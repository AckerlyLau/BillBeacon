/*
 * Copyright (C) 2023 ankio(ankio@ankio.net)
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

package org.ezbook.server.analysis

import androidx.room.withTransaction
import com.google.gson.JsonParser
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.YiMuBillType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.baseAmountOrNull
import org.ezbook.server.log.ServerLog
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.CategoryPath
import java.math.BigDecimal

data class DedupCandidate(
    val direction: String,
    val baseAmount: Double,
    val time: Long,
    val currencyCode: String = "",
    val bookName: String = "",
    val accountFrom: String = "",
    val accountTo: String = "",
    val rawAccountFrom: String = "",
    val rawAccountTo: String = "",
    val shopName: String = "",
    val shopItem: String = "",
    val remark: String = "",
    val cateName: String = "",
    val tags: List<String> = emptyList(),
    // 只有本地外币快照持有第二对金额和币种。不能把换算后的金额再标成原币。
    val originalAmount: Double? = null,
    val originalCurrencyCode: String = "",
    val uncertain: Boolean = false,
    // 本地退款在常规去重中归到收入方向，但不能作为存疑转账的到账凭据。
    val refund: Boolean = false,
)

fun BillInfoModel.toDedupCandidate(baseCurrency: String): DedupCandidate? {
    val direction = YiMuBillType.direction(type)?.code ?: return null
    val projected = baseAmountOrNull(baseCurrency) ?: return null
    val foreign = currency.takeIf { it.isNotBlank() }?.let { currencyCode().trim().uppercase() }
        ?.takeUnless { it.equals(baseCurrency, true) }
    return DedupCandidate(
        direction, projected, time,
        currencyCode = baseCurrency.trim().uppercase(),
        originalAmount = foreign?.let { money }, originalCurrencyCode = foreign.orEmpty(),
        bookName = bookName, accountFrom = accountNameFrom, accountTo = accountNameTo,
        rawAccountFrom = rawAccountNameFrom, rawAccountTo = rawAccountNameTo,
        shopName = shopName, shopItem = shopItem, remark = remark, cateName = cateName, tags = getTagList(),
        uncertain = isUncertain(), refund = type == BillType.IncomeRefund,
    )
}

fun ExternalBillModel.toDedupCandidate(baseCurrency: String = DefaultData.SETTING_BASE_CURRENCY): DedupCandidate? {
    val direction = type.trim().lowercase()
    if (direction !in listOf("expense", "income", "transfer", "repayment") || !money.isFinite()) return null
    return DedupCandidate(
        direction, money, time, currencyCode = currency.trim().ifBlank { baseCurrency }.uppercase(),
        bookName = bookName, accountFrom = account, accountTo = toAccount,
        remark = remark, cateName = CategoryPath.join(category, subCategory),
        tags = runCatching { JsonParser.parseString(tagsJson).asJsonArray.map { it.asString } }.getOrDefault(emptyList()),
    )
}

/** 存疑转账只识别到一张卡时，用它核对收支。展示名与原始名必须整侧选择。 */
private fun useTransferDestination(
    income: Boolean, from: String, rawFrom: String, to: String, rawTo: String,
): Boolean {
    val hasFrom = from.isNotBlank() || rawFrom.isNotBlank()
    val hasTo = to.isNotBlank() || rawTo.isNotBlank()
    return if (hasFrom == hasTo) income else hasTo
}

internal fun BillInfoModel.transferAccountFor(target: BillType): Pair<String, String> {
    val destination = if (isUncertain() && type == BillType.Transfer &&
        (target == BillType.Income || target == BillType.Expend)
    ) {
        useTransferDestination(target == BillType.Income, accountNameFrom, rawAccountNameFrom, accountNameTo, rawAccountNameTo)
    } else target == BillType.Income || target == BillType.IncomeRefund
    return if (destination) accountNameTo to rawAccountNameTo else accountNameFrom to rawAccountNameFrom
}

/** 远端复核、写前检查和本地多渠道合并共用同一组互斥条件。 */
object DuplicateDetector {
    private val tolerance = BigDecimal("0.005")
    private val cardDigits = Regex("""\d{3,}(?:[ -]\d{3,})*""")
    private fun String.explicitBook() = trim().takeUnless { it.isEmpty() || it == "默认账本" }

    fun isPotentialDuplicate(a: DedupCandidate, b: DedupCandidate, windowMillis: Long): Boolean {
        val distance = maxOf(a.time, b.time) - minOf(a.time, b.time)
        if (distance !in 0..windowMillis) return false
        if (a.direction == b.direction) return samePayment(a, b)
        if (a.uncertain == b.uncertain) return false

        val pending = if (a.uncertain) a else b
        val confirmed = if (a.uncertain) b else a
        if (pending.refund || confirmed.refund) return false
        val compatible = when (pending.direction) {
            "expense" -> confirmed.direction == "transfer" || confirmed.direction == "repayment"
            "income" -> confirmed.direction == "transfer"
            "transfer" -> confirmed.direction == "expense" ||
                confirmed.direction == "income" || confirmed.direction == "repayment"
            else -> false
        }
        return compatible && samePayment(a.alignedForTransfer(b), b.alignedForTransfer(a))
    }

    // 将单账户收支放到待核对的一侧，转账、还款自身始终保留两侧完整证据。
    private fun DedupCandidate.alignedForTransfer(other: DedupCandidate): DedupCandidate {
        if (direction != "income" && direction != "expense") return this
        val destination = if (other.uncertain && other.direction == "transfer") {
            useTransferDestination(
                direction == "income", other.accountFrom, other.rawAccountFrom, other.accountTo, other.rawAccountTo,
            )
        } else direction == "income"
        val account = accountFrom.ifBlank { accountTo }
        val raw = rawAccountFrom.ifBlank { rawAccountTo }
        return if (destination) copy(accountFrom = "", rawAccountFrom = "", accountTo = account, rawAccountTo = raw)
        else copy(accountFrom = account, rawAccountFrom = raw, accountTo = "", rawAccountTo = "")
    }

    internal fun sameAmountAndCurrency(a: DedupCandidate, b: DedupCandidate): Boolean {
        if (!a.baseAmount.isFinite() || !b.baseAmount.isFinite()) return false
        fun near(left: Double, right: Double) = left.isFinite() && right.isFinite() &&
            (left.toBigDecimal() - right.toBigDecimal()).abs() <= tolerance
        val left = a.originalAmount
        val right = b.originalAmount
        if (left != null && right != null) return a.originalCurrencyCode.equals(b.originalCurrencyCode, true) && near(left, right)
        if (left != null && a.originalCurrencyCode.equals(b.currencyCode, true)) return near(left, b.baseAmount)
        if (right != null && b.originalCurrencyCode.equals(a.currencyCode, true)) return near(a.baseAmount, right)
        // 异币等值的旧快照可能只是默认汇率 1，不能仅凭同额认领。
        return a.currencyCode.equals(b.currencyCode, true) && left != a.baseAmount && right != b.baseAmount &&
            near(a.baseAmount, b.baseAmount)
    }

    /** 转账识别可配对方向相反的入账和出账，仍需核对同一笔金额、账本和同侧账户。 */
    internal fun samePayment(a: DedupCandidate, b: DedupCandidate): Boolean {
        if (!sameAmountAndCurrency(a, b)) return false
        val bookA = a.bookName.explicitBook()
        val bookB = b.bookName.explicitBook()
        if (bookA != null && bookB != null && bookA != bookB) return false
        // 存疑单不能因另一侧只写了通用钱包名，就忽略映射前后本已矛盾的卡号。
        if ((a.uncertain || b.uncertain) && (!a.consistentCards() || !b.consistentCards())) return false
        // 单账户收支在旧记录中可能只填写了转入侧。与一木提交时选取账户的顺序保持一致。
        val single = a.direction == b.direction && (a.direction == "expense" || a.direction == "income")
        fun account(from: String, to: String) = if (single && from.isBlank()) to else from
        return compatibleSide(
            account(a.accountFrom, a.accountTo), account(a.rawAccountFrom, a.rawAccountTo),
            account(b.accountFrom, b.accountTo), account(b.rawAccountFrom, b.rawAccountTo),
        ) && compatibleSide(a.accountTo, a.rawAccountTo, b.accountTo, b.rawAccountTo)
    }

    private fun DedupCandidate.consistentCards() =
        compatibleAccount(accountFrom, rawAccountFrom) && compatibleAccount(accountTo, rawAccountTo)

    // 不同渠道可能只有一方记录了映射前的卡号，必须交叉检查同一侧的原始和展示账户。
    private fun compatibleSide(a: String, rawA: String, b: String, rawB: String) =
        compatibleAccount(a, b) && compatibleAccount(a, rawB) &&
            compatibleAccount(rawA, b) && compatibleAccount(rawA, rawB)

    internal fun compatibleAccount(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank() || a == b) return true
        // 形如 6222****1234 的掩码账户只取末段，完整卡号则不能仅按相同尾号合并。
        fun number(value: String) = cardDigits.findAll(value).lastOrNull()?.value?.filter { it.isDigit() }
        val left = number(a) ?: return true
        val right = number(b) ?: return true
        if (left.length > 4 && right.length > 4) return left == right
        return left.endsWith(right) || right.endsWith(left)
    }

    fun completenessScore(c: DedupCandidate): Int {
        var score = 0
        val category = c.cateName.trim()
        if (category.isNotEmpty() && category !in listOf("其他", "其它", "未分类")) {
            score += 3
            if (category.substringAfter('-', "").isNotBlank()) score++
        }
        if (c.accountFrom.isNotBlank() || c.accountTo.isNotBlank()) score += 2
        if (c.direction == "transfer" && c.accountTo.isNotBlank()) score++
        if (c.shopName.isNotBlank()) score += 2
        if (c.shopItem.isNotBlank()) score += 2
        val note = c.remark.trim()
        if (note.isNotEmpty() && (note != c.shopName.trim() || note.length >= 4)) score++
        if (c.tags.any { it.isNotBlank() }) score++
        if (c.bookName.explicitBook() != null) score++
        return score
    }

    fun recommendSide(remote: DedupCandidate, local: DedupCandidate): String {
        val diff = completenessScore(local) - completenessScore(remote)
        val hasSource = local.shopName.isNotBlank() || local.shopItem.isNotBlank() || local.remark.isNotBlank()
        return if (diff > 0 || diff == 0 && hasSource) "local" else "remote"
    }

    // 银行动账短信有时在支付通知数分钟后送达，普通渠道继续遵循用户配置。
    internal fun matchWindow(window: Long, bill: BillInfoModel): Long =
        if (bill.app == "com.android.phone" || bill.channel.contains("短信") ||
            bill.channel.contains("sms", ignoreCase = true)) maxOf(window, SMS_WINDOW) else window

    internal const val SMS_WINDOW = 10 * 60_000L

    /** 已入库账单的显式归组。新采集只用 [find] 取快照，提交前不改父子单。 */
    suspend fun detect(billInfoModel: BillInfoModel): BillInfoModel? {
        val db = Db.get()
        return db.withTransaction {
            // 调用方可能还持有归组前的对象，不能再次把已归组的子单当作新来源。
            val dao = db.billInfoDao()
            if (dao.queryId(billInfoModel.id) != billInfoModel || dao.queryGroup(billInfoModel.id).isNotEmpty()) {
                return@withTransaction null
            }
            find(billInfoModel, db)?.also { process(it, billInfoModel) }
        }
    }

    internal suspend fun find(billInfoModel: BillInfoModel, db: AppDatabase): BillInfoModel? {
        if (billInfoModel.isChild() || !SettingUtils.autoGroup()) return null
        val window = SettingUtils.autoGroupTimeThreshold().coerceAtLeast(0) * 1000L
        val base = SettingUtils.baseCurrency()
        val time = billInfoModel.time
        // 仅在 SQL 中限时。不同币种快照的原始金额及收入/退款枚举不能用作前置等值筛选。
        val search = maxOf(window, SMS_WINDOW)
        val incomingWindow = matchWindow(window, billInfoModel)
        return db.billInfoDao().getBillsByTimeRange(time - search, time + search).firstOrNull { bill ->
            if (bill.id == billInfoModel.id ||
                !isDuplicate(billInfoModel, bill, base, matchWindow(incomingWindow, bill))
            ) return@firstOrNull false
            if (!bill.isUncertain() && !billInfoModel.isUncertain()) {
                return@firstOrNull bill.type != BillType.Transfer || !BillMerger.isUserLocked(bill)
            }
            // 已确认的父单只能接受迟到的卡号证据，不能把已锁定的存疑单或关联退款换成另一来源。
            !BillMerger.isUserLocked(billInfoModel) && !(bill.isUncertain() && BillMerger.isUserLocked(bill)) &&
                !db.refundMatchDao().hasActiveLink(bill.id, "") &&
                (billInfoModel.id <= 0L || !db.refundMatchDao().hasActiveLink(billInfoModel.id, ""))
        }
    }

    internal fun isDuplicate(
        bill1: BillInfoModel,
        bill2: BillInfoModel,
        baseCurrency: String = DefaultData.SETTING_BASE_CURRENCY,
        windowMillis: Long = DefaultData.AUTO_GROUP_TIME_THRESHOLD * 1000L,
    ): Boolean {
        val a = bill1.toDedupCandidate(baseCurrency) ?: return false
        val b = bill2.toDedupCandidate(baseCurrency) ?: return false
        if (!isPotentialDuplicate(a, b, windowMillis)) return false

        if (bill1.generateByAi() && bill2.generateByAi()) return false
        val sameChannel = sharesSource(bill1, bill2)
        if ((a.uncertain || b.uncertain) && sameChannel) return false
        if ((bill1.type == BillType.Transfer || bill2.type == BillType.Transfer) &&
            (bill1.channel.isBlank() || bill2.channel.isBlank() || sameChannel)) return false
        if (bill1.time == bill2.time) {
            // 短信/通知时间常仅精确到分钟，同渠道仍需商户信号。
            return !sameChannel || hasMerchant(bill1) && hasMerchant(bill2) && sameMerchant(bill1, bill2)
        }
        return !sameChannel
    }

    /**
     * 商户信息是否兼容：任一方没有商户信息时视为兼容；
     * 否则一方的商户/商品片段需全部出现在另一方中（父账单合并后会拼接多个来源）。
     * 用于区分「同渠道、同一分钟、同金额」的两笔不同交易（短信时间仅精确到分钟）。
     */
    internal fun sameMerchant(a: BillInfoModel, b: BillInfoModel): Boolean {
        fun parts(x: BillInfoModel) = listOf(x.shopName, x.shopItem)
            .flatMap { it.split(Regex("\\s+")) }.filter { it.isNotEmpty() }
        val pa = parts(a)
        val pb = parts(b)
        if (pa.isEmpty() || pb.isEmpty()) return true
        val ta = pa.joinToString(" ")
        val tb = pb.joinToString(" ")
        return pa.all { tb.contains(it) } || pb.all { ta.contains(it) }
    }

    private fun hasMerchant(b: BillInfoModel) = b.shopName.isNotBlank() || b.shopItem.isNotBlank()

    // 规则可能省略渠道名。有明确的相同应用时，双方均缺省也属于同一来源。
    internal fun sharesSource(a: BillInfoModel, b: BillInfoModel) =
        sharesChannel(a.channel, b.channel) || (a.app.isNotBlank() && a.app == b.app &&
            (a.app == "com.android.phone" || a.channel.isBlank() && b.channel.isBlank()))

    /**
     * 渠道是否相同：父账单合并后渠道会拼接为「A B」，需按空白拆分逐个比较，
     * 否则同渠道的第二笔真实交易会因字符串不相等被误判为重复。
     */
    internal fun sharesChannel(a: String, b: String): Boolean {
        val ta = a.split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
        val tb = b.split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
        return ta.isNotEmpty() && ta.any { it in tb }
    }

    /**
     * 处理重复账单
     *
     * 职责：标记去重关系、合并基础数据、持久化
     * 不负责：分类决策（返回后由 BillService 统一处理）
     */
    private suspend fun process(
        parentBill: BillInfoModel,
        currentBill: BillInfoModel
    ) {
        ServerLog.d("去重：合并 parentId=${parentBill.id}, currentId=${currentBill.id}")

        // 设置去重关系
        currentBill.groupId = parentBill.id

        // 合并账单基础数据（不含分类）
        val child = BillMerger.mergeBillData(currentBill, parentBill)

        // 更新数据库
        BillMerger.saveBillGroup(child, parentBill)

        ServerLog.d("去重：合并完成，parentId=${parentBill.id} childId=${currentBill.id}")
    }
}

