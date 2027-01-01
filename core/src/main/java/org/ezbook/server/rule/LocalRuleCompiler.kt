/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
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

package org.ezbook.server.rule

import com.google.gson.Gson
import com.google.gson.JsonObject
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.RuleModel

/** type 是采集来源，billType 是命中后生成的账单类型。 */
data class LocalRuleSpec(
    val name: String = "",
    val app: String = "",
    val type: String = "NOTICE",
    val action: String = "record",
    val regex: String = "",
    val enabled: Boolean = true,
    val autoRecord: Boolean = false,
    val billType: String = "Expend",
    val money: String = "",
    val shopName: String = "",
    val shopItem: String = "",
    val accountNameFrom: String = "",
    val accountNameTo: String = "",
    val fee: String = "",
    val currency: String = "",
    val time: String = "",
    val testData: String = "",
) {
    val effectiveAutoRecord get() = action == "record" && autoRecord
}

/** 手工表单和助手只提供数据。正则、字段值均作为字符串字面量，执行体由这里唯一生成。 */
object LocalRuleCompiler {
    val actions = listOf("record", "uncertain", "ignore")
    private val gson = Gson()
    private val identifier = Regex("""[\p{L}_$][\p{L}\p{Nd}_$]*""")
    private val keywords = ("await break case catch class const continue debugger default delete do else enum " +
        "export extends false finally for function if import in instanceof let new null return static super " +
        "switch this throw true try typeof var void while with yield implements interface package private " +
        "protected public").split(' ').toSet()

    fun validIdentifier(name: String) = identifier.matches(name) && name !in keywords

    private fun form(rule: RuleModel) = runCatching { gson.fromJson(rule.struct, JsonObject::class.java) }.getOrNull()

    /** 旧表单未声明动作时按记账处理；云规则没有本地动作。 */
    fun actionOf(rule: RuleModel): String =
        if (rule.creator == "user") form(rule)?.text("action")?.takeIf { it in actions } ?: "record" else "record"

    fun isIgnore(rule: RuleModel) = actionOf(rule) == "ignore"

    fun isUncertain(rule: RuleModel) = actionOf(rule) == "uncertain"

    private fun JsonObject.text(key: String, default: String = "") =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString ?: default

    fun fromForm(f: JsonObject) = LocalRuleSpec(
        name = f.text("name"), app = f.text("app"), type = f.text("rule_type", "NOTICE"),
        action = f.text("action", "record"), regex = f.text("regex"),
        autoRecord = f.text("action", "record") == "record" && f.text("autoRecord").toBoolean(),
        billType = f.text("type", "Expend"), money = f.text("money"),
        shopName = f.text("shopName"), shopItem = f.text("shopItem"),
        accountNameFrom = f.text("accountNameFrom"), accountNameTo = f.text("accountNameTo"),
        fee = f.text("fee"), currency = f.text("currency"), time = f.text("time"), testData = f.text("testData"),
    )

    fun fromRule(rule: RuleModel): LocalRuleSpec {
        val spec = fromForm(form(rule) ?: JsonObject())
        return spec.copy(name = rule.name, app = rule.app, type = rule.type, enabled = rule.enabled,
            autoRecord = spec.action == "record" && rule.autoRecord)
    }

    // 编辑器历史表单用 rule_type 表示采集来源，type 表示账单类型。开关值以 Room 列为准。
    fun toStruct(spec: LocalRuleSpec, systemRuleName: String): String = gson.toJson(mapOf(
        "name" to spec.name, "app" to spec.app, "creator" to "user", "systemRuleName" to systemRuleName,
        "rule_type" to spec.type, "type" to spec.billType, "action" to spec.action, "regex" to spec.regex,
        "money" to spec.money, "shopName" to spec.shopName, "shopItem" to spec.shopItem,
        "accountNameFrom" to spec.accountNameFrom, "accountNameTo" to spec.accountNameTo,
        "fee" to spec.fee, "currency" to spec.currency, "time" to spec.time,
        "testData" to spec.testData, "autoRecord" to spec.effectiveAutoRecord.toString(),
    ))

