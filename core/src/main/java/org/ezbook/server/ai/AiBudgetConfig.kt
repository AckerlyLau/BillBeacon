/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai

enum class AiBudgetPeriod(val id: String) {
    NONE("none"), WEEKLY("weekly"), MONTHLY("monthly"), QUARTERLY("quarterly"), YEARLY("yearly");

    companion object {
        fun from(id: String) = entries.firstOrNull { it.id == id } ?: NONE
    }
}

/** 按百万 token 计价。未单列缓存价时沿用输入价。 */
data class AiBudgetConfig(
    val inputPricePerMillion: Double? = null,
    val outputPricePerMillion: Double? = null,
    val cachedInputPricePerMillion: Double? = null,
    val currency: String = "CNY",
    val period: AiBudgetPeriod = AiBudgetPeriod.NONE,
    val limitAmount: Double? = null,
    val warningPercent: Int = 80,
    val pauseBackgroundOnLimit: Boolean = false,
) {
    /** 单价只决定新增费用。清空单价并不会撤销本期已经发生的费用。 */
    val activeLimit: Double? get() = limitAmount?.takeIf { period != AiBudgetPeriod.NONE && it.isFinite() && it > 0 }

    /** 旧备份中个别数值异常时只舍弃该项，保留可用的档案和其他价格。 */
    fun normalized(): AiBudgetConfig = copy(
        inputPricePerMillion = inputPricePerMillion.validMoney(),
        outputPricePerMillion = outputPricePerMillion.validMoney(),
        cachedInputPricePerMillion = cachedInputPricePerMillion.validMoney(),
        currency = currency.trim().uppercase().takeIf { it.length == 3 && it.all { c -> c in 'A'..'Z' } } ?: "CNY",
        limitAmount = limitAmount.validMoney(),
        warningPercent = warningPercent.takeIf { it in warningLevels } ?: 80,
    )

    private fun Double?.validMoney() = this?.takeIf { it.isFinite() && it >= 0 }

    companion object {
        val warningLevels = setOf(0, 50, 70, 80, 90)
    }
}

data class TokenUsage(val uncachedInput: Long = 0, val cachedInput: Long = 0, val output: Long = 0)

data class AiUsageSnapshot(
    val requests: Long = 0,
    val tokens: TokenUsage = TokenUsage(),
    val cost: Double = 0.0,
)
