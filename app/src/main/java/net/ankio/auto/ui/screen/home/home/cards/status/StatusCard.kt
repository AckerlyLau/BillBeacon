/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.ui.screen.home.home.cards.status

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.outlined.TrackChanges
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import net.ankio.auto.R
import net.ankio.auto.storage.Logger
import net.ankio.auto.ui.screen.common.Chevron
import net.ankio.auto.ui.screen.common.DesignRow
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.StatusTag
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.DesignColors
import net.ankio.theme.PreviewAll
import net.ankio.theme.PreviewAllThemes
import net.ankio.theme.ThemePreviewConfig
import net.ankio.theme.ThemePreviewParameterProvider
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeText

object StatusCardTags {
    const val STATUS = "status:row"
    const val DETAILS = "status:details"
    const val APP = "status:app"
    const val RULE = "status:rule"
}

@Composable
fun StatusCardContent(
    vm: StatusCardViewModel = viewModel(),
    mcpEnabled: Boolean = PrefManager.usesYiMuLedger(),
    onCheckAppUpdate: () -> Unit,
    onCheckRuleUpdate: () -> Unit,
) {
    val isActive by vm.isActive
    val missingOverlay by vm.missingOverlay
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val versionName by vm.versionName
    val debugMode by vm.debugMode
    val ruleVersion by vm.ruleVersion
    val ruleUpdate by vm.ruleUpdate
    val channelText by vm.channelText

    StatusCardContent(
        isActive = isActive,
        versionName = versionName,
        debugMode = debugMode,
        ruleVersion = ruleVersion,
        ruleUpdate = ruleUpdate,
        channelText = channelText,
        onCheckAppUpdate = onCheckAppUpdate,
        onCheckRuleUpdate = onCheckRuleUpdate,
        missingOverlay = missingOverlay,
        mcpEnabled = mcpEnabled,
        onFix = {
            runCatching {
                ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + ctx.packageName)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { Logger.w("Opening overlay settings failed: ${it.javaClass.simpleName}") }
        },
    )
}

/** 首页状态：运行中 / 运行中但缺少权限（设计稿「缺少悬浮窗…· 点击修复」）/ 未运行 */
internal enum class HomeStatus { RUNNING, MISSING_PERMISSION, INACTIVE }

private fun String.ruleInfo() = trim().takeUnless { it.isEmpty() || it.equals("none", ignoreCase = true) }

internal fun homeStatus(isActive: Boolean, missingOverlay: Boolean): HomeStatus = when {
    !isActive -> HomeStatus.INACTIVE
    missingOverlay -> HomeStatus.MISSING_PERMISSION
    else -> HomeStatus.RUNNING
}

/**
 * 首页状态卡（设计稿：状态点 + 「服务运行中」+ 模式说明），
 * 展开详情后可分别检查应用与规则版本，缺少权限时点状态区直接修复。
 */
@Composable
internal fun StatusCardContent(
    isActive: Boolean,
    versionName: String,
    debugMode: Boolean,
    ruleVersion: String,
    ruleUpdate: String,
    channelText: String,
    onCheckAppUpdate: () -> Unit,
    onCheckRuleUpdate: () -> Unit,
    missingOverlay: Boolean = false,
    mcpEnabled: Boolean = false,
    onFix: () -> Unit = {},
) {
    val d = AnkioTheme.design
    val status = homeStatus(isActive, missingOverlay)
    var expanded by rememberSaveable { mutableStateOf(false) }
    val toggle = { expanded = !expanded }
    val details = stringResource(if (expanded) R.string.tonal_home_collapse else R.string.tonal_home_details)
    val title = stringResource(when (status) {
        HomeStatus.RUNNING -> R.string.home_status_running
        HomeStatus.MISSING_PERMISSION -> R.string.home_status_missing
        HomeStatus.INACTIVE -> R.string.home_status_inactive
    })
    val subtitle = stringResource(when (status) {
        HomeStatus.RUNNING -> if (mcpEnabled) R.string.tonal_home_yimu else R.string.home_status_running_desc
        HomeStatus.MISSING_PERMISSION -> R.string.home_status_missing_overlay_desc
        HomeStatus.INACTIVE -> R.string.home_status_inactive_desc
    })
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(d.dimens.cardRadius)).background(d.colors.tonalLow)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < 306.dp || LocalDensity.current.fontScale > 1.2f
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).testTag(StatusCardTags.STATUS)
                        .clickable(role = Role.Button, onClick = if (status == HomeStatus.MISSING_PERMISSION) onFix else toggle)
                        .heightIn(min = 70.dp).padding(start = 14.dp, top = 12.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(42.dp).background(d.colors.accentSoft, RoundedCornerShape(15.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        ThemeIcon(Icons.Outlined.TrackChanges, null, Modifier.size(22.dp), d.colors.accent)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ThemeText(title, d.type.body.copy(fontWeight = FontWeight.SemiBold),
                                d.colors.text, Modifier.weight(1f, fill = false))
                            Spacer(Modifier.width(7.dp))
                            Box(Modifier.size(6.dp).background(statusDotColor(status == HomeStatus.RUNNING, d.colors), CircleShape))
                        }
                        ThemeText(subtitle, d.type.rowSub.copy(lineBreak = LineBreak.Heading), d.colors.muted)
                    }
                }
                Row(
                    Modifier.testTag(StatusCardTags.DETAILS).clickable(role = Role.Button, onClick = toggle)
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    if (!compact) ThemeText(details, d.type.rowSub.copy(fontWeight = FontWeight.SemiBold), d.colors.accent)
                    ThemeIcon(
                        if (expanded) Icons.Filled.KeyboardArrowUp else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        details.takeIf { compact }, Modifier.size(if (compact) 20.dp else 16.dp), d.colors.accent,
                    )
                }
            }
        }
        if (!expanded) return@Column
        RowDivider()
        DesignRow(
            title = stringResource(R.string.home_status_app_version, versionName),
            subtitle = channelText,
            modifier = Modifier.testTag(StatusCardTags.APP),
            trailing = {
                if (debugMode) StatusTag(stringResource(R.string.debug_tag), d.colors.warning, d.colors.warningSoft)
                else Chevron()
            },
            onClick = onCheckAppUpdate,
        )
        RowDivider()
        val version = ruleVersion.ruleInfo()
        DesignRow(
            title = if (version == null) stringResource(R.string.pref_rule_version)
                else stringResource(R.string.home_status_rule_version, version),
            subtitle = if (version == null) stringResource(R.string.pref_rules_unavailable) else ruleUpdate.ruleInfo(),
            modifier = Modifier.testTag(StatusCardTags.RULE),
            trailing = { Chevron() },
            onClick = onCheckRuleUpdate,
        )
    }
}

@PreviewAll
@Composable
private fun StatusCardPreview(
    @PreviewParameter(ThemePreviewParameterProvider::class) config: ThemePreviewConfig
) {
    PreviewAllThemes(config) {
        StatusCardContent(
            isActive = true,
            versionName = "2.6.0",
            debugMode = true,
            ruleVersion = "v2026.03",
            ruleUpdate = "2026-03-16",
            channelText = "Stable",
            onCheckAppUpdate = {},
            onCheckRuleUpdate = {},
        )
    }
}

/** 状态点颜色：运行中为成功绿，未激活为警示橙（设计稿） */
internal fun statusDotColor(isActive: Boolean, colors: DesignColors): Color =
    if (isActive) colors.success else colors.warning
