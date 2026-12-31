/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai.tools

import com.google.gson.JsonObject
import org.ezbook.server.ai.AiRuntime
import org.ezbook.server.constant.AssetIconCatalog
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.IconDomain
import org.ezbook.server.log.redactSensitiveFields

/** 只发送脱敏名称、账户类型与文字目录，不发送图像、余额或账户附加字段。 */
object AssetIconTool {
    private val icons = IconSuggestion(IconDomain.ASSET, AssetIconCatalog::byKey)

    private val imageOrUrl = Regex("""(?i)(?:https?|content|file)://|data:image/|base64,""")

    internal fun safeName(value: String): String {
        if (imageOrUrl.containsMatchIn(value)) return "***"
        val sanitized = redactSensitiveFields(value, diagnostics = false, registered = AiRuntime.registeredSecrets())
        return safeCategoryField(sanitized, "").take(80)
    }

    suspend fun suggest(name: String, type: AssetsType): List<AssetIconCatalog.Entry> {
        require(name.isNotBlank())
        val account = JsonObject().apply {
            addProperty("name", safeName(name))
            addProperty("type", when (type) {
                AssetsType.NORMAL -> "普通资产"
                AssetsType.CREDIT -> "信用账户"
                AssetsType.BORROWER -> "借出应收"
                AssetsType.CREDITOR -> "借入应付"
            })
        }
        return icons.request(account)
    }

    internal fun parse(text: String) = icons.parse(text)
}
