/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package org.ezbook.server.agent

import com.google.gson.JsonObject
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.AssetsModel
import java.security.MessageDigest

internal const val BUILTIN_ASSET_ICONS = "list_builtin_asset_icons"
internal const val ASSET_ICONS = "list_asset_icons"

internal suspend fun AgentPrivacy.assetIcons(db: AppDatabase, args: JsonObject): String {
    args.fields("missingOnly", "limit", "offset")
    val missingOnly = args.flag("missingOnly") ?: true
    val assets = db.assetsDao().load().filter { it.id > 0 && (!missingOnly || it.icon.isBlank()) }
    return iconPage(args, assets) {
        obj("id" to it.id, "name" to redact(it.name).iconDisplayName(), "type" to it.type.name,
            "currentIcon" to IconTask.ASSET.publicValue(it.icon))
    }
}

// 用原名和类型的摘要区分脱敏后同名的卡片。快照无需附加信息、币种或排序。
internal fun AssetsModel.iconState(): AssetIconState {
    val identity = MessageDigest.getInstance("SHA-256").digest("${type.name}:$name".toByteArray()).toHexString()
    return AssetIconState(sampleText(name.iconDisplayName()), identity, icon)
}

internal data class AssetIconState(val name: String, val identity: String, val icon: String) {
    fun description() = "$name → ${IconTask.ASSET.publicValue(icon).removePrefix("builtin:asset_icon_").ifBlank { "∅" }}"
    override fun toString() = "AssetIconState(icon=${IconTask.ASSET.publicValue(icon)})"
}

internal fun Mutation.assetIconPreview(privacy: AgentPrivacy): AssetIconPreview? {
    val old = before?.assetIcon ?: return null
    if (privacy.redact(old.name) != old.name || privacy.redact(old.icon) != old.icon) invalid("private_icon")
    return AssetIconPreview(old.name, IconTask.ASSET.publicValue(old.icon),
        IconTask.ASSET.publicValue(requireNotNull(after?.assetIcon).icon))
}
