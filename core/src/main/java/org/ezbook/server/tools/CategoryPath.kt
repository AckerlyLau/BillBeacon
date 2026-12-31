/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.tools

/** 一木支出允许“一级-二级”或带空格的写法。收入项中的连字符属于名称。 */
object CategoryPath {
    fun split(value: String, income: Boolean = false): Pair<String, String> {
        val name = value.trim()
        if (income) return name to ""
        val i = name.indexOf('-')
        if (i <= 0 || i == name.lastIndex) return name to ""
        return name.substring(0, i).trimEnd() to name.substring(i + 1).trimStart()
    }

    fun join(parent: String, child: String): String =
        listOf(parent.trim(), child.trim()).filter(String::isNotEmpty).joinToString(" - ")
}
