/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonObject
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.rule.LocalRuleCompiler
import org.ezbook.server.rule.LocalRuleSpec
import java.util.UUID
import org.ezbook.server.settings.SettingsStore

/** 稳定的逻辑 ID 用于审计及冲突检测，绝不拿模型输入直接查询设置表。 */
internal enum class CaptureKey(val id: Long, val field: String, val setting: String, val fallback: String) {
    WHITE(1, "dataFilterWhitelist", Setting.DATA_FILTER, DefaultData.DATA_FILTER),
    BLACK(2, "dataFilterBlacklist", Setting.DATA_FILTER_BLACKLIST, DefaultData.DATA_FILTER_BLACKLIST),
    APPS(3, "listenerApps", Setting.LISTENER_APP_LIST, DefaultData.APP_FILTER),
    NOTE(4, "noteFormat", Setting.NOTE_FORMAT, DefaultData.NOTE_FORMAT);

    suspend fun row(db: AppDatabase): CaptureConfig {
        val stored = SettingsStore.read(setting, db)
        return CaptureConfig(id, field, stored ?: fallback, missing = stored == null)
    }

    companion object {
        fun parse(field: String?) = entries.firstOrNull { it.field == field }
            ?: throw RuleValidationError("key", entries.map { it.field })
    }
}

internal fun String.csvEntries() = split(',').map { it.trim() }.filter { it.isNotEmpty() }
private val packageName = Regex("""[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)*""")

internal fun ChangeRequest.captureChange(table: List<ManagedEntity>): Mutation {
    val key = CaptureKey.parse(input.string("key"))
    val row = table.single { it.id == key.id } as CaptureConfig
    val value = if (key == CaptureKey.NOTE) {
        input.fields("type", "key", "value")
        input.string("value")?.takeIf { it.length <= 1000 } ?: invalid("value")
    } else {
        input.fields("type", "key", "add", "remove")
        fun entries(field: String): Set<String> {
            val raw = input.get(field) ?: return emptySet()
            if (!raw.isJsonArray) invalid(field)
            return raw.asJsonArray.map {
                if (!it.isJsonPrimitive || !it.asJsonPrimitive.isString) invalid(field)
                val entry = it.asString.trim()
                if (entry.isEmpty() || entry.length > 255 || ',' in entry || '\n' in entry || '\r' in entry) invalid(field)
                if (key == CaptureKey.APPS && !packageName.matches(entry)) invalid(field)
                entry
            }.toSet()
        }
        val add = entries("add")
        val remove = entries("remove")
        if (add.isEmpty() && remove.isEmpty() || add.any { it in remove }) invalid("add")
        (row.value.csvEntries().toSet() - remove + add).joinToString(",")
    }
    if (value == row.value) invalid("no_change")
    return build(row, row.copy(value = value, missing = false))
}

/** RecognitionRule 已含名称、开关、来源、脚本与 element（识别表单的 struct）。 */
internal data class RecognitionState(
    val app: String, val type: String, val systemRuleName: String, val autoRecord: Boolean, val updateAt: Long,
)

internal fun RuleModel.recognitionRow() = RecognitionRule(
    id.toLong(), name, enabled = enabled, creator = creator, js = js, element = struct,
    recognition = RecognitionState(app, type, systemRuleName, autoRecord, updateAt),
)

internal fun RecognitionRule.recognitionModel(): RuleModel {
    val state = recognition
    return RuleModel().also {
        it.id = id.coerceAtLeast(0).toInt()
        it.name = name
        it.app = state.app
        it.type = state.type
        it.creator = creator
        it.enabled = enabled
        it.autoRecord = state.autoRecord
        it.systemRuleName = state.systemRuleName
        it.updateAt = state.updateAt
        it.js = js
        it.struct = element
    }
}

internal fun RecognitionRule.recognitionDescription(): String = buildString {
    val rule = recognitionModel()
    append("$name · ${rule.app} · ${rule.type}")
    append(if (enabled) " ✓" else " ⊘")
    append(" · autoRecord=${rule.autoRecord}")
    if (creator == "user") {
        val spec = LocalRuleCompiler.fromRule(rule)
        append("\n${spec.action} · ${spec.regex}")
        if (spec.action != "ignore") {
            append("\n${spec.billType} · ${spec.money}")
            for ((k, v) in spec.mappings()) if (v.isNotBlank()) append(" · $k=$v")
        }
    }
}

private fun LocalRuleSpec.mappings() = mapOf(
    "shopName" to shopName, "shopItem" to shopItem, "accountNameFrom" to accountNameFrom,
    "accountNameTo" to accountNameTo, "fee" to fee, "currency" to currency, "time" to time,
)

