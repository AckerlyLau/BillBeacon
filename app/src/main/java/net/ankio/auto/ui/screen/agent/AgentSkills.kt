/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package net.ankio.auto.ui.screen.agent

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.FactCheck
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.automirrored.outlined.Rule
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material.icons.outlined.CreditCard
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Merge
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.ui.graphics.vector.ImageVector
import net.ankio.auto.R

enum class SkillGroup(@StringRes val title: Int) {
    CAPTURE(R.string.agent_group_capture),
    MAPPING(R.string.agent_group_mapping),
    LEDGER(R.string.agent_group_ledger),
}

/** 技能只提供可编辑的任务说明。工具权限、写入确认仍由助手原有流程控制。 */
enum class AgentSkill(
    val id: String,
    val group: SkillGroup,
    @StringRes val title: Int,
    @StringRes val summary: Int,
    @StringRes val promptTemplate: Int,
    val tools: List<String>,
    val icon: ImageVector,
    @StringRes val quickTitle: Int? = null,
) {
    WRITE_LOCAL_RULE(
        "write_local_rule", SkillGroup.CAPTURE, R.string.skill_write_rule, R.string.skill_write_rule_note,
        R.string.skill_write_rule_prompt, listOf("search_raw_data", "search_recognition_rules", "propose_rule_changes"),
        Icons.AutoMirrored.Outlined.Rule, R.string.quick_write,
    ),
    BLOCK_FALSE_CAPTURE(
        "block_false_capture", SkillGroup.CAPTURE, R.string.skill_block, R.string.skill_block_note,
        R.string.skill_block_prompt,
        listOf("search_raw_data", "search_recognition_rules", "get_capture_config", "propose_rule_changes"),
        Icons.Outlined.Block, R.string.quick_block,
    ),
    TUNE_REMARK_TEMPLATE(
        "tune_remark_template", SkillGroup.CAPTURE, R.string.skill_remark, R.string.skill_remark_note,
        R.string.skill_remark_prompt, listOf("get_capture_config", "search_recent_bills", "propose_rule_changes"),
        Icons.Outlined.Description,
    ),
    CONSOLIDATE_CATEGORY_RULES(
        "consolidate_category_rules", SkillGroup.MAPPING, R.string.skill_merge, R.string.skill_merge_note,
        R.string.agent_consolidate_prompt, listOf("list_catalog", "search_category_rules", "propose_rule_changes"),
        Icons.Outlined.Merge, R.string.quick_merge,
    ),
    FIX_UNMAPPED_ASSETS(
        "fix_unmapped_assets", SkillGroup.MAPPING, R.string.skill_assets, R.string.skill_assets_note,
        R.string.skill_assets_prompt,
        listOf("list_catalog", "search_asset_maps", "search_recent_bills", "propose_rule_changes"),
        Icons.Outlined.AccountBalanceWallet, R.string.quick_assets,
    ),
    MIGRATE_CLEANUP_CATEGORY(
        "migrate_cleanup_category", SkillGroup.MAPPING, R.string.skill_migrate, R.string.skill_migrate_note,
        R.string.skill_migrate_prompt, listOf("list_catalog", "query_yimu_bills", "search_category_rules",
            "search_category_maps", "propose_ledger_writes", "propose_rule_changes"),
        Icons.Outlined.Category,
    ),
    ASSIGN_CATEGORY_ICONS(
        "assign_category_icons", SkillGroup.MAPPING, R.string.skill_assign_category_icons,
        R.string.skill_assign_category_icons_note, R.string.skill_assign_category_icons_prompt,
        listOf("list_builtin_icons", "list_category_icons", "propose_rule_changes"), Icons.Outlined.Palette,
    ),
    ASSIGN_BOOK_ICONS(
        "assign_book_icons", SkillGroup.MAPPING, R.string.skill_assign_book_icons,
        R.string.skill_assign_book_icons_note, R.string.skill_assign_book_icons_prompt,
        listOf("list_builtin_book_icons", "list_book_icons", "propose_rule_changes"), Icons.AutoMirrored.Outlined.MenuBook,
    ),
    ASSIGN_ASSET_ICONS(
        "assign_asset_icons", SkillGroup.MAPPING, R.string.skill_assign_asset_icons,
        R.string.skill_assign_asset_icons_note, R.string.skill_assign_asset_icons_prompt,
        listOf("list_builtin_asset_icons", "list_asset_icons", "propose_rule_changes"), Icons.Outlined.CreditCard,
    ),
    TRIAGE_BUFFER_PENDING(
        "triage_buffer_pending", SkillGroup.LEDGER, R.string.skill_triage, R.string.skill_triage_note,
        R.string.skill_triage_prompt,
        listOf("search_buffer_pending", "search_raw_data", "propose_rule_changes", "propose_ledger_writes"),
        Icons.Outlined.Inbox,
    ),
    COMPARE_MONTHLY_SPENDING(
        "compare_monthly_spending", SkillGroup.LEDGER, R.string.skill_compare, R.string.skill_compare_note,
        R.string.skill_compare_prompt, listOf("query_yimu_stats"), Icons.Outlined.BarChart, R.string.quick_compare,
    ),
    RECONCILE_AND_AUDIT(
        "reconcile_and_audit", SkillGroup.LEDGER, R.string.skill_audit, R.string.skill_audit_note,
        R.string.skill_audit_prompt,
        listOf("reconcile_ledger", "query_yimu_bills", "propose_rule_changes", "propose_ledger_writes"),
        Icons.AutoMirrored.Outlined.FactCheck, R.string.quick_audit,
    );

    fun prompt(context: Context, appDataId: Long = 0L): String {
        val template = context.getString(promptTemplate)
        // 只传记录 ID，原文由只读工具按需脱敏后返回。
        return if (appDataId > 0 && "search_raw_data" in tools) {
            context.getString(R.string.agent_skill_sample, appDataId) + "\n" + template
        } else template
    }

    companion object {
        val featured = entries.filter { it.quickTitle != null }
    }
}

/** 页面入口只预填一句可编辑的问题。长模板仍用于技能库和历史会话的重建。 */
internal fun AgentSkill.shortPrompt(context: Context): String = context.getString(when (this) {
    AgentSkill.WRITE_LOCAL_RULE -> R.string.entry_prompt_write
    AgentSkill.BLOCK_FALSE_CAPTURE -> R.string.entry_prompt_block
    AgentSkill.TUNE_REMARK_TEMPLATE -> R.string.entry_prompt_remark
    AgentSkill.CONSOLIDATE_CATEGORY_RULES -> R.string.entry_prompt_cleanup
    AgentSkill.FIX_UNMAPPED_ASSETS -> R.string.entry_prompt_assets
    AgentSkill.MIGRATE_CLEANUP_CATEGORY -> R.string.entry_prompt_migrate
    AgentSkill.ASSIGN_CATEGORY_ICONS -> R.string.entry_prompt_category_icons
    AgentSkill.ASSIGN_BOOK_ICONS -> R.string.entry_prompt_book_icons
    AgentSkill.ASSIGN_ASSET_ICONS -> R.string.entry_prompt_asset_icons
    AgentSkill.TRIAGE_BUFFER_PENDING -> R.string.entry_prompt_triage
    AgentSkill.COMPARE_MONTHLY_SPENDING -> R.string.entry_prompt_compare
    AgentSkill.RECONCILE_AND_AUDIT -> R.string.entry_prompt_audit
})
