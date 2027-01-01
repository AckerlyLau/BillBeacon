/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.db.model

/** v26 reason 原有的可选前缀。只读开头的完整凭据，正文可含竖线或换行。 */
internal data class RefundMatchMetadata(
    val text: String = "",
    val selection: Selection? = null,
    val origin: String? = null,
    val balance: String? = null,
    val income: Income? = null,
) {
    // 只用于策略 B。收入请求发出前进入 VERIFY，只有确认没写入才可重新进入 READY。
    enum class Income(val key: String) { READY("ready"), VERIFY("verify") }

    data class Selection(val fingerprint: String, val version: Int = 4)

    fun encode() = buildString {
        income?.let { append("income-v1:${it.key}|") }
        origin?.let { append("origin-v1:$it|") }
        balance?.let { append("balance-v1:$it|") }
        selection?.let { append("selection-v${it.version}:${it.fingerprint}|") }
        append(text)
    }

    fun withNote(note: String) = copy(text = listOf(text, note).filter(String::isNotBlank).joinToString(" "))

    companion object {
        private val proof = Regex("[0-9a-f]{64}")
        fun decode(value: String): RefundMatchMetadata {
            var tail = value
            fun consume(key: String): String? {
                if (!tail.startsWith(key)) return null
                val digest = tail.substringAfter(key).substringBefore('|', "")
                if (!proof.matches(digest)) return null
                tail = tail.substringAfter('|')
                return digest
            }
            val income = Income.entries.firstOrNull { tail.startsWith("income-v1:${it.key}|") }
            if (income != null) tail = tail.substringAfter('|')
            val origin = consume("origin-v1:")
            val balance = consume("balance-v1:")
            val selected = (4 downTo 2).firstNotNullOfOrNull { version ->
                consume("selection-v$version:")?.let { Selection(it, version) }
            }
            return RefundMatchMetadata(tail, selected, origin, balance, income)
        }
    }
}

internal val RefundMatchModel.metadata get() = RefundMatchMetadata.decode(reason)
