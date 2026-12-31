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

@file:Suppress("DEPRECATION")

package com.google.android.accessibility.selecttospeak

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.google.android.accessibility.selecttospeak.SelectToSpeakService.Companion.instance
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import net.ankio.auto.service.AnalysisUtils
import net.ankio.auto.service.OcrService
import net.ankio.auto.service.ocr.PageSignatureManager
import net.ankio.auto.storage.Logger
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.utils.Debounce

/**
 * OCR 无障碍服务
 *
 * 职责：
 * - 跟踪当前前台应用包名及 Activity（通过窗口变化事件）
 * - 页面切换时自动触发 OCR：当切换到已记住页面或白名单应用时
 * - 通过 takeScreenshot 获取屏幕截图
 * - 提供收起通知栏能力（performGlobalAction）
 *
 * 该服务仅在用户选择「无障碍」授权方式时由系统启动，
 * 通过静态 [instance] 引用供 [net.ankio.auto.service.ocr.OcrTools] 访问。
 */
class SelectToSpeakService : AccessibilityService() {

    /** 仅在本进程核对。页面内容只保留摘要，不放入 Intent。 */
    internal data class CaptureWindow(
        val packageName: String, val windowId: Int, val activity: String, val signature: String,
    )

    companion object {
        /** 当前服务实例，null 表示服务未运行 */
        @Volatile
        var instance: SelectToSpeakService? = null
            private set

        /** 最近一次检测到的前台应用包名 */
        @Volatile
        var topPackage: String? = null
            private set

        /** 最近一次检测到的 Activity 类名（TYPE_WINDOW_STATE_CHANGED 时 event.className） */
        @Volatile
        var topActivity: String? = null
            private set

        private const val RESERVATION_MS = 5_000L
        private var reservedWindow: CaptureWindow? = null
        private var lastContentFingerprint: String? = null
        private var reservedAt = 0L
        private var ticket = 0L

        @Synchronized
        internal fun reserve(fingerprint: String, now: Long, window: CaptureWindow? = null): Long? {
            if (lastContentFingerprint == fingerprint && now - reservedAt in 0 until RESERVATION_MS) return null
            reservedWindow = window
            lastContentFingerprint = fingerprint
            reservedAt = now
            return ++ticket
        }

        @Synchronized
        private fun clearReservation() {
            reservedWindow = null
            lastContentFingerprint = null
        }

        @Synchronized
        fun releaseFailed(id: Long) {
            if (id != 0L && id == ticket) clearReservation()
        }

        @Synchronized
        private fun matches(id: Long, window: CaptureWindow): Boolean {
            return id == ticket && window == reservedWindow &&
                SystemClock.elapsedRealtime() - reservedAt in 0 until RESERVATION_MS
        }

        @Synchronized
        internal fun complete(id: Long) {
            if (id != 0L && id == ticket) reservedWindow = null
        }

        var structFp: String? = null

    }

    /** 内容变化防抖：最后一次变化后 500ms 执行，保证一定会执行 */
    private val contentChangeDebounce = Debounce<Unit>(delayMs = 500) {
        processContentChange()
    }

    private fun filterPkg(pkg: String?): Boolean {
        if (pkg.isNullOrEmpty()) {
            Logger.d("Package name is null or empty, skip")
            return false
        }

        val p = pkg.lowercase()

        // 1. 过滤标准 Android 系统组件
        if (p == "android" || p.startsWith("com.android.")) {
            Logger.d("Filter out Android system package: $pkg")
            return false
        }

        // 2. 过滤常见的厂商系统/设置/安全弹窗组件
        if (p.contains("systemui") || p.contains("settings") ||
            p.contains("safecenter") || p.contains("permissioncontroller")
        ) {
            Logger.d("Filter out system/settings package: $pkg")
            return false
        }

        // 3. 过滤桌面 (Launcher)

        val androidLauncherList = listOf<String>(
            "com.google.android.apps.nexuslauncher",   // Google Pixel (Pixel Launcher)
            "com.sec.android.app.launcher",             // 三星 (One UI Home)
            "com.miui.home",                            // 小米/红米 (MIUI/HyperOS)
            "com.huawei.android.launcher",              // 华为 (HarmonyOS/EMUI)
            "com.hihonor.android.launcher",             // 荣耀 (MagicOS)
            "com.oppo.launcher",                        // OPPO (ColorOS)
            "com.vivo.launcher",                        // vivo (部分海外版或新机型)
            "net.oneplus.launcher",                     // 一加 (氢OS/早期氧OS)
            "com.meizu.flyme.launcher",                 // 魅族 (Flyme)
            "com.motorola.launcher3",                   // 摩托罗拉
            "com.android.launcher3",                    // AOSP/原生安卓/类原生
            "com.transsion.hilauncher",                 // 传音 (Tecno/Infinix)
            "com.nothing.launcher"                      // Nothing Phone
        )

        if (androidLauncherList.any { p.contains(it) }) {
            Logger.d("Filter out known launcher package: $pkg")
            return false
        }

        return true
    }

