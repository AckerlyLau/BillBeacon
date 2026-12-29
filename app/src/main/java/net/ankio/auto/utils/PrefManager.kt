/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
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

package net.ankio.auto.utils

import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.service.CurrencySyncWorker
import net.ankio.auto.service.YiMuSentinelCoordinator

import java.io.File
import android.content.Context.MODE_PRIVATE
import androidx.core.content.edit
import android.content.SharedPreferences
import com.google.gson.JsonObject
import com.tencent.mmkv.MMKV
import java.util.UUID
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.ai.AiUsageLedger
import org.ezbook.server.runtime.CoreRuntime
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.storage.backup.BackupGate
import net.ankio.auto.storage.backup.configuredHttpUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.App
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.SettingAPI
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.settings.AiPrompt
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.BillCacheCleaner
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.YiMuMergeLevel
import org.ezbook.server.settings.CaptureConfigMirror
import org.ezbook.server.settings.SettingUtils

internal object BillResultClickAction {
    const val BOOK_APP = DefaultData.BILL_RESULT_CLICK_ACTION
    const val BILLS = "bills"
    const val BUFFER = "buffer"

    fun normalize(value: String?): String = when (value) {
        BILLS -> BILLS
        BUFFER -> BUFFER
        else -> BOOK_APP
    }
}

/**
 * 偏好设置管理器
 * 统一管理应用所有配置项，使用 Setting.kt 定义的 key 和 DefaultData.kt 定义的默认值
 * 提供类型安全的读写接口，并支持与后端同步
 */
object PrefManager {

    private const val SETTINGS_STORE_ID = "settings"
    private const val MMKV_MIGRATED_FLAG = "_mmkv_migrated_v1"

    internal const val LEGACY_PACKAGE_NAME = "net.ankio.auto"

    // ======== 类型代理：统一封装 SharedPreferences 读写 ========
    // 使用 runCatching 提供容错机制，避免类型转换异常导致崩溃
    private fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        runCatching { pref.getBoolean(key, defaultValue) }.getOrDefault(defaultValue)

    private fun putBoolean(key: String, value: Boolean) {
        pref.edit { putBoolean(key, value) }
        // 异步同步到核心配置库
        sync(key)
    }

    private fun getInt(key: String, defaultValue: Int): Int =
        runCatching { pref.getInt(key, defaultValue) }.getOrDefault(defaultValue)

    private fun putInt(key: String, value: Int) {
        pref.edit { putInt(key, value) }
        // 异步同步到核心配置库
        sync(key)
    }

    private fun getLong(key: String, defaultValue: Long): Long =
        runCatching { pref.getLong(key, defaultValue) }.getOrDefault(defaultValue)

    private fun putLong(key: String, value: Long) {
        pref.edit { putLong(key, value) }
        // 异步同步到核心配置库
        sync(key)
    }

    private fun getString(key: String, defaultValue: String): String =
        runCatching { pref.getString(key, defaultValue) ?: defaultValue }.getOrDefault(defaultValue)

    private fun putString(key: String, value: String) {
        pref.edit { putString(key, value) }
        // 异步同步到核心配置库
        sync(key)
    }

    @Volatile private var epoch = 0L

    internal suspend fun drainForTest() {
        epoch++
        CaptureConfigMirror.serialized { }
    }

    private fun sync(key: String) {
        val entry = SyncablePref.entries.firstOrNull { it.key == key } ?: return
        val owner = epoch
        App.launchIO {
            CaptureConfigMirror.serialized {
                if (owner == epoch && !BackupGate.closed) SettingAPI.set(key, entry.getValue(this@PrefManager))
            }
        }
    }

    /** 配置存储实例 - 由 MMKV 提供底层存储（MMKV 实现了 SharedPreferences） */
    private val mmkv: MMKV by lazy { createMmkvPreferences() }

    /** 仅测试注入：JVM 单测无法加载 MMKV 原生库 */
    @Volatile
    private var prefOverride: SharedPreferences? = null

    private val pref: SharedPreferences
        get() {
            check(!BackupGate.closed)
            return prefOverride ?: mmkv
        }

    @androidx.annotation.VisibleForTesting
    internal fun useForTest(preferences: SharedPreferences?) {
        epoch++
        if (preferences == null || preferences !== prefOverride) testSecrets.clear()
        LogPrivacy.clearForTest()
        checkedLegacyRoom = false
        prefOverride = preferences
        if (preferences != null) {
            bindCaptureConfig()
            migrateAiProfiles()
            bindAi()
        } else {
            CaptureConfigMirror.install(null)
            CoreRuntime.setAiSecretProvider(null)
            CoreRuntime.setAiProfileProvider(null)
            CoreRuntime.setAssistantProfileProvider(null)
            AiUsageLedger.setProfiles(null)
            CoreRuntime.setApiKeyProvider { "" }
            CoreRuntime.setBoundApiKeyProvider(null)
        }
    }

    /** 事务已经落库，只更新本机值，避免经 setter 再次排队覆盖后续回滚。 */
    internal fun bindCaptureConfig() {
        CaptureConfigMirror.install { values ->
            pref.edit { values.forEach { (key, value) -> this.putString(key, value) } }
        }
    }

    internal suspend fun syncCaptureSettings() = CaptureConfigMirror.serialized {
        if (!BackupGate.closed) SettingAPI.setBatch(
            SyncablePref.entries.filter { it.key in CaptureConfigMirror.keys }
                .associate { it.key to it.getValue(this@PrefManager) }
        )
    }

    // MMKV 不保存类型标签，getAll() 不受支持。按实际读写契约枚举，包含升级前已写入的键。
    private val booleanSettings = setOf(
        Setting.MANUAL_SYNC, Setting.ALLOW_BACKGROUND_URI_LAUNCH, Setting.AUTO_RECORD_BILL,
        Setting.LANDSCAPE_DND, Setting.AUTO_GROUP, Setting.AUTO_TRANSFER_RECOGNITION,
        Setting.AI_BILL_RECOGNITION, Setting.AI_VISION_RECOGNITION, Setting.SHOW_RULE_NAME,
        Setting.SETTING_FEE, Setting.SETTING_TAG, Setting.BILL_FLAG_NOT_COUNT,
        Setting.BILL_FLAG_NOT_BUDGET, Setting.AUTO_CREATE_CATEGORY, Setting.AI_CATEGORY_RECOGNITION,
        Setting.SETTING_ASSET_MANAGER, Setting.SETTING_CURRENCY_MANAGER, Setting.SETTING_REIMBURSEMENT,
        Setting.SETTING_DEBT, Setting.AUTO_ASSET_MAPPING, Setting.AI_ASSET_MAPPING,
        Setting.SETTING_BOOK_MANAGER, Setting.AGENT_USE_CUSTOM_MODEL, Setting.AGENT_THINKING_ENABLED,
        Setting.YIMU_MCP_ENABLED, Setting.YIMU_MCP_LOOPBACK_ONLY, Setting.YIMU_MCP_SILENT_WRITE,
        Setting.YIMU_MCP_FALLBACK_URI, Setting.YIMU_SENTINEL_NOTIFY, Setting.YIMU_SENTINEL_PAY_NOTIFY,
        Setting.YIMU_SYNC_ON_APP_OPEN, Setting.YIMU_SYNC_WORK_ENABLED, Setting.YIMU_REFUND_AI_ENABLED,
        Setting.SHOW_SUCCESS_POPUP, Setting.BILL_RESULT_NOTIFICATION, Setting.BILL_ATTENTION_NOTIFICATION,
        Setting.BILL_LIVE_UPDATE,
        Setting.SHOW_DUPLICATED_POPUP, Setting.OCR_BACK_TAP_TRIGGER, Setting.OCR_ACCESSIBILITY_AUTO_TRIGGER,
        Setting.OCR_SHOW_ANIMATION, Setting.OCR_ACCESSIBILITY_KEEP_ALIVE, Setting.USE_ROUND_STYLE,
        Setting.IS_EXPENSE_RED, Setting.IS_INCOME_UP, Setting.CONFIRM_DELETE_BILL,
        Setting.FEATURE_AI_AVAILABLE, Setting.AI_MONTHLY_SUMMARY, Setting.RULE_MATCH_INCLUDE_DISABLED,
        Setting.AUTO_BACKUP, Setting.USE_WEBDAV, Setting.CHECK_APP_UPDATE,
        Setting.CHECK_RULE_UPDATE, Setting.ENABLE_UPSTREAM_RULE_REPORT, Setting.DEBUG_MODE,
        Setting.KEEP_ALIVE_OVERLAY, Setting.HIDE_FROM_RECENTS, Setting.NO_FOREGROUND_SERVICE,
        Setting.IGNORE_ASSET, Setting.HIDE_ICON, "home_privacy_mode",
        "backup_encrypt", Setting.BACKUP_INCLUDE_CREDENTIALS, "bill_export_enabled",
        "help_documentation_opened",
    )
    private val integerSettings = setOf(
        Setting.DELAYED_SYNC_THRESHOLD, Setting.AUTO_GROUP_TIME_THRESHOLD, Setting.AUTO_TRANSFER_TIME_THRESHOLD,
        Setting.AGENT_CONTEXT_LENGTH, Setting.AGENT_MAX_OUTPUT_TOKENS, Setting.AGENT_COMPACT_THRESHOLD,
        Setting.LOCAL_BILL_CACHE_DAYS, Setting.YIMU_SYNC_WORK_HOURS, Setting.FLOAT_TIMEOUT_OFF,
        Setting.BACKUP_KEEP_COUNT, Setting.INTRO_INDEX,
    )

