/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonObject
import org.ezbook.server.agent.ParamSpec.Choice
import org.ezbook.server.agent.ParamSpec.Decimal
import org.ezbook.server.agent.ParamSpec.Fields
import org.ezbook.server.agent.ParamSpec.Flag
import org.ezbook.server.agent.ParamSpec.Items
import org.ezbook.server.agent.ParamSpec.Text
import org.ezbook.server.agent.ParamSpec.Whole
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.IconDomain
import org.ezbook.server.rule.LocalRuleCompiler

/** 每个参数在所属对象中声明类型，嵌套数组和对象同样递归生成 JSON Schema。 */
internal sealed interface ParamSpec {
    data object Text : ParamSpec
    data object Whole : ParamSpec
    data object Decimal : ParamSpec
    data object Flag : ParamSpec
    class Choice(val values: List<String>) : ParamSpec
    class Items(val item: ParamSpec) : ParamSpec
    class Fields(val properties: Map<String, ParamSpec>, val required: List<String> = emptyList()) : ParamSpec

    fun schema(): JsonObject = when (this) {
        Text -> obj("type" to "string")
        Whole -> obj("type" to "integer")
        Decimal -> obj("type" to "number")
        Flag -> obj("type" to "boolean")
        is Choice -> obj("type" to "string", "enum" to values)
        is Items -> obj("type" to "array", "items" to item.schema())
        is Fields -> obj("type" to "object", "properties" to properties.mapValues { it.value.schema() },
            "required" to required.takeIf { it.isNotEmpty() })
    }
}

internal val standardChanges = ChangeType.entries.filterNot { it.isIcon }
internal val IconDomain.change get() = ChangeType.entries.single { it.table.iconDomain == this }

private val sourceType = Choice(DataType.entries.map { it.name })
private val strings = Items(Text)
private val conditions = Fields(mapOf(
    "type" to Text, "connector" to Text, "content" to Text, "regex" to Flag,
    "minAmount" to Decimal, "maxAmount" to Decimal, "minTime" to Text, "maxTime" to Text, "billType" to Text,
), listOf("type"))
internal val recognitionFields = mapOf(
    "name" to Text, "app" to Text, "type" to sourceType, "action" to Choice(LocalRuleCompiler.actions),
    "regex" to Text, "enabled" to Flag, "autoRecord" to Flag, "money" to Text, "billType" to Text,
    "shopName" to Text, "shopItem" to Text, "accountNameFrom" to Text, "accountNameTo" to Text,
    "fee" to Text, "time" to Text, "currency" to Text, "testData" to Text,
)

private fun proposal(operation: Fields) = Fields(
    mapOf("summary" to Text, "operations" to Items(operation)), listOf("summary", "operations"))

private fun ruleProposal(domain: IconDomain?): Fields {
    val types = if (domain == null) standardChanges else standardChanges + domain.change
    val fields = linkedMapOf(
        "type" to Choice(types.map { it.name }), "id" to Whole, "book" to Text, "category" to Text,
        "remark" to Text, "sort" to Whole, "enabled" to Flag, "billType" to Text, "name" to Text,
        "mapName" to Text, "regex" to Flag, "conditions" to Items(conditions), "appDataId" to Whole,
        "rule" to Fields(recognitionFields), "autoRecord" to Flag, "key" to Choice(CaptureKey.entries.map { it.field }),
        "add" to strings, "remove" to strings, "value" to Text,
    )
    if (domain != null) fields["iconKey"] = Text
    return proposal(Fields(fields, listOf("type")))
}

private val billFields = mapOf(
    "type" to Choice(directions), "amount" to Decimal, "time" to Text, "category" to Text,
    "sub_category" to Text, "account" to Text, "book" to Text, "remark" to Text,
    "tags" to strings, "is_excluded" to Flag,
)
private val writeProposal = proposal(Fields(billFields + mapOf(
    "action" to Choice(ledgerActions), "id" to Text, "ids" to strings,
    "bills" to Items(Fields(billFields, listOf("amount", "category", "type"))),
    "from_account" to Text, "to_account" to Text, "fee" to Decimal, "add" to strings,
    "remove" to strings, "create_tags" to Flag,
), listOf("action")))

private val page = mapOf("limit" to Whole, "offset" to Whole)
private val search = mapOf("keyword" to Text) + page
private val window = mapOf("book" to Text, "month" to Text, "startDate" to Text, "endDate" to Text)
private val statistics = window + mapOf(
    "metric" to Choice(metrics), "type" to Choice((directions + investmentDirections).distinct()),
    "granularity" to Choice(granularities), "compareMonth" to Text, "compareStartDate" to Text,
    "compareEndDate" to Text, "days" to Whole, "withSubCategory" to Flag, "mergeSubTags" to Flag,
    "includeInvestments" to Flag, "includeSettled" to Flag, "includeEnded" to Flag,
    "account" to Text, "investment" to Text,
) + page
private val bills = search + window + mapOf(
    "type" to Choice(directions + "all"), "category" to Text, "tag" to Text, "account" to Text,
    "minAmount" to Decimal, "maxAmount" to Decimal, "sort" to Choice(ledgerSorts),
    "includeExcluded" to Flag, "ids" to strings,
)
private val icons = page + ("missingOnly" to Flag)