    private fun setForeground(pkg: String?, activity: String?) {
        if (pkg != topPackage || activity != topActivity || pkg == null) {
            contentChangeDebounce.cancel()
            structFp = null
            clearReservation()
        }
        topPackage = pkg
        topActivity = activity
    }

    private inline fun <T> withRoot(read: (AccessibilityNodeInfo) -> T): T? {
        val node = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        return try { read(node) } finally { node.recycle() }
    }

    suspend fun getTopPackage(): String? = withTimeoutOrNull(10_000L) {
        while (instance === this@SelectToSpeakService) {
            withRoot { node ->
                val pkg = node.packageName?.toString()?.takeIf(::filterPkg)
                if (pkg != topPackage || pkg == null) setForeground(pkg, null)
                return@withTimeoutOrNull pkg
            }
            // 无障碍树暂未就绪时允许取最近的前台事件。自动截图另行要求实际读取到窗口。
            topPackage?.let { return@withTimeoutOrNull it }
            delay(500)
        }
        null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Logger.d("Accessibility service connected")
        // 每次 onServiceConnected 都启动主 Activity 会把用户从待识别 App（银行/微信等）强行拉回自动记账，
        // 且此时 topPackage 尚未更新，易触发「无法正确识别前台应用」。
        // 从系统设置开启无障碍后，用户按返回键即可回到原应用。
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString()
        if (pkg == null || !filterPkg(pkg)) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) setForeground(null, null)
            return
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                setForeground(pkg, event.className?.toString()?.takeIf { it.isNotBlank() })
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (!PrefManager.ocrAccessibilityAutoTrigger || pkg != topPackage) return
                contentChangeDebounce.run()
            }

            else -> {

            }
        }
    }

    /** 从同一棵活动窗口树读取结构和内容，避免把切页后的文字归给之前的应用。 */
    private fun processContentChange() {
        val pkg = topPackage ?: return
        if (!PrefManager.ocrAccessibilityAutoTrigger || pkg !in PrefManager.appWhiteList) return
        val activity = topActivity.orEmpty()
        val id = withRoot { root ->
            if (root.packageName?.toString() != pkg) return
            val structure = buildStructureSkeleton(root, 0, 5)
            structFp = structure
            if (!PageSignatureManager.matches(pkg, activity, structure)) return
            val text = collectTextFromNodeWithWebView(root, 0, 50)
            if (text.isBlank() || !AnalysisUtils.inWhitelist(text) || AnalysisUtils.inBlackList(text)) return
            val window = CaptureWindow(pkg, root.windowId, activity, generateFingerprint("$structure|$text"))
            reserve(generateFingerprint("$pkg|$activity|$text"), SystemClock.elapsedRealtime(), window)
        } ?: return
        OcrService.request(this, manual = false, reservation = id)
    }

    /** 截图前后各核对一次。背部双击没有预订票据，也要求前后为同一窗口。 */
    internal fun captureWindow(pkg: String, reservation: Long): CaptureWindow? {
        if (instance !== this || pkg != topPackage || pkg !in PrefManager.appWhiteList) return null
        if (reservation != 0L && !PrefManager.ocrAccessibilityAutoTrigger) return null
        return withRoot { root ->
            if (root.packageName?.toString() != pkg) return null
            val structure = buildStructureSkeleton(root, 0, 5)
            val text = collectTextFromNodeWithWebView(root, 0, 50)
            val window = CaptureWindow(pkg, root.windowId, topActivity.orEmpty(), generateFingerprint("$structure|$text"))
            window.takeIf { reservation == 0L || matches(reservation, it) }
        }
    }

    /** 交易内容独立于结构匹配。保留金额、单号及时间，仅缓存摘要。 */
    fun generateFingerprint(ocrText: String): String {
        if (ocrText.isBlank()) return ""
        val normalized = ocrText.replace(Regex("(?<=\\d),(?=\\d)"), "")
            .replace(Regex("\\s+"), " ").trim()
        val bytes = java.security.MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray())
        return android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }

    /**
     * 收集页面视图结构指纹：类名 + id + name 骨架。
     * 不含文本，不受数据变化影响；同一页面布局始终产生近似结果。
     * - class: 节点类名（短名）
     * - id: viewIdResourceName 最后一段（如 btn_submit）
     * - name: contentDescription 归一化后（数字替换为 #，截断 30 字符）
     */
    fun collectStructureFingerprint(): String = withRoot { buildStructureSkeleton(it, 0, 5) }.orEmpty()

    /**
     * 递归构建结构骨架：class + id + name，每层最多取前 10 个子节点。
     * 格式：cls / cls#id / cls@name / cls#id@name
     */
    private fun buildStructureSkeleton(
        node: AccessibilityNodeInfo,
        depth: Int,
        maxDepth: Int
    ): String {
        if (depth > maxDepth) return ""
        val descriptor = buildNodeDescriptor(node)
        val childCount = minOf(node.childCount, 10)
        val children = (0 until childCount).mapNotNull { i ->
            node.getChild(i)?.let { child ->
                try { buildStructureSkeleton(child, depth + 1, maxDepth) } finally { child.recycle() }
            }
        }.filter { it.isNotEmpty() }
        return if (children.isEmpty()) descriptor else "$descriptor[${children.joinToString(",")}]"
    }

    /**
     * 构建单节点描述符：class + id(viewIdResourceName) + name(contentDescription)
     * - id: 取 viewIdResourceName 最后一段，如 "com.xx:id/btn_ok" -> "btn_ok"
     * - name: contentDescription 归一化（数字->#，空白归一，截断 30 字符）
     */
    private fun buildNodeDescriptor(node: AccessibilityNodeInfo): String {
        val cls = node.className?.toString()?.substringAfterLast('.') ?: "?"
        val id =
            node.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        val name = node.contentDescription?.toString()
            ?.replace(Regex("\\d+(\\.\\d+)?"), "#")
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.take(30)
            ?.takeIf { it.isNotBlank() }
        return buildString {
            append(cls)
            id?.let { append("#$it") }
            name?.let { append("@$it") }
        }
    }

    /**
     * 遍历收集文本，遇到 WebView 时专项遍历其子控件
     */
    private fun collectTextFromNodeWithWebView(
        node: AccessibilityNodeInfo,
        depth: Int,
        maxDepth: Int
    ): String {
        if (depth > maxDepth) return ""
        val texts = mutableListOf<String>()
        val childCount = node.childCount
        if (childCount > 0) {
            for (i in 0 until childCount) {
                node.getChild(i)?.let { child ->
                    try {
                    val grandchildCount = child.childCount
                    if (grandchildCount > 0) {
                        texts.add(collectTextFromNodeWithWebView(child, depth + 1, maxDepth))
                    } else {
                        child.text?.toString()?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
                        child.contentDescription?.toString()?.takeIf { it.isNotBlank() }
                            ?.let { texts.add(it) }
                    }
                    } finally { child.recycle() }
                }
            }
        } else {
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
            node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
        }
        return texts.filter { it.isNotBlank() }.joinToString(" ")
    }

    override fun onInterrupt() {
        Logger.w("Accessibility service interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        Logger.d("Accessibility service destroyed")
        contentChangeDebounce.cancel()
        if (instance !== this) return
        instance = null
        setForeground(null, null)
    }
}
