package org.ezbook.server.analysis

import org.ezbook.server.constant.BillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.dao.AmountRow
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BillSummaryModel
import org.ezbook.server.db.model.CategoryStatsModel
import org.ezbook.server.db.model.ShopStatsModel
import org.ezbook.server.db.model.removeParent
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.projectAmount
import org.ezbook.server.tools.roundAmount

/** 月卡、图表和摘要共用本币口径。退款冲减净支出，分布的分母仍为消费总额。 */
internal class PeriodFigures(rows: List<AmountRow>, val base: String) {
    var missingRateCount = 0
        private set
    val bills = rows.mapNotNull { row ->
        if ((row.flag and BillInfoModel.FLAG_NOT_COUNT) != 0) return@mapNotNull null
        if (row.type != BillType.Expend && row.type != BillType.Income && row.type != BillType.IncomeRefund)
            return@mapNotNull null
        val amount = projectAmount(row.money, row.currency, base)
        if (amount == null) {
            missingRateCount++
            return@mapNotNull null
        }
        BillSummaryModel(row.time, row.type, amount, row.cateName, row.shopName, row.shopItem)
    }
    val totalTransactions = bills.size + missingRateCount
    val expenses by lazy { bills.filter { it.type == BillType.Expend } }
    val grossExpense = bills.sumOf { if (it.type == BillType.Expend) it.money else 0.0 }.roundAmount()
    val refund = bills.sumOf { if (it.type == BillType.IncomeRefund) it.money else 0.0 }.roundAmount()
    val expense = (grossExpense - refund).roundAmount()
    val income = bills.sumOf { if (it.type == BillType.Income) it.money else 0.0 }.roundAmount()

    fun categories(type: BillType) = bills.filter { it.type == type }.groupBy { it.cateName.removeParent() }
        .map { (name, values) -> CategoryStatsModel(name, values.sumOf { it.money }.roundAmount(), values.size) }
        .sortedByDescending { it.amount }

    private val merchants by lazy {
        expenses.filter { it.shopName.isNotBlank() }.groupBy { it.shopName.trim() }
            .map { (name, values) -> ShopStatsModel(name, values.sumOf { it.money }.roundAmount(), values.size) }
            .sortedByDescending { it.amount }
    }

    fun shops() = merchants.take(20)
    fun frequentShops() = merchants.sortedByDescending { it.count }.take(20)

    companion object {
        suspend fun load(
            start: Long, end: Long, base: String? = null, config: AnalysisLedger? = AnalysisLedger.provider(),
        ): PeriodFigures {
            require(start <= end)
            val target = base ?: SettingUtils.baseCurrency()
            val rows = config?.amountRows(start, end) ?: Db.get().billInfoDao().amountRows(start, end)
            return PeriodFigures(rows, target)
        }
    }
}