    @Synchronized
    internal fun settingsForBackup(): Map<String, Any> {
        val store = pref
        val keys = if (store is MMKV) store.allKeys().orEmpty().asList() else store.all.keys
        return buildMap {
            for (key in keys) {
                if (key == MMKV_MIGRATED_FLAG || key in Setting.credentialKeys) continue
                val value = when (key) {
                    in booleanSettings -> store.getBoolean(key, false)
                    in integerSettings -> store.getInt(key, 0)
                    Setting.LAST_BACKUP_TIME, YIMU_ENDPOINT_CHANGED_AT -> store.getLong(key, 0L)
                    Setting.BILL_RESULT_CLICK_ACTION -> billResultClickAction
                    Setting.AI_PROFILES -> AiProfiles.encode(aiProfiles)
                    else -> {
                        val raw = store.getString(key, null) ?: continue
                        AiPrompt.entries.firstOrNull { it.key == key }?.stored(raw) ?: raw
                    }
                }
                put(key, value)
            }
        }
    }

    /** 备份前刷盘，确保 MMKV 内存修改全部落入 files/mmkv */
    fun flushForBackup() {
        if (prefOverride != null) return
        mmkv.sync()
    }

    /** 恢复并即将重启前同步并关闭 MMKV，避免文件替换期间产生写入竞态 */
    @Synchronized
    fun closeForRestore() {
        if (prefOverride != null) return
        mmkv.sync()
        BackupGate.closed = true
        MMKV.onExit()
    }

    private fun createMmkvPreferences(): MMKV {
        val mmkv = MMKV.mmkvWithID(SETTINGS_STORE_ID, MMKV.MULTI_PROCESS_MODE)
        migrateLegacySharedPreferences(mmkv)
        return mmkv
    }

    /** 首次启动时把旧 settings.xml 一次性迁移到 MMKV */
    private fun migrateLegacySharedPreferences(mmkvPreferences: MMKV) {
        if (mmkvPreferences.getBoolean(MMKV_MIGRATED_FLAG, false)) return

        val legacyPreferences = autoApp.getSharedPreferences(SETTINGS_STORE_ID, MODE_PRIVATE)
        if (legacyPreferences.all.isNotEmpty()) {
            mmkvPreferences.importFromSharedPreferences(legacyPreferences)
        }

        mmkvPreferences.edit { putBoolean(MMKV_MIGRATED_FLAG, true) }
    }

    /**
     * 全量同步本地 Pref 到后端。
     * 通过 enum 枚举可同步属性，直接读取 PrefManager 属性，避免遍历 pref 所有键值对。
     * 调用方需自行节流（如使用 [Throttle]）。
     */
    suspend fun syncAllToBackend() = withContext(Dispatchers.IO) {
        CaptureConfigMirror.serialized {
            SettingAPI.clearLocalSecrets()
            val settings = synchronized(this@PrefManager) {
                // 旧包可能固化了默认全文。趁仍能精确识别它时清理本机副本，避免下次升级误判为自定义。
                for (prompt in AiPrompt.entries) {
                    val raw = getString(prompt.key, "")
                    val stored = prompt.stored(raw)
                    if (raw != stored) pref.edit { putString(prompt.key, stored) }
                }
                SyncablePref.entries.associate { it.key to it.getValue(this@PrefManager) }
            }
            SettingAPI.setBatch(settings)
        }
    }

    /** 可同步到后端的设置项，与 PrefManager 属性一一对应，通过 entries 遍历 */
    private enum class SyncablePref(val key: String, val getValue: PrefManager.() -> String) {
        RULE_VERSION(Setting.RULE_VERSION, { ruleVersion }),
        LANDSCAPE_DND(Setting.LANDSCAPE_DND, { landscapeDnd.toString() }),
        AUTO_GROUP(Setting.AUTO_GROUP, { autoGroup.toString() }),
        AUTO_GROUP_TIME_THRESHOLD(
            Setting.AUTO_GROUP_TIME_THRESHOLD,
            { autoGroupTimeThreshold.toString() }),
        AUTO_TRANSFER_RECOGNITION(
            Setting.AUTO_TRANSFER_RECOGNITION,
            { autoTransferRecognition.toString() }),
        AUTO_TRANSFER_TIME_THRESHOLD(
            Setting.AUTO_TRANSFER_TIME_THRESHOLD,
            { autoTransferTimeThreshold.toString() }),
        AI_BILL_RECOGNITION(Setting.AI_BILL_RECOGNITION, { aiBillRecognition.toString() }),
        AI_VISION_RECOGNITION(Setting.AI_VISION_RECOGNITION, { aiVisionRecognition.toString() }),
        DATA_FILTER(Setting.DATA_FILTER, { getString(Setting.DATA_FILTER, DefaultData.DATA_FILTER) }),
        DATA_FILTER_BLACKLIST(Setting.DATA_FILTER_BLACKLIST, { getString(Setting.DATA_FILTER_BLACKLIST, DefaultData.DATA_FILTER_BLACKLIST) }),
        LISTENER_APP_LIST(Setting.LISTENER_APP_LIST, { getString(Setting.LISTENER_APP_LIST, DefaultData.APP_FILTER) }),
        NOTE_FORMAT(Setting.NOTE_FORMAT, { noteFormat }),
        AI_CATEGORY_RECOGNITION(
            Setting.AI_CATEGORY_RECOGNITION,
            { aiCategoryRecognition.toString() }),
        SETTING_ASSET_MANAGER(Setting.SETTING_ASSET_MANAGER, { featureAssetManage.toString() }),
        SETTING_CURRENCY_MANAGER(
            Setting.SETTING_CURRENCY_MANAGER,
            { featureMultiCurrency.toString() }),
        SETTING_BASE_CURRENCY(Setting.SETTING_BASE_CURRENCY, { baseCurrency }),
        AUTO_ASSET_MAPPING(Setting.AUTO_ASSET_MAPPING, { autoAssetMapping.toString() }),
        AI_ASSET_MAPPING(Setting.AI_ASSET_MAPPING, { aiAssetMapping.toString() }),
        DEFAULT_BOOK_NAME(Setting.DEFAULT_BOOK_NAME, { defaultBook }),
        FEATURE_AI_AVAILABLE(Setting.FEATURE_AI_AVAILABLE, { featureAiAvailable.toString() }),
        AI_PROFILES(Setting.AI_PROFILES, { AiProfiles.encode(aiProfiles) }),
        AI_ACTIVE_PROFILE_ID(Setting.AI_ACTIVE_PROFILE_ID, { activeAiProfileId }),
        AI_AGENT_PROFILE_ID(Setting.AI_AGENT_PROFILE_ID, { agentAiProfileId }),
        API_PROVIDER(Setting.API_PROVIDER, { apiProvider }),
        API_URI(Setting.API_URI, { apiUri }),
        API_MODEL(Setting.API_MODEL, { apiModel }),
        AI_BILL_RECOGNITION_PROMPT(Setting.AI_BILL_RECOGNITION_PROMPT, { aiBillRecognitionPrompt }),
        AI_ASSET_MAPPING_PROMPT(Setting.AI_ASSET_MAPPING_PROMPT, { aiAssetMappingPrompt }),
        AI_CATEGORY_RECOGNITION_PROMPT(
            Setting.AI_CATEGORY_RECOGNITION_PROMPT,
            { aiCategoryRecognitionPrompt }),
        AI_SUMMARY_PROMPT(Setting.AI_SUMMARY_PROMPT, { aiSummaryPrompt }),
        AI_AGENT_EXTRA_PROMPT(Setting.AI_AGENT_EXTRA_PROMPT, { aiAgentExtraPrompt }),
        AI_MONTHLY_SUMMARY(Setting.AI_MONTHLY_SUMMARY, { aiMonthlySummary.toString() }),
        RULE_MATCH_INCLUDE_DISABLED(
            Setting.RULE_MATCH_INCLUDE_DISABLED,
            { ruleMatchIncludeDisabled.toString() }),
        DEBUG_MODE(Setting.DEBUG_MODE, { debugMode.toString() }),
    }

    // ===================================================================
    // 记账设置 (settings_recording.xml)
    // ===================================================================

    // -------- 记账应用 --------
    /** 记账软件包名 - 目标记账应用的包名 */
    var bookApp: String
        get() = normalizeBookApp(getString(Setting.BOOK_APP_ID, DefaultData.BOOK_APP))
        set(value) = putString(Setting.BOOK_APP_ID, normalizeBookApp(value))

    // 历史备份中的本地账本使用旧 applicationId，第三方账本包名原样保留。
    private fun normalizeBookApp(pkg: String) =
        if (pkg == LEGACY_PACKAGE_NAME) BuildConfig.APPLICATION_ID else pkg

    /** 手动同步模式 - 开启后保存账单不主动调用同步 */
    var manualSync: Boolean
        get() = getBoolean(Setting.MANUAL_SYNC, DefaultData.MANUAL_SYNC)
        set(value) = putBoolean(Setting.MANUAL_SYNC, value)

    /** 仅在用户确认已授予后台弹出界面及关联启动权限后开启。 */
    var allowBackgroundUriLaunch: Boolean
        get() = getBoolean(Setting.ALLOW_BACKGROUND_URI_LAUNCH, false)
        set(value) = putBoolean(Setting.ALLOW_BACKGROUND_URI_LAUNCH, value)

    /** 延迟同步阈值 - 未同步账单达到此数量时自动同步（0表示实时同步） */
    var delayedSyncThreshold: Int
        get() = getInt(Setting.DELAYED_SYNC_THRESHOLD, DefaultData.DELAYED_SYNC_THRESHOLD)
        set(value) = putInt(Setting.DELAYED_SYNC_THRESHOLD, value)

    // -------- 记录方式 --------
    /** 自动记录账单开关 - 全局自动记账功能总开关 */
    var autoRecordBill: Boolean
        get() = getBoolean(Setting.AUTO_RECORD_BILL, DefaultData.AUTO_RECORD_BILL)
        set(value) = putBoolean(Setting.AUTO_RECORD_BILL, value)

    /** 横屏勿扰模式开关 - 横屏时是否暂停自动记账 */
    var landscapeDnd: Boolean
        get() = getBoolean(Setting.LANDSCAPE_DND, DefaultData.LANDSCAPE_DND)
        set(value) = putBoolean(Setting.LANDSCAPE_DND, value)

