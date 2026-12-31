/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.ledger.yimu.fingerprint

/**
 * 会话 v1 的确认指纹覆盖审计快照的 JSON 字段顺序和默认值。仅在落盘或计算指纹时
 * 补齐旧格式的公共字段。识别字段在 missing 之前，图标在其后，空的嵌套字段不写。
 */
private fun ManagedEntity.snapshotJson(legacyDexOrder: Boolean = false): JsonObject {
    val values = json.toJsonTree(this).asJsonObject
    val row = obj(
        "table" to table, "id" to id, "name" to "", "mapName" to "", "regex" to false,
        "sort" to 0, "enabled" to true, "creator" to "user", "js" to "", "element" to "",
        "recognition" to values.remove("recognition"), "missing" to false,
    )
    for ((key, value) in values.entrySet()) row.add(key, value)
    if (!legacyDexOrder) return row
    // 旧 Android 版 Gson 反射外层 RuleRow 时按 DEX 字段名顺序输出。嵌套值仍由原适配器负责。
    return JsonObject().apply {
        for (key in row.keySet().sorted()) add(key, row[key])
    }
}

internal fun snapshotRows(rows: List<ManagedEntity>): String = json.toJson(rows.map { it.snapshotJson() })

/** 按已知表名选择确切类型，旧记录中多余的占位字段不参与相等比较。 */
internal fun readSnapshot(value: String): List<ManagedEntity> =
    JsonParser.parseString(value).asJsonArray.map { row ->
        val type = when (RuleTable.valueOf(row.asJsonObject["table"].asString)) {
            RuleTable.RULE -> CategoryRule::class.java
            RuleTable.CATEGORY -> CategoryMapping::class.java
            RuleTable.ASSET -> AssetMapping::class.java
            RuleTable.DATA_RULE -> RecognitionRule::class.java
            RuleTable.CAPTURE_CONFIG -> CaptureConfig::class.java
            RuleTable.CATEGORY_ICON -> CategoryIcon::class.java
            RuleTable.BOOK_ICON -> BookIcon::class.java
            RuleTable.ASSET_ICON -> AssetIcon::class.java
        }
        json.fromJson(row, type)
    }

// v1 指纹包含完整旧值。新值通常比较编译结果，避免 JSON 数字格式变化导致误报。
// 识别规则会生成随机函数名和时间，必须按原协议比较结构化输入。
internal fun RuleChangePlan.confirmationFingerprint(legacyDexOrder: Boolean = false) = fingerprint(
    summary, mutations.map { it.type }, mutations.map { it.before?.snapshotJson(legacyDexOrder) },
    mutations.map { if (it.type.table == RuleTable.DATA_RULE) it.input else it.after?.snapshotJson(legacyDexOrder) },
)

internal fun RuleChangePlan.matchesConfirmation(original: String) =
    original == confirmationFingerprint() || original == confirmationFingerprint(legacyDexOrder = true)
