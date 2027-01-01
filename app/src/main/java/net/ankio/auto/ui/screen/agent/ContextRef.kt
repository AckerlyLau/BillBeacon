/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import android.util.Base64
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import net.ankio.auto.storage.LogPrivacy
import org.ezbook.server.agent.AgentPrivacy
import org.ezbook.server.constant.IconDomain

internal const val MAX_REFS = 8
internal const val MAX_IMAGES = 4
private const val MAX_CHARS = 6000

internal enum class RefKind(val key: String) {
    IMAGE("image"), FILE("file"), SMS("sms"), NOTIFICATION("notification"),
    RAW("raw"), BILL("bill"), ANALYSIS("analysis"), SCENE("scene"),
}

/** 引用只读。原始 URI、权限和未脱敏的报文不会进入草稿或聊天记录。 */
internal class ContextRef private constructor(
    val kind: RefKind,
    val title: String,
    val text: String,
    val source: String,
    val jpeg: ByteArray? = null,
    val truncated: Boolean = false,
    val iconDomain: IconDomain? = null,
) {
    val missingImage get() = kind == RefKind.IMAGE && jpeg == null

    fun metadataOnly() = if (jpeg == null) this else ContextRef(kind, title, "", source)

    fun toJson() = JsonObject().apply {
        addProperty("kind", kind.key)
        addProperty("title", LogPrivacy.sessionText(title))
        iconDomain?.let { addProperty("iconDomain", it.referenceKey) }
        if (truncated) addProperty("truncated", true)
        if (source.isNotEmpty()) addProperty("source", LogPrivacy.sessionText(source))
        if (text.isNotEmpty()) addProperty("text", LogPrivacy.sessionText(text))
    }

    companion object {
        private fun clean(value: String) = AgentPrivacy.referenceText(LogPrivacy.sessionText(value)).trim()

        private fun limit(clean: String, limit: Int): String {
            if (clean.length <= limit) return clean
            return clean.take(limit - 1).trimEnd { it.isHighSurrogate() } + "…"
        }

        fun text(
            kind: RefKind, title: String, text: String, source: String = "", iconDomain: IconDomain? = null,
        ): ContextRef {
            require(iconDomain == null || kind == RefKind.SCENE)
            require(kind != RefKind.IMAGE)
            val body = clean(text)
            return ContextRef(kind, limit(clean(title), 100), limit(body, MAX_CHARS), limit(clean(source), 240),
                truncated = body.length > MAX_CHARS, iconDomain = iconDomain)
        }

        fun image(title: String, jpeg: ByteArray): ContextRef {
            require(jpeg.isNotEmpty() && jpeg.size <= 512 * 1024)
            return ContextRef(RefKind.IMAGE, limit(clean(title), 100), "", "", jpeg)
        }

        fun read(row: JsonObject): ContextRef? {
            fun field(key: String) = row.get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val kind = RefKind.entries.firstOrNull { it.key == field("kind") } ?: return null
            val body = if (kind == RefKind.IMAGE) "" else clean(field("text"))
            return ContextRef(kind, limit(clean(field("title")), 100), limit(body, MAX_CHARS),
                limit(clean(field("source")), 240), truncated = field("truncated") == "true" || body.length > MAX_CHARS,
                iconDomain = if (kind == RefKind.SCENE) IconDomain.entries.find { it.referenceKey == field("iconDomain") } else null)
        }
    }
}

/** 与气泡正文分开拼装。正文使用 JSON 字符串转义，避免引用内容伪造其它条目。 */
internal fun List<ContextRef>.withQuestion(question: String): String {
    if (isEmpty()) return question
    val references = JsonArray().apply { for (ref in this@withQuestion) add(ref.toJson()) }
    return "$question\n\n[References]\n$references\n[/References]"
}

internal fun List<ContextRef>.imageUrls() = mapNotNull { ref ->
    ref.jpeg?.let { "data:image/jpeg;base64," + Base64.encodeToString(it, Base64.NO_WRAP) }
}