    // -------- 账单识别 --------
    /** 自动去重（去重）开关 - 是否合并相似交易记录 */
    var autoGroup: Boolean
        get() = getBoolean(Setting.AUTO_GROUP, DefaultData.AUTO_GROUP)
        set(value) = putBoolean(Setting.AUTO_GROUP, value)

    /** 自动去重时间阈值 - 前后时间阈值（秒），在此时间范围内的相似账单会被去重 */
    var autoGroupTimeThreshold: Int
        get() = getInt(Setting.AUTO_GROUP_TIME_THRESHOLD, DefaultData.AUTO_GROUP_TIME_THRESHOLD)
        set(value) = putInt(Setting.AUTO_GROUP_TIME_THRESHOLD, value)

    /** 自动识别转账账单开关 - 将短时间内发生的收入和支出账单识别为转账账单 */
    var autoTransferRecognition: Boolean
        get() = getBoolean(Setting.AUTO_TRANSFER_RECOGNITION, DefaultData.AUTO_TRANSFER_RECOGNITION)
        set(value) = putBoolean(Setting.AUTO_TRANSFER_RECOGNITION, value)

    /** 转账账单合并时间阈值 - 前后时间阈值（秒），在此时间范围内的收入和支出账单会被识别为转账 */
    var autoTransferTimeThreshold: Int
        get() = getInt(
            Setting.AUTO_TRANSFER_TIME_THRESHOLD,
            DefaultData.AUTO_TRANSFER_TIME_THRESHOLD
        )
        set(value) = putInt(Setting.AUTO_TRANSFER_TIME_THRESHOLD, value)

    /** 使用AI识别账单 - 从原始数据中提取账单信息 */
    var aiBillRecognition: Boolean
        get() = getBoolean(Setting.AI_BILL_RECOGNITION, DefaultData.AI_BILL_RECOGNITION)
        set(value) = putBoolean(Setting.AI_BILL_RECOGNITION, value)

    /** 直接将图片发给大模型识别 - 需选择支持视觉的模型（如 gpt-4o、gemini-pro-vision、qwen-vl 等） */
    var aiVisionRecognition: Boolean
        get() = getBoolean(Setting.AI_VISION_RECOGNITION, DefaultData.AI_VISION_RECOGNITION)
        set(value) = putBoolean(Setting.AI_VISION_RECOGNITION, value)

    // -------- 账单管理 --------
    /** 显示规则名称开关 - 记账时是否显示匹配的规则名 */
    var showRuleName: Boolean
        get() = getBoolean(Setting.SHOW_RULE_NAME, DefaultData.SHOW_RULE_NAME)
        set(value) = putBoolean(Setting.SHOW_RULE_NAME, value)

    /** 手续费功能开关 - 是否启用手续费记录 */
    var featureFee: Boolean
        get() = getBoolean(Setting.SETTING_FEE, DefaultData.SETTING_FEE)
        set(value) = putBoolean(Setting.SETTING_FEE, value)

    /** 标签功能开关 - 是否启用交易标签功能 */
    var featureTag: Boolean
        get() = getBoolean(Setting.SETTING_TAG, DefaultData.SETTING_TAG)
        set(value) = putBoolean(Setting.SETTING_TAG, value)

    /** 备注格式模板 - 自动记账时的备注格式（如 "【商户名称】【商品名称】"） */
    var noteFormat: String
        get() = getString(Setting.NOTE_FORMAT, DefaultData.NOTE_FORMAT)
        set(value) = putString(Setting.NOTE_FORMAT, value)

    // -------- 账单标记 --------
    /** 不计收支标记开关 - 仅控制账单行徽章显隐 */
    var billFlagNotCount: Boolean
        get() = getBoolean(Setting.BILL_FLAG_NOT_COUNT, DefaultData.BILL_FLAG_NOT_COUNT)
        set(value) = putBoolean(Setting.BILL_FLAG_NOT_COUNT, value)

    /** 不计预算标记开关 - 仅控制账单行徽章显隐 */
    var billFlagNotBudget: Boolean
        get() = getBoolean(Setting.BILL_FLAG_NOT_BUDGET, DefaultData.BILL_FLAG_NOT_BUDGET)
        set(value) = putBoolean(Setting.BILL_FLAG_NOT_BUDGET, value)

    // -------- 分类管理 --------
    /** 记住分类开关 - 手动选择分类时记住该选择，用于相似账单 */
    var rememberCategory: Boolean
        get() = getBoolean(Setting.AUTO_CREATE_CATEGORY, DefaultData.AUTO_CREATE_CATEGORY)
        set(value) = putBoolean(Setting.AUTO_CREATE_CATEGORY, value)

    /** 使用AI识别分类 - 自动分类账单 */
    var aiCategoryRecognition: Boolean
        get() = getBoolean(Setting.AI_CATEGORY_RECOGNITION, DefaultData.AI_CATEGORY_RECOGNITION)
        set(value) = putBoolean(Setting.AI_CATEGORY_RECOGNITION, value)

    // -------- 资产管理 --------
    /** 资产管理功能开关 - 是否启用资产管理模块 */
    var featureAssetManage: Boolean
        get() = getBoolean(Setting.SETTING_ASSET_MANAGER, DefaultData.SETTING_ASSET_MANAGER)
        set(value) = putBoolean(Setting.SETTING_ASSET_MANAGER, value)

    /** 多币种功能开关 - 是否支持多币种记账 */
    var featureMultiCurrency: Boolean
        get() = getBoolean(Setting.SETTING_CURRENCY_MANAGER, DefaultData.SETTING_CURRENCY_MANAGER)
        set(value) {
            putBoolean(Setting.SETTING_CURRENCY_MANAGER, value)
            CurrencySyncWorker.configure()
        }

    /** 切换开关或本位币后立即重试时，不等异步偏好队列最终收敛。 */
    internal suspend fun syncCurrencySettings() = CaptureConfigMirror.serialized {
        if (BackupGate.closed) return@serialized false
        val enabled = featureMultiCurrency
        val base = baseCurrency
        if (SettingUtils.featureMultiCurrency() == enabled && SettingUtils.baseCurrency() == base) return@serialized true
        SettingAPI.setBatch(mapOf(
            Setting.SETTING_CURRENCY_MANAGER to enabled.toString(),
            Setting.SETTING_BASE_CURRENCY to base,
        ))
    }

    /** 本位币 - 用户的基准记账币种，默认 CNY */
    var baseCurrency: String
        get() = getString(Setting.SETTING_BASE_CURRENCY, DefaultData.SETTING_BASE_CURRENCY)
        set(value) = putString(Setting.SETTING_BASE_CURRENCY, value)

    /** 常用币种 - 用户选中的常用币种代码，逗号分隔 */
    var selectedCurrencies: String
        get() = getString(
            Setting.SETTING_SELECTED_CURRENCIES,
            DefaultData.SETTING_SELECTED_CURRENCIES
        )
        set(value) = putString(Setting.SETTING_SELECTED_CURRENCIES, value)

    /** 获取用户选中的常用币种代码集合 */
    fun getSelectedCurrencySet(): Set<String> =
        selectedCurrencies.split(",").filter { it.isNotBlank() }.toSet()

    /** 报销功能开关 - 是否启用报销记录功能 */
    var featureReimbursement: Boolean
        get() = getBoolean(Setting.SETTING_REIMBURSEMENT, DefaultData.SETTING_REIMBURSEMENT)
        set(value) = putBoolean(Setting.SETTING_REIMBURSEMENT, value)

    /** 债务功能开关 - 是否启用借贷记录功能 */
    var featureDebt: Boolean
        get() = getBoolean(Setting.SETTING_DEBT, DefaultData.SETTING_DEBT)
        set(value) = putBoolean(Setting.SETTING_DEBT, value)

    /** 记住资产映射开关 - 自动创建资产映射规则，记住本次账单选择的资产（非AI版本） */
    var autoAssetMapping: Boolean
        get() = getBoolean(Setting.AUTO_ASSET_MAPPING, DefaultData.AUTO_ASSET_MAPPING)
        set(value) = putBoolean(Setting.AUTO_ASSET_MAPPING, value)

    /** 使用AI进行资产映射 - 将账单映射到对应资产账户 */
    var aiAssetMapping: Boolean
        get() = getBoolean(Setting.AI_ASSET_MAPPING, DefaultData.AI_ASSET_MAPPING)
        set(value) = putBoolean(Setting.AI_ASSET_MAPPING, value)

    // -------- 账本配置 --------
    /** 多账本功能开关 - 是否支持多个账本管理 */
    var featureMultiBook: Boolean
        get() = getBoolean(Setting.SETTING_BOOK_MANAGER, DefaultData.SETTING_BOOK_MANAGER)
        set(value) = putBoolean(Setting.SETTING_BOOK_MANAGER, value)

    /** 仅在同时选择一木并启用 MCP 时，使用远端账本及短期识别缓存。 */
    fun usesYiMuLedger() = AppAdapterManager.adapter().capabilities.isBidirectionalMcp

    // 助手密钥独立存放。端点和能力缓存随本地偏好备份。
    var agentUseCustomModel: Boolean
        get() = getBoolean(Setting.AGENT_USE_CUSTOM_MODEL, DefaultData.AGENT_USE_CUSTOM_MODEL)
        set(value) = putBoolean(Setting.AGENT_USE_CUSTOM_MODEL, value)

    @set:Synchronized
    var agentApiProvider: String
        get() = getString(Setting.AGENT_API_PROVIDER, DefaultData.AGENT_API_PROVIDER)
        set(value) = putString(Setting.AGENT_API_PROVIDER, value)

    @set:Synchronized
    var agentApiUri: String
        get() = getString(Setting.AGENT_API_URI, DefaultData.AGENT_API_URI)
        set(value) = putString(Setting.AGENT_API_URI, AiProfiles.cleanEndpoint(value))

