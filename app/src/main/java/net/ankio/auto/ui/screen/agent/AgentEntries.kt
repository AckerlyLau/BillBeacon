/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import android.content.Context
import java.time.YearMonth
import net.ankio.auto.R
import net.ankio.auto.ui.screen.bill.BufferEntry
import net.ankio.auto.ui.screen.bill.BufferFilter
import net.ankio.auto.ui.screen.bill.DecisionBill
import net.ankio.auto.ui.screen.bill.decisionBill
import net.ankio.auto.ui.screen.bill.mergedSide
import net.ankio.auto.ui.screen.mapping.MappingTab
import net.ankio.auto.ui.screen.rule.CLOUD_RULES
import net.ankio.auto.utils.DateUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.IconDomain
import org.ezbook.server.db.dao.CaptureSample

internal class AgentEntry(val prompt: String, val references: List<ContextRef>)

internal fun AgentSkill.scene(context: Context, scope: String = ""): ContextRef = with(context) {
    val (description, domain) = when (this@scene) {
        AgentSkill.ASSIGN_CATEGORY_ICONS -> R.string.entry_ref_categories to IconDomain.CATEGORY
        AgentSkill.ASSIGN_BOOK_ICONS -> R.string.entry_ref_books to IconDomain.BOOK
        AgentSkill.ASSIGN_ASSET_ICONS -> R.string.entry_ref_assets to IconDomain.ASSET
        AgentSkill.CONSOLIDATE_CATEGORY_RULES -> R.string.entry_ref_consolidate to null
        else -> summary to null
    }
    val body = buildString {
        append(getString(description))
        if (domain != null) appendLine().append(getString(R.string.entry_ref_icons))
        if (scope.isNotBlank()) appendLine().append(scope)
    }
    ContextRef.text(RefKind.SCENE, getString(title), body, iconDomain = domain)
}

internal fun AgentSkill.entry(context: Context, scope: String = "") =
    AgentEntry(shortPrompt(context), listOf(scene(context, scope)))

internal fun Context.mappingEntry(tab: MappingTab, search: String = ""): AgentEntry {
    val skill = when (tab) {
        MappingTab.Asset -> AgentSkill.FIX_UNMAPPED_ASSETS
        MappingTab.CategoryRule -> AgentSkill.CONSOLIDATE_CATEGORY_RULES
        MappingTab.Category -> null
    }
    if (skill != null) return skill.entry(this)
    val title = getString(tab.title)
    val body = buildString {
        append(getString(R.string.entry_ref_mapping))
        if (search.isNotBlank()) appendLine().append(getString(R.string.entry_ref_search, search))
    }
    return AgentEntry(getString(R.string.agent_mapping_prompt, title), listOf(ContextRef.text(RefKind.SCENE, title, body)))
}

internal fun Context.rulesEntry(
    creator: String, appName: String, app: String = "", type: String = "", search: String = "", write: Boolean = false,
): AgentEntry {
    val segment = getString(if (creator == CLOUD_RULES) R.string.recognition_rules_cloud else R.string.recognition_rules_local)
    val title = getString(R.string.entry_ref_rules, segment, appName.ifBlank { getString(R.string.agent_rule_all_apps) })
    val scope = buildString {
        appendLine(title)
        if (app.isNotBlank()) appendLine(app)
        if (type.isNotBlank()) appendLine(getString(R.string.entry_ref_type, type))
        if (search.isNotBlank()) appendLine(getString(R.string.entry_ref_search, search))
        append(getString(R.string.entry_ref_rule_scope))
    }
    return AgentEntry(getString(if (write) R.string.entry_prompt_write else R.string.entry_prompt_tune),
        listOf(ContextRef.text(RefKind.SCENE, title, scope)))
}

internal fun Context.rawEntry(id: Long, item: CaptureSample?): AgentEntry {
    val body = buildString {
        appendLine(getString(R.string.entry_ref_sample_task))
        if (item != null && item.id == id) {
            appendLine("${item.app} · ${captureChannel(item.type)} · ${DateUtils.stampToDate(item.time)}")
            append(item.data)
        }
    }
    val source = "appDataId=$id"
    return AgentEntry(getString(R.string.entry_prompt_sample),
        listOf(ContextRef.text(RefKind.RAW, getString(R.string.entry_ref_sample), body, source)))
}

internal fun Context.bufferScope(filter: BufferFilter, days: Int): String =
    getString(R.string.entry_ref_buffer, getString(filter.label), days)

