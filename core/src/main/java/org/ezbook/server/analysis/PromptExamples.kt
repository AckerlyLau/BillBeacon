package org.ezbook.server.analysis

import org.ezbook.server.ai.tools.PromptInputs
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.dao.AmountRow
import org.ezbook.server.settings.AiPrompt
import java.time.LocalDate
import java.time.ZoneId

/** 设置页的离线示例。只向正式输入模板传入合成数据，不访问账本、设置、图片或模型。 */
object PromptExamples {
    private val day = LocalDate.of(2026, 4, 18)
    private const val APP = "示例支付"
    private const val SHOP = "晴川咖啡"
    private const val CATEGORY = "餐饮 - 咖啡"

    fun userInput(prompt: AiPrompt, withImage: Boolean = false): String = when (prompt) {
        AiPrompt.BILL -> PromptInputs.bill(
            APP, if (withImage) DataType.OCR else DataType.NOTICE,
            day.atTime(12, 30).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
            if (withImage) "支付成功  ￥18.00  $SHOP  燕麦拿铁" else "12:30 向晴川咖啡付款 18.00 元，支付成功。",
            withImage, "餐饮,咖啡,交通,日用", "工资,奖金",
        )
        AiPrompt.ASSET -> PromptInputs.asset(APP, BillType.Transfer, "零钱", "储蓄", "示例零钱,示例储蓄,示例钱包")
        AiPrompt.CATEGORY -> PromptInputs.category(
            "$day 12:30 | 18.0 | 示例账本 | $SHOP · 燕麦拿铁 | MCP", APP, DataType.DATA,
            (1L..10L).map { "${day.minusDays(it)} 12:15 | 16.0 | 示例账本 | $SHOP · 拿铁 | 示例支付 | $CATEGORY" },
            "餐饮 - 其他", listOf("餐饮", CATEGORY, "餐饮 - 午餐", "交通"),
        )
        AiPrompt.SUMMARY -> summary()
        AiPrompt.AGENT -> "请对比本月和上月的支出，列出变化最大的三个分类。"
    }

    private fun summary(): String {
        val zone = ZoneId.systemDefault()
        val start = day.withDayOfMonth(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = day.plusMonths(1).withDayOfMonth(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
        val title = "2026 年 4 月"
        // 和真实月报一样，汇总按子类归并，明细保留完整分类路径。
        val sample = AmountRow(
            time = day.atTime(12, 30).atZone(zone).toInstant().toEpochMilli(),
            type = BillType.Expend, money = 18.0, currency = "CNY", flag = 0,
            cateName = CATEGORY, shopName = SHOP, shopItem = "燕麦拿铁",
        )
        val current = SummaryService.periodData(PeriodFigures(listOf(sample), "CNY"))
        val empty = SummaryService.periodData(PeriodFigures(emptyList(), "CNY"))
        val json = SummaryService.buildFinancialJson(title, start, end, current, empty)
        return PromptInputs.summary(title, start, end, json)
    }
}
