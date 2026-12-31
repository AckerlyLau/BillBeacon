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

package net.ankio.theme

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import androidx.core.content.edit
import kotlin.math.roundToInt
import kotlin.ranges.ClosedFloatingPointRange

/** 与 AppCompatDelegate 夜模式常量一致，供 setDefaultNightMode 使用 */
private const val MODE_NIGHT_NO = 1
private const val MODE_NIGHT_YES = 2
private const val MODE_NIGHT_FOLLOW_SYSTEM = -1

/**
 * 沿用已有 theme_prefs，仅解析配色和缩放，忽略旧版界面引擎字段。
 * 需在 Application.onCreate 中调用 [init]。
 */
object ThemeSettings {

    private const val PREFS_NAME = "theme_prefs"
    private const val KEY_MODE = "theme_mode"
    private const val KEY_AMOLED = "amoled_black"
    private const val KEY_FOLLOW_SYSTEM_ACCENT = "follow_system_accent"
    private const val KEY_SEED = "palette_seed"
    const val BEACON = "BEACON"
    private const val KEY_DISPLAY_PERCENTAGE = "display_percentage"

    private const val DEFAULT_THEME_COLOR = "MATERIAL_DEFAULT"
    private const val DEFAULT_DISPLAY_PERCENTAGE = 100

    /** 显示比例允许范围。下限避免点击区域过小，上限避免布局坍塌。 */
    const val MIN_DISPLAY_PERCENTAGE = 85
    const val MAX_DISPLAY_PERCENTAGE = 130

    /** 滑块步进（百分比点），与 [displayPercentageSliderSteps] 一致。 */
    const val DISPLAY_PERCENTAGE_STEP = 5

    /** 显示比例滑块的 valueRange。 */
    val displayPercentageValueRange: ClosedFloatingPointRange<Float>
        get() = MIN_DISPLAY_PERCENTAGE.toFloat()..MAX_DISPLAY_PERCENTAGE.toFloat()

    /**
     * Material Slider 的 steps：范围两端各一档，中间每 [DISPLAY_PERCENTAGE_STEP]% 一档。
     * 85..130 步进 5 → 共 10 档 → steps = 8。
     */
    val displayPercentageSliderSteps: Int
        get() = (MAX_DISPLAY_PERCENTAGE - MIN_DISPLAY_PERCENTAGE) / DISPLAY_PERCENTAGE_STEP - 1

    /** 将滑块浮点值对齐到合法步进整数（如 87 → 85，88 → 90）。 */
    fun snapDisplayPercentage(sliderValue: Float): Int =
        ((sliderValue / DISPLAY_PERCENTAGE_STEP).roundToInt() * DISPLAY_PERCENTAGE_STEP)
            .coerceIn(MIN_DISPLAY_PERCENTAGE, MAX_DISPLAY_PERCENTAGE)

    private lateinit var appContext: Context
    private lateinit var pref: SharedPreferences

    /** 在 Application.onCreate 调用，传入 application context。 */
    fun init(context: Context, legacySettings: SharedPreferences? = null) {
        appContext = context.applicationContext
        pref = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // v203 单文件备份恢复时，原设备的独立 theme_prefs 可能仍在。优先接收旧设置表中
        // 明确提供的值，完成迁移后消费旧键，避免每次重启覆盖用户后续操作。
        val key = "theme_color_mode"
        val restored = legacySettings?.takeIf { it.contains(key) }?.let {
            runCatching { it.getString(key, null)?.toIntOrNull() }.getOrNull()
                ?: runCatching { it.getInt(key, -1) }.getOrNull()
        }?.takeIf { it in 0..6 }
        if (restored != null || !pref.contains(KEY_MODE)) migratePalette(restored)
        if (restored != null) legacySettings.edit { remove(key) }
    }

    // 旧版 theme_prefs.xml 用 color_mode，早期 .pk 也有 theme_color_mode。
    // 0–2 为固定调色板，3–5 和 6 使用壁纸或用户自选种子。仅在初始化时翻译一次。
    private fun migratePalette(restored: Int?) {
        val old = pref.all
        val value = restored ?: (old["color_mode"] ?: old["theme_color_mode"])?.toString()?.toIntOrNull() ?: 0
        val mode = when (value) {
            1, 4 -> ThemeMode.LIGHT
            2, 5, 6 -> ThemeMode.DARK
            else -> ThemeMode.SYSTEM
        }
        val palette = value in 3..6
        val dynamic = palette && (restored != null || old[KEY_FOLLOW_SYSTEM_ACCENT] != false)
        val oldSeed = old["theme_color"] as? String
        val seed = when {
            !palette || restored != null -> BEACON
            oldSeed != null -> oldSeed
            dynamic -> BEACON
            else -> DEFAULT_THEME_COLOR
        }
        pref.edit {
            putInt(KEY_MODE, mode.id)
            putBoolean(KEY_FOLLOW_SYSTEM_ACCENT, dynamic)
            putString(KEY_SEED, seed)
            putBoolean(KEY_AMOLED, value == 6)
        }
    }