internal suspend fun AppDatabase.checkRecognitionNames(changes: List<Mutation>) {
    val forms = changes.filter { it.type == ChangeType.CREATE_LOCAL_RULE || it.type == ChangeType.UPDATE_LOCAL_RULE }
        .map { (it.after as RecognitionRule).recognitionModel() }
    if (forms.distinctBy { Triple(it.app, it.type, it.name) }.size != forms.size) invalid("duplicate")
    for (form in forms) {
        val same = ruleDao().query(form.type, form.app, form.name, "user")
        if (same != null && same.id != form.id) invalid("duplicate")
    }
}

internal fun ChangeRequest.recognitionChange(table: List<ManagedEntity>, approved: RecognitionRule?): Mutation {
    val old = find(table) as? RecognitionRule
    if ((type == ChangeType.CREATE_LOCAL_RULE) != (old == null)) invalid("id")
    if (type == ChangeType.TOGGLE_RECOGNITION_RULE) {
        input.fields("type", "id", "enabled", "autoRecord")
        val row = old ?: invalid("id")
        val previous = row.recognition
        val auto = input.flag("autoRecord") ?: previous.autoRecord
        val changed = row.copy(
            enabled = input.flag("enabled") ?: row.enabled,
            recognition = previous.copy(autoRecord = auto && LocalRuleCompiler.actionOf(row.recognitionModel()) == "record"),
        )
        if (row == changed) invalid("no_change")
        return build(row, changed)
    }
    if (old != null && old.creator != "user") invalid("creator")
    if (type == ChangeType.DELETE_LOCAL_RULE) return delete(old)
    // 业务动作与采集来源各有 type，故将可编辑表单置于独立的 rule 对象。
    input.fields("type", "id", "rule", "appDataId")
    input.integer("appDataId")?.let { if (it <= 0) invalid("appDataId") }
    val form = input.get("rule")?.takeIf { it.isJsonObject }?.asJsonObject ?: invalid("rule")
    form.fields(*recognitionFields.keys.toTypedArray())
    val prior = old?.let { LocalRuleCompiler.fromRule(it.recognitionModel()) } ?: LocalRuleSpec()
    fun text(key: String, default: String, limit: Int = 255) =
        form.string(key)?.also { if (it.length > limit) invalid(key) } ?: default
    val spec = LocalRuleSpec(
        name = text("name", prior.name).trim(), app = text("app", prior.app).trim(),
        type = text("type", prior.type), action = text("action", prior.action), regex = text("regex", prior.regex, 1024),
        enabled = form.flag("enabled") ?: prior.enabled, autoRecord = form.flag("autoRecord") ?: prior.autoRecord,
        billType = text("billType", prior.billType), money = text("money", prior.money),
        shopName = text("shopName", prior.shopName), shopItem = text("shopItem", prior.shopItem),
        accountNameFrom = text("accountNameFrom", prior.accountNameFrom),
        accountNameTo = text("accountNameTo", prior.accountNameTo),
        fee = text("fee", prior.fee), currency = text("currency", prior.currency),
        time = text("time", prior.time), testData = text("testData", prior.testData, 4096),
    )
    if (spec.name.isBlank()) invalid("name")
    if (!packageName.matches(spec.app)) invalid("app")
    if (DataType.entries.none { it.name == spec.type }) invalid("type")
    if (spec.action !in LocalRuleCompiler.actions) invalid("action")
    if (spec.action != "ignore") {
        if (spec.money.isBlank()) invalid("money")
        if (BillType.entries.none { it.name == spec.billType }) invalid("billType")
    }
    // 首次规划时生成，确认时复用，禁止模型指定变量名或脚本。
    val identifier = approved?.recognition?.systemRuleName
        ?: old?.recognition?.systemRuleName?.takeIf(LocalRuleCompiler::validIdentifier)
        ?: "rule_" + UUID.randomUUID().toString().replace("-", "")
    val code = try {
        LocalRuleCompiler.compile(spec, identifier)
    } catch (_: IllegalArgumentException) {
        invalid("regex")
    }
    if (spec.action != "ignore") {
        val groups = Regex(spec.regex).toPattern().matcher("").groupCount()
        for ((key, value) in spec.mappings() + ("money" to spec.money)) {
            // 编译器保留不存在的 $n 字面量，不能让金额归一化把它误当成整数 n。
            if (Regex("""\$([1-9]\d*)""").findAll(value).any { (it.groupValues[1].toIntOrNull() ?: Int.MAX_VALUE) > groups })
                invalid(key)
        }
    }
    return build(old, RecognitionRule(
        old?.id ?: -index.toLong(), spec.name,
        enabled = spec.enabled, js = code, element = LocalRuleCompiler.toStruct(spec, identifier),
        recognition = RecognitionState(spec.app, spec.type, identifier, spec.effectiveAutoRecord,
            approved?.recognition?.updateAt ?: System.currentTimeMillis()),
    ))
}
