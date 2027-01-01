/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.PauseCircle
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeText

/** 展开状态只属于当前这次生成。结束、重试和重新进入页面时都按实际工作状态重新决定。 */
@Composable
internal fun AgentTimeline(steps: List<TraceStep>, working: Boolean, activeTool: TraceStep.Tool?) {
    if (steps.isEmpty()) return
    val d = AnkioTheme.design
    val c = d.colors
    var expanded by remember(working) { mutableStateOf(working) }
    Column(Modifier.fillMaxWidth().clip(agentCorner).background(c.tonalLow)) {
        Row(
            Modifier.fillMaxWidth().testTag("agent:thinking")
                .clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(if (expanded) R.string.agent_trace_collapse else R.string.agent_trace_expand),
                ) { expanded = !expanded }
                .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ThemeText(stringResource(R.string.agent_reasoning), d.type.sectionLabel, c.accent, Modifier.weight(1f))
            val calls = steps.count { it is TraceStep.Tool }
            if (calls > 0) {
                ThemeText(stringResource(R.string.agent_trace_count, calls), d.type.rowSub, c.muted,
                    Modifier.padding(end = 8.dp))
            }
            ThemeIcon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null,
                Modifier.size(20.dp), c.accent)
        }
        if (expanded || activeTool != null) {
            Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 10.dp)) {
                // 收起进行中的过程时，仍显示当前正在进行的操作。
                val visible = if (expanded) steps else listOfNotNull(activeTool)
                visible.forEachIndexed { index, step ->
                    val rail = Modifier.fillMaxWidth().drawBehind {
                        val x = 8.dp.toPx()
                        val node = 16.dp.toPx()
                        drawLine(c.line, Offset(x, if (index == 0) node else 0f),
                            Offset(x, if (index == visible.lastIndex) node else size.height), 1.dp.toPx())
                    }.padding(vertical = 6.dp)
                    when (step) {
                        is TraceStep.Thought -> Row(rail, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(Modifier.size(16.dp, 20.dp), contentAlignment = Alignment.Center) {
                                Box(Modifier.size(8.dp).background(c.accent, CircleShape))
                            }
                            ThemeText(step.text, d.type.body, c.muted)
                        }
                        is TraceStep.Tool -> Box(rail.testTag("agent:trace:tool:${step.callId}")) {
                            if (step.callId == activeTool?.callId) AgentProgress(step.kind.label(running = true))
                            else ToolResult(step)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolResult(step: TraceStep.Tool) {
    val d = AnkioTheme.design
    val c = d.colors
    val (icon, label, tint) = when (step.status) {
        ToolStatus.DONE -> Triple(Icons.Outlined.CheckCircle, R.string.agent_trace_done, c.success)
        ToolStatus.FAILED -> Triple(Icons.Outlined.ErrorOutline, R.string.agent_trace_failed, c.danger)
        ToolStatus.INTERRUPTED -> Triple(Icons.Outlined.PauseCircle, R.string.agent_trace_interrupted, c.warm)
        ToolStatus.RUNNING -> Triple(Icons.Outlined.Schedule, R.string.agent_trace_running, c.accent)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ThemeIcon(icon, null, Modifier.padding(top = 2.dp).size(16.dp).background(c.tonalLow), tint)
        ThemeText(stringResource(step.kind.label(running = false)), d.type.pageSubtitle, c.text, Modifier.weight(1f))
        ThemeText(stringResource(label), d.type.rowSub, tint)
    }
}

// 只使用本地化文案，结束后不再使用“正在…”提示。不读取协议名、参数或返回内容。
private fun TraceTool.label(running: Boolean): Int = when (this) {
    TraceTool.CATALOG -> if (running) R.string.agent_catalog else R.string.agent_trace_catalog
    TraceTool.CATEGORY_RULES -> if (running) R.string.agent_rules else R.string.agent_trace_category_rules
    TraceTool.CATEGORY_MAPS -> if (running) R.string.agent_maps else R.string.agent_trace_category_maps
    TraceTool.ASSET_MAPS -> if (running) R.string.agent_maps else R.string.agent_trace_asset_maps
    TraceTool.RECENT_BILLS -> if (running) R.string.agent_samples else R.string.agent_trace_recent_bills
    TraceTool.RAW_DATA -> if (running) R.string.agent_search_raw else R.string.agent_trace_raw_data
    TraceTool.RECOGNITION_RULES -> if (running) R.string.agent_search_recognition else R.string.agent_trace_recognition_rules
    TraceTool.CAPTURE_CONFIG -> if (running) R.string.agent_capture_config else R.string.agent_trace_capture_config
    TraceTool.BUFFER_PENDING -> if (running) R.string.agent_search_buffer else R.string.agent_trace_buffer_pending
    TraceTool.STATS -> if (running) R.string.agent_stats else R.string.agent_trace_stats
    TraceTool.BILLS -> if (running) R.string.agent_bills else R.string.agent_trace_bills
    TraceTool.RECONCILE -> if (running) R.string.agent_reconcile else R.string.agent_trace_reconcile
    TraceTool.RULE_PLAN -> if (running) R.string.agent_dry_run else R.string.agent_trace_rule_plan
    TraceTool.WRITE_PLAN -> if (running) R.string.agent_write_preview else R.string.agent_trace_write_plan
    TraceTool.BUILTIN_ICONS -> if (running) R.string.agent_builtin_icons else R.string.agent_trace_builtin_icons
    TraceTool.CATEGORY_ICONS -> if (running) R.string.agent_category_icons else R.string.agent_trace_category_icons
    TraceTool.BUILTIN_BOOK_ICONS -> if (running) R.string.agent_builtin_book_icons else R.string.agent_trace_builtin_book_icons
    TraceTool.BOOK_ICONS -> if (running) R.string.agent_book_icons else R.string.agent_trace_book_icons
    TraceTool.BUILTIN_ASSET_ICONS -> if (running) R.string.agent_builtin_asset_icons else R.string.agent_trace_builtin_asset_icons
    TraceTool.ASSET_ICONS -> if (running) R.string.agent_asset_icons else R.string.agent_trace_asset_icons
    TraceTool.UNKNOWN -> if (running) R.string.agent_trace_running_unknown else R.string.agent_trace_unknown
}