    private fun requirePref(): SharedPreferences {
        check(::pref.isInitialized) {
            "ThemeSettings.init(application) 必须在 Application.onCreate 中调用"
        }
        return pref
    }

    var mode: ThemeMode
        get() = ThemeMode.fromId(requirePref().getInt(KEY_MODE, ThemeMode.SYSTEM.id))
        set(value) = requirePref().edit { putInt(KEY_MODE, value.id) }

    var dynamicColor: Boolean
        get() = requirePref().getBoolean(KEY_FOLLOW_SYSTEM_ACCENT, false)
        set(value) = requirePref().edit { putBoolean(KEY_FOLLOW_SYSTEM_ACCENT, value) }

    var amoled: Boolean
        get() = requirePref().getBoolean(KEY_AMOLED, false)
        set(value) = requirePref().edit { putBoolean(KEY_AMOLED, value) }

    /**
     * 全局显示比例（百分比，范围 [MIN_DISPLAY_PERCENTAGE]..[MAX_DISPLAY_PERCENTAGE]）。
     * 100 = 系统默认密度。AutoTheme 会按此值缩放 LocalDensity，影响所有 dp / sp 渲染。
     * 读写自动 coerceIn 保护边界，避免极端值导致布局坍塌。
     */
    var displayPercentage: Int
        get() = requirePref().getInt(KEY_DISPLAY_PERCENTAGE, DEFAULT_DISPLAY_PERCENTAGE)
            .coerceIn(MIN_DISPLAY_PERCENTAGE, MAX_DISPLAY_PERCENTAGE)
        set(value) = requirePref().edit {
            putInt(KEY_DISPLAY_PERCENTAGE, value.coerceIn(MIN_DISPLAY_PERCENTAGE, MAX_DISPLAY_PERCENTAGE))
        }

    /** 选择指定的色板会退出壁纸取色，切换壁纸取色则保留上次的色板选择。 */
    var themeColor: String
        get() = requirePref().getString(KEY_SEED, BEACON) ?: BEACON
        set(value) = requirePref().edit {
            putString(KEY_SEED, value)
            putBoolean(KEY_FOLLOW_SYSTEM_ACCENT, false)
        }

    val keyColor: Int
        get() = themeColor.takeUnless { it == BEACON }?.let(::seedColorFromThemeKey) ?: 0

    fun colorModeToNightMode(): Int = when (mode) {
        ThemeMode.DARK -> MODE_NIGHT_YES
        ThemeMode.SYSTEM -> MODE_NIGHT_FOLLOW_SYSTEM
        ThemeMode.LIGHT -> MODE_NIGHT_NO
    }

    private fun isNightModeEnabled(config: Configuration): Boolean =
        mode.isDark(config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)

    fun shouldUseDarkTheme(context: Context): Boolean =
        isNightModeEnabled(context.resources.configuration)

    /** 是否处于深色主题（需已 init） */
    val isDark: Boolean
        get() = isNightModeEnabled(requireContext().resources.configuration)

    private fun requireContext(): Context {
        check(::appContext.isInitialized) {
            "ThemeSettings.init(application) 必须在 Application.onCreate 中调用"
        }
        return appContext
    }

    /** 主题化上下文，供 View 膨胀使用 */
    fun themedContext(context: Context): Context {
        val config = context.resources.configuration
        val shouldUseNight = isNightModeEnabled(config)
        val desiredNightFlag =
            if (shouldUseNight) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        val currentNightFlag = config.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (currentNightFlag == desiredNightFlag) return context
        val override = Configuration(config).apply {
            uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or desiredNightFlag
        }
        return context.createConfigurationContext(override)
    }

    /** 当前 AppSettings，供 AutoTheme 使用 */
    fun getAppSettings(): AppSettings = AppSettings(mode, keyColor, displayPercentage, dynamicColor, amoled)
}