/** 只摘录当前卡片的业务字段。外部行的负数展示 ID 不能当作本地账单编号。 */
internal fun Context.billEntry(row: BufferEntry): AgentEntry {
    val status = getString(row.status.label)
    fun billRef(side: DecisionBill, detail: String = ""): ContextRef {
        val bill = side.bill
        val external = side.remote
        val ids = buildList {
            if (external != null) {
                add("externalBillId=${external.id}")
                if (external.remoteId.isNotBlank()) add("remoteBillId=${external.remoteId}")
            } else {
                val localId = (row as? BufferEntry.Merged)?.audit?.localBillId ?: bill.id
                if (localId > 0) add("localBillId=$localId")
                if (row is BufferEntry.Local && row.refund != null) add("refundId=${row.refund.match.id}")
            }
            if (side.sourceId > 0) add("appDataId=${side.sourceId}")
        }.joinToString(" · ")
        val title = getString(if (external == null) R.string.buffer_local else R.string.buffer_remote)
        val body = buildString {
            appendLine(getString(R.string.entry_ref_status, status))
            appendLine("${DateUtils.stampToDate(bill.time)} · ${billHeading(bill)}")
            appendLine(getString(R.string.entry_ref_bill, bill.bookName, bill.cateName))
            val accounts = listOf(bill.accountNameFrom, bill.accountNameTo).filter(String::isNotBlank)
            if (accounts.isNotEmpty()) appendLine(getString(R.string.entry_ref_accounts, accounts.joinToString(" → ")))
            val notes = listOf(bill.shopName, bill.shopItem, bill.remark).filter(String::isNotBlank).distinct()
            if (notes.isNotEmpty()) appendLine(getString(R.string.entry_ref_detail, notes.joinToString(" · ")))
            if (bill.tags.isNotBlank()) appendLine(getString(R.string.entry_ref_tags, bill.tags))
            if (detail.isNotBlank()) append(detail)
        }
        return ContextRef.text(RefKind.BILL, title, body, ids)
    }
    val refs = buildList {
        when (row) {
            is BufferEntry.Local -> add(billRef(row.decisionBill()))
            is BufferEntry.DuplicateReview -> {
                val detail = if (row.local == null) "" else getString(R.string.entry_ref_recommend,
                    getString(if (row.recommendedSide == "local") R.string.buffer_local else R.string.buffer_remote))
                add(billRef(row.decisionBill(), detail))
                row.local?.let { add(billRef(DecisionBill(it))) }
            }
            is BufferEntry.CategoryReview -> {
                val changes = row.suggestedPatch.changes
                val details = if (changes.isEmpty()) "" else getString(R.string.entry_ref_suggest, changes.joinToString(" · "))
                if (row is BufferEntry.Merged) {
                    // 对照卡里的两个历史快照，不能将已被替换的旧账单当成另一笔在账记录。
                    val both = row.audit.kind == "kept_both"
                    val kept = getString(if (both) R.string.buffer_kept_both else R.string.buffer_winner)
                    val other = getString(when {
                        both -> R.string.buffer_kept_both
                        row.audit.winnerSide == "remote" -> R.string.buffer_absorbed
                        else -> R.string.buffer_replaced
                    })
                    add(billRef(row.mergedSide(true), "$kept\n$details"))
                    add(billRef(row.mergedSide(false), other))
                } else add(billRef(row.decisionBill(), details))
            }
        }
    }
    val prompt = when {
        row is BufferEntry.Merged -> R.string.entry_prompt_history
        row is BufferEntry.DuplicateReview && row.local != null -> R.string.entry_prompt_duplicate
        row is BufferEntry.Local && row.refund != null -> R.string.entry_prompt_refund
        else -> R.string.entry_prompt_bill
    }
    return AgentEntry(getString(prompt), refs)
}

/** 与业务入口共用同一套可移除的场景引用，只有实际选择后才附加到当前草稿。 */
internal fun sceneReferences(context: Context): List<ContextRef> = with(context) {
    val month = YearMonth.now()
    fun period(m: YearMonth) = getString(R.string.entry_ref_period, m.atDay(1), m.atEndOfMonth())
    buildList {
        add(ContextRef.text(RefKind.SCENE, getString(R.string.entry_ref_month), period(month)))
        add(ContextRef.text(RefKind.SCENE, getString(R.string.entry_ref_last_month), period(month.minusMonths(1))))
        add(mappingEntry(MappingTab.Category).references.single())
        for (skill in AgentSkill.entries) {
            val scope = when (skill) {
                AgentSkill.COMPARE_MONTHLY_SPENDING -> period(month) + "\n" + period(month.minusMonths(1))
                AgentSkill.RECONCILE_AND_AUDIT -> period(month)
                AgentSkill.TRIAGE_BUFFER_PENDING -> bufferScope(BufferFilter.ALL, PrefManager.localBillCacheDays)
                AgentSkill.TUNE_REMARK_TEMPLATE -> getString(R.string.entry_ref_template, PrefManager.noteFormat)
                AgentSkill.BLOCK_FALSE_CAPTURE -> getString(R.string.entry_ref_filters,
                    PrefManager.dataFilter, PrefManager.dataFilterBlacklist)
                else -> ""
            }
            add(skill.scene(context, scope))
        }
    }
}
