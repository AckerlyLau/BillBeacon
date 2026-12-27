/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package net.ankio.auto.ui.screen.rule

import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.tools.runCatchingExceptCancel

/** 「全部」固定在应用滚动区上方，便于随时返回跨应用列表。 */
@Composable
internal fun RuleAppRail(apps: List<RuleApp>, total: Int, selected: String, onSelect: (String) -> Unit) {
    val d = AnkioTheme.design
    val (installed, missing) = remember(apps) { apps.partition { it.installed } }
    val icons = remember { LruCache<String, ImageBitmap>(24) }
    Column(Modifier.width(92.dp).fillMaxHeight().testTag(RuleTags.SIDEBAR)) {
        AppChoice(null, total, selected.isEmpty(), icons, onSelect)
        LazyColumn(Modifier.weight(1f).testTag(RuleTags.APP_LIST)) {
            items(installed, key = { it.pkg }) { AppChoice(it, it.count, it.pkg == selected, icons, onSelect) }
            if (missing.isNotEmpty()) {
                item {
                    ThemeText(
                        stringResource(R.string.recognition_rules_uninstalled),
                        d.type.caption.copy(textAlign = TextAlign.Center), d.colors.muted,
                        Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag(RuleTags.UNINSTALLED),
                    )
                }
                items(missing, key = { it.pkg }) { AppChoice(it, it.count, it.pkg == selected, icons, onSelect) }
            }
        }
    }
    Box(Modifier.width(1.dp).fillMaxHeight().background(d.colors.line))
}

@Composable
private fun AppChoice(
    app: RuleApp?,
    count: Int,
    selected: Boolean,
    icons: LruCache<String, ImageBitmap>,
    onSelect: (String) -> Unit,
) {
    val d = AnkioTheme.design
    val pkg = app?.pkg.orEmpty()
    val color = if (selected) d.colors.accent else d.colors.text
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(12.dp)).background(if (selected) d.colors.accentSoft else Color.Transparent)
            .testTag(RuleTags.app(pkg)).selectable(selected, role = Role.RadioButton) { onSelect(pkg) }
            .heightIn(min = 48.dp).padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (app == null) ThemeText(stringResource(R.string.filter_type_all), d.type.rowTitle, color)
            else AppIcon(app, icons)
            ThemeText(
                count.toString(), d.type.caption, if (selected) d.colors.onAccent else d.colors.text,
                Modifier.testTag(RuleTags.count(pkg)).clip(RoundedCornerShape(12.dp))
                    .background(if (selected) d.colors.accent else d.colors.card)
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            )
        }
        if (app != null) ThemeText(
            app.name, d.type.rowSub.copy(textAlign = TextAlign.Center), color,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 只为可见且已安装的应用解码所需尺寸的图标，缓存随侧栏释放。 */
@Composable
private fun AppIcon(app: RuleApp, icons: LruCache<String, ImageBitmap>) {
    val pm = LocalContext.current.packageManager
    val size = with(LocalDensity.current) { 26.dp.roundToPx() }
    val bitmap = if (app.installed) produceState<ImageBitmap?>(icons.get(app.pkg), app.pkg, size) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                runCatchingExceptCancel {
                    pm.getApplicationIcon(app.pkg).toBitmap(size, size).asImageBitmap()
                }.getOrNull()
            }?.also { icons.put(app.pkg, it) }
        }
    }.value else null
    val modifier = Modifier.size(26.dp)
    if (bitmap != null) Image(bitmap, null, modifier)
    else ThemeIcon(R.drawable.ic_apps, null, modifier, tint = AnkioTheme.design.colors.muted)
}
