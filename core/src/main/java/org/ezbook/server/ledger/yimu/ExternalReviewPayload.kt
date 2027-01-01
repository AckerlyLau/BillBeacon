/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.analysis.CategoryTrace
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpJsonRpc

/** 持久化值沿用 v26。未知状态不能被当成可执行的复核。 */
enum class ReviewState(val value: String) {
    NONE("none"), PENDING("pending"), DUPLICATE("duplicate_suspected"), REVIEWED("reviewed"),
    APPLIED("applied"), IGNORED("ignored");

    val awaitingReview get() = this == PENDING || this == DUPLICATE
    val closed get() = this == APPLIED || this == IGNORED
}

enum class ExternalBillOrigin(val value: String) {
    HISTORY("history"), EXTERNAL_AUTO("external_auto"), SELF_WRITTEN("self_written")
}

val ExternalBillModel.reviewStatus get() = ReviewState.entries.find { it.value == reviewState }
val ExternalBillModel.billOrigin get() = ExternalBillOrigin.entries.find { it.value == origin }

/** null 表示不改；空子分类是明确清空。分类、方向、子分类需要作为一个整体比较。 */
data class ReviewFields(
    val type: String? = null, val category: String? = null, val subCategory: String? = null,
    val book: String? = null, val account: String? = null,
) {
    internal fun conflicts(before: ReviewFields, now: ReviewFields): Boolean {
        fun changed(old: String?, actual: String?, target: String?) =
            actual != old && actual != (target ?: old)
        val classifying = type != null || category != null || subCategory != null
        return classifying && (changed(before.type, now.type, type) ||
            changed(before.category, now.category, category) ||
            changed(before.subCategory, now.subCategory, subCategory)) ||
            book != null && changed(before.book, now.book, book) ||
            account != null && changed(before.account, now.account, account)
    }

    internal fun pendingPatch(now: ReviewFields, income: Boolean): BillPatch {
        val nextType = type?.takeUnless { it == now.type }
        return BillPatch(
            type = nextType,
            category = category?.takeUnless { it == now.category && nextType == null },
            subCategory = subCategory?.takeUnless { income || it == now.subCategory },
            book = book?.takeUnless { it == now.book }, account = account?.takeUnless { it == now.account },
        )
    }

    internal fun json() = args("type" to type, "category" to category, "sub_category" to subCategory,
        "book" to book, "account" to account)
}

internal fun ExternalBillModel.reviewFields() = ReviewFields(type, category, subCategory, bookName, account)

/** 唯一的复核载荷编解码器。appDataId 和 localBillId 必须保持顶层，供 v26 的 json_extract 使用。 */
data class ExternalReviewPayload(
    val fields: ReviewFields = ReviewFields(),
    val tags: List<String> = emptyList(),
    val baseline: ReviewFields? = null,
    val localBillId: Long? = null,
    val ignoredLocalBillId: Long? = null,
    val appDataId: Long? = null,
    val recommended: String? = null,
    val categoryTrace: CategoryTrace? = null,
    val mergeAudit: MergeAudit? = null,
    val originalLocal: BillInfoModel? = null,
    val originalRemote: BillInfoModel? = null,
    val matchingSource: String? = null,
    val initialHistory: Boolean = false,
    val time: String? = null, val amount: Double? = null, val toAccount: String? = null,
    val remark: String? = null, val shopName: String? = null, val shopItem: String? = null,
) {
    internal val hasChanges get() = fields != ReviewFields() || tags.isNotEmpty()

    /** 结案剥离可执行操作和临时匹配信息，保留溯源与折叠快照。 */
    internal fun evidence() = ExternalReviewPayload(
        appDataId = appDataId, categoryTrace = categoryTrace, mergeAudit = mergeAudit,
    )

    fun encode(): String {
        val data = fields.json()
        val details = args(
            "tags" to tags.takeIf { it.isNotEmpty() || originalLocal != null }, "baseline" to baseline?.json(),
            "localBillId" to localBillId, "ignoredLocalBillId" to ignoredLocalBillId, "appDataId" to appDataId,
            "recommended" to recommended, "categoryTrace" to categoryTrace, "mergeAudit" to mergeAudit,
            "originalLocal" to originalLocal, "originalRemote" to originalRemote, "origin" to matchingSource,
            "initialHistory" to initialHistory.takeIf { it }, "time" to time, "amount" to amount,
            "toAccount" to toAccount, "remark" to remark, "shopName" to shopName, "shopItem" to shopItem,
        )
        for ((name, value) in details.entrySet()) data.add(name, value)
        return data.toString()
    }

    companion object {
        private fun JsonObject.text(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString
        private fun JsonObject.fields() = ReviewFields(text("type"), text("category"), text("sub_category"),
            text("book"), text("account"))

        fun decode(raw: String): ExternalReviewPayload? {
            if (raw.isBlank()) return null
            val data = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: return null
            fun <T> snapshot(key: String, type: Class<T>): T? = data[key]?.takeIf { it.isJsonObject }?.let {
                runCatching { McpJsonRpc.gson.fromJson(it, type) }.getOrNull()
            }
            // 旧行可能只有 appDataId，缺失的审计快照不能妨碍其它字段解析。
            val audit = data["mergeAudit"]?.takeIf { it.isJsonObject }?.asJsonObject
                ?.takeIf { it["winnerSnapshot"]?.isJsonObject == true && it["loserSnapshot"]?.isJsonObject == true }
                ?.let { snapshot("mergeAudit", MergeAudit::class.java) }
            return ExternalReviewPayload(
                fields = data.fields(),
                tags = data["tags"]?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull {
                    it.takeIf { tag -> tag.isJsonPrimitive }?.asString
                }.orEmpty(),
                baseline = data["baseline"]?.takeIf { it.isJsonObject }?.asJsonObject?.fields(),
                localBillId = data.text("localBillId")?.toLongOrNull(),
                ignoredLocalBillId = data.text("ignoredLocalBillId")?.toLongOrNull(),
                appDataId = data.text("appDataId")?.toLongOrNull(), recommended = data.text("recommended"),
                categoryTrace = snapshot("categoryTrace", CategoryTrace::class.java), mergeAudit = audit,
                originalLocal = snapshot("originalLocal", BillInfoModel::class.java),
                originalRemote = snapshot("originalRemote", BillInfoModel::class.java),
                matchingSource = data.text("origin"), initialHistory = data.text("initialHistory") == "true",
                time = data.text("time"), amount = data.text("amount")?.toDoubleOrNull()?.takeIf { it.isFinite() },
                toAccount = data.text("toAccount"), remark = data.text("remark"),
                shopName = data.text("shopName"), shopItem = data.text("shopItem"),
            )
        }
    }
}

internal fun ExternalBillModel.reviewPayload() =
    ExternalReviewPayload.decode(suggestedPatchJson) ?: ExternalReviewPayload()
