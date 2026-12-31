/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.common

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import org.ezbook.server.constant.IconDomain

/** 资源 ID 只在界面层使用。搜索可容忍空白与分隔符，AI 与落盘仍使用原始键。 */
open class PaintedIcon internal constructor(
    domain: IconDomain, val key: String, @DrawableRes val drawable: Int, @StringRes val label: Int,
) {
    private val entry = requireNotNull(domain.byKey(key))
    val value = entry.value
    internal val terms = (entry.keywords.split(' ') + listOf(key, entry.zhName, entry.enName))
        .map(String::lowercase).filter(String::isNotBlank)
        .flatMap { listOf(it, normalize(it)) }.distinct()

    fun matches(query: String): Boolean {
        val search = normalize(query)
        return terms.any { search in it }
    }

    private fun normalize(value: String) = value.trim().lowercase().replace('_', ' ').replace('-', ' ')
}

/** 三个选择器共用内置图鉴、查找与分词。各域仅定义资源表和业务优先级。 */
abstract class BuiltinIconResolver<E : PaintedIcon>(val domain: IconDomain) {
    abstract val icons: List<E>

    protected val keys by lazy { icons.associateBy { it.key } }
    private val words by lazy {
        icons.flatMap { icon -> icon.terms.map { it to icon } }.sortedByDescending { it.first.length }
    }

    fun builtin(value: String?): E? = domain.fromValue(value?.trim())?.let { keys[it.key] }

    protected fun matchesByName(name: String): Sequence<Pair<String, E>> {
        val text = name.trim().lowercase()
        val tokens = text.split(wordBreak)
        return words.asSequence().filter { (term, _) ->
            if (term.all { it in 'a'..'z' }) term in tokens else term in text
        }
    }

    protected companion object {
        val wordBreak = Regex("[^a-z]+")
    }
}
