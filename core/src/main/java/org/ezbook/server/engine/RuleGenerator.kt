/*
 * Copyright (C) 2024 ankio(ankio@ankio.net)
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

package org.ezbook.server.engine

import com.google.gson.Gson
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.rule.LocalRuleCompiler
import org.ezbook.server.settings.SettingUtils

/**
 * 从 Room 读取启用的规则并组装兼容云规则的脚本
 */
object RuleGenerator {
    fun validIdentifier(name: String) = LocalRuleCompiler.validIdentifier(name)

    // 生成 hook的 js代码
    // creator: "system" 生成系统规则，"user" 生成用户规则；为兼容旧接口，默认使用启用规则（保持原行为）
    suspend fun data(app: String, type: DataType, creator: String? = null): String {
        return data(app, type, creator, RuleScope.Enabled)
    }

    /**
     * 规则范围控制：启用规则或禁用规则。
     */
    enum class RuleScope {
        Enabled,
        Disabled
    }

    /**
     * 生成规则匹配的 JS 代码。
     * @param app 应用包名
     * @param type 数据类型
     * @param creator 规则来源（system/user/null）
     * @param scope 规则范围（启用/禁用）
     */
    suspend fun data(
        app: String,
        type: DataType,
        creator: String? = null,
        scope: RuleScope
    ): String {
        val (ignore, records) = loadRules(app, type, creator, scope).partition(LocalRuleCompiler::isIgnore)
        val rules = if (scope == RuleScope.Enabled) ignore + records else records
        if (rules.isEmpty()) return ""
        return buildRuleJs(SettingUtils.jsCommon(), rules)
    }

    /** 忽略规则先单独跑完原文和表单格式，避免原文上的普通规则抢先记账。 */
    internal suspend fun recognitionScripts(
        app: String, type: DataType, creator: String, scope: RuleScope, db: AppDatabase,
    ): List<String> {
        val rules = loadRules(app, type, creator, scope, db)
        if (rules.isEmpty()) return emptyList()
        val common = SettingUtils.jsCommon()
        if (creator != "user") return listOf(buildRuleJs(common, rules))
        val (ignore, record) = rules.partition(LocalRuleCompiler::isIgnore)
        return buildList {
            if (scope == RuleScope.Enabled && ignore.isNotEmpty()) add(buildRuleJs("", ignore))
            if (record.isNotEmpty()) add(buildRuleJs(common, record))
        }
    }

    /**
     * 按范围加载规则列表。
     */
    private suspend fun loadRules(
        app: String,
        type: DataType,
        creator: String?,
        scope: RuleScope,
        db: AppDatabase = Db.get(),
    ): List<RuleModel> {
        val dao = db.ruleDao()
        return when (scope) {
            RuleScope.Enabled -> when (creator) {
                "system" -> dao.loadAllEnabledByCreator(app, type.name, "system")
                "user" -> dao.loadAllEnabledByCreator(app, type.name, "user")
                else -> dao.loadAllEnabled(app, type.name)
            }

            RuleScope.Disabled -> when (creator) {
                "system" -> dao.loadAllDisabledByCreator(app, type.name, "system")
                "user" -> dao.loadAllDisabledByCreator(app, type.name, "user")
                else -> dao.loadAllDisabled(app, type.name)
            }
        }
    }

    /**
     * 将规则列表拼装为可执行的 JS。
     */
    internal fun buildRuleJs(commonJs: String, rules: List<RuleModel>): String {
        // 混合预览与正式识别一致：本地按原顺序匹配后才看云端，只有本地可标记存疑。
        val (local, cloud) = rules.filter { validIdentifier(it.systemRuleName) }.partition { it.creator == "user" }
        if (local.isEmpty() && cloud.isEmpty()) return ""
        val js = StringBuilder().appendLine(commonJs)
        val gson = Gson()
        val rulesStr = (local + cloud).joinToString(",", "[", "]") { rule ->
            js.appendLine(rule.js)
            """{"name":${gson.toJson(rule.name)},"obj":${rule.systemRuleName}}"""
        }
        js.append("\n")
        //基础的js
        js.append(
            """
                
             var window = {};
             window.rules = $rulesStr;
             window.data = data;
             
             var data = window.data || '';
             var rules = window.rules || [];

             for (var i = 0; i < rules.length; i++) {
               var rule = rules[i];
               var result = null;

               try {
                 result = rule.obj.get(data);
               } catch (e) {
                 continue; // 出错就跳过
               }

               if (result && (result.ignore === true || (result.money && parseFloat(result.money) > 0))) {
                 result.ruleName = rule.name;
                 if (i >= ${local.size}) delete result.uncertain;
                 print(JSON.stringify(result));
                 break;
               }
             }



             
        """.trimIndent()
        )

        return js.toString()
    }

    /** 未下载云规则包时，也能准确匹配自建时段规则（包括跨午夜的范围）。 */
    internal fun categoryCommon(shared: String) = shared + "\n" + """
        if (typeof common === 'undefined') globalThis.common = {};
        if (typeof common.isTimeInRange !== 'function') common.isTimeInRange = function(a,b,t) {
            function minutes(x){var p=x.split(':');return +p[0]*60 + +p[1];}
            var l=minutes(a),r=minutes(b),v=minutes(t);
            return l<=r ? v>=l&&v<=r : v>=l||v<=r;
        };
    """.trimIndent()

    suspend fun category(): String = category(Db.get().categoryRuleDao().loadEnabled())

    internal suspend fun category(rules: List<CategoryRuleModel>, includeCloud: Boolean = true): String = buildCategoryJs(
        SettingUtils.jsCommon(), if (includeCloud) SettingUtils.jsCategory() else "", rules.map { it.js }
    )

    internal fun buildCategoryJs(commonJs: String, category: String, custom: List<String>) = """
        var window = JSON.parse(data);
        ${categoryCommon(commonJs)}
        ${categoryBody(category, custom)}
        if (categoryInfo != null) print(JSON.stringify(categoryInfo));
    """.trimIndent()

    /** 正式识账和批量试跑共用参数顺序、原始/规整字段选择及云脚本调用约定。 */
    internal fun categoryBody(category: String, custom: List<String>): String {
        // 记录真正 return 的规则位置，不能用相同的目标分类反推条件。
        val categoryCustom = custom.mapIndexed { index, js ->
            "try { __matchedCategoryRule=$index;\n$js\n} catch (e) {}"
        }.joinToString("\n")
        return """
            var __matchedCategoryRule = -1;
            function getCategory(money,type,shopName,shopItem,time,ruleName){ $categoryCustom return null;};
            // 自定义分类规则优先使用清洗后的商户元数据，避免动态数字影响匹配稳定性
            var categoryInfo = getCategory(
                window.money,
                window.type,
                window.shopNameSanitized || window.shopName,
                window.shopItemSanitized || window.shopItem,
                window.time,
                window.ruleName
            );
            if (categoryInfo == null && ${category.isNotBlank()}) {
                __matchedCategoryRule = -1;
                $category
                categoryInfo = category.get(window.money, window.type, window.shopName, window.shopItem, window.time, window.ruleName);
            }
            if (window.traceCategory && categoryInfo && __matchedCategoryRule >= 0) {
                categoryInfo.__ruleIndex = __matchedCategoryRule;
            }
        """.trimIndent()
    }

}