/** 名称、提示、可见域、原生/ReAct 参数和执行入口共享一个定义。 */
internal class AgentToolDef(
    val name: String,
    val label: String,
    val domain: IconDomain?,
    val proposal: Boolean,
    private val parameters: (IconDomain?) -> Fields,
    val execute: suspend ToolCall.() -> AgentToolResult,
) {
    fun visibleTo(active: IconDomain?) = domain == null || domain == active
    fun declaration(active: IconDomain?) =
        obj("name" to name, "description" to label, "parameters" to parameters(active).schema())
}

private fun read(
    name: String, label: String, fields: Map<String, ParamSpec>, domain: IconDomain? = null,
    required: List<String> = emptyList(), run: suspend ToolCall.() -> String,
) = AgentToolDef(name, label, domain, false, { Fields(fields, required) }) { AgentToolResult(run()) }

private fun builtin(name: String, label: String, domain: IconDomain) =
    read(name, label, mapOf("keyword" to Text), domain) { privacy.builtinIcons(args, domain) }

internal const val CATALOG = "list_catalog"
internal const val CATEGORY_RULES = "search_category_rules"
internal const val RAW_DATA = "search_raw_data"
internal const val RECOGNITION_RULES = "search_recognition_rules"
internal const val CAPTURE_CONFIG = "get_capture_config"
internal const val BUFFER_PENDING = "search_buffer_pending"
internal const val STATS = "query_yimu_stats"
internal const val BILLS = "query_yimu_bills"
internal const val RECONCILE = "reconcile_ledger"
internal const val PROPOSE_WRITES = "propose_ledger_writes"
internal const val PROPOSE = "propose_rule_changes"
internal const val BUILTIN_ICONS = "list_builtin_icons"
internal const val CATEGORY_ICONS = "list_category_icons"
internal const val BUILTIN_BOOK_ICONS = "list_builtin_book_icons"
internal const val BOOK_ICONS = "list_book_icons"
internal const val BUILTIN_ASSET_ICONS = "list_builtin_asset_icons"
internal const val ASSET_ICONS = "list_asset_icons"

internal val agentTools = listOf(
    read(CATALOG, "查询账本、分类、资产和标签", search, run = ToolCall::catalog),
    read(CATEGORY_RULES, "查询分类规则", search + mapOf("category" to Text, "enabledOnly" to Flag),
        run = ToolCall::categoryRules),
    read(TraceTool.CATEGORY_MAPS.function, "查询分类映射", search, run = ToolCall::categoryMaps),
    read(TraceTool.ASSET_MAPS.function, "查询资产映射", search + ("emptyOnly" to Flag), run = ToolCall::assetMaps),
    read(TraceTool.RECENT_BILLS.function, "查询近期账单样本", search + mapOf("account" to Text, "category" to Text,
        "days" to Whole), run = ToolCall::recentBills),
    read(RAW_DATA, "查询采集报文", search + mapOf("id" to Whole, "app" to Text, "type" to sourceType,
        "matched" to Choice(listOf("all", "true", "false"))), run = ToolCall::capture),
    read(RECOGNITION_RULES, "查询识别规则", search + mapOf("creator" to Choice(listOf("all", "user", "system")),
        "app" to Text, "type" to sourceType, "enabledOnly" to Flag), run = ToolCall::capture),
    read(CAPTURE_CONFIG, "查询采集和备注设置", emptyMap(), run = ToolCall::capture),
    read(BUFFER_PENDING, "查询缓冲区待办", search, run = ToolCall::capture),
    read(STATS, "正在查询账本财务统计…", statistics, required = listOf("metric"), run = ToolCall::ledgerRead),
    read(BILLS, "正在检索账单明细…", bills, run = ToolCall::ledgerRead),
    read(RECONCILE, "正在对账并巡检账单…", window, run = ToolCall::ledgerRead),
    AgentToolDef(PROPOSE_WRITES, "生成账本写入预览，等待用户确认", null, true, { writeProposal }, ToolCall::writePlan),
    AgentToolDef(PROPOSE, "验证规则变更并试跑", null, true, ::ruleProposal, ToolCall::rulePlan),
    builtin(BUILTIN_ICONS, "查询可用的内置分类图标", IconDomain.CATEGORY),
    read(CATEGORY_ICONS, "查询分类及其当前图标", icons + mapOf("book" to Text,
        "billType" to Choice(listOf("Expend", "Income"))), IconDomain.CATEGORY) { privacy.categoryIcons(db, args) },
    builtin(BUILTIN_BOOK_ICONS, "查询可用的内置账本图标", IconDomain.BOOK),
    read(BOOK_ICONS, "查询账本及其当前图标", icons, IconDomain.BOOK) { privacy.bookIcons(db, args) },
    builtin(BUILTIN_ASSET_ICONS, "查询可用的内置资产图标", IconDomain.ASSET),
    read(ASSET_ICONS, "查询资产及其当前图标", icons, IconDomain.ASSET) { privacy.assetIcons(db, args) },
).associateBy { it.name }

private fun declarationsFor(domain: IconDomain?) = agentTools.values.filter { it.visibleTo(domain) }
    .map { it.declaration(domain) }

internal val declarations = declarationsFor(null)
private val iconDeclarations = IconDomain.entries.associateWith { lazy { declarationsFor(it) } }
internal val IconDomain.tools get() = iconDeclarations.getValue(this).value
internal val toolLabels = agentTools.filterValues { it.domain == null }.mapValues { it.value.label }