    var agentApiKey: String
        get() = deviceSecret(Setting.AGENT_API_KEY)
        set(value) = putDeviceSecret(Setting.AGENT_API_KEY, value)

    var agentApiModel: String
        get() = getString(Setting.AGENT_API_MODEL, DefaultData.AGENT_API_MODEL)
        set(value) = putString(Setting.AGENT_API_MODEL, value)

    private fun validAgentTemperature(v: String) = v.takeIf { it.toDoubleOrNull()?.let { n -> n in 0.0..1.5 } == true } ?: DefaultData.AGENT_TEMPERATURE

    var agentTemperature: String
        get() = validAgentTemperature(getString(Setting.AGENT_TEMPERATURE, DefaultData.AGENT_TEMPERATURE))
        set(value) = putString(Setting.AGENT_TEMPERATURE, validAgentTemperature(value))

    var agentThinkingEnabled: Boolean
        get() = getBoolean(Setting.AGENT_THINKING_ENABLED, DefaultData.AGENT_THINKING_ENABLED)
        set(value) = putBoolean(Setting.AGENT_THINKING_ENABLED, value)

    private fun validAgentToolMode(v: String) = v.takeIf { it in setOf("auto", "native", "react") } ?: DefaultData.AGENT_TOOL_MODE

    var agentToolMode: String
        get() = validAgentToolMode(getString(Setting.AGENT_TOOL_MODE, DefaultData.AGENT_TOOL_MODE))
        set(value) = putString(Setting.AGENT_TOOL_MODE, validAgentToolMode(value))

    internal val agentContextRange = 4096..2_000_000
    internal val agentThresholdRange = 50..95

    private fun validContextLength(value: Int) = value.takeIf { it in agentContextRange } ?: DefaultData.AGENT_CONTEXT_LENGTH
    private fun validOutputLimit(value: Int) = value.takeIf { it in 0 until agentContextLength } ?: 0
    private fun validThreshold(value: Int) = value.takeIf { it in agentThresholdRange } ?: DefaultData.AGENT_COMPACT_THRESHOLD

    @set:Synchronized
    var agentContextLength: Int
        get() = validContextLength(getInt(Setting.AGENT_CONTEXT_LENGTH, DefaultData.AGENT_CONTEXT_LENGTH))
        set(value) {
            val length = validContextLength(value)
            pref.edit {
                if (agentMaxOutputTokens >= length) putInt(Setting.AGENT_MAX_OUTPUT_TOKENS, 0)
                putInt(Setting.AGENT_CONTEXT_LENGTH, length)
            }
        }

    @set:Synchronized
    var agentMaxOutputTokens: Int
        get() = validOutputLimit(getInt(Setting.AGENT_MAX_OUTPUT_TOKENS, DefaultData.AGENT_MAX_OUTPUT_TOKENS))
        set(value) = putInt(Setting.AGENT_MAX_OUTPUT_TOKENS, validOutputLimit(value))

    @set:Synchronized
    var agentCompactThreshold: Int
        get() = validThreshold(getInt(Setting.AGENT_COMPACT_THRESHOLD, DefaultData.AGENT_COMPACT_THRESHOLD))
        set(value) = putInt(Setting.AGENT_COMPACT_THRESHOLD, validThreshold(value))

    /** 与 AgentSettings 读取快照使用同一把锁，避免读到两次编辑拼接的预算。 */
    @Synchronized
    internal fun saveAgentBudget(length: Int, output: Int, threshold: Int) {
        require(length in agentContextRange && output in 0 until length && threshold in agentThresholdRange)
        pref.edit {
            putInt(Setting.AGENT_CONTEXT_LENGTH, length)
            putInt(Setting.AGENT_MAX_OUTPUT_TOKENS, output)
            putInt(Setting.AGENT_COMPACT_THRESHOLD, threshold)
        }
    }

    var agentToolsCapabilityCache: String
        get() = getString(Setting.AGENT_TOOLS_CAPABILITY_CACHE, DefaultData.AGENT_TOOLS_CAPABILITY_CACHE)
        set(value) = pref.edit { putString(Setting.AGENT_TOOLS_CAPABILITY_CACHE, value) }

    var localBillCacheDays: Int
        get() = BillCacheCleaner.retentionDays(getInt(Setting.LOCAL_BILL_CACHE_DAYS, DefaultData.LOCAL_BILL_CACHE_DAYS))
        set(value) = putInt(Setting.LOCAL_BILL_CACHE_DAYS, BillCacheCleaner.retentionDays(value))

    var yimuMcpEnabled: Boolean
        get() = getBoolean(Setting.YIMU_MCP_ENABLED, false)
        set(value) = putBoolean(Setting.YIMU_MCP_ENABLED, value)

    private const val YIMU_ENDPOINT_CHANGED_AT = "yimu_endpoint_changed_at"

    internal val yimuEndpointChangedAt get() = getLong(YIMU_ENDPOINT_CHANGED_AT, 0L)

    @set:Synchronized
    var yimuMcpUrl: String
        get() = getString(Setting.YIMU_MCP_URL, McpHttpClient.DEFAULT_ENDPOINT)
        set(value) {
            val endpoint = value.trim()
            // 首次配置前没有远端记录。切换已使用的服务时隔离旧镜像、关联和复核项。
            val changed = endpoint != yimuMcpUrl &&
                (pref.contains(Setting.YIMU_MCP_URL) || yimuMcpToken.isNotBlank())
            pref.edit {
                if (changed) putLong(YIMU_ENDPOINT_CHANGED_AT, System.currentTimeMillis())
                putString(Setting.YIMU_MCP_URL, endpoint)
            }
        }

    // 独立 MMKV 命名空间，随设备保留。禁止写入设置表或 .pk 偏好快照。
    private val mcpSecrets by lazy {
        MMKV.nameSpace(autoApp.noBackupFilesDir.absolutePath).mmkvWithID("yimu_mcp")
    }

    // Device credentials never travel with files/mmkv or the preference snapshot.
    private var checkedLegacyRoom = false
    private val testSecrets = mutableMapOf<String, String>()
    internal fun testSecretKeys() = testSecrets.keys.toSet()

    // The binding lives beside the secret, never in a portable settings file. WebDAV uses
    // a directory, so /dav and /dav/ resolve to the same upload target. NAS uses the exact URL.
    private val transferKeys = setOf(Setting.WEBDAV_PASSWORD, Setting.BILL_EXPORT_TOKEN)

    private fun destination(key: String): String {
        val dav = key == Setting.WEBDAV_PASSWORD
        val raw = if (dav) webdavUrl else billExportUrl
        val url = configuredHttpUrl(raw)
        val target = if (dav) url?.newBuilder()?.addPathSegment("AutoAccounting")?.build() else url
        val identity = "${target ?: raw.trim()}\u0000${if (dav) webdavUser else ""}"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
        return java.util.Base64.getEncoder().encodeToString(digest)
    }

    private fun storedSecret(key: String): String? =
        if (prefOverride == null) mcpSecrets.getString(key, null) else testSecrets[key]

    private fun writeDeviceSlot(key: String, value: String) {
        check(!BackupGate.closed)
        if (prefOverride == null) check(mcpSecrets.encode(key, value))
        else testSecrets[key] = value
    }

    private fun pinDestination(key: String) {
        val binding = "$key.destination"
        if (storedSecret(binding) != null) return
        writeDeviceSlot(binding, destination(key))
        if (prefOverride == null) mcpSecrets.sync()
    }

    /** Pin even the anonymous case before replacing the live preferences with a .pk. */
    @Synchronized
    internal fun pinTransferDestinations() = transferKeys.forEach(::pinDestination)

    @Synchronized
    internal fun requiresRebind(key: String): Boolean {
        if (key !in transferKeys) return false
        val bound = storedSecret("$key.destination") ?: return false
        return bound != destination(key)
    }

    private fun setDestination(field: String, value: String, secret: String) {
        // First-time anonymous WebDAV setup is an explicit choice. Subsequent edits, including
        // changing just the account, must not inherit the old permission to send files.
        if (pref.contains(field) || storedSecret(secret) != null || pref.contains(secret)) pinDestination(secret)
        putString(field, value)
        pinDestination(secret)
    }

    @Synchronized
    private fun putDeviceSecret(key: String, value: String) {
        writeDeviceSlot(key, value)
        if (key in transferKeys) writeDeviceSlot("$key.destination", destination(key))
        if (prefOverride == null) mcpSecrets.sync()
        if (key == Setting.AI_PROFILE_KEYS) LogPrivacy.protectProfiles(AiProfiles.keys(value).values)
        else LogPrivacy.protect(key, value)
        if (pref.contains(key)) {
            pref.edit(commit = true) { remove(key) }
            if (prefOverride == null) mmkv.trim()
        }
    }

    @Synchronized
    private fun deviceSecret(key: String): String {
        check(!BackupGate.closed)
        if (key == Setting.BILL_EXPORT_TOKEN && !checkedLegacyRoom && org.ezbook.server.db.Db.isAvailable()) {
            checkedLegacyRoom = true
            App.launchIO { SettingAPI.clearLocalSecrets() }
        }
        val current = storedSecret(key)
        if (key != Setting.AI_PROFILE_KEYS) LogPrivacy.protect(key, current.orEmpty())
        if (requiresRebind(key)) return ""
        if (!pref.contains(key)) return current.orEmpty()
        val migrated = current ?: getString(key, "")
        putDeviceSecret(key, migrated)
        return migrated
    }

    internal fun bindAi() {
        AiUsageLedger.setProfiles(aiProfiles)
        CoreRuntime.setApiKeyProvider { apiKey }
        CoreRuntime.setBoundApiKeyProvider(::boundApiKey)
        CoreRuntime.setAiSecretProvider(::aiSecrets)
        CoreRuntime.setAssistantProfileProvider(::effectiveAgentAiProfile)
        CoreRuntime.setAiProfileProvider {
            synchronized(this) {
                // An intentionally empty selection must not resurrect a stale Room mirror.
                activeAiProfile() ?: if (pref.contains(Setting.AI_PROFILES)) {
                    AiModelProfile("", "", AiProtocol.OPENAI_CHAT, "", "") to ""
                } else null
            }
        }
    }

