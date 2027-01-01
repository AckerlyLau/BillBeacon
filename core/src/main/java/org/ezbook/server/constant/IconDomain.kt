/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.constant

/** 持久化前缀是旧账单、备份和审计的一部分，与枚举名称无关。 */
enum class IconDomain(val prefix: String, val referenceKey: String) {
    CATEGORY("builtin:cate_icon_", "category"),
    BOOK("builtin:book_icon_", "book"),
    ASSET("builtin:asset_icon_", "asset");

    val entriesList: List<BuiltinIcon>
        get() = when (this) {
            CATEGORY -> CategoryIconCatalog.entries
            BOOK -> BookIconCatalog.entries
            ASSET -> AssetIconCatalog.entries
        }

    private val index by lazy { entriesList.associateBy { it.key } }
    private val searchTerms by lazy {
        entriesList.associate { entry ->
            val names = entry.keywords.split(' ') + listOf(entry.key, entry.zhName, entry.enName)
            entry.key to names.filter(String::isNotBlank)
                .flatMap { listOf(it.lowercase(), normalized(it)) }.distinct()
        }
    }

    /** 名称兜底仍可用原始 key，搜索框和助手统一容忍空白与分隔符。 */
    fun terms(key: String): List<String> = searchTerms.getValue(key)

    fun matches(key: String, query: String): Boolean {
        val search = normalized(query)
        return terms(key).any { search in it }
    }

    private companion object {
        val separators = Regex("""[\s_-]+""")
        fun normalized(value: String) = value.trim().lowercase().replace(separators, " ")
    }

    /** AI 只接收目录中的原始 key，不接受任意资源路径。 */
    fun byKey(key: String): BuiltinIcon? = index[key]

    fun fromValue(value: String?): BuiltinIcon? =
        value?.takeIf { it.startsWith(prefix) }?.let { byKey(it.removePrefix(prefix)) }
}

interface BuiltinIcon {
    val key: String
    val zhName: String
    val enName: String
    val keywords: String
    val domain: IconDomain
    val value: String get() = domain.prefix + key
}
