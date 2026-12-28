/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonParser

/** JSON ReAct 的 final.answer 已到达的部分可直接显示，不把工具调用 JSON 画进气泡。 */
internal class ReactAnswer {
    private val raw = StringBuilder()
    private val decoded = StringBuilder()
    private var cursor = -1
    private var closed = false

    fun delta(piece: String): String {
        raw.append(piece)
        if (closed) return ""
        if (cursor == -1) {
            cursor = answer.find(raw)?.range?.last?.plus(1) ?: return ""
        }
        val previous = decoded.length
        while (cursor < raw.length) {
            when (val c = raw[cursor]) {
                '"' -> { closed = true; break }
                '\\' -> {
                    if (cursor + 1 == raw.length) break
                    val unicode = raw[cursor + 1] == 'u'
                    val end = cursor + if (unicode) 6 else 2
                    if (end > raw.length && unicode && raw.substring(cursor + 2).all { it.isDigit() || it in "abcdefABCDEF" }) break
                    val stop = if (unicode && (end > raw.length || raw.substring(cursor + 2, end).toIntOrNull(16) == null))
                        cursor + 2 else end
                    val escape = raw.substring(cursor, stop)
                    val value = if (escape[1] in "\"\\/bfnrtu") {
                        runCatching { JsonParser.parseString("\"" + escape + "\"").asString }.getOrNull()
                    } else null
                    decoded.append(value ?: escape)
                    cursor = stop
                }
                else -> { decoded.append(c); cursor++ }
            }
        }
        return decoded.substring(previous)
    }

    val completed get() = closed && decoded.isNotBlank()

    // 只容忍 final 正文中的错误转义。若闭引号之后还有说明文字或第二个对象，
    // 整段都是普通回答，不能把前面的示例当成协议包。
    fun recoveredFinal(): String? {
        if (!completed) return null
        val suffix = raw.substring(cursor + 1).trim()
        if (!suffix.startsWith('}')) return null
        val fence = if (raw.trimStart().startsWith("```")) "```" else ""
        return decoded.toString().takeIf { suffix.drop(1).trim() == fence }
    }

    companion object {
        private val answer = Regex("""^\s*(?:```(?:json)?\s*)?\{\s*"action"\s*:\s*"final"\s*,\s*"answer"\s*:\s*"""")
    }
}
