/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonObject
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.yimu.reviewData
import org.ezbook.server.ledger.yimu.tags
import org.ezbook.server.rule.LocalRuleCompiler
import org.ezbook.server.tools.DataConvert

internal const val RAW_DATA = "search_raw_data"
internal const val RECOGNITION_RULES = "search_recognition_rules"
internal const val CAPTURE_CONFIG = "get_capture_config"
internal const val BUFFER_PENDING = "search_buffer_pending"

/** 只返回显式选择的字段，禁止把脚本、截图、复核原始快照或无关设置序列化给模型。 */
internal class CaptureReads(private val db: AppDatabase, private val privacy: AgentPrivacy) {
    suspend fun read(name: String, args: JsonObject): String {
        if (name == CAPTURE_CONFIG) {
            args.fields()
            val result = JsonObject()
            for (key in CaptureKey.entries) {
                val raw = key.row(db).mapName
                if (key == CaptureKey.NOTE) result.addProperty(key.field, privacy.captureText(raw))
                else result.add(key.field, json.toJsonTree(privacy.tags(raw.csvEntries()).map { privacy.captureText(it, 255) }))
            }
            // 通常只有几十个词。若个性化名单很长，保留提示，不把截断的名单当完整配置。
            val out = result.toString()
            return if (out.toByteArray().size <= MAX_TOOL_BYTES) out
                else obj("error" to "capture_config_too_large", "truncated" to true).toString()
        }
        val limit = (args.integer("limit") ?: 20L).coerceIn(1, 50).toInt()
        val offset = (args.integer("offset") ?: 0L).also { if (it !in 0..Int.MAX_VALUE.toLong()) invalid("offset") }.toInt()
        val keyword = args.string("keyword").orEmpty()
        val app = args.string("app")?.takeIf { it.isNotBlank() }
        val type = args.string("type")?.also { if (DataType.entries.none { entry -> it == entry.name }) invalid("type") }
        val rows = when (name) {
            RAW_DATA -> {
                args.fields("app", "type", "matched", "keyword", "id", "limit", "offset")
                val matched = when (args["matched"]?.takeIf { it.isJsonPrimitive }?.asString) {
                    "all" -> null
                    null -> if (args.has("matched")) invalid("matched") else null
                    "true" -> true
                    "false" -> false
                    else -> invalid("matched")
                }
                val id = args.integer("id")?.also { if (it <= 0) invalid("id") }
                db.dataDao().captureSamples(app, type, limit + 1, offset, id, matched, keyword).map { row ->
                    // 使用与试跑相同的扁平格式，避免模型针对 JSON 转义编写正则。
                    val data = privacy.captureText(DataConvert.convert(row.data))
                    obj("id" to row.id, "appDataId" to row.id, "app" to row.app, "type" to row.type,
                        "time" to row.time, "matched" to row.match, "rule" to row.rule, "data" to data)
                }
            }
            RECOGNITION_RULES -> {
                args.fields("creator", "app", "type", "keyword", "enabledOnly", "limit", "offset")
                val creator = args.string("creator")?.takeUnless { it == "all" }
                if (creator != null && creator !in setOf("system", "user")) invalid("creator")
                db.ruleDao().searchForms(creator, app, type, args.flag("enabledOnly") ?: false, keyword,
                    limit + 1, offset).map { row ->
                    val form = if (row.creator == "user") {
                        json.toJsonTree(LocalRuleCompiler.fromRule(row)).asJsonObject.apply { remove("testData") }
                    } else obj("name" to row.name, "app" to row.app, "type" to row.type,
                        "enabled" to row.enabled, "autoRecord" to row.autoRecord)
                    form.apply {
                        addProperty("id", row.id)
                        addProperty("creator", row.creator)
                    }
                }
            }
            BUFFER_PENDING -> {
                args.fields("keyword", "limit", "offset")
                buffer().filter { keyword.isBlank() || it.toString().contains(keyword, ignoreCase = true) }
                    .drop(offset).take(limit + 1)
            }
            else -> invalid("unknown_tool")
        }
        return privacy.result(JsonObject(), mapOf("items" to rows.take(limit)), sampleLimit = when (name) {
            RAW_DATA -> 4096
            RECOGNITION_RULES -> 1024
            else -> 120
        }, resumeAt = { count -> (offset + count).takeIf { count < rows.size } })
    }

    private fun BillInfoModel.summary() = obj(
        "localBillId" to id, "appDataId" to appDataId.takeIf { it > 0 }, "state" to state.name,
        "time" to time, "amount" to money, "currency" to currency, "type" to type.name,
        "book" to bookName, "category" to cateName, "account" to accountNameFrom, "toAccount" to accountNameTo,
        "shopName" to shopName, "shopItem" to shopItem, "remark" to remark, "syncError" to syncError,
        "app" to app, "rule" to ruleName, "tags" to privacy.tags(getTagList()).take(20),
    )

    private suspend fun buffer(): List<JsonObject> {
        val bills = db.billInfoDao()
        val waiting = bills.loadBuffer(Long.MAX_VALUE).associateBy { it.id }.toMutableMap()
        val reviews = db.externalBillDao().pending().map { row ->
            val patch = row.reviewData()
            fun primitive(key: String) = patch[key]?.takeIf { it.isJsonPrimitive }?.asString
            // 已合并但分类尚待确认时，本地识别行可能已过期；与缓冲区一样从留存的本地侧提取摘要。
            val audit = patch["mergeAudit"]?.takeIf { it.isJsonObject }?.asJsonObject
            val linked = audit?.get("localBillId")?.takeIf { it.isJsonPrimitive }?.asString
            val id = (primitive("localBillId") ?: linked)?.toLongOrNull()?.takeIf { it > 0 }
            val local = id?.let { waiting.remove(it) ?: bills.queryId(it) }
            val original = if (audit != null && linked != null) {
                val localWon = audit["winnerSide"]?.takeIf { it.isJsonPrimitive }?.asString == "local"
                audit[if (localWon) "winnerSnapshot" else "loserSnapshot"]
            } else patch["originalLocal"]
            val localSummary = local?.summary() ?: original?.takeIf { it.isJsonObject }?.let {
                runCatching { json.fromJson(it, BillInfoModel::class.java).summary() }.getOrNull()
            }
            val suggested = JsonObject()
            for (key in listOf("type", "category", "sub_category", "book", "account")) {
                primitive(key)?.let { suggested.addProperty(key, it) }
            }
            patch["tags"]?.takeIf { it.isJsonArray }?.asJsonArray?.let { tags ->
                val labels = tags.mapNotNull { it.takeIf { t -> t.isJsonPrimitive }?.asString }
                suggested.add("tags", json.toJsonTree(privacy.tags(labels).take(20)))
            }
            val remote = obj("remoteId" to privacy.reference(row.remoteId), "type" to row.type, "amount" to row.money,
                "currency" to row.currency, "time" to row.time, "book" to row.bookName,
                "category" to row.category, "sub_category" to row.subCategory, "account" to row.account,
                "toAccount" to row.toAccount, "remark" to row.remark, "tags" to privacy.tags(row.tags()).take(20))
            obj("externalBillId" to row.id, "reviewState" to row.reviewState, "localBillId" to id,
                "appDataId" to primitive("appDataId")?.toLongOrNull(), "recommended" to primitive("recommended"),
                "suggestedPatch" to suggested, "remote" to remote, "local" to localSummary)
        }
        return reviews + waiting.values.map { it.summary() }
    }
}
