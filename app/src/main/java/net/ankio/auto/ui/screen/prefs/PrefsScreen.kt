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

package net.ankio.auto.ui.screen.prefs

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonSkippableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.Chevron
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.screen.common.ResIcon
import net.ankio.auto.ui.screen.common.positionOf
import net.ankio.auto.ui.screen.sheet.FormSheetLayout
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeListPopupColumn
import net.ankio.theme.compat.ThemeListPopupItem
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeSuperListPopup
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.ThemeTextField
import net.ankio.theme.settings.SettingCard
import net.ankio.theme.settings.SettingCardPosition
import net.ankio.theme.settings.ThemeSectionHeader
import net.ankio.theme.settings.ThemeSettingClick
import net.ankio.theme.settings.ThemeSettingSwitch
import net.ankio.theme.sheet.ThemeBottomSheet

object PrefsTags {
    const val EDIT_FIELD = "prefs_edit_field"
    const val EDIT_OK = "prefs_edit_ok"
    fun item(key: String) = "pref_$key"
}

@Composable
fun PrefsScreen(title: String, controller: PrefsController, onBack: () -> Unit, header: @Composable () -> Unit = {}) {
    ListPage(title, onBack) {
        // 二级页面隐藏重复图标，长说明留给正文。
        androidx.compose.runtime.CompositionLocalProvider(net.ankio.theme.settings.LocalSettingIcons provides false) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                header()
                Column(Modifier.padding(horizontal = AnkioTheme.design.dimens.pageMargin)) {
                    PrefGroups(controller)
                }
            }
        }
    }
    controller.editing?.let { EditSheet(it, controller) }
    controller.choosing?.let { PresetSheet(it, controller) }
}

@Composable
internal fun PrefGroups(controller: PrefsController) {
    controller.version // 订阅偏好写入及 onResume 后的刷新
    controller.sections.forEach { section ->
        ThemeSectionHeader(stringResource(section.title))
        section.items.forEachIndexed { i, p -> PrefItem(p, controller, positionOf(i, section.items.size)) }
    }
}

// 摘要/可用性来自外部可变状态（PrefManager），参数不变也必须重算，否则 invalidate() 后摘要不刷新
@NonSkippableComposable
@Composable
private fun PrefItem(p: Pref, c: PrefsController, pos: SettingCardPosition) {
    val ctx = LocalContext.current
    val on = p.enabled()
    val m = Modifier.testTag(PrefsTags.item(p.key)).alpha(if (on) 1f else 0.38f)
        .semantics { if (!on) disabled() }
    val icon: @Composable () -> Unit = { ResIcon(p.icon) }
    when (p) {
        is PresetPref -> PresetRow(p, p.current(), m, pos) { c.click(p) }
        is SwitchPref -> ThemeSettingSwitch(
            title = stringResource(p.title), checked = p.get(), onCheckedChange = { c.toggle(p, it) },
            startAction = icon, modifier = m, summary = p.dynamicSummary?.invoke(ctx) ?: p.summary?.let { stringResource(it) }, position = pos,
        )
        is ChoicePref -> {
            val options = remember(p, ctx) { p.options(ctx) }
            val value = p.get()
            val selected = options.firstOrNull { it.second == value } ?: options.firstOrNull()
            val label = selected?.let { (text, key) -> p.compactLabels[key]?.let { ctx.getString(it) } ?: text }.orEmpty()
            val title = stringResource(p.title)
            val summary = p.dynamicSummary?.invoke(ctx) ?: p.summaryRes?.let { stringResource(it) }
            var expanded by remember(p, on) { mutableStateOf(false) }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                // 标题与当前值先分配宽度，长说明只在左侧换行。放不下时把值移到标题下方。
                val measure = rememberTextMeasurer()
                val textWidth = measure.measure(title, AnkioTheme.design.type.rowTitle).size.width +
                    measure.measure(label, AnkioTheme.textStyles.footnote1).size.width
                val inline = with(LocalDensity.current) { textWidth.toDp() + 64.dp <= maxWidth }
                SettingCard(
                    icon, title, m, position = pos,
                    subtitle = if (inline) summary else listOfNotNull(label, summary).joinToString("\n"),
                    trailingValue = if (inline) label else "",
                    onClick = if (on && options.isNotEmpty()) ({ expanded = true }) else null,
                )
                ThemeSuperListPopup(show = expanded, onDismissRequest = { expanded = false }, maxHeight = 300.dp) {
                    ThemeListPopupColumn {
                        options.forEach { (text, key) ->
                            ThemeListPopupItem(text) {
                                expanded = false
                                c.choose(p, key)
                            }
                        }
                    }
                }
            }
        }
        is ClickPref -> ThemeSettingClick(stringResource(p.title), { c.click(p) }, icon, m, p.summary(ctx), pos)
        is TextPref -> SettingCard(icon, stringResource(p.title), m, p.summary(ctx),
            onClick = if (on) ({ c.click(p) }) else null, position = pos,
            trailing = if (p.numeric) ({ Chevron() }) else null)
    }
}

@Composable
private fun EditSheet(p: TextPref, c: PrefsController) {
    var text by remember(p.key) { mutableStateOf(p.get()) }
    ThemeBottomSheet(onDismissRequest = c::cancelEdit) {
        FormSheetLayout(actions = {
            ThemeSecondaryButton(onClick = c::cancelEdit, text = stringResource(R.string.cancel_msg), modifier = Modifier.weight(1f).testTag("prefs:editCancel"))
            ThemePrimaryButton(onClick = { c.submitEdit(text) }, text = stringResource(R.string.sure_msg),
                modifier = Modifier.weight(1f).testTag(PrefsTags.EDIT_OK))
        }) {
            net.ankio.auto.ui.screen.common.SheetTitle(stringResource(p.title))
            p.summary(LocalContext.current)?.takeIf { it.isNotBlank() && !p.password }?.let { ThemeText(it, AnkioTheme.design.type.rowSub, AnkioTheme.design.colors.muted) }
            ThemeTextField(
                text, { text = it },
                modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp).testTag(PrefsTags.EDIT_FIELD),
                singleLine = !p.multiLine, maxLines = if (p.multiLine) 8 else 1,
                placeholder = p.placeholder,
                secure = p.password,
                keyboardOptions = when { p.numeric -> KeyboardOptions(keyboardType = KeyboardType.Number); p.password -> KeyboardOptions(keyboardType = KeyboardType.Password); else -> KeyboardOptions.Default },
            )
        }
    }
}
