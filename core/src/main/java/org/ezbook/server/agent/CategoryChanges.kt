/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonObject
import org.ezbook.server.rule.CategoryRuleCompiler
import org.ezbook.server.rule.CategoryRuleSpec

internal fun ChangeRequest.categoryChange(table: List<CategoryRule>, catalog: Catalog): Mutation {
    val old = find(table)
    return when (type) {
        ChangeType.DELETE_CATEGORY_RULE -> delete(old)
        ChangeType.CREATE_CATEGORY_RULE, ChangeType.UPDATE_CATEGORY_RULE -> {
            input.fields("type", "id", "sort", "enabled", "book", "category", "billType", "conditions", "remark")
            if ((type == ChangeType.CREATE_CATEGORY_RULE) != (old == null)) invalid("id")
            val (js, element) = compile(rule(input, old, catalog))
            if (old == null && table.any { it.js == js }) invalid("duplicate")
            build(old, CategoryRule(old?.id ?: -index.toLong(), sort(input, categoryRule = true) ?: old?.sort ?: 0,
                enabled = input.flag("enabled") ?: old?.enabled ?: true, creator = old?.creator ?: "user",
                js = js, element = element))
        }
        ChangeType.REORDER_CATEGORY_RULE, ChangeType.TOGGLE_CATEGORY_RULE -> {
            val row = old ?: invalid("id")
            build(row, adjustRule(row, catalog))
        }
        else -> invalid("type")
    }
}

private fun ChangeRequest.adjustRule(row: CategoryRule, catalog: Catalog): CategoryRule {
    val toggle = type == ChangeType.TOGGLE_CATEGORY_RULE
    input.fields("type", "id", if (toggle) "enabled" else "sort")
    val changed = if (toggle) row.copy(enabled = input.flag("enabled") ?: invalid("enabled"))
        else row.copy(sort = sort(input, categoryRule = true) ?: invalid("sort"))
    if (!changed.enabled) return changed

    // 重新启用时只用结构化条件，和新建、编辑共用每个 OR 分支的目录和方向检查。
    val spec = rule(input, row, catalog)
    val (js, element) = compile(spec)
    val consistent = row.js == js || (spec.remark.isEmpty() && row.js == compile(spec, false).first)
    if (consistent) return changed
    // 仅排序时允许没有显式方向的旧规则，但不借机重写其脚本。试跑还要检查新胜出的方向。
    if (!toggle) {
        val original = CategoryRuleSpec.parse(row.element)
        if (row.js != compile(original).first && row.js != compile(original, false).first) invalid("rule_requires_update")
        return changed
    }
    if (row.enabled) invalid("rule_requires_update")
    return changed.copy(js = js, element = element)
}

internal fun ChangeRequest.mappingChange(table: List<Mapping>, catalog: Catalog): Mutation {
    val old = find(table)
    if (type.isDelete) return delete(old)
    val asset = type.table == RuleTable.ASSET
    if (asset) input.fields("type", "id", "name", "mapName", "regex", "sort")
    else input.fields("type", "id", "name", "mapName", "book", "billType")
    val name = input.string("name") ?: old?.name ?: invalid("name")
    val target = input.string("mapName") ?: invalid("mapName")
    if (name.isBlank() || name.length > 200 || target.isBlank()) invalid("name")
    val same = table.filter { it.name == name }
    if (same.size > 1 || (old != null && same.any { it.key != old.key })) invalid("duplicate")
    val previous = old ?: same.singleOrNull()
    val id = previous?.id ?: -index.toLong()
    val next = if (asset) {
        val regex = input.flag("regex") ?: (previous as? AssetMapping)?.regex ?: false
        if (regex) checkPattern(name)
        requireKnown("mapName", target, catalog.assets)
        AssetMapping(id, name, target, regex, sort(input) ?: previous?.sort ?: 0)
    } else {
        val book = input.string("book")?.also { requireKnown("book", it, catalog.books.keys) }
        requireKnown("mapName", target, catalog.paths(book, direction(input)))
        CategoryMapping(id, name, target)
    }
    return build(previous, next)
}

private fun sort(input: JsonObject, categoryRule: Boolean = false): Int? = input.integer("sort")?.let {
    // 记住分类会在当前最小 sort 之前插入，整理时允许保留这些负顺序。
    val first = if (categoryRule) Int.MIN_VALUE + 1L else 0L
    if (it !in first..Int.MAX_VALUE.toLong()) invalid("sort")
    it.toInt()
}

private fun direction(input: JsonObject) = input.string("billType")?.also {
    if (it !in listOf("Income", "Expend")) invalid("billType")
}