    @Synchronized
    internal fun boundApiKey(provider: String, uri: String): String {
        if (!pref.contains(Setting.AI_PROFILES)) return apiKey
        val (profile, key) = activeAiProfile() ?: return ""
        return key.takeIf { provider == profile.protocol.id && uri == profile.baseUrl }.orEmpty()
    }

    @Synchronized
    internal fun aiSecrets(): Collection<String> = profileKeys().values + listOf(apiKey, agentApiKey)

    private fun profileKeys() = AiProfiles.keys(deviceSecret(Setting.AI_PROFILE_KEYS))

    val aiProfiles: List<AiModelProfile>
        @Synchronized get() = AiProfiles.decode(getString(Setting.AI_PROFILES, "[]"))

    val activeAiProfileId: String
        @Synchronized get() = getString(Setting.AI_ACTIVE_PROFILE_ID, "")

    /** 空 ID 表示始终跟随识别模型。显式选择同一档案则固定使用它。 */
    val agentAiProfileId: String
        @Synchronized get() = getString(Setting.AI_AGENT_PROFILE_ID, "")

    @Synchronized
    fun aiProfileKey(id: String): String = profileKeys()[id].orEmpty()

    /** Read metadata and its key under the same monitor, independent of asynchronous Room mirrors. */
    @Synchronized
    internal fun activeAiProfile(): Pair<AiModelProfile, String>? = profileWithKey(activeAiProfileId)

    @Synchronized
    fun agentAiProfile(): Pair<AiModelProfile, String>? = profileWithKey(agentAiProfileId)

    @Synchronized
    fun effectiveAgentAiProfile(): Pair<AiModelProfile, String>? = agentAiProfile() ?: activeAiProfile()

    private fun profileWithKey(id: String): Pair<AiModelProfile, String>? {
        if (id.isBlank()) return null
        val profile = aiProfiles.find { it.id == id } ?: return null
        return profile to aiProfileKey(id)
    }

    @Synchronized
    fun selectAgentAiProfile(id: String) {
        if (id == agentAiProfileId || (id.isNotEmpty() && aiProfiles.none { it.id == id })) return
        putString(Setting.AI_AGENT_PROFILE_ID, id)
    }

    @Synchronized
    fun saveAiProfile(profile: AiModelProfile, key: String) {
        require(profile.id.isNotBlank() && profile.name.isNotBlank() && profile.model.isNotBlank())
        require(AiProfiles.validEndpoint(profile.baseUrl) && profile.safeMetadata(aiSecrets() + key))
        val profiles = aiProfiles.toMutableList()
        val index = profiles.indexOfFirst { it.id == profile.id }
        if (index < 0) profiles.add(profile) else profiles[index] = profile
        storeProfiles(profiles, activeAiProfileId.ifBlank { profile.id }, profileKeys() + (profile.id to key))
    }

    @Synchronized
    fun activateAiProfile(id: String) {
        val profiles = aiProfiles
        if (id != activeAiProfileId && profiles.any { it.id == id }) storeProfiles(profiles, id, profileKeys())
    }

    @Synchronized
    fun deleteAiProfile(id: String) {
        val profiles = aiProfiles
        if (profiles.none { it.id == id }) return
        val remaining = profiles.filterNot { it.id == id }
        val active = if (id == activeAiProfileId) remaining.firstOrNull()?.id.orEmpty() else activeAiProfileId
        storeProfiles(remaining, active, profileKeys() - id)
        AiUsageLedger.remove(id)
    }

    private fun storeProfiles(
        profiles: List<AiModelProfile>, active: String, keys: Map<String, String>,
        assistant: String = agentAiProfileId, notify: Boolean = true,
    ) {
        val selected = profiles.find { it.id == active }
        val credentials = JsonObject()
        for (profile in profiles) keys[profile.id]?.takeIf(String::isNotBlank)?.let {
            credentials.addProperty(profile.id, it)
        }
        val encoded = if (credentials.size() == 0) "" else credentials.toString()
        if (deviceSecret(Setting.AI_PROFILE_KEYS) != encoded) putDeviceSecret(Setting.AI_PROFILE_KEYS, encoded)
        else LogPrivacy.protectProfiles(keys.values)
        val selectedKey = selected?.let { keys[it.id] }.orEmpty()
        if (apiKey != selectedKey) apiKey = selectedKey
        pref.edit(commit = true) {
            putString(Setting.AI_PROFILES, AiProfiles.encode(profiles))
            putString(Setting.AI_ACTIVE_PROFILE_ID, selected?.id.orEmpty())
            // 删除、备份恢复和旧版升级都在替换档案时清除失效的绑定。
            putString(Setting.AI_AGENT_PROFILE_ID, profiles.find { it.id == assistant }?.id.orEmpty())
            putString(Setting.API_PROVIDER, selected?.protocol?.id.orEmpty())
            putString(Setting.API_URI, selected?.baseUrl.orEmpty())
            putString(Setting.API_MODEL, selected?.model.orEmpty())
        }
        AiUsageLedger.setProfiles(profiles)
        if (notify) {
            val owner = epoch
            App.launchIO { if (owner == epoch) syncAiSettings(owner) }
        }
    }

    internal suspend fun syncAiSettings(owner: Long = epoch) = CaptureConfigMirror.serialized {
        if (!BackupGate.closed && owner == epoch) {
            val settings = synchronized(this@PrefManager) {
                mapOf(
                    Setting.AI_PROFILES to AiProfiles.encode(aiProfiles),
                    Setting.AI_ACTIVE_PROFILE_ID to activeAiProfileId,
                    Setting.AI_AGENT_PROFILE_ID to agentAiProfileId,
                    Setting.API_PROVIDER to apiProvider, Setting.API_URI to apiUri, Setting.API_MODEL to apiModel,
                )
            }
            SettingAPI.setBatch(settings)
        }
    }

    /** Legacy preferences can arrive either on upgrade or after a .pk handoff. Never borrow an
     * existing device's key for a different server imported from a credential-free archive. */
    @Synchronized
    internal fun migrateAiProfiles(restored: Map<String, String>? = null, previous: List<AiModelProfile> = emptyList()) {
        val stored = aiProfiles
        val noLegacy = apiUri.isBlank() && apiModel.isBlank() && getString(Setting.API_PROVIDER, "").isBlank()
        // A blank archive replacing saved profiles must not resurrect the former active key as
        // a legacy account on the following restart.
        val clearedByRestore = restored != null && Setting.API_KEY !in restored && previous.any { it.id != "legacy" }
        if (stored.isNotEmpty() || (noLegacy && !agentUseCustomModel &&
                (pref.contains(Setting.AI_PROFILES) || clearedByRestore))) {
            val keys = profileKeys()
            val retained = if (restored == null || Setting.AI_PROFILE_KEYS in restored) keys
            else keys.filterKeys { id ->
                val old = previous.find { it.id == id }
                val incoming = stored.find { it.id == id }
                old != null && incoming != null && old.protocol == incoming.protocol && old.baseUrl == incoming.baseUrl
            }
            val selected = activeAiProfileId.takeIf { (it.isBlank() && pref.contains(Setting.AI_ACTIVE_PROFILE_ID)) || stored.any { p -> p.id == it } }
                ?: stored.firstOrNull()?.id.orEmpty()
            storeProfiles(stored, selected, retained, notify = false)
            return
        }
        val profiles = mutableListOf<AiModelProfile>()
        val keys = mutableMapOf<String, String>()
        fun add(name: String, provider: String, uri: String, model: String, key: String) {
            val id = UUID.randomUUID().toString()
            fun cleanField(value: String) = org.ezbook.server.log.redactSensitiveFields(value, false, listOf(key))
            profiles += AiModelProfile(id, cleanField(name), AiProtocol.from(provider),
                cleanField(AiProfiles.legacyBase(provider, uri)), cleanField(model))
            keys[id] = key
        }
        val base = getString(Setting.API_PROVIDER, "")
        val previousBase = previous.find { it.id == "legacy" }
        val sameLegacy = previousBase != null && previousBase.baseUrl == apiUri && previousBase.protocol == AiProtocol.from(base)
        val key = if (restored == null) apiKey.ifBlank { AiProfiles.legacyKey(apiUri) }
            else restored[Setting.API_KEY] ?: if (sameLegacy) apiKey else ""
        if (base.isNotBlank() || apiUri.isNotBlank() || apiModel.isNotBlank() || (restored == null && key.isNotBlank())) {
            val provider = base.ifBlank { if (apiUri.isBlank()) "DeepSeek" else "" }
            add(provider.ifBlank { apiModel.ifBlank { "OpenAI Chat" } }, provider, apiUri, apiModel, key)
        }
        val active = profiles.firstOrNull()?.id.orEmpty()
        val oldKey = if (restored == null) agentApiKey.ifBlank { AiProfiles.legacyKey(agentApiUri) }
            else restored[Setting.AGENT_API_KEY].orEmpty()
        val assistant = if (agentUseCustomModel && (agentApiUri.isNotBlank() || agentApiModel.isNotBlank() || oldKey.isNotBlank())) {
            add(autoApp.getString(R.string.ai_profile_previous_assistant), agentApiProvider, agentApiUri, agentApiModel, oldKey)
            profiles.last().id
        } else ""
        if (profiles.isNotEmpty()) {
            storeProfiles(profiles, active, keys, assistant, notify = false)
            if (agentUseCustomModel) {
                pref.edit(commit = true) {
                    remove(Setting.AGENT_USE_CUSTOM_MODEL)
                    remove(Setting.AGENT_API_PROVIDER)
                    remove(Setting.AGENT_API_URI)
                    remove(Setting.AGENT_API_MODEL)
                }
                agentApiKey = ""
            }
        } else if (agentAiProfileId.isNotEmpty()) {
            pref.edit(commit = true) { remove(Setting.AI_AGENT_PROFILE_ID) }
        }
        if (agentApiUri != AiProfiles.cleanEndpoint(agentApiUri)) agentApiUri = AiProfiles.cleanEndpoint(agentApiUri)
    }

