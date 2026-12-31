/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.constant

/** 账本图标的唯一标识、语义和 AI 白名单。数据库只存 value，不存 Android 资源编号。 */
object BookIconCatalog {
    class Entry internal constructor(
        override val key: String, override val zhName: String,
        override val enName: String, override val keywords: String,
    ) : BuiltinIcon {
        override val domain get() = IconDomain.BOOK
    }

    val entries = listOf(
        Entry("daily", "日常生活", "Daily", "日常 生活 日用 开销 日记 默认 随手记 everyday living"),
        Entry("food", "餐饮吃喝", "Food", "餐饮 吃喝 吃喝拉撒 饭钱 一日三餐 干饭 美食 食堂 外卖 带饭 伙食 餐费 meals dining"),
        Entry("shopping", "大额购物", "Shopping", "购物 大额 大件 网购 消费 采购 买买买 好物 shopping purchases"),
        Entry("reimburse", "报销", "Expenses", "可报销款 差旅报销 报销款 报账 公费 报销 reimbursement expenses"),
        Entry("advance", "预付垫付", "Advances", "预付报销 垫付报销 预付 垫付 代付 预支 垫款 先行支付 advance prepaid"),
        Entry("family", "家庭", "Family", "家庭 全家 家用 一家人 亲子 家庭生活 家庭开支 household"),
        Entry("couple", "情侣恋爱", "Couple", "情侣 恋爱 二人世界 约会 另一半 夫妻 两个人 甜蜜 dating love"),
        Entry("baby", "宝宝育儿", "Baby", "育儿 宝宝 养娃 奶粉 母婴 孕期 新生儿 infant parenting"),
        Entry("pet", "宠物", "Pets", "宠物 喵星人 毛孩子 猫咪 小狗 养猫 养狗 猫粮 狗粮 猫 狗 puppy kitten"),
        Entry("home", "居家租房", "Housing", "居家 租房 房租 房费 住宿 水电 物业 小家 rental rent housing"),
        Entry("renovation", "装修买房", "Renovation", "装修 买房 新房 家装 家居 置业 家具 购房 软装 remodel furniture"),
        Entry("wedding", "婚礼", "Wedding", "婚礼 婚庆 结婚 备婚 婚宴 婚纱 蜜月 marriage bridal"),
        Entry("car", "养车出行", "Transport", "养车 出行 通勤 交通 车费 油费 加油 汽车 停车 打车 地铁 用车 auto commute"),
        Entry("travel", "旅行度假", "Travel", "出游 旅行 旅游 度假 假期 游玩 攻略 自驾游 旅途 trip holiday vacation"),
        Entry("work", "工作职场", "Work", "工作 职场 办公 工资 公司 出差 差旅 上班 office job"),
        Entry("side_hustle", "副业兼职", "Side jobs", "副业 兼职 接单 外快 自由职业 副业收入 freelancing freelance gigs"),
        Entry("business", "生意店铺", "Business", "生意 店铺 小店 开店 经营 营业 创业 进货 网店 店面 shop store startup"),
        Entry("study", "学习考证", "Study", "学习 考证 读书 校园 学费 教育 培训 考试 留学 大学 考研 student school tuition"),
        Entry("medical", "健康医疗", "Health", "健康 医疗 体检 看病 买药 医院 保健 治疗 医药 medicine health clinic"),
        Entry("fitness", "运动健身", "Fitness", "运动 健身 跑步 瑜伽 游泳 锻炼 体育 训练 gym sports"),
        Entry("gift", "人情礼金", "Gifts", "人情 礼金 礼物 红包 份子钱 随礼 往来 送礼 presents"),
        Entry("hobby", "兴趣娱乐", "Hobbies", "兴趣 娱乐 爱好 游戏 电影 摄影 追星 玩乐 休闲 hobby fun games"),
        Entry("digital", "数码装备", "Tech", "数码 装备 电子产品 设备 手机 电脑 科技 电子 硬件 digital tech gadgets"),
        Entry("savings", "储蓄攒钱", "Savings", "储蓄 攒钱 存款 存钱 小金库 备用金 目标 saving deposit"),
        Entry("invest", "投资理财", "Investing", "投资 理财 股票 基金 证券 定投 分红 股市 investment stocks funds"),
        Entry("debt", "债务还贷", "Debt", "债务 还贷 房贷 车贷 还款 贷款 负债 借贷 欠款 分期 loan mortgage"),
        Entry("shared", "公共分摊", "Shared", "公共 公用 共享 分摊 合租 聚会 AA制 AA 平摊 共同 split joint"),
        Entry("other", "其他综合", "Other", "其他 其它 综合 杂项 杂费 misc miscellaneous"),
    )

    fun byKey(key: String): Entry? = IconDomain.BOOK.byKey(key) as? Entry
}
