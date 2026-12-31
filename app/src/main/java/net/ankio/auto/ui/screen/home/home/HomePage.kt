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

package net.ankio.auto.ui.screen.home.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.DesignTags
import net.ankio.auto.ui.screen.common.SectionLabel
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeText

object HomeTags {
    const val EXPLORE = "home:explore"
    const val BOOK_APP = "home:book_app"
    const val LOG = "home:log"
    fun section(title: String) = "home:section:$title"
}

/** 首页分区：小标题 + 内容卡片，统一层级与间距（状态卡作为首屏主体不加标题） */
@Composable
fun HomeSection(
    title: String,
    action: String? = null,
    onAction: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth().testTag(HomeTags.section(title)), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(title, action, onAction)
        content()
    }
}

/**
 * 首页（规则引擎状态 + 本月收支 + 记账应用与快捷入口）。
 * 卡片以 slot 传入，便于页面宿主复用、也便于测试。
 */
@Composable
fun HomePage(
    vm: HomeViewModel,
    onExplore: () -> Unit,
    onLog: () -> Unit,
    onOpenHelpDoc: () -> Unit,
    bookAppName: String = "",
    onBookAppClick: (() -> Unit)? = null,
    cards: @Composable () -> Unit,
) {
    val d = AnkioTheme.design
    Column(Modifier.fillMaxSize().background(d.colors.bg)) {
        HomeHeader(bookAppName, onBookAppClick, onExplore, onLog)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(start = d.dimens.pageMargin, end = d.dimens.pageMargin, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) { cards() }
    }
    when (vm.notice) {
        HomeNotice.Canary -> ConfirmSheet(
            stringResource(R.string.canary_warning_title), stringResource(R.string.canary_warning_message),
            onConfirm = { vm.confirm() }, onDismiss = vm::dismiss,
            confirmText = stringResource(R.string.canary_warning_confirm),
            cancelText = stringResource(R.string.canary_warning_enable_debug),
            onSecondaryClick = vm::enableDebug,
        )
        HomeNotice.HelpDoc -> ConfirmSheet(
            stringResource(R.string.help_doc_reminder_title), stringResource(R.string.help_doc_reminder_message),
            onConfirm = { if (vm.confirm()) onOpenHelpDoc() }, onDismiss = vm::dismiss,
            confirmText = stringResource(R.string.help_doc_reminder_positive),
            cancelText = stringResource(R.string.help_doc_reminder_negative),
        )
        null -> Unit
    }
}

/** 品牌图标保留原来的引导入口。右侧显示实际记账应用，避免暗示月报只统计某一账本。 */
@Composable
private fun HomeHeader(
    bookAppName: String,
    onBookAppClick: (() -> Unit)?,
    onExplore: () -> Unit,
    onLog: () -> Unit,
) {
    val d = AnkioTheme.design
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp)) {
        val compact = maxWidth < 330.dp || LocalDensity.current.fontScale > 1.25f
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ThemeIconButton(onExplore, Modifier.testTag(HomeTags.EXPLORE)) {
                Box(Modifier.size(32.dp).background(d.colors.accentSoft, CircleShape)) {
                    ThemeIcon(
                        R.drawable.ic_launcher_monochrome, stringResource(R.string.title_home),
                        Modifier.size(32.dp).scale(1.7f), tint = d.colors.accent,
                    )
                }
            }
            BasicText(
                stringResource(R.string.app_name), Modifier.weight(1f).testTag(DesignTags.PAGE_TITLE),
                style = d.type.pageTitle.copy(color = d.colors.text), maxLines = 1, overflow = TextOverflow.Ellipsis,
                autoSize = TextAutoSize.StepBased(minFontSize = 14.sp, maxFontSize = d.type.pageTitle.fontSize, stepSize = 1.sp),
            )
            if (onBookAppClick != null && bookAppName.isNotBlank()) {
                Box(
                    Modifier.clip(CircleShape).testTag(HomeTags.BOOK_APP)
                        .clickable(role = Role.Button, onClickLabel = stringResource(R.string.tonal_home_switch),
                            onClick = onBookAppClick)
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        Modifier.background(d.colors.tonalLow, CircleShape).padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ThemeIcon(R.drawable.ic_book, bookAppName.takeIf { compact }, Modifier.size(16.dp), tint = d.colors.text)
                        if (!compact) {
                            ThemeText(bookAppName, d.type.rowSub, d.colors.text, Modifier.widthIn(max = 96.dp),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            ThemeIcon(Icons.Filled.KeyboardArrowDown, null, Modifier.size(14.dp), tint = d.colors.text)
                        }
                    }
                }
            }
            ThemeIconButton(onLog, Modifier.testTag(HomeTags.LOG)) {
                ThemeIcon(R.drawable.menu_item_log, stringResource(R.string.title_log), Modifier.size(22.dp), tint = d.colors.text)
            }
        }
    }
}
