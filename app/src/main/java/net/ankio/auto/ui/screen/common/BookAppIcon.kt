/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package net.ankio.auto.ui.screen.common

import android.content.pm.PackageManager
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import coil3.compose.SubcomposeAsyncImage
import coil3.compose.SubcomposeAsyncImageContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.utils.PackageManagerCompat
import net.ankio.theme.AnkioTheme
import org.ezbook.server.tools.runCatchingExceptCancel

/** 桌面入口可能使用独立的别名图标。系统拒绝查询入口时仍尝试应用图标。 */
internal suspend fun PackageManager.launcherIcon(pkg: String, pixels: Int): ImageBitmap? =
    runCatchingExceptCancel {
        getLaunchIntentForPackage(pkg)?.component?.let { getActivityIcon(it).toBitmap(pixels, pixels).asImageBitmap() }
    }.getOrNull() ?: runCatchingExceptCancel {
        getApplicationIcon(pkg).toBitmap(pixels, pixels).asImageBitmap()
    }.getOrNull()

private data class IconKey(val pkg: String, val pixels: Int, val updatedAt: Long)
private val installedIcons = LruCache<IconKey, ImageBitmap>(16)

private suspend fun PackageManager.bookIcon(pkg: String, pixels: Int): ImageBitmap? = withContext(Dispatchers.IO) {
    // 只缓存成功的位图，不持有 Activity 或 Drawable，安装/更新应用后重新取图。
    val updatedAt = PackageManagerCompat.getPackageInfo(this@bookIcon, pkg)?.lastUpdateTime
    val key = updatedAt?.let { IconKey(pkg, pixels, it) }
    key?.let { installedIcons.get(it) } ?: launcherIcon(pkg, pixels)?.also {
        if (key != null) installedIcons.put(key, it)
    }
}

private data class Lookup(val bitmap: ImageBitmap?)

/** 本机查询结束前不发网络请求，外部应用始终使用中性占位。 */
@Composable
internal fun BookAppIcon(pkg: String, url: String, size: Dp, installed: Boolean = true) {
    val radius = size * 0.27f
    val shape = RoundedCornerShape(radius)
    val modifier = Modifier.size(size).border(0.5.dp, AnkioTheme.design.colors.line, shape).clip(shape)
    if (pkg == BuildConfig.APPLICATION_ID) {
        Image(painterResource(R.drawable.ic_launcher), null, modifier.testTag("bookIcon:self:$pkg"))
        return
    }

    val pm = LocalContext.current.packageManager
    val pixels = with(LocalDensity.current) { size.roundToPx() }
    key(pkg, pixels, installed) {
        val lookup by produceState<Lookup?>(null) {
            value = Lookup(if (installed) pm.bookIcon(pkg, pixels) else null)
        }
        val bitmap = lookup?.bitmap
        when {
            bitmap != null -> Image(bitmap, null, modifier.testTag("bookIcon:local:$pkg"))
            lookup == null || url.isBlank() -> IconTile(R.drawable.home_app_book, size, radius)
            else -> SubcomposeAsyncImage(
                model = rememberImageModel(url),
                contentDescription = null,
                modifier = modifier,
                loading = { IconTile(R.drawable.home_app_book, size, radius) },
                error = {
                    Box(Modifier.testTag("bookIcon:fallback:$pkg")) { IconTile(R.drawable.home_app_book, size, radius) }
                },
                success = { SubcomposeAsyncImageContent(Modifier.testTag("bookIcon:remote:$pkg")) },
            )
        }
    }
}
