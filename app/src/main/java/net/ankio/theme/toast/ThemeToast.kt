/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 */

package net.ankio.theme.toast

import android.app.Application
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import net.ankio.theme.AnkioTheme
import net.ankio.theme.AutoTheme
import net.ankio.theme.ThemeSettings
import net.ankio.theme.compose.OverlayLifecycleOwner

object ThemeToast {

    enum class Position { Top, Center, Bottom }

    enum class Style { Error, Success, Warning, Info }

    data class Config(
        val position: Position = Position.Bottom,
    ) {
        companion object {
            fun fromPosition(position: String) = Config(
                position = when (position.lowercase()) {
                    "top" -> Position.Top
                    "center" -> Position.Center
                    else -> Position.Bottom
                },
            )
        }
    }

    private const val DURATION_MS = 3_000L
    private const val EDGE_MARGIN_DP = 80

    private var appContext: Application? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var session: OverlaySession? = null
    private val dismissRunnable = Runnable { dismissOverlay() }

    fun init(application: Application) {
        appContext = application
    }

    fun show(
        message: String,
        style: Style = Style.Info,
        config: Config = Config(),
    ) {
        val ctx = appContext ?: return
        mainHandler.post {
            dismissOverlay()
            if (Settings.canDrawOverlays(ctx)) {
                tryShowOverlay(ctx, message, style, config)
            } else {
                Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun tryShowOverlay(
        ctx: Context,
        message: String,
        style: Style,
        config: Config,
    ) {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val owner = OverlayLifecycleOwner()
        val composeView = ComposeView(ctx).apply {
            owner.attach(this)
            setContent {
                AutoTheme {
                    OverlayToastContent(message, style)
                }
            }
        }
        val params = buildLayoutParams(ctx, config)
        try {
            wm.addView(composeView, params)
            session = OverlaySession(composeView, wm, owner)
            mainHandler.postDelayed(dismissRunnable, DURATION_MS)
        } catch (_: Exception) {
            owner.destroy()
            Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildLayoutParams(ctx: Context, config: Config): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = when (config.position) {
                Position.Top -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
                Position.Center -> Gravity.CENTER
                Position.Bottom -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            }
            // 悬浮窗边距是 WindowManager 层的 px，不走 Compose 的 LocalDensity，
            // 因此手动乘上「显示比例」，否则缩放后 Toast 会贴边。
            val percentage = runCatching { ThemeSettings.displayPercentage }.getOrElse { 100 }
            val density = ctx.resources.displayMetrics.density * (percentage / 100f)
            val edgeMarginPx = (EDGE_MARGIN_DP * density).toInt()
            y = when (config.position) {
                Position.Top -> edgeMarginPx
                Position.Center -> 0
                Position.Bottom -> edgeMarginPx
            }
        }

    private fun dismissOverlay() {
        mainHandler.removeCallbacks(dismissRunnable)
        val current = session
        session = null
        current?.detach()
    }

    private class OverlaySession(
        private val view: View,
        private val wm: WindowManager,
        private val owner: OverlayLifecycleOwner,
    ) {
        fun detach() {
            try {
                // addView 成功后即已注册，首帧 attach 前也需要移除。
                wm.removeViewImmediate(view)
            } catch (_: Exception) {}
            owner.destroy()
        }
    }
}

@Immutable
private data class ToastVisuals(
    val icon: ImageVector,
    val container: Color,
) {
    val signal = toastForeground(container)
}

/** 取黑、白中与实际底色对比度更高的一种，也适用于厂商动态色。 */
internal fun toastForeground(background: Color): Color =
    if (background.luminance() > 0.179f) Color.Black else Color.White

@Composable
internal fun OverlayToastContent(
    message: String,
    style: ThemeToast.Style,
) {
    val semantic = AnkioTheme.semantic
    val visuals = when (style) {
        ThemeToast.Style.Error -> ToastVisuals(Icons.Rounded.Warning, semantic.error.text)
        ThemeToast.Style.Success -> ToastVisuals(Icons.Rounded.Check, semantic.success.text)
        ThemeToast.Style.Warning -> ToastVisuals(Icons.Rounded.Warning, semantic.warning.text)
        ThemeToast.Style.Info -> ToastVisuals(Icons.Rounded.Info, semantic.info.text)
    }

    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(26.dp))
            .background(visuals.container)
            .widthIn(max = 520.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(visuals.icon, null, Modifier.size(22.dp), tint = visuals.signal)
            Text(
                text = message,
                color = visuals.signal,
                style = AnkioTheme.textStyles.body2,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}
