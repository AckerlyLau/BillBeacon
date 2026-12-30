/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.common

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import net.ankio.auto.R
import org.ezbook.server.constant.AssetIconCatalog
import org.ezbook.server.constant.AssetsType

object AssetIconResolver {
    class Icon internal constructor(val key: String, @DrawableRes val drawable: Int, @StringRes val label: Int) {
        private val entry = requireNotNull(AssetIconCatalog.byKey(key))
        val value = entry.value
        internal val terms = (entry.keywords.split(' ') + listOf(key.replace('_', ' '), entry.zhName, entry.enName))
            .map { it.lowercase() }.distinct()

        fun matches(query: String) = terms.any { it.contains(query.trim(), ignoreCase = true) }
    }

    val icons = listOf(
        Icon("wallet", R.drawable.asset_icon_wallet, R.string.asset_label_wallet),
        Icon("cash", R.drawable.asset_icon_cash, R.string.asset_label_cash),
        Icon("bank_card", R.drawable.asset_icon_bank_card, R.string.asset_label_bank_card),
        Icon("credit_card", R.drawable.asset_icon_credit_card, R.string.asset_label_credit_card),
        Icon("mobile_pay", R.drawable.asset_icon_mobile_pay, R.string.asset_label_mobile_pay),
        Icon("balance", R.drawable.asset_icon_balance, R.string.asset_label_balance),
        Icon("deposit", R.drawable.asset_icon_deposit, R.string.asset_label_deposit),
        Icon("salary", R.drawable.asset_icon_salary, R.string.asset_label_salary),
        Icon("stock", R.drawable.asset_icon_stock, R.string.asset_label_stock),
        Icon("fund", R.drawable.asset_icon_fund, R.string.asset_label_fund),
        Icon("gold", R.drawable.asset_icon_gold, R.string.asset_label_gold),
        Icon("insurance", R.drawable.asset_icon_insurance, R.string.asset_label_insurance),
        Icon("housing_fund", R.drawable.asset_icon_housing_fund, R.string.asset_label_housing_fund),
        Icon("social_security", R.drawable.asset_icon_social_security, R.string.asset_label_social_security),
        Icon("campus_card", R.drawable.asset_icon_campus_card, R.string.asset_label_campus_card),
        Icon("transit_card", R.drawable.asset_icon_transit_card, R.string.asset_label_transit_card),
        Icon("gift_card", R.drawable.asset_icon_gift_card, R.string.asset_label_gift_card),
        Icon("prepaid", R.drawable.asset_icon_prepaid, R.string.asset_label_prepaid),
        Icon("foreign_currency", R.drawable.asset_icon_foreign_currency, R.string.asset_label_foreign_currency),
        Icon("digital_wallet", R.drawable.asset_icon_digital_wallet, R.string.asset_label_digital_wallet),
        Icon("receivable", R.drawable.asset_icon_receivable, R.string.asset_label_receivable),
        Icon("reimburse", R.drawable.asset_icon_reimburse, R.string.asset_label_reimburse),
        Icon("payable", R.drawable.asset_icon_payable, R.string.asset_label_payable),
        Icon("loan", R.drawable.asset_icon_loan, R.string.asset_label_loan),
        Icon("credit_line", R.drawable.asset_icon_credit_line, R.string.asset_label_credit_line),
        Icon("other", R.drawable.asset_icon_other, R.string.asset_label_other),
    )
    private val values = icons.associateBy { it.value }
    private val keys = icons.associateBy { it.key }
    private val terms = icons.flatMap { icon -> icon.terms.map { it to icon } }
        .sortedByDescending { it.first.length }
    private val wordBreak = Regex("[^a-z]+")

    fun builtin(value: String?): Icon? = values[value?.trim()]

    /** 具体用途优先于通道名（如「支付宝花呗」「银行工资卡」），只有通用名称时才看账户类型。 */
    fun match(name: String, type: AssetsType = AssetsType.NORMAL): Icon {
        val text = name.trim().lowercase()
        val words = text.split(wordBreak)
        var generic: Icon? = null
        for ((term, icon) in terms) {
            if (term.all { it in 'a'..'z' }) {
                if (term !in words) continue
            } else if (term !in text) continue
            if (icon.key == "balance" && term in listOf("零钱", "余额")) {
                if (generic == null) generic = icon
                continue
            }
            when (icon.key) {
                "mobile_pay" -> generic = icon
                "bank_card", "wallet", "other" -> if (generic == null) generic = icon
                else -> return icon
            }
        }
        if (generic?.key == "bank_card" && type == AssetsType.CREDIT) return keys.getValue("credit_card")
        return generic ?: keys.getValue(when (type) {
            AssetsType.CREDIT -> "credit_card"
            AssetsType.BORROWER -> "receivable"
            AssetsType.CREDITOR -> "payable"
            AssetsType.NORMAL -> "wallet"
        })
    }

    @DrawableRes
    fun resolveByName(name: String, type: AssetsType = AssetsType.NORMAL): Int = match(name, type).drawable
}
