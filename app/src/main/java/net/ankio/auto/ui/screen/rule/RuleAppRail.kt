/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package net.ankio.auto.ui.screen.rule

import android.content.pm.PackageManager
import android.provider.Telephony
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.text.font.FontWeight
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
    Column(Modifier.width(68.dp).fillMaxHeight().testTag(RuleTags.SIDEBAR).padding(top = 10.dp)) {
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
    val label = app?.name ?: stringResource(R.string.rule_apps_all)
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 1.dp)
            .clip(RoundedCornerShape(12.dp)).background(if (selected) d.colors.accentSoft else Color.Transparent)
            .testTag(RuleTags.app(pkg)).selectable(selected, role = Role.RadioButton) { onSelect(pkg) }
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(Modifier.fillMaxWidth().heightIn(min = 34.dp), contentAlignment = Alignment.BottomCenter) {
            if (app == null) {
                ThemeIcon(R.drawable.ic_apps, null, Modifier.size(28.dp),
                    if (selected) d.colors.accent else d.colors.muted)
            } else AppIcon(app, icons)
            ThemeText(
                count.toString(), d.type.caption.copy(fontWeight = FontWeight.SemiBold),
                if (selected) d.colors.onAccent else d.colors.text,
                Modifier.align(Alignment.TopEnd).testTag(RuleTags.count(pkg)).clip(RoundedCornerShape(12.dp))
                    .background(if (selected) d.colors.accent else d.colors.card)
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
        ThemeText(
            label, d.type.rowSub.copy(textAlign = TextAlign.Center,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
            if (selected) d.colors.accent else d.colors.text,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 只为可见且已安装的应用解码所需尺寸的图标，缓存随侧栏释放。 */
@Composable
private fun AppIcon(app: RuleApp, icons: LruCache<String, ImageBitmap>) {
    val context = LocalContext.current
    val size = with(LocalDensity.current) { 28.dp.roundToPx() }
    val bitmap = if (app.installed) produceState<ImageBitmap?>(icons.get(app.pkg), app.pkg, size) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                // 短信统一归在电话服务名下，图标优先取用户实际使用的短信应用。
                val pkg = if (app.pkg == "com.android.phone") {
                    runCatchingExceptCancel { Telephony.Sms.getDefaultSmsPackage(context) }.getOrNull()
                } else app.pkg
                pkg?.let { context.packageManager.ruleIcon(it, size) }
            }?.also { icons.put(app.pkg, it) }
        }
    }.value else null
    val modifier = Modifier.size(28.dp)
    if (bitmap != null) {
        Image(bitmap, null, modifier.testTag(RuleTags.icon(app.pkg)))
        return
    }
    val d = AnkioTheme.design
    val (background, foreground) = when (app.pkg) {
        "com.tencent.mm" -> d.colors.successSoft to d.colors.success
        "com.eg.android.AlipayGphone", "com.android.phone" -> d.colors.accentSoft to d.colors.accent
        else -> d.colors.muted.copy(alpha = .14f) to d.colors.text
    }
    Box(modifier.background(background, RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
        if (app.pkg == "com.android.phone") ThemeIcon(R.drawable.ic_sms, null, Modifier.size(18.dp), foreground)
        else ThemeText(app.name.take(1).uppercase(), d.type.rowTitle, foreground)
    }
}

/** 桌面入口可以有自己的图标。无入口或无法加载时继续尝试应用本身的图标。 */
private suspend fun PackageManager.ruleIcon(pkg: String, size: Int): ImageBitmap? =
    runCatchingExceptCancel {
        getLaunchIntentForPackage(pkg)?.component?.let { getActivityIcon(it).toBitmap(size, size).asImageBitmap() }
    }.getOrNull() ?: runCatchingExceptCancel {
        getApplicationIcon(pkg).toBitmap(size, size).asImageBitmap()
    }.getOrNull()
