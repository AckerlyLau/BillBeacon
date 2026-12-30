/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.common

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import net.ankio.auto.R
import org.ezbook.server.constant.BookIconCatalog

object BookIconResolver {
    class Icon internal constructor(val key: String, @DrawableRes val drawable: Int, @StringRes val label: Int) {
        private val entry = requireNotNull(BookIconCatalog.byKey(key))
        val value = entry.value
        internal val terms = (entry.keywords.split(' ') + listOf(key.replace('_', ' '), entry.zhName, entry.enName))
            .map { it.lowercase() }.distinct()

        fun matches(query: String) = terms.any { it.contains(query.trim(), ignoreCase = true) }
    }

    val icons = listOf(
        Icon("daily", R.drawable.book_icon_daily, R.string.book_label_daily),
        Icon("food", R.drawable.book_icon_food, R.string.book_label_food),
        Icon("shopping", R.drawable.book_icon_shopping, R.string.book_label_shopping),
        Icon("reimburse", R.drawable.book_icon_reimburse, R.string.book_label_reimburse),
        Icon("advance", R.drawable.book_icon_advance, R.string.book_label_advance),
        Icon("family", R.drawable.book_icon_family, R.string.book_label_family),
        Icon("couple", R.drawable.book_icon_couple, R.string.book_label_couple),
        Icon("baby", R.drawable.book_icon_baby, R.string.book_label_baby),
        Icon("pet", R.drawable.book_icon_pet, R.string.book_label_pet),
        Icon("home", R.drawable.book_icon_home, R.string.book_label_home),
        Icon("renovation", R.drawable.book_icon_renovation, R.string.book_label_renovation),
        Icon("wedding", R.drawable.book_icon_wedding, R.string.book_label_wedding),
        Icon("car", R.drawable.book_icon_car, R.string.book_label_car),
        Icon("travel", R.drawable.book_icon_travel, R.string.book_label_travel),
        Icon("work", R.drawable.book_icon_work, R.string.book_label_work),
        Icon("side_hustle", R.drawable.book_icon_side_hustle, R.string.book_label_side_hustle),
        Icon("business", R.drawable.book_icon_business, R.string.book_label_business),
        Icon("study", R.drawable.book_icon_study, R.string.book_label_study),
        Icon("medical", R.drawable.book_icon_medical, R.string.book_label_medical),
        Icon("fitness", R.drawable.book_icon_fitness, R.string.book_label_fitness),
        Icon("gift", R.drawable.book_icon_gift, R.string.book_label_gift),
        Icon("hobby", R.drawable.book_icon_hobby, R.string.book_label_hobby),
        Icon("digital", R.drawable.book_icon_digital, R.string.book_label_digital),
        Icon("savings", R.drawable.book_icon_savings, R.string.book_label_savings),
        Icon("invest", R.drawable.book_icon_invest, R.string.book_label_invest),
        Icon("debt", R.drawable.book_icon_debt, R.string.book_label_debt),
        Icon("shared", R.drawable.book_icon_shared, R.string.book_label_shared),
        Icon("other", R.drawable.book_icon_other, R.string.book_label_other),
    )
    private val values = icons.associateBy { it.value }
    private val terms = icons.flatMap { icon -> icon.terms.map { it to icon } }
        .sortedByDescending { it.first.length }
    private val wordBreak = Regex("[^a-z]+")

    fun builtin(value: String?): Icon? = values[value?.trim()]

    /** 长词优先，例如「预付报销」比「报销」更具体。英文按单词匹配，避免 card 命中 car。 */
    fun match(name: String): Icon {
        val text = name.trim().lowercase()
        val words = text.split(wordBreak)
        return terms.firstOrNull { (term, _) ->
            if (term.all { it in 'a'..'z' }) term in words else term in text
        }?.second ?: values.getValue("builtin:book_icon_daily")
    }

    @DrawableRes
    fun resolveByName(name: String): Int = match(name).drawable
}
