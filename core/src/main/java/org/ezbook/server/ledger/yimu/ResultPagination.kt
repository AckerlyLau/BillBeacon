/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.ledger.mcp.invalidResponse
import org.ezbook.server.ledger.mcp.jsonBool
import org.ezbook.server.ledger.mcp.jsonInt

/** 分页只读取响应包装层，绝不从账单正文、标签和备注推断完整性。 */
internal class ResultPagination(parts: List<JsonObject>, private val exact: Boolean = false) {
    private val more: Boolean?
    private val cursor: Int?
    private val total: Int?

    init {
        if (exact) {
            val groups = parts.flatMap { obj ->
                listOfNotNull(obj["bills"], obj["items"], obj["list"], obj["records"], obj["data"]?.takeIf { it.isJsonArray })
            }.filterNot { it.isJsonNull }
            if (groups.any { !it.isJsonArray || it != groups.first() }) invalidResponse()
        }
        // 只支持响应层、元信息、分页三个位置。未知的嵌套包装不能作为已读完的证据。
        val metaKeys = setOf("meta", "metadata")
        val pageKeys = setOf("pagination", "pageinfo", "paging", "pager", "page")
        fun List<JsonObject>.children(keys: Set<String>) = flatMap { obj ->
            obj.entrySet().mapNotNull { (name, item) ->
                val key = McpJsonRpc.fieldKey(name)
                when {
                    key !in keys || item.isJsonNull -> null
                    item.isJsonObject -> item.asJsonObject
                    key == "page" && jsonInt(item) != null -> null
                    else -> invalidResponse()
                }
            }
        }
        val meta = parts.children(metaKeys)
        val pages = (parts + meta).children(pageKeys)
        if (meta.children(metaKeys).isNotEmpty() || pages.children(metaKeys + pageKeys).isNotEmpty()) invalidResponse()
        val fields = (pages + meta + parts).flatMap { it.entrySet() }
            .filterNot { it.value.isJsonNull }.groupBy({ McpJsonRpc.fieldKey(it.key) }, { it.value })
        fun <T> read(vararg keys: String, parse: (JsonElement) -> T?): T? {
            val values = keys.flatMap { fields[it].orEmpty() }.map { parse(it) ?: invalidResponse() }.distinct()
            if (values.size > 1) invalidResponse()
            return values.singleOrNull()
        }
        fun count(item: JsonElement) = jsonInt(item)?.takeIf { it >= 0 }
        more = read("truncated", "hasmore", parse = ::jsonBool)
        cursor = read("nextoffset", parse = ::count)
        // 独立分页对象存在时，外层 total 可能是整元金额，不能用作页数或缺单判断。
        // 只有旧式平铺回包才用整数 total 推断条数。
        val counts = read("matchedcount", "totalcount", parse = ::count)
        total = when {
            counts != null -> counts
            pages.isNotEmpty() -> pages.firstNotNullOfOrNull { it["total"]?.let(::count) }
            else -> fields["total"]?.firstNotNullOfOrNull(::count)
        }
    }

    fun <T> page(
        items: List<T>, offset: Int, previousTotal: Int? = null, balance: Double? = null,
    ): DetailPage<T> {
        val end = offset.toLong() + items.size
        val expected = total
        val remaining = expected?.let { it > end }
        val changed = !exact && previousTotal != null && expected != null && expected != previousTotal
        if (!exact && previousTotal != null && items.isEmpty()) {
            return DetailPage(items, null, expected, balance)
        }
        if (!changed && remaining != null && more != null && more != remaining) invalidResponse()
        if (!changed && expected != null && items.isNotEmpty() && expected < end) invalidResponse()
        val truncated = more ?: remaining ?: (cursor != null)
        if (!truncated) return DetailPage(items, null, expected, balance)
        val next = cursor ?: end.takeIf { it <= Int.MAX_VALUE }?.toInt() ?: invalidResponse()
        if (next <= offset || items.isEmpty() || !changed && expected != null && next >= expected) invalidResponse()
        return DetailPage(items, next, expected, balance)
    }
}
