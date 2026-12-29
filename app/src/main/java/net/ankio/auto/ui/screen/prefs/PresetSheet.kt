package net.ankio.auto.ui.screen.prefs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.SheetTitle
import net.ankio.auto.ui.screen.sheet.FormSheetLayout
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCard
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.settings.SettingCardPosition
import net.ankio.theme.settings.toShape
import net.ankio.theme.sheet.ThemeBottomSheet

@Composable
internal fun PresetRow(pref: PresetPref, level: PresetLevel?, modifier: Modifier, position: SettingCardPosition, open: () -> Unit) {
    val d = AnkioTheme.design
    ThemeCard(modifier.fillMaxWidth().padding(vertical = 1.5.dp), position.toShape(), d.colors.accentSoft, onClick = open) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                ThemeText(stringResource(pref.title), d.type.rowSub, d.colors.accent)
                ThemeText(stringResource(level?.label ?: R.string.preset_custom), d.type.cardTitle, d.colors.text)
            }
            ThemeIcon(Icons.Filled.ExpandMore, null, tint = d.colors.accent)
        }
    }
}

@Composable
internal fun PresetSheet(pref: PresetPref, controller: PrefsController) {
    val preview = controller.preview
    val d = AnkioTheme.design
    ThemeBottomSheet(onDismissRequest = controller::closePreset) {
        key(preview?.id) {
            if (preview == null) {
                FormSheetLayout(spacing = 8.dp) {
                    SheetTitle(stringResource(pref.title))
                    controller.version // 返回设置页时重新读取前置条件。
                    val options = pref.levels()
                    val active = pref.current(options)
                    for (option in options + null) {
                        val id = option?.id ?: "custom"
                        val checked = active == option
                        ThemeCard(
                            modifier = Modifier.fillMaxWidth().testTag("preset:$id").semantics { selected = checked },
                            containerColor = if (checked) d.colors.accentSoft else d.colors.tonalLow,
                            onClick = { controller.choosePreset(id)?.let { ToastUtils.info(it) } },
                        ) {
                            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    ThemeText(stringResource(option?.label ?: R.string.preset_custom),
                                        d.type.rowTitle, if (checked) d.colors.accent else d.colors.text)
                                    ThemeText(stringResource(option?.description ?: R.string.preset_custom_hint),
                                        d.type.rowSub, d.colors.muted)
                                }
                                if (checked) ThemeIcon(Icons.Filled.CheckCircle, null, Modifier.padding(start = 10.dp), d.colors.accent)
                            }
                        }
                    }
                    pref.explanation()?.let { ThemeText(stringResource(it), d.type.rowSub, d.colors.muted) }
                }
            } else {
                FormSheetLayout(actions = {
                    ThemeSecondaryButton(onClick = controller::closePreset, text = stringResource(R.string.btn_cancel),
                        modifier = Modifier.weight(1f).testTag("preset:cancel"))
                    ThemePrimaryButton(onClick = { controller.confirmPreset()?.let { ToastUtils.info(it) } },
                        text = stringResource(R.string.preset_apply), modifier = Modifier.weight(1f).testTag("preset:apply"))
                }) {
                    SheetTitle(stringResource(preview.label))
                    ThemeText(stringResource(preview.description), d.type.body, d.colors.muted)
                    ChangeList(preview.changes)
                    preview.impact?.let { ThemeText(stringResource(it), d.type.rowSub, d.colors.warning) }
                }
            }
        }
    }
}

@Composable
private fun ChangeList(changes: List<PresetChange>) {
    val d = AnkioTheme.design
    val context = LocalContext.current
    ThemeCard(Modifier.fillMaxWidth(), RoundedCornerShape(16.dp), d.colors.tonalLow) {
        changes.forEachIndexed { index, change ->
            if (index != 0) RowDivider(12.dp)
            FlowRow(
                Modifier.fillMaxWidth().testTag("preset:diff:${change.key}").padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                ThemeText(stringResource(change.title), d.type.body, d.colors.text, Modifier.padding(end = 8.dp))
                ThemeText("${change.before(context)} → ${change.after(context)}", d.type.body, d.colors.accent)
            }
        }
    }
}
