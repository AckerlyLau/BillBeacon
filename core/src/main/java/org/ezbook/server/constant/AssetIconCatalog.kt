/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.constant

/** 资产图标的唯一标识、语义和 AI 白名单。数据库只存 value，不存 Android 资源编号。 */
object AssetIconCatalog {
    class Entry internal constructor(
        override val key: String, override val zhName: String,
        override val enName: String, override val keywords: String,
    ) : BuiltinIcon {
        override val domain get() = IconDomain.ASSET
    }

    val entries = listOf(
        Entry("wallet", "通用钱包", "Wallet", "钱包 钱包夹 皮夹 随身 pocket purse"),
        Entry("cash", "现金", "Cash", "现金 现钞 纸币 硬币 备用金 现金袋 banknotes coins"),
        Entry("bank_card", "银行卡", "Bank card", "银行卡 银行 储蓄卡 借记卡 储蓄账户 工行 建行 交行 农行 招行 中行 招商 bank debit checking"),
        Entry("credit_card", "信用卡", "Credit card", "信用卡 贷记卡 双币卡 creditcard"),
        Entry("mobile_pay", "移动支付", "Mobile pay", "移动支付 微信 微信支付 支付宝 云闪付 财付通 手机支付 wechat alipay unionpay"),
        Entry("balance", "零钱活期", "Balance", "零钱 活期 余额 零钱通 余额宝 余利宝 change"),
        Entry("deposit", "定期存款", "Deposit", "定期 存单 存款 定存 大额存单 fixed savings"),
        Entry("salary", "工资卡", "Payroll", "工资 薪水 工资卡 薪资 薪酬 收薪 薪金 paycheque"),
        Entry("stock", "股票证券", "Stocks", "股票 证券 股市 证券账户 股票账户 券商 炒股 股息 shares equities broker"),
        Entry("fund", "基金", "Fund", "基金 基金定投 定投 理财 理财产品 ETF funds"),
        Entry("gold", "黄金贵金属", "Gold", "黄金 贵金属 积存金 金条 白银 bullion"),
        Entry("insurance", "保险", "Insurance", "保险 保单 寿险 商业险 车险 policy"),
        Entry("housing_fund", "公积金", "Housing fund", "公积金 住房公积金 provident"),
        Entry("social_security", "社保医保", "Social security", "社保 医保 医保卡 社会保障 社会保险 医疗保险 社保卡 medicare"),
        Entry("campus_card", "校园饭卡", "Campus card", "校园 学生卡 饭卡 餐卡 食堂 校园卡 校园一卡通 campus canteen"),
        Entry("transit_card", "交通卡", "Transit card", "交通卡 公交 地铁 通勤 一卡通 交通联合 通行卡 ETC 高速 乘车码 metro subway transit"),
        Entry("gift_card", "购物礼品卡", "Gift card", "礼品卡 购物卡 超市卡 礼券 代金券 消费券 voucher"),
        Entry("prepaid", "会员储值", "Prepaid", "会员 储值 充值 储值卡 会员卡 预付卡 饮品卡 次卡 membership top-up"),
        Entry("foreign_currency", "外币账户", "FX account", "外币 外汇 美元 美金 港元 港币 欧元 日元 英镑 美元账户 USD HKD EUR JPY GBP forex"),
        Entry("digital_wallet", "数字钱包", "Digital wallet", "数字钱包 数字人民币 数字货币 虚拟币 链上钱包 数字资产 crypto e-cny"),
        Entry("receivable", "借出应收", "Receivable", "借出 应收 代收 他人欠我 借给 收款 债权 lent"),
        Entry("reimburse", "报销垫付", "Expenses", "报销 垫付 垫款 差旅报销 出差垫付 报账 代付 reimbursement"),
        Entry("payable", "借入应付", "Payable", "借入 应付 欠款 欠他人 待还 债务 borrowed"),
        Entry("loan", "贷款分期", "Loan", "贷款 分期 房贷 车贷 还贷 还款 按揭 借款 mortgage installment"),
        Entry("credit_line", "消费信贷", "Credit line", "花呗 白条 月付 先用后付 信用付 信贷 消费贷 消费金融 paylater bnpl"),
        Entry("other", "其他资产", "Other", "其他 其它 综合 杂项 未分类 misc"),
    )

    fun byKey(key: String): Entry? = IconDomain.ASSET.byKey(key) as? Entry
}