    // 拦截无条件命中和嵌套无限重复；保留金额常用的可选小数组、非贪婪匹配。
    // 实际输入只交给有内存、时间限制的 QuickJS 执行。
    private val escaped = Regex("""\\.|\[[^\]]+\]""")
    private val nestedRepeat = Regex("""\([^()]*[+*][^()]*\)(?:[+*]|\{\d+,\})""")

    private fun validate(pattern: String) {
        require(pattern.isNotBlank() && pattern.length <= 1024)
        require(!nestedRepeat.containsMatchIn(escaped.replace(pattern, "x")))
        val regex = runCatching { Regex(pattern) }.getOrNull()
        require(regex != null && !regex.containsMatchIn(""))
    }

    fun compile(spec: LocalRuleSpec, systemRuleName: String): String {
        require(validIdentifier(systemRuleName))
        validate(spec.regex)
        if (spec.action == "ignore") return """
            let $systemRuleName = {
                get(data) {
                    const pattern = new RegExp(${gson.toJson(spec.regex)});
                    return pattern.test(data) ? { ignore: true } : null;
                }
            };
        """.trimIndent()
        val uncertain = spec.action == "uncertain"
        require((spec.action == "record" || uncertain) && spec.money.isNotBlank())
        if (uncertain) require(BillType.entries.any { it.name == spec.billType })
        return """
            let $systemRuleName = {
                get(data) {
                    const pattern = new RegExp(${gson.toJson(spec.regex)});
                    const matches = pattern.exec(data);
                    if (matches) {
                        const expand = value => value.replace(/\$([1-9]\d*)/g, (text, index) =>
                            index < matches.length ? (matches[index] ?? '') : text
                        );
                        const type = expand(${gson.toJson(spec.billType)});
                        let money = expand(${gson.toJson(spec.money)});
                        const shopName = expand(${gson.toJson(spec.shopName)});
                        const shopItem = expand(${gson.toJson(spec.shopItem)});
                        const accountNameFrom = expand(${gson.toJson(spec.accountNameFrom)});
                        const accountNameTo = expand(${gson.toJson(spec.accountNameTo)});
                        let fee = expand(${gson.toJson(spec.fee)});
                        const currency = expand(${gson.toJson(spec.currency)});
                        const time = expand(${gson.toJson(spec.time)});
                        const normalizeAmount = (value) => {
                            const raw = (value ?? '').toString().trim();
                            if (!raw) return '';
                            const cleaned = raw.replace(/[^\d.\-+]/g, '');
                            const sign = cleaned.startsWith('-') ? '-' : '';
                            const unsigned = cleaned.replace(/^[+\-]/, '');
                            const firstDotIndex = unsigned.indexOf('.');
                            const normalized = firstDotIndex >= 0
                                ? unsigned.slice(0, firstDotIndex + 1) + unsigned.slice(firstDotIndex + 1).replace(/\./g, '')
                                : unsigned;
                            const parsed = parseFloat(sign + normalized);
                            return Number.isFinite(parsed) ? parsed.toString() : '';
                        };
                        money = normalizeAmount(money);
                        if (money !== '') money = Math.abs(Number(money)).toString();
                        fee = normalizeAmount(fee);
                        return {
                            type: type,
                            money: money,
                            shopName: shopName,
                            shopItem: shopItem,
                            accountNameFrom: accountNameFrom,
                            accountNameTo: accountNameTo,
                            fee: fee,
                            currency: currency,
                            timeText: time,
                            channel: ${gson.toJson("${spec.app}:${spec.type}")}${if (uncertain) ", uncertain: true" else ""}
                        };
                    }
                    return null;
                }
            };
        """.trimIndent()
    }
}