private fun rule(input: JsonObject, old: CategoryRule?, catalog: Catalog): CategoryRuleSpec {
    val previous = old?.let { CategoryRuleSpec.parse(it.element) }
    val storedBook = input.string("book") ?: previous?.book ?: invalid("book")
    // 旧手动规则的默认账本是动态引用。目录按当前有效账本校验，脚本保留原引用。
    val book = if (!input.has("book") && storedBook == CategoryRuleSpec.DEFAULT_BOOK)
        catalog.effectiveBook(storedBook) else storedBook
    val category = input.string("category") ?: previous?.category ?: invalid("category")
    val remark = input.string("remark") ?: previous?.remark.orEmpty()
    if (remark.length > 300) invalid("remark")
    requireKnown("book", book, catalog.books.keys)
    val raw = input.get("conditions")
    val conditions = when {
        raw == null -> previous?.conditions ?: invalid("conditions")
        raw.isJsonArray -> raw.asJsonArray.map {
            if (!it.isJsonObject) invalid("conditions")
            condition(it.asJsonObject)
        }
        else -> invalid("conditions")
    }
    // 上限统计编译后的全部节点。每个 OR 分支可能多出一条方向条件，二次编辑沿用同一限制。
    val maxConditions = 32
    if (conditions.size !in 1..maxConditions) invalid("conditions")
    val spec = CategoryRuleSpec(conditions, storedBook, category, catalog.books.getValue(book), remark)
    val explicit = direction(input)
    val types = catalog.categories.getValue(book).filterValues { category in it }.keys
    requireKnown("category", category, catalog.paths(book, explicit))
    // JS 的 && 比 || 优先。每个 OR 分支都要单独满足目标分类的收支限制。
    val guarded = mutableListOf<Map<String, Any>>()
    val starts = conditions.indices.filter { it == 0 || !spec.isAnd(it) } + conditions.size
    starts.zipWithNext().forEach { (start, end) ->
        val group = conditions.subList(start, end)
        val guards = group.filter { it["type"] == "type" }.map { normalize(it)["billType"].toString() }.distinct()
        if (guards.size > 1 || (explicit != null && guards.any { it != explicit })) invalid("billType")
        val guard = guards.singleOrNull() ?: explicit ?: types.singleOrNull()
        if (guard != null) requireKnown("category", category, catalog.paths(book, guard))
        guarded += group
        if (guards.isEmpty() && guard != null) guarded += CategoryRuleCompiler.billType(guard == "Income", guard)
    }
    if (guarded.size > maxConditions) invalid("conditions")
    return spec.copy(conditions = guarded)
}

private fun compile(spec: CategoryRuleSpec, includeRemark: Boolean = true) =
    try { CategoryRuleCompiler.compile(spec, includeRemark) } catch (_: Exception) { invalid("conditions") }

private fun normalize(c: Map<String, Any>) = try {
    CategoryRuleCompiler.normalize(c)
} catch (_: Exception) { invalid("conditions") }

private fun checkPattern(s: String) {
    try { CategoryRuleCompiler.safeRegex(s) } catch (_: Exception) { invalid("regex") }
}

private fun condition(c: JsonObject): Map<String, Any> {
    val type = c.string("type") ?: invalid("conditions")
    val connector = c.string("connector") ?: "AND"
    if (connector !in setOf("AND", "OR")) invalid("connector")
    fun fields(vararg keys: String) = c.fields("type", "connector", *keys)
    fun amount(key: String): Float = c[key]?.let {
        if (!it.isJsonPrimitive || !it.asJsonPrimitive.isNumber) invalid(key)
        val value = it.asFloat
        if (!value.isFinite() || value == 0f && it.asBigDecimal.signum() != 0) invalid(key)
        value
    } ?: 0f
    val result = when (type) {
        "shopName", "shopItem" -> {
            fields("content", "regex")
            val value = c.string("content")?.takeIf { it.isNotBlank() && it.length <= 200 } ?: invalid("content")
            val regex = c.flag("regex") ?: false
            if (regex) checkPattern(value)
            val name = if (type == "shopName") "商家" else "商品"
            CategoryRuleCompiler.text(type, regex, value, name + (if (regex) "正则" else "包含") + "【$value】")
        }
        "moneyRange" -> {
            fields("minAmount", "maxAmount")
            val min = amount("minAmount")
            val max = amount("maxAmount")
            val label = when {
                min == max -> "= $min"
                min == 0f -> "< $max"
                max == 0f -> "> $min"
                else -> "$min < ¥ < $max"
            }
            runCatching { CategoryRuleCompiler.money(min, max, "¥ $label") }.getOrElse { invalid("moneyRange") }
        }
        "timeRange" -> {
            fields("minTime", "maxTime")
            val min = c.string("minTime") ?: invalid("minTime")
            val max = c.string("maxTime") ?: invalid("maxTime")
            runCatching { CategoryRuleCompiler.time(min, max, "$min–$max") }.getOrElse { invalid("timeRange") }
        }
        "type", "billType" -> {
            fields("billType")
            val value = direction(c) ?: invalid("billType")
            CategoryRuleCompiler.billType(value == "Income", value)
        }
        else -> invalid("conditions")
    }
    return if (connector == "OR") result + ("jsPre" to " || ") else result
}
