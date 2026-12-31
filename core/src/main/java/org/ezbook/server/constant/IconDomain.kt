/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.constant

/** 持久化前缀是旧账单、备份和审计的一部分，与枚举名称无关。 */
enum class IconDomain(val prefix: String) {
    CATEGORY("builtin:cate_icon_"),
    BOOK("builtin:book_icon_"),
    ASSET("builtin:asset_icon_");

    val entriesList: List<BuiltinIcon>
        get() = when (this) {
            CATEGORY -> CategoryIconCatalog.entries
            BOOK -> BookIconCatalog.entries
            ASSET -> AssetIconCatalog.entries
        }

    private val index by lazy { entriesList.associateBy { it.key } }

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