    /** 普通升级允许迁移历史设置；恢复时只接受独立加密条目，不从旧包的普通偏好取凭据。 */
    @Synchronized
    internal fun migrateCredentials(restored: Map<String, String>? = null) {
        val keys = Setting.credentialKeys
        if (restored != null) {
            if (keys.any(pref::contains)) pref.edit(commit = true) { keys.forEach(::remove) }
            restored.forEach { (key, value) ->
                if (key in keys && value.isNotEmpty()) putDeviceSecret(key, value)
            }
        }
        keys.forEach { key ->
            val secret = deviceSecret(key)
            // Upgrade existing installations, including WebDAV directories that never had a password.
            if (key in transferKeys && (secret.isNotEmpty() ||
                    key == Setting.WEBDAV_PASSWORD && pref.contains(Setting.WEBDAV_URL))) pinDestination(key)
        }
        val old = autoApp.getSharedPreferences(SETTINGS_STORE_ID, MODE_PRIVATE)
        if (keys.any(old::contains)) {
            val edit = old.edit()
            keys.forEach(edit::remove)
            check(edit.commit())
        }
    }

    @Synchronized
    internal fun credentialsForBackup() =
        Setting.credentialKeys.associateWith(::deviceSecret).filterValues { it.isNotEmpty() }

    var yimuMcpToken: String
        get() = deviceSecret(Setting.YIMU_MCP_TOKEN)
        set(value) = putDeviceSecret(Setting.YIMU_MCP_TOKEN, value)

    var yimuMcpLoopbackOnly: Boolean
        get() = getBoolean(Setting.YIMU_MCP_LOOPBACK_ONLY, true)
        set(value) = putBoolean(Setting.YIMU_MCP_LOOPBACK_ONLY, value)

    var yimuMcpSilentWrite: Boolean
        get() = getBoolean(Setting.YIMU_MCP_SILENT_WRITE, true)
        set(value) = putBoolean(Setting.YIMU_MCP_SILENT_WRITE, value)

    var yimuMcpFallbackUri: Boolean
        get() = getBoolean(Setting.YIMU_MCP_FALLBACK_URI, true)
        set(value) = putBoolean(Setting.YIMU_MCP_FALLBACK_URI, value)

    var yimuMcpRefundCategory: String
        get() = getString(Setting.YIMU_MCP_REFUND_CATEGORY, "退款")
        set(value) = putString(Setting.YIMU_MCP_REFUND_CATEGORY, value)

    var yimuMcpRefundTag: String
        get() = getString(Setting.YIMU_MCP_REFUND_TAG, "退款")
        set(value) = putString(Setting.YIMU_MCP_REFUND_TAG, value)

    var yimuSentinelNotify: Boolean
        get() = getBoolean(Setting.YIMU_SENTINEL_NOTIFY, true)
        set(value) = putBoolean(Setting.YIMU_SENTINEL_NOTIFY, value)

    var yimuSentinelPayNotify: Boolean
        get() = getBoolean(Setting.YIMU_SENTINEL_PAY_NOTIFY, false)
        set(value) = putBoolean(Setting.YIMU_SENTINEL_PAY_NOTIFY, value)

    var yimuSyncOnAppOpen: Boolean
        get() = getBoolean(Setting.YIMU_SYNC_ON_APP_OPEN, true)
        set(value) = putBoolean(Setting.YIMU_SYNC_ON_APP_OPEN, value)

    var yimuSyncWorkEnabled: Boolean
        get() = getBoolean(Setting.YIMU_SYNC_WORK_ENABLED, false)
        set(value) = putBoolean(Setting.YIMU_SYNC_WORK_ENABLED, value)

    var yimuSyncWorkHours: Int
        get() = getInt(Setting.YIMU_SYNC_WORK_HOURS, 12)
        set(value) = putInt(Setting.YIMU_SYNC_WORK_HOURS, value)

    var yimuReviewMode: String
        get() = getString(Setting.YIMU_REVIEW_MODE, "suggest")
        set(value) = putString(Setting.YIMU_REVIEW_MODE, value)

    var yimuAutoMergeLevel: String
        get() = YiMuMergeLevel.parse(getString(Setting.YIMU_AUTO_MERGE_LEVEL, YiMuMergeLevel.STANDARD.value)).value
        set(value) = putString(Setting.YIMU_AUTO_MERGE_LEVEL, YiMuMergeLevel.parse(value).value)

    var yimuRefundAiEnabled: Boolean
        get() = getBoolean(Setting.YIMU_REFUND_AI_ENABLED, true)
        set(value) = putBoolean(Setting.YIMU_REFUND_AI_ENABLED, value)

    var yimuRefundStrategy: String
        get() = getString(Setting.YIMU_REFUND_STRATEGY, "strategy_b")
        set(value) = putString(Setting.YIMU_REFUND_STRATEGY, value)

    var yimuRefundDoneTag: String
        get() = getString(Setting.YIMU_REFUND_DONE_TAG, "已退款")
        set(value) = putString(Setting.YIMU_REFUND_DONE_TAG, value)

    var yimuPartialRefundTag: String
        get() = getString(Setting.YIMU_PARTIAL_REFUND_TAG, "部分退款")
        set(value) = putString(Setting.YIMU_PARTIAL_REFUND_TAG, value)

    @Synchronized
    fun yimuConfig() = YiMuMcpConfig(
        endpoint = yimuMcpUrl, token = yimuMcpToken, enabled = yimuMcpEnabled,
        loopbackOnly = yimuMcpLoopbackOnly, silentWrite = yimuMcpSilentWrite,
        fallbackUri = yimuMcpFallbackUri, refundCategory = yimuMcpRefundCategory, refundTag = yimuMcpRefundTag,
        reviewMode = yimuReviewMode, refundAiEnabled = yimuRefundAiEnabled, refundStrategy = yimuRefundStrategy,
        refundDoneTag = yimuRefundDoneTag, partialRefundTag = yimuPartialRefundTag,
        mergeLevel = yimuAutoMergeLevel,
        endpointChangedAt = yimuEndpointChangedAt,
    )

    @Synchronized
    internal fun refundConfig(): YiMuMcpConfig? =
        if (bookApp == YiMuSentinelCoordinator.PACKAGE) yimuConfig() else null

    /** 默认账本名称 - 新建记录时的默认账本 */
    var defaultBook: String
        get() = getString(Setting.DEFAULT_BOOK_NAME, DefaultData.DEFAULT_BOOK_NAME)
        set(value) = putString(Setting.DEFAULT_BOOK_NAME, value)

    // ===================================================================
    // 交互设置 (settings_interaction.xml)
    // ===================================================================

    // -------- 通知设置 --------
    private fun validToastStyle(value: String) =
        if (value == "overlay") value else DefaultData.TOAST_STYLE

    var toastStyle: String
        get() = validToastStyle(getString(Setting.TOAST_STYLE, DefaultData.TOAST_STYLE))
        set(value) = putString(Setting.TOAST_STYLE, validToastStyle(value))

    /** 提醒位置 - top/center/bottom */
    var toastPosition: String
        get() = getString(Setting.TOAST_POSITION, DefaultData.TOAST_POSITION)
        set(value) = putString(Setting.TOAST_POSITION, value)

    /** 成功提示弹窗开关 - 记账成功后是否显示提示 */
    var showSuccessPopup: Boolean
        get() = getBoolean(Setting.SHOW_SUCCESS_POPUP, DefaultData.SHOW_SUCCESS_POPUP)
        set(value) = putBoolean(Setting.SHOW_SUCCESS_POPUP, value)

    var billResultNotification: Boolean
        get() = getBoolean(Setting.BILL_RESULT_NOTIFICATION, DefaultData.BILL_RESULT_NOTIFICATION)
        set(value) = putBoolean(Setting.BILL_RESULT_NOTIFICATION, value)

    var billResultClickAction: String
        get() = BillResultClickAction.normalize(getString(Setting.BILL_RESULT_CLICK_ACTION, BillResultClickAction.BOOK_APP))
        set(value) = putString(Setting.BILL_RESULT_CLICK_ACTION, BillResultClickAction.normalize(value))

    var billAttentionNotification: Boolean
        get() = getBoolean(Setting.BILL_ATTENTION_NOTIFICATION, DefaultData.BILL_ATTENTION_NOTIFICATION)
        set(value) = putBoolean(Setting.BILL_ATTENTION_NOTIFICATION, value)

    var billLiveUpdate: Boolean
        get() = getBoolean(Setting.BILL_LIVE_UPDATE, DefaultData.BILL_LIVE_UPDATE)
        set(value) = putBoolean(Setting.BILL_LIVE_UPDATE, value)

    /** 重复提示弹窗开关 - 检测到重复记录时是否提示 */
    var showDuplicatedPopup: Boolean
        get() = getBoolean(Setting.SHOW_DUPLICATED_POPUP, DefaultData.SHOW_DUPLICATED_POPUP)
        set(value) = putBoolean(Setting.SHOW_DUPLICATED_POPUP, value)

    // -------- OCR识别 --------
    /**
     * 双击背部传感器触发当前页 OCR（[BackTapOcrTriggerService]），
     * 仅依赖 [CoreService] 是否在运行。存储键仍为 [Setting.OCR_BACK_TAP_TRIGGER]（原「翻转触发」开关位）。
     */
    var ocrBackTapTrigger: Boolean
        get() = getBoolean(Setting.OCR_BACK_TAP_TRIGGER, DefaultData.OCR_BACK_TAP_TRIGGER)
        set(value) = putBoolean(Setting.OCR_BACK_TAP_TRIGGER, value)

