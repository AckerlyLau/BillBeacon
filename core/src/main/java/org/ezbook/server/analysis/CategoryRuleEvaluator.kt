/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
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

/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.analysis

import com.google.gson.Gson
import com.google.gson.JsonObject
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.YiMuBillType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.engine.JsExecutor
import org.ezbook.server.engine.RuleGenerator
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.LedgerTime
import org.ezbook.server.tools.runCatchingExceptCancel
import org.ezbook.server.tools.safeGetStringNonBlank

/** 一木只有备注。独立一木侧沿用双字段约定，不能把备注补进已有识别上下文的空字段。 */
internal fun ExternalBillModel.ruleInput(): BillInfoModel {
    val note = remark.trim()
    return BillInfoModel(
        type = YiMuBillType.from(this.type)?.local ?: BillType.Transfer,
        money = money, time = time, bookName = bookName, fee = fee,
        accountNameFrom = account, accountNameTo = toAccount,
        shopName = note, shopItem = note, remark = note, app = "com.wangc.bill",
    )
}

/** 已关联的本地商户和商品也要规整。只有单独评估一木侧时才逐字匹配备注。 */
internal fun categoryRuleInput(local: BillInfoModel?, remote: ExternalBillModel? = null): JsonObject = JsonObject().apply {
    val bill = local ?: requireNotNull(remote).ruleInput()
    fun normalize(raw: String) = if (local == null) raw else sanitizeCategoryMetaForRule(raw).ifEmpty { raw }
    addProperty("type", bill.type.name)
    addProperty("money", bill.money)
    addProperty("shopName", bill.shopName)
    addProperty("shopItem", bill.shopItem)
    addProperty("traceCategory", true)
    addProperty("shopNameSanitized", normalize(bill.shopName))
    addProperty("shopItemSanitized", normalize(bill.shopItem))
    addProperty("time", LedgerTime.CLOCK.format(bill.time))
    addProperty("ruleName", bill.ruleName)
    addProperty("channel", bill.channel)
}

/** 仅执行规则和记录命中依据。分类优先级、目录、映射和 AI 由 CategoryEngine 决定。 */
internal class CategoryRuleEvaluator(
    val db: AppDatabase,
    private val executor: JsExecutor,
    private val generator: RuleGenerator = RuleGenerator,
) {
    suspend fun evaluate(
        bill: BillInfoModel, cloudOnly: Boolean = false, input: JsonObject = categoryRuleInput(bill),
    ): JsonObject? {
        val rules = if (cloudOnly) emptyList() else db.categoryRuleDao().loadEnabled()
        val js = if (cloudOnly) {
            val script = SettingUtils.jsCategory()
            if (script.isBlank()) return null
            generator.buildCategoryJs(SettingUtils.jsCommon(), script, emptyList())
        } else generator.category(rules, includeCloud = false)
        val category = runCatchingExceptCancel {
            Gson().fromJson(executor.run(js, input.toString()), JsonObject::class.java)
        }.getOrNull()
        val matched = category?.remove("__ruleIndex")?.asInt?.let(rules::getOrNull)
        bill.recordDecision(CategoryTrace(if (cloudOnly) "cloud_rule" else "rule",
            rule = matched?.conditionSummary().orEmpty(), result = category.safeGetStringNonBlank("category", "")))
        return category
    }
}

/** 规则助手试跑已分类的历史单时保留既有分类。新单由 CategoryEngine 独立判定。 */
internal fun pickRuleCategory(ruleCategory: String, existing: String): String {
    return when {
        !ruleCategory.isUnclassified() -> ruleCategory.trim()
        !existing.isUnclassified() -> existing.trim()
        else -> "其他"
    }
}


/**
 * 清洗用于“自定义分类规则匹配”的商户元数据。
 *
 * 设计目标：
 * 1) 移除金额噪声（货币符号、金额单位）以提高规则稳定性
 * 2) 保留业务数字特征（如 12306、iPhone15），避免过度清洗导致误伤
 * 3) 与客户端自动记住分类的清洗逻辑保持一致
 */
fun sanitizeCategoryMetaForRule(inputRaw: String): String {
    if (inputRaw.isEmpty()) return inputRaw
    return inputRaw
        // 清理金额格式：¥100.00 / $5.5
        .replace(Regex("[¥$€£￥]\\s*\\d+(?:\\.\\d+)?"), "")
        // 清理带金额单位的片段：100元 / 88.8块 / 30円
        .replace(Regex("\\d+(?:\\.\\d+)?\\s*[元円块]"), "")
        // 清理纯字母长串（订单号残余）
        .replace(Regex("[A-Za-z]{6,}"), "")
        // 清理多余空白和标点残留
        .replace(Regex("[\\s\\-_/]+"), " ")
        .trim()
}
