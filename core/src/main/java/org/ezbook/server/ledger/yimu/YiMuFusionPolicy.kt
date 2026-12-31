/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import org.ezbook.server.analysis.BillMerger
import org.ezbook.server.analysis.DuplicateDetector
import org.ezbook.server.analysis.toDedupCandidate
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.AssetsModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel

/** 只挂靠来源时不需要 BillInput（转账和还款也没有对应的更新协议）。 */
internal data class FusionPlan(
    val update: BillInput? = null,
    val classification: ReviewSuggestion = ReviewSuggestion(),
    val reviewOnly: Boolean = false,
)

private fun String.meaningful() = trim().takeUnless { it in BillMerger.paymentChannels }.orEmpty()
private val cardDigits = Regex("""\d{3,}""")

/** 先核对所有原始来源，再择优。不能让某次资产映射、父单合并或旧复核快照掩盖另一张卡。 */
internal class YiMuFusionPolicy(
    private val row: ExternalBillModel,
    private val sources: List<BillInfoModel>,
    private val level: YiMuMergeLevel,
    private val defaultBook: String,
) {
    private val transfer = row.type.isAccountTransfer()
    private fun mainAccount(from: String, to: String) = if (!transfer && from.isBlank()) to else from
    private val from = listOf(mainAccount(row.account, row.toAccount)) + sources.flatMap {
        listOf(mainAccount(it.accountNameFrom, it.accountNameTo), mainAccount(it.rawAccountNameFrom, it.rawAccountNameTo))
    }
    private val to = listOf(row.toAccount) + sources.flatMap {
        listOf(it.accountNameTo, it.rawAccountNameTo)
    }
    // 本地识账会将默认占位符解析成实际名称。非默认账本才参与冲突判断，已记账时保留一木的账本。
    private val books = (listOf(row.bookName) + sources.map { it.bookName })
        .map { it.explicitBook(defaultBook) }.filter(String::isNotEmpty).distinct()
    private val preferredBook = row.bookName.explicitBook().ifBlank { books.firstOrNull().orEmpty() }

    fun isCandidate(baseCurrency: String, window: Long): Boolean {
        val remote = row.toDedupCandidate() ?: return false
        for ((index, bill) in sources.withIndex()) {
            if (bill.type == BillType.IncomeRefund) return false
            val local = bill.toDedupCandidate(baseCurrency) ?: return false
            if (!local.direction.sameYiMuDirection(remote.direction)) return false
            if (!remote.currencyCode.ifBlank { baseCurrency }.equals(local.currencyCode.ifBlank { baseCurrency }, true)) return false
            if (index == 0) {
                if (!local.inPaymentWindow(remote, DuplicateDetector.matchWindow(window, bill))) return false
            } else if (!DuplicateDetector.sameAmountAndCurrency(remote, local)) return false
        }
        return hasDetails()
    }

    fun compatibleSources(): Boolean {
        if (books.size > 1 && (level != YiMuMergeLevel.AGGRESSIVE || row.bookName.explicitBook().isBlank())) return false
        return compatibleCards(from) && compatibleCards(to)
    }

    private fun compatibleCards(names: List<String>): Boolean {
        val cards = names.distinct().filter { cardDigits.containsMatchIn(it) }
        return cards.all { a -> cards.all { b -> DuplicateDetector.compatibleAccount(a, b) } }
    }

    private fun accountAllowed(asset: String, existing: String): Boolean {
        if (asset.isBlank() || existing.isBlank() || asset == existing) return true
        return when (level) {
            YiMuMergeLevel.OFF -> false
            YiMuMergeLevel.CONSERVATIVE -> asset.meaningful().isEmpty() || existing.meaningful().isEmpty() ||
                asset.contains(existing) || existing.contains(asset) ||
                cardDigits.containsMatchIn(asset) && cardDigits.containsMatchIn(existing) &&
                    DuplicateDetector.compatibleAccount(asset, existing)
            else -> true
        }
    }

    private fun hasDetails() = transfer && from.any(String::isNotBlank) && to.any(String::isNotBlank) ||
        !row.category.isFallbackCategory() || row.remark.meaningful().isNotEmpty() ||
        row.location.isNotBlank() || row.tagNames().isNotEmpty() || (from + to).any { it.meaningful().isNotEmpty() } ||
        sources.any { bill ->
            !bill.cateName.isFallbackCategory() || bill.getTagList().isNotEmpty() ||
                listOf(bill.shopName, bill.shopItem, bill.remark).any { it.meaningful().isNotEmpty() }
        }

    private fun context(known: List<AssetsModel>, category: String): BillInfoModel {
        val bill = sources.first().copy(cateName = category, bookName = preferredBook)
        for (source in sources.drop(1)) {
            BillMerger.mergeAccountInfo(source, bill, known)
            BillMerger.mergeShopInfo(source, bill)
            BillMerger.mergeChannelInfo(source, bill)
            BillMerger.mergeFeeInfo(source, bill)
            if (bill.remark.meaningful().isEmpty()) bill.remark = source.remark
        }
        // 保留实际商户和商品的完整字面值，避免银行短信的通道名污染精确规则。
        val merchants = sources.filter { it.shopName.meaningful().isNotEmpty() }
        if (merchants.isEmpty()) bill.shopName = ""
        val merchant = merchants.firstOrNull { it.app == "com.tencent.mm" } ?: merchants.singleOrNull()
        merchant?.let {
            bill.shopName = it.shopName
            if (it.shopItem.isNotBlank()) bill.shopItem = it.shopItem
            if (it.remark.meaningful().isNotEmpty()) bill.remark = it.remark
        }
        if (bill.fee == 0.0) bill.fee = row.fee
        bill.setTagList(sources.flatMap { it.getTagList() }.cleanTags())
        return bill
    }

    private fun categorySource(): BillInfoModel? {
        // 父单可能沿用 AI 子单的分类，规则名却已替换为合并展示名。此时父单不能重复充当非 AI 证据。
        val aiCategories = sources.filter { it.isChild() && it.hasAiCategory() }
            .map { it.groupId to it.categoryPair() }.toSet()
        val classified = sources.filterNot {
            it.cateName.isFallbackCategory() || (!it.isChild() && (it.id to it.categoryPair()) in aiCategories)
        }
        val preferred = classified.filterNot { it.hasAiCategory() }.ifEmpty { classified }
        val first = preferred.firstOrNull() ?: return null
        if (row.type == "income") return first
        val parent = if (row.category.isFallbackCategory()) first.categoryPair().first else row.category
        return preferred.firstOrNull {
            val (category, child) = it.categoryPair()
            category == parent && child.isNotEmpty()
        } ?: first
    }

    /** 分类不一致不等于交易不一致。关闭自动融合时仍保留原来的人工对比。 */
    private fun category(suggestion: ReviewSuggestion, local: BillInfoModel): Pair<String, String>? {
        val original = row.category to row.subCategory
        val proposed = when {
            !suggestion.category.isFallbackCategory() -> suggestion.category to suggestion.subCategory
            // 实际复核已按目录排除无效分类，不能再从本地带回被拒绝的类别。
            suggestion.trace != null || local.cateName.isFallbackCategory() -> original
            row.type == "income" -> local.cateName to ""
            else -> local.categoryPair()
        }
        if (level == YiMuMergeLevel.OFF) {
            if (!local.cateName.isFallbackCategory() && local.categoryPair() != original) return null
            val localCategory = suggestion.trace?.localCategory.orEmpty()
            if (localCategory.isNotEmpty() && localCategory != row.path()) return null
            return original.takeIf { it == proposed }
        }
        if (suggestion.fromRule || suggestion.fromAi) return proposed
        return if (row.category.isFallbackCategory() || row.category == proposed.first && row.subCategory.isBlank())
            proposed else original
    }

    suspend fun plan(
        known: List<AssetsModel>, analyze: (suspend (ExternalBillModel) -> ReviewSuggestion)?,
        mode: String = "suggest",
    ): FusionPlan? {
        if (transfer) return FusionPlan().takeIf {
            compatibleSources() && sources.all { accountAllowed(it.accountNameFrom, row.account) && accountAllowed(it.accountNameTo, row.toAccount) }
        }
        val source = categorySource()
        val bill = context(known, source?.cateName.orEmpty())
        bill.categoryTrace = source?.categoryTrace.orEmpty()
        // 拼接后的规则名可能以别的来源结尾。以实际提供分类的来源为准。
        val suggestion = analyze?.invoke(row) ?: reviewRules(
            row, bill, localAi = source?.hasAiCategory() == true, sources = sources,
        )
        // 金额、币种、方向等已核对。账本、卡号或合并策略不允许自动操作时，仍向人工复核提供分类依据。
        val manual = FusionPlan(classification = suggestion, reviewOnly = true)
        if (!compatibleSources() || suggestion.type.isNotBlank() && suggestion.type != row.type) return manual
        if (suggestion.confidence < 0.85 && !suggestion.fromAi) return manual
        val (parent, child) = category(suggestion, bill) ?: return manual
        // 只有分类服从「仅建议」。互补的账户、标签和备注仍按合并档位独立处理。
        val autoCategory = suggestion.autoCategory(level, mode) || !suggestion.fromRule && !suggestion.fromAi
        val classification = ReviewSuggestion(
            category = parent, subCategory = child, fromRule = suggestion.fromRule, fromAi = suggestion.fromAi,
            trace = suggestion.trace,
        )
        val ruleBook = suggestion.book.explicitBook(defaultBook)
        val book = preferredBook.ifBlank { ruleBook }.ifBlank { row.bookName }
        if (ruleBook.isNotEmpty() && ruleBook != book &&
            (level != YiMuMergeLevel.AGGRESSIVE || row.bookName.explicitBook().isEmpty())) return manual

        val asset = suggestion.account.ifBlank { bill.accountNameFrom.ifBlank { bill.accountNameTo } }
        if (!accountAllowed(asset, row.account) || !from.all { DuplicateDetector.compatibleAccount(asset, it) }) return manual
        val preferred = when (level) {
            YiMuMergeLevel.OFF -> row.account
            YiMuMergeLevel.CONSERVATIVE -> if (row.account.isBlank() ||
                row.account.meaningful().isEmpty() && asset.meaningful().isNotEmpty()) asset else row.account
            else -> BillMerger.selectBetterAccount(asset, row.account, known)
        }
        val note = suggestion.remark.meaningful().ifBlank { bill.remark.meaningful() }.ifBlank {
            listOf(bill.shopName, bill.shopItem).map { it.meaningful() }.filter(String::isNotEmpty).distinct().joinToString(" ")
        }
        val old = row.asInput()
        val improved = old.copy(
            category = if (autoCategory) parent else row.category,
            subCategory = if (autoCategory) child else row.subCategory,
            account = preferred, book = book,
            remark = if (row.remark.meaningful().isEmpty() && note.isNotBlank()) note else row.remark,
            tags = (old.tags + bill.getTagList() + suggestion.tags).cleanTags(),
        )
        if (level == YiMuMergeLevel.OFF) {
            // 仅标签不同不需要用户选边，关闭自动合并时也不向一木写标签。
            if (improved.copy(tags = old.tags) != old || note.isNotEmpty() && note != row.remark) return manual
            return FusionPlan(classification = classification)
        }
        return FusionPlan(improved.takeIf { it != old }, classification)
    }
}