    /** 无障碍模式下页面切换时是否自动触发OCR */
    var ocrAccessibilityAutoTrigger: Boolean
        get() = getBoolean(
            Setting.OCR_ACCESSIBILITY_AUTO_TRIGGER,
            DefaultData.OCR_ACCESSIBILITY_AUTO_TRIGGER
        )
        set(value) = putBoolean(Setting.OCR_ACCESSIBILITY_AUTO_TRIGGER, value)

    /** 是否在OCR识别期间显示动画悬浮窗 */
    var ocrShowAnimation: Boolean
        get() = getBoolean(Setting.OCR_SHOW_ANIMATION, DefaultData.OCR_SHOW_ANIMATION)
        set(value) = putBoolean(Setting.OCR_SHOW_ANIMATION, value)

    /** 常驻后台识别：开启时无障碍持续运行；关闭时 OCR 结束后自动停止无障碍 */
    var ocrAccessibilityKeepAlive: Boolean
        get() = getBoolean(
            Setting.OCR_ACCESSIBILITY_KEEP_ALIVE,
            DefaultData.OCR_ACCESSIBILITY_KEEP_ALIVE
        )
        set(value) = putBoolean(Setting.OCR_ACCESSIBILITY_KEEP_ALIVE, value)

    // -------- 弹窗风格 --------
    /** 圆角风格开关 - 是否使用圆角 UI 设计 */
    var uiRoundStyle: Boolean
        get() = getBoolean(Setting.USE_ROUND_STYLE, DefaultData.USE_ROUND_STYLE)
        set(value) = putBoolean(Setting.USE_ROUND_STYLE, value)

    /** 支出是否显示为红色 - true=支出红色/收入绿色，false=支出绿色/收入红色 */
    var isExpenseRed: Boolean
        get() = getBoolean(Setting.IS_EXPENSE_RED, DefaultData.IS_EXPENSE_RED)
        set(value) = putBoolean(Setting.IS_EXPENSE_RED, value)

    /** 收入是否显示向上箭头 - true=收入向上/支出向下，false=收入向下/支出向上 */
    var isIncomeUp: Boolean
        get() = getBoolean(Setting.IS_INCOME_UP, DefaultData.IS_INCOME_UP)
        set(value) = putBoolean(Setting.IS_INCOME_UP, value)

    // -------- 记账小面板 --------
    /** 记账小面板显示位置 - left/right/top */
    var floatGravityPosition: String
        get() = getString(Setting.FLOAT_GRAVITY_POSITION, DefaultData.FLOAT_GRAVITY_POSITION)
        set(value) = putString(Setting.FLOAT_GRAVITY_POSITION, value)

    /** 悬浮窗超时时间 - 自动关闭时间（秒，如 "10"） */
    var floatTimeoutOff: Int
        get() = getInt(Setting.FLOAT_TIMEOUT_OFF, DefaultData.FLOAT_TIMEOUT_OFF)
        set(value) = putInt(Setting.FLOAT_TIMEOUT_OFF, value)

    /** 悬浮窗超时操作 - 超时后的动作（如 "dismiss", "minimize"） */
    var floatTimeoutAction: String
        get() = getString(Setting.FLOAT_TIMEOUT_ACTION, DefaultData.FLOAT_TIMEOUT_ACTION)
        set(value) = putString(Setting.FLOAT_TIMEOUT_ACTION, value)

    /** 悬浮窗点击事件 - 单击悬浮窗的响应动作 */
    var floatClick: String
        get() = getString(Setting.FLOAT_CLICK, DefaultData.FLOAT_CLICK)
        set(value) = putString(Setting.FLOAT_CLICK, value)

    /** 悬浮窗长按事件 - 长按悬浮窗的响应动作 */
    var floatLongClick: String
        get() = getString(Setting.FLOAT_LONG_CLICK, DefaultData.FLOAT_LONG_CLICK)
        set(value) = putString(Setting.FLOAT_LONG_CLICK, value)

    // -------- 记账面板 --------
    /** 删除账单二次确认 - 删除前是否弹出确认 */
    var confirmDeleteBill: Boolean
        get() = getBoolean(Setting.CONFIRM_DELETE_BILL, DefaultData.CONFIRM_DELETE_BILL)
        set(value) = putBoolean(Setting.CONFIRM_DELETE_BILL, value)

    // ===================================================================
    // AI助理 (settings_ai_assistant.xml)
    // ===================================================================

    // -------- AI配置 --------
    /** AI功能可用性总开关 - 控制AI功能是否可用 */
    var featureAiAvailable: Boolean
        get() = getBoolean(Setting.FEATURE_AI_AVAILABLE, DefaultData.FEATURE_AI_AVAILABLE)
        set(value) = putBoolean(Setting.FEATURE_AI_AVAILABLE, value)

    /** 旧版 Provider 名称（兼容用） */
    @set:Synchronized
    var apiProvider: String
        get() = getString(Setting.API_PROVIDER, DefaultData.API_PROVIDER)
        set(value) = putString(Setting.API_PROVIDER, value)

    /** 统一 API Key（与核心 SettingUtils.apiKey 对齐） */
    var apiKey: String
        get() = deviceSecret(Setting.API_KEY)
        set(value) = putDeviceSecret(Setting.API_KEY, value)

    /** 直连 API 地址（与核心 SettingUtils.apiUri 对齐） */
    @set:Synchronized
    var apiUri: String
        get() = getString(Setting.API_URI, DefaultData.API_URI)
        set(value) = putString(Setting.API_URI, AiProfiles.cleanEndpoint(value))

    /** 直连模型（与核心 SettingUtils.apiModel 对齐） */
    var apiModel: String
        get() = getString(Setting.API_MODEL, DefaultData.API_MODEL)
        set(value) = putString(Setting.API_MODEL, value)

    // -------- 提示词管理 --------
    // SyncablePref 读取这里的规范化存储值，使用方通过 AiPrompt.effective 展开默认文本。
    private fun readPrompt(type: AiPrompt) = type.stored(getString(type.key, ""))
    @Synchronized
    private fun writePrompt(type: AiPrompt, text: String) = putString(type.key, type.stored(text))

    /** 账单识别提示词 */
    var aiBillRecognitionPrompt: String
        get() = readPrompt(AiPrompt.BILL)
        set(value) = writePrompt(AiPrompt.BILL, value)

    /** 资产映射提示词 */
    var aiAssetMappingPrompt: String
        get() = readPrompt(AiPrompt.ASSET)
        set(value) = writePrompt(AiPrompt.ASSET, value)

    /** 分类识别提示词 */
    var aiCategoryRecognitionPrompt: String
        get() = readPrompt(AiPrompt.CATEGORY)
        set(value) = writePrompt(AiPrompt.CATEGORY, value)

    /** AI 总结提示词 */
    var aiSummaryPrompt: String
        get() = readPrompt(AiPrompt.SUMMARY)
        set(value) = writePrompt(AiPrompt.SUMMARY, value)

    /** 只存助手的附加偏好。工具协议和安全规则由核心在请求时拼接。 */
    var aiAgentExtraPrompt: String
        get() = readPrompt(AiPrompt.AGENT)
        set(value) = writePrompt(AiPrompt.AGENT, value)

    // -------- AI功能 --------
    /** 使用AI进行账单总结（月度） - 生成月度财务总结 */
    var aiMonthlySummary: Boolean
        get() = getBoolean(Setting.AI_MONTHLY_SUMMARY, DefaultData.AI_MONTHLY_SUMMARY)
        set(value) = putBoolean(Setting.AI_MONTHLY_SUMMARY, value)

    /** 禁用规则参与匹配开关 - 命中禁用规则时跳过AI识别 */
    var ruleMatchIncludeDisabled: Boolean
        get() = getBoolean(
            Setting.RULE_MATCH_INCLUDE_DISABLED,
            DefaultData.RULE_MATCH_INCLUDE_DISABLED
        )
        set(value) = putBoolean(Setting.RULE_MATCH_INCLUDE_DISABLED, value)

    // ===================================================================
    // 数据管理 (settings_data_management.xml)
    // ===================================================================

    // -------- 自动备份 --------
    /** 自动备份开关 - 是否定期自动备份数据 */
    var autoBackup: Boolean
        get() = getBoolean(Setting.AUTO_BACKUP, DefaultData.AUTO_BACKUP)
        set(value) = putBoolean(Setting.AUTO_BACKUP, value)

    /** 备份保留数量 - 本地和WebDAV备份都保留的文件数量 */
    var backupKeepCount: Int
        get() = getInt(Setting.BACKUP_KEEP_COUNT, DefaultData.BACKUP_KEEP_COUNT)
        set(value) = putInt(Setting.BACKUP_KEEP_COUNT, value)

    // -------- 本地备份 --------
    /** 本地备份路径 */
    var localBackupPath: String
        get() = getString(Setting.LOCAL_BACKUP_PATH, DefaultData.LOCAL_BACKUP_PATH)
        set(value) = putString(Setting.LOCAL_BACKUP_PATH, value)

    // -------- WebDAV备份 --------
    /** WebDAV 服务开关 - 是否启用 WebDAV 同步 */
    var useWebdav: Boolean
        get() = getBoolean(Setting.USE_WEBDAV, DefaultData.USE_WEBDAV)
        set(value) = putBoolean(Setting.USE_WEBDAV, value)

    /**
     * WebDAV 服务器 URL - 完整的 WebDAV 服务器地址
     *
     * 自动迁移逻辑：如果检测到旧的 host+path 配置，自动合并为 URL
     */
    @get:Synchronized
    @set:Synchronized
    var webdavUrl: String
        get() {
            // 先尝试读取新配置
            val url = getString(Setting.WEBDAV_URL, "").trim()
            if (pref.contains(Setting.WEBDAV_URL)) return url

            // 兼容性：如果新配置为空，尝试从旧配置迁移
            val oldHost = runCatching {
                pref.getString("setting_webdav_host", null)
            }.getOrNull()

            val oldPath = runCatching {
                pref.getString("setting_webdav_path", null)
            }.getOrNull()

            if (!oldHost.isNullOrEmpty()) {
                // 自动迁移：合并 host 和 path
                val host = oldHost.trim().trim('/')
                val path = oldPath?.trim('/') ?: ""
                val migratedUrl = if (path.isNotEmpty()) "$host/$path" else host

                // 写入新配置
                putString(Setting.WEBDAV_URL, migratedUrl)

                // 清理旧配置
                pref.edit {
                    remove("setting_webdav_host")
                    remove("setting_webdav_path")
                }

                return migratedUrl
            }

            return DefaultData.WEBDAV_URL
        }
        set(value) = setDestination(Setting.WEBDAV_URL, value.trim(), Setting.WEBDAV_PASSWORD)

    /** WebDAV 用户名 */
    @set:Synchronized
    var webdavUser: String
        get() = getString(Setting.WEBDAV_USER, DefaultData.WEBDAV_USER)
        set(value) = setDestination(Setting.WEBDAV_USER, value, Setting.WEBDAV_PASSWORD)

    /** WebDAV 密码 */
    var webdavPassword: String
        get() = deviceSecret(Setting.WEBDAV_PASSWORD)
        set(value) = putDeviceSecret(Setting.WEBDAV_PASSWORD, value)

    // ===================================================================
    // 系统设置 (settings_system.xml)
    // ===================================================================

    // -------- 外观设置 --------
    /** 系统语言设置 - 应用语言（"SYSTEM" 或具体语言代码） */
    var language: String
        get() = getString(Setting.SYSTEM_LANGUAGE, DefaultData.SYSTEM_LANGUAGE)
        set(value) = putString(Setting.SYSTEM_LANGUAGE, value)

    // 主题相关（colorMode/followSystemAccent/themeColor）已迁移至 ThemeManager

    // -------- 更新设置 --------
    /** 自动检查规则更新开关 */
    var autoCheckRuleUpdate: Boolean
        get() = getBoolean(Setting.CHECK_RULE_UPDATE, DefaultData.CHECK_RULE_UPDATE)
        set(value) = putBoolean(Setting.CHECK_RULE_UPDATE, value)

    /** 仅控制用户主动向上游提交样本，独立于规则更新。 */
    var enableUpstreamRuleReport: Boolean
        get() = getBoolean(Setting.ENABLE_UPSTREAM_RULE_REPORT, DefaultData.ENABLE_UPSTREAM_RULE_REPORT)
        set(value) = putBoolean(Setting.ENABLE_UPSTREAM_RULE_REPORT, value)

    /**
     * 更新渠道 - 应用更新来源。
     *
     * 读取时自动迁移历史值：Stable/Beta/beta → stable、Canary/canary → preview。
     */
    var appChannel: String
        get() = when (val channel = getString(Setting.UPDATE_CHANNEL, DefaultData.UPDATE_CHANNEL)) {
            "Stable", "Beta", "beta" -> CHANNEL_STABLE
            "Canary", "canary" -> CHANNEL_PREVIEW
            else -> channel
        }
        set(value) = putString(Setting.UPDATE_CHANNEL, value)

    // -------- 高级功能 --------
    /** 调试模式开关 - 是否启用调试功能和日志 */
    var debugMode: Boolean
        get() = getBoolean(Setting.DEBUG_MODE, BuildConfig.DEBUG)
        set(value) {
            putBoolean(Setting.DEBUG_MODE, value)
            if (!value) App.launchIO { File(autoApp.cacheDir, "images_ocr").deleteRecursively() }
        }

    // -------- 后台与保活 --------
    /** 常驻 1px 透明保活悬浮窗开关 - 关闭可消除系统「正在其他应用上方显示」常驻提醒 */
    var keepAliveOverlay: Boolean
        get() = getBoolean(Setting.KEEP_ALIVE_OVERLAY, DefaultData.KEEP_ALIVE_OVERLAY)
        set(value) = putBoolean(Setting.KEEP_ALIVE_OVERLAY, value)

    /** 隐藏后台开关 - 在系统最近任务（多任务卡片）中隐藏本应用 */
    var hideFromRecents: Boolean
        get() = getBoolean(Setting.HIDE_FROM_RECENTS, DefaultData.HIDE_FROM_RECENTS)
        set(value) = putBoolean(Setting.HIDE_FROM_RECENTS, value)

    /** 无前台服务保活模式 - 不常驻 CoreService 前台服务，依靠通知监听、静态短信广播与进程内核心运行 */
    var noForegroundService: Boolean
        get() = getBoolean(Setting.NO_FOREGROUND_SERVICE, DefaultData.NO_FOREGROUND_SERVICE)
        set(value) = putBoolean(Setting.NO_FOREGROUND_SERVICE, value)

    // ===================================================================
    // 其他设置（不在设置页面显示，但需要保留）
    // ===================================================================

    // -------- 自动记账相关（内部使用） --------
    /** 记住的页面特征（JSON 数组）- 用于 OCR 精准触发 */
    var pageSignatures: String
        get() = getString(Setting.PAGE_SIGNATURES, "[]")
        set(value) = putString(Setting.PAGE_SIGNATURES, value)

    /** 监听应用白名单 - 允许自动记账的应用包名列表（CSV 格式存储） */
    var appWhiteList: MutableList<String>
        get() = getString(Setting.LISTENER_APP_LIST, DefaultData.APP_FILTER)
            .split(",").filter { it.isNotEmpty() }.toMutableList()
        set(value) = putString(Setting.LISTENER_APP_LIST, value.joinToString(","))

    /** 数据过滤关键字（白名单） - 匹配任一关键词才进入分析流程（每行一个关键词） */
    var dataFilter: String
        get() = getString(Setting.DATA_FILTER, DefaultData.DATA_FILTER)
            .replace(",", "\n")
        set(value) = putString(
            Setting.DATA_FILTER, value.lines()
            .map { it.trim() }.filter { it.isNotEmpty() }.joinToString(",")
        )

    /** 数据过滤关键字（黑名单） - 匹配白名单后，再排除包含这些关键词的数据（每行一个关键词） */
    var dataFilterBlacklist: String
        get() = getString(Setting.DATA_FILTER_BLACKLIST, DefaultData.DATA_FILTER_BLACKLIST)
            .replace(",", "\n")
        set(value) = putString(
            Setting.DATA_FILTER_BLACKLIST, value.lines()
            .map { it.trim() }.filter { it.isNotEmpty() }.joinToString(",")
        )

    // -------- 备份时间 --------
    /** 最后备份时间 - Unix 时间戳 */
    var lastBackupTime: Long
        get() = getLong(Setting.LAST_BACKUP_TIME, DefaultData.LAST_BACKUP_TIME)
        set(value) = putLong(Setting.LAST_BACKUP_TIME, value)

    /** 引导页进度索引 - 用户完成的引导步骤 */
    var introIndex: Int
        get() = getInt(Setting.INTRO_INDEX, DefaultData.INTRO_INDEX)
        set(value) = putInt(Setting.INTRO_INDEX, value)

    /** 本地实例 ID - 设备唯一标识符 */
    var localID: String
        get() = getString(Setting.LOCAL_ID, DefaultData.LOCAL_ID)
        set(value) = putString(Setting.LOCAL_ID, value)

    /** 访问令牌 - 用于服务端认证的 Token */
    var token: String
        get() = deviceSecret(Setting.TOKEN)
        set(value) = putDeviceSecret(Setting.TOKEN, value)

    // -------- 更新设置（其他） --------
    /** 规则版本号 - 当前使用的记账规则版本 */
    var ruleVersion: String
        get() = getString(Setting.RULE_VERSION, DefaultData.RULE_VERSION)
        set(value) = putString(Setting.RULE_VERSION, value)

    /** 规则更新时间 - 最后更新规则的时间标识 */
    var ruleUpdate: String
        get() = getString(Setting.RULE_UPDATE_TIME, DefaultData.RULE_UPDATE_TIME)
        set(value) = putString(Setting.RULE_UPDATE_TIME, value)

    // -------- 脚本设置 --------
    // -------- 其他 --------
    // ======== Canary版本警告设置 ========
    /** 上次警告的Canary版本 - 记录已经显示过警告的版本号 */
    var lastCanaryWarningVersion: String
        get() = getString("canary_warning_version", "")
        set(value) = putString("canary_warning_version", value)

    /** 首页隐私模式 - 是否隐藏首页收支金额 */
    var homePrivacyMode: Boolean
        get() = getBoolean("home_privacy_mode", false)
        set(value) = putBoolean("home_privacy_mode", value)

    var backupEncrypt: Boolean
        get() = getBoolean("backup_encrypt", false)
        set(value) = putBoolean("backup_encrypt", value)

    var backupIncludeCredentials: Boolean
        get() = getBoolean(Setting.BACKUP_INCLUDE_CREDENTIALS, false)
        set(value) = putBoolean(Setting.BACKUP_INCLUDE_CREDENTIALS, value)

    var billExportEnabled: Boolean
        get() = getBoolean("bill_export_enabled", false)
        set(value) = putBoolean("bill_export_enabled", value)

    @set:Synchronized
    var billExportUrl: String
        get() = getString("bill_export_url", "")
        set(value) = setDestination("bill_export_url", value.trim(), Setting.BILL_EXPORT_TOKEN)

    var billExportToken: String
        get() = deviceSecret(Setting.BILL_EXPORT_TOKEN)
        set(value) = putDeviceSecret(Setting.BILL_EXPORT_TOKEN, value.trim())

    /**
     * 是否已通过应用内入口打开过帮助文档（与「关于 → 官网」同一地址）。
     * 为 true 时首页不再弹出阅读文档提醒。
     */
    var helpDocumentationOpened: Boolean
        get() = getBoolean("help_documentation_opened", false)
        set(value) = putBoolean("help_documentation_opened", value)

    // -------- 更新渠道常量 --------
    /** 更新渠道：稳定版 */
    const val CHANNEL_STABLE = "stable"

    /** 更新渠道：预览版 */
    const val CHANNEL_PREVIEW = "preview"

}
