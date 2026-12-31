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

import android.content.SharedPreferences
import androidx.core.content.edit
import net.ankio.auto.App
import net.ankio.auto.BuildConfig
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.autoApp
import net.ankio.auto.service.CurrencySyncWorker
import net.ankio.auto.service.YiMuSentinelCoordinator
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.utils.PrefStoreBackend.key
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.ai.AiUsageLedger
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.BillCacheCleaner
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.YiMuMergeLevel
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.settings.AiPrompt
import java.io.File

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

/** 单进程偏好门面。核心直接读取同一存储，无需启动同步或后台复制。 */
object PrefManager {
    internal const val LEGACY_PACKAGE_NAME = "net.ankio.auto"

    private val pref get() = PrefStoreBackend.preferences

    init {
        // 批量写入的档案元数据，以及仅旧安装仍可能保存的布尔项。
        key(Setting.AI_PROFILES, "[]")
        key(Setting.AI_ACTIVE_PROFILE_ID, "")
        key(Setting.AI_AGENT_PROFILE_ID, "")
        key(Setting.CHECK_APP_UPDATE, false)
        key(Setting.IGNORE_ASSET, false)
        key(Setting.HIDE_ICON, false)
    }

    @androidx.annotation.VisibleForTesting
    internal fun useForTest(preferences: SharedPreferences?) {
        if (preferences == null || preferences !== PrefStoreBackend.prefOverride) DeviceSecretVault.clearTestSecrets()
        LogPrivacy.clearForTest()
        PrefStoreBackend.prefOverride = preferences
        if (preferences != null) {
            bindSettings()
            migrateAiProfiles()
            bindAi()
        } else {
            CoreRuntime.setSettingsProvider(null)
            CoreRuntime.setAiSecretProvider(null)
            CoreRuntime.setAiProfileProvider(null)
            CoreRuntime.setAssistantProfileProvider(null)
            AiUsageLedger.setProfiles(null)
            CoreRuntime.setApiKeyProvider { "" }
            CoreRuntime.setBoundApiKeyProvider(null)
        }
    }

    internal fun bindSettings() {
        // 旧备份可能固化了默认全文，升级时按原来的比较规则恢复为跟随默认。
        for ((prompt, entry) in prompts) {
            val raw = entry.get()
            val stored = prompt.stored(raw)
            if (raw != stored) entry.set(stored)
        }
        CoreRuntime.setSettingsProvider(PrefStoreBackend)
    }

    @Synchronized
    internal fun settingsForBackup() = PrefStoreBackend.settingsForBackup()
    fun flushForBackup() = PrefStoreBackend.flushForBackup()
    @Synchronized
    fun closeForRestore() = PrefStoreBackend.closeForRestore()

    @Synchronized
    private fun deviceSecret(key: String) = DeviceSecretVault.deviceSecret(key)
    @Synchronized
    private fun putDeviceSecret(key: String, value: String) = DeviceSecretVault.putDeviceSecret(key, value)
    internal fun testSecretKeys() = DeviceSecretVault.testSecretKeys()
    @Synchronized
    internal fun pinTransferDestinations() = DeviceSecretVault.pinTransferDestinations()
    @Synchronized
    internal fun requiresRebind(key: String) = DeviceSecretVault.requiresRebind(key)
    @Synchronized
    internal fun migrateCredentials(restored: Map<String, String>? = null) = DeviceSecretVault.migrateCredentials(restored)
    @Synchronized
    internal fun credentialsForBackup() = DeviceSecretVault.credentialsForBackup()

    internal fun bindAi() {
        AiUsageLedger.setProfiles(aiProfiles)
        CoreRuntime.setApiKeyProvider { apiKey }
        CoreRuntime.setBoundApiKeyProvider(::boundApiKey)
        CoreRuntime.setAiSecretProvider(::aiSecrets)
        CoreRuntime.setAssistantProfileProvider(::effectiveAgentAiProfile)
        CoreRuntime.setAiProfileProvider {
            synchronized(this) {
                // 明确清空的档案不再回退到旧版 API 配置。
                activeAiProfile() ?: if (pref.contains(Setting.AI_PROFILES)) {
                    AiModelProfile("", "", AiProtocol.OPENAI_CHAT, "", "") to ""
                } else null
            }
        }
    }

    @Synchronized
    internal fun boundApiKey(provider: String, uri: String) = AiProfileStore.boundApiKey(provider, uri)
    @Synchronized
    internal fun aiSecrets() = AiProfileStore.aiSecrets()
    @get:Synchronized
    val aiProfiles get() = AiProfileStore.aiProfiles
    @get:Synchronized
    val activeAiProfileId get() = AiProfileStore.activeAiProfileId
    @get:Synchronized
    val agentAiProfileId get() = AiProfileStore.agentAiProfileId
    @Synchronized
    fun aiProfileKey(id: String) = AiProfileStore.aiProfileKey(id)
    @Synchronized
    internal fun activeAiProfile() = AiProfileStore.activeAiProfile()
    @Synchronized
    fun agentAiProfile() = AiProfileStore.agentAiProfile()
    @Synchronized
    fun effectiveAgentAiProfile() = AiProfileStore.effectiveAgentAiProfile()
    @Synchronized
    fun selectAgentAiProfile(id: String) = AiProfileStore.selectAgentAiProfile(id)
    @Synchronized
    fun saveAiProfile(profile: AiModelProfile, key: String) = AiProfileStore.saveAiProfile(profile, key)
    @Synchronized
    fun activateAiProfile(id: String) = AiProfileStore.activateAiProfile(id)
    @Synchronized
    fun deleteAiProfile(id: String) = AiProfileStore.deleteAiProfile(id)
    @Synchronized
    internal fun migrateAiProfiles(restored: Map<String, String>? = null, previous: List<AiModelProfile> = emptyList()) =
        AiProfileStore.migrateAiProfiles(restored, previous)

    // ===================================================================
    // 记账设置 (settings_recording.xml)
    // ===================================================================

    private val bookAppKey = key(Setting.BOOK_APP_ID, DefaultData.BOOK_APP)
    // -------- 记账应用 --------
    /** 记账软件包名 - 目标记账应用的包名 */
    var bookApp: String
        get() = normalizeBookApp(bookAppKey.get())
        set(value) = bookAppKey.set(normalizeBookApp(value))

    // 历史备份中的本地账本使用旧 applicationId，第三方账本包名原样保留。
    private fun normalizeBookApp(pkg: String) =
        if (pkg == LEGACY_PACKAGE_NAME) BuildConfig.APPLICATION_ID else pkg

    /** 手动同步模式 - 开启后保存账单不主动调用同步 */
    var manualSync: Boolean by key(Setting.MANUAL_SYNC, DefaultData.MANUAL_SYNC)

    /** 仅在用户确认已授予后台弹出界面及关联启动权限后开启。 */
    var allowBackgroundUriLaunch: Boolean by key(Setting.ALLOW_BACKGROUND_URI_LAUNCH, false)

    /** 延迟同步阈值 - 未同步账单达到此数量时自动同步（0表示实时同步） */
    var delayedSyncThreshold: Int by key(Setting.DELAYED_SYNC_THRESHOLD, DefaultData.DELAYED_SYNC_THRESHOLD)

    // -------- 记录方式 --------
    /** 自动记录账单开关 - 全局自动记账功能总开关 */
    var autoRecordBill: Boolean by key(Setting.AUTO_RECORD_BILL, DefaultData.AUTO_RECORD_BILL)

    /** 横屏勿扰模式开关 - 横屏时是否暂停自动记账 */
    var landscapeDnd: Boolean by key(Setting.LANDSCAPE_DND, DefaultData.LANDSCAPE_DND)

    // -------- 账单识别 --------
    /** 自动去重（去重）开关 - 是否合并相似交易记录 */
    var autoGroup: Boolean by key(Setting.AUTO_GROUP, DefaultData.AUTO_GROUP)

    /** 自动去重时间阈值 - 前后时间阈值（秒），在此时间范围内的相似账单会被去重 */
    var autoGroupTimeThreshold: Int by key(Setting.AUTO_GROUP_TIME_THRESHOLD, DefaultData.AUTO_GROUP_TIME_THRESHOLD)

    /** 自动识别转账账单开关 - 将短时间内发生的收入和支出账单识别为转账账单 */
    var autoTransferRecognition: Boolean by key(Setting.AUTO_TRANSFER_RECOGNITION, DefaultData.AUTO_TRANSFER_RECOGNITION)

    /** 转账账单合并时间阈值 - 前后时间阈值（秒），在此时间范围内的收入和支出账单会被识别为转账 */
    var autoTransferTimeThreshold: Int by key(Setting.AUTO_TRANSFER_TIME_THRESHOLD, DefaultData.AUTO_TRANSFER_TIME_THRESHOLD)

    /** 使用AI识别账单 - 从原始数据中提取账单信息 */
    var aiBillRecognition: Boolean by key(Setting.AI_BILL_RECOGNITION, DefaultData.AI_BILL_RECOGNITION)

    /** 直接将图片发给大模型识别 - 需选择支持视觉的模型（如 gpt-4o、gemini-pro-vision、qwen-vl 等） */
    var aiVisionRecognition: Boolean by key(Setting.AI_VISION_RECOGNITION, DefaultData.AI_VISION_RECOGNITION)

    // -------- 账单管理 --------
    /** 显示规则名称开关 - 记账时是否显示匹配的规则名 */
    var showRuleName: Boolean by key(Setting.SHOW_RULE_NAME, DefaultData.SHOW_RULE_NAME)

    /** 手续费功能开关 - 是否启用手续费记录 */
    var featureFee: Boolean by key(Setting.SETTING_FEE, DefaultData.SETTING_FEE)

    /** 标签功能开关 - 是否启用交易标签功能 */
    var featureTag: Boolean by key(Setting.SETTING_TAG, DefaultData.SETTING_TAG)

    /** 备注格式模板 - 自动记账时的备注格式（如 "【商户名称】【商品名称】"） */
    var noteFormat: String by key(Setting.NOTE_FORMAT, DefaultData.NOTE_FORMAT)

    // -------- 账单标记 --------
    /** 不计收支标记开关 - 仅控制账单行徽章显隐 */
    var billFlagNotCount: Boolean by key(Setting.BILL_FLAG_NOT_COUNT, DefaultData.BILL_FLAG_NOT_COUNT)

    /** 不计预算标记开关 - 仅控制账单行徽章显隐 */
    var billFlagNotBudget: Boolean by key(Setting.BILL_FLAG_NOT_BUDGET, DefaultData.BILL_FLAG_NOT_BUDGET)

    // -------- 分类管理 --------
    /** 记住分类开关 - 手动选择分类时记住该选择，用于相似账单 */
    var rememberCategory: Boolean by key(Setting.AUTO_CREATE_CATEGORY, DefaultData.AUTO_CREATE_CATEGORY)

    /** 使用AI识别分类 - 自动分类账单 */
    var aiCategoryRecognition: Boolean by key(Setting.AI_CATEGORY_RECOGNITION, DefaultData.AI_CATEGORY_RECOGNITION)

    // -------- 资产管理 --------
    /** 资产管理功能开关 - 是否启用资产管理模块 */
    var featureAssetManage: Boolean by key(Setting.SETTING_ASSET_MANAGER, DefaultData.SETTING_ASSET_MANAGER)

    private val featureMultiCurrencyKey = key(Setting.SETTING_CURRENCY_MANAGER, DefaultData.SETTING_CURRENCY_MANAGER)
    /** 多币种功能开关 - 是否支持多币种记账 */
    var featureMultiCurrency: Boolean
        get() = featureMultiCurrencyKey.get()
        set(value) {
            featureMultiCurrencyKey.set(value)
            CurrencySyncWorker.configure()
        }

    /** 本位币 - 用户的基准记账币种，默认 CNY */
    var baseCurrency: String by key(Setting.SETTING_BASE_CURRENCY, DefaultData.SETTING_BASE_CURRENCY)

    /** 常用币种 - 用户选中的常用币种代码，逗号分隔 */
    var selectedCurrencies: String by key(Setting.SETTING_SELECTED_CURRENCIES, DefaultData.SETTING_SELECTED_CURRENCIES)

    /** 获取用户选中的常用币种代码集合 */
    fun getSelectedCurrencySet(): Set<String> =
        selectedCurrencies.split(",").filter { it.isNotBlank() }.toSet()

    /** 报销功能开关 - 是否启用报销记录功能 */
    var featureReimbursement: Boolean by key(Setting.SETTING_REIMBURSEMENT, DefaultData.SETTING_REIMBURSEMENT)

    /** 债务功能开关 - 是否启用借贷记录功能 */
    var featureDebt: Boolean by key(Setting.SETTING_DEBT, DefaultData.SETTING_DEBT)

    /** 记住资产映射开关 - 自动创建资产映射规则，记住本次账单选择的资产（非AI版本） */
    var autoAssetMapping: Boolean by key(Setting.AUTO_ASSET_MAPPING, DefaultData.AUTO_ASSET_MAPPING)

    /** 使用AI进行资产映射 - 将账单映射到对应资产账户 */
    var aiAssetMapping: Boolean by key(Setting.AI_ASSET_MAPPING, DefaultData.AI_ASSET_MAPPING)

    // -------- 账本配置 --------
    /** 多账本功能开关 - 是否支持多个账本管理 */
    var featureMultiBook: Boolean by key(Setting.SETTING_BOOK_MANAGER, DefaultData.SETTING_BOOK_MANAGER)

    /** 仅在同时选择一木并启用 MCP 时，使用远端账本及短期识别缓存。 */
    fun usesYiMuLedger() = AppAdapterManager.adapter().capabilities.isBidirectionalMcp

    // 助手密钥独立存放。端点和能力缓存随本地偏好备份。
    var agentUseCustomModel: Boolean by key(Setting.AGENT_USE_CUSTOM_MODEL, DefaultData.AGENT_USE_CUSTOM_MODEL)

    @set:Synchronized
    var agentApiProvider: String by key(Setting.AGENT_API_PROVIDER, DefaultData.AGENT_API_PROVIDER)

    private val agentApiUriKey = key(Setting.AGENT_API_URI, DefaultData.AGENT_API_URI)
    @set:Synchronized
    var agentApiUri: String
        get() = agentApiUriKey.get()
        set(value) = agentApiUriKey.set(AiProfiles.cleanEndpoint(value))

    var agentApiKey: String
        get() = deviceSecret(Setting.AGENT_API_KEY)
        set(value) = putDeviceSecret(Setting.AGENT_API_KEY, value)

    var agentApiModel: String by key(Setting.AGENT_API_MODEL, DefaultData.AGENT_API_MODEL)

    private fun validAgentTemperature(v: String) = v.takeIf { it.toDoubleOrNull()?.let { n -> n in 0.0..1.5 } == true } ?: DefaultData.AGENT_TEMPERATURE

    private val agentTemperatureKey = key(Setting.AGENT_TEMPERATURE, DefaultData.AGENT_TEMPERATURE)
    var agentTemperature: String
        get() = validAgentTemperature(agentTemperatureKey.get())
        set(value) = agentTemperatureKey.set(validAgentTemperature(value))

    var agentThinkingEnabled: Boolean by key(Setting.AGENT_THINKING_ENABLED, DefaultData.AGENT_THINKING_ENABLED)

    private fun validAgentToolMode(v: String) = v.takeIf { it in setOf("auto", "native", "react") } ?: DefaultData.AGENT_TOOL_MODE

    private val agentToolModeKey = key(Setting.AGENT_TOOL_MODE, DefaultData.AGENT_TOOL_MODE)
    var agentToolMode: String
        get() = validAgentToolMode(agentToolModeKey.get())
        set(value) = agentToolModeKey.set(validAgentToolMode(value))

    internal val agentContextRange = 4096..2_000_000
    internal val agentThresholdRange = 50..95

    private fun validContextLength(value: Int) = value.takeIf { it in agentContextRange } ?: DefaultData.AGENT_CONTEXT_LENGTH
    private fun validOutputLimit(value: Int) = value.takeIf { it in 0 until agentContextLength } ?: 0
    private fun validThreshold(value: Int) = value.takeIf { it in agentThresholdRange } ?: DefaultData.AGENT_COMPACT_THRESHOLD

    private val agentContextLengthKey = key(Setting.AGENT_CONTEXT_LENGTH, DefaultData.AGENT_CONTEXT_LENGTH)
    @set:Synchronized
    var agentContextLength: Int
        get() = validContextLength(agentContextLengthKey.get())
        set(value) {
            val length = validContextLength(value)
            pref.edit {
                if (agentMaxOutputTokens >= length) putInt(Setting.AGENT_MAX_OUTPUT_TOKENS, 0)
                putInt(Setting.AGENT_CONTEXT_LENGTH, length)
            }
        }

    private val agentMaxOutputTokensKey = key(Setting.AGENT_MAX_OUTPUT_TOKENS, DefaultData.AGENT_MAX_OUTPUT_TOKENS)
    @set:Synchronized
    var agentMaxOutputTokens: Int
        get() = validOutputLimit(agentMaxOutputTokensKey.get())
        set(value) = agentMaxOutputTokensKey.set(validOutputLimit(value))

    private val agentCompactThresholdKey = key(Setting.AGENT_COMPACT_THRESHOLD, DefaultData.AGENT_COMPACT_THRESHOLD)
    @set:Synchronized
    var agentCompactThreshold: Int
        get() = validThreshold(agentCompactThresholdKey.get())
        set(value) = agentCompactThresholdKey.set(validThreshold(value))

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

    var agentToolsCapabilityCache: String by key(Setting.AGENT_TOOLS_CAPABILITY_CACHE, DefaultData.AGENT_TOOLS_CAPABILITY_CACHE)

    private val localBillCacheDaysKey = key(Setting.LOCAL_BILL_CACHE_DAYS, DefaultData.LOCAL_BILL_CACHE_DAYS)
    var localBillCacheDays: Int
        get() = BillCacheCleaner.retentionDays(localBillCacheDaysKey.get())
        set(value) = localBillCacheDaysKey.set(BillCacheCleaner.retentionDays(value))

    var yimuMcpEnabled: Boolean by key(Setting.YIMU_MCP_ENABLED, false)

    private const val YIMU_ENDPOINT_CHANGED_AT = "yimu_endpoint_changed_at"

    private val yimuEndpointChangedAtKey = key(YIMU_ENDPOINT_CHANGED_AT, 0L)
    internal val yimuEndpointChangedAt get() = yimuEndpointChangedAtKey.get()

    private val yimuMcpUrlKey = key(Setting.YIMU_MCP_URL, McpHttpClient.DEFAULT_ENDPOINT)
    @set:Synchronized
    var yimuMcpUrl: String
        get() = yimuMcpUrlKey.get()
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

    var yimuMcpToken: String
        get() = deviceSecret(Setting.YIMU_MCP_TOKEN)
        set(value) = putDeviceSecret(Setting.YIMU_MCP_TOKEN, value)

    var yimuMcpLoopbackOnly: Boolean by key(Setting.YIMU_MCP_LOOPBACK_ONLY, true)

    var yimuMcpSilentWrite: Boolean by key(Setting.YIMU_MCP_SILENT_WRITE, true)

    var yimuMcpFallbackUri: Boolean by key(Setting.YIMU_MCP_FALLBACK_URI, true)

    var yimuMcpRefundCategory: String by key(Setting.YIMU_MCP_REFUND_CATEGORY, "退款")

    var yimuMcpRefundTag: String by key(Setting.YIMU_MCP_REFUND_TAG, "退款")

    var yimuSentinelNotify: Boolean by key(Setting.YIMU_SENTINEL_NOTIFY, true)

    var yimuSentinelPayNotify: Boolean by key(Setting.YIMU_SENTINEL_PAY_NOTIFY, false)

    var yimuSyncOnAppOpen: Boolean by key(Setting.YIMU_SYNC_ON_APP_OPEN, true)

    var yimuSyncWorkEnabled: Boolean by key(Setting.YIMU_SYNC_WORK_ENABLED, false)

    var yimuSyncWorkHours: Int by key(Setting.YIMU_SYNC_WORK_HOURS, 12)

    var yimuReviewMode: String by key(Setting.YIMU_REVIEW_MODE, "suggest")

    private val yimuAutoMergeLevelKey = key(Setting.YIMU_AUTO_MERGE_LEVEL, YiMuMergeLevel.STANDARD.value)
    var yimuAutoMergeLevel: String
        get() = YiMuMergeLevel.parse(yimuAutoMergeLevelKey.get()).value
        set(value) = yimuAutoMergeLevelKey.set(YiMuMergeLevel.parse(value).value)

    var yimuRefundAiEnabled: Boolean by key(Setting.YIMU_REFUND_AI_ENABLED, true)

    var yimuRefundStrategy: String by key(Setting.YIMU_REFUND_STRATEGY, "strategy_b")

    var yimuRefundDoneTag: String by key(Setting.YIMU_REFUND_DONE_TAG, "已退款")

    var yimuPartialRefundTag: String by key(Setting.YIMU_PARTIAL_REFUND_TAG, "部分退款")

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
    var defaultBook: String by key(Setting.DEFAULT_BOOK_NAME, DefaultData.DEFAULT_BOOK_NAME)

    // ===================================================================
    // 交互设置 (settings_interaction.xml)
    // ===================================================================

    // -------- 通知设置 --------
    private fun validToastStyle(value: String) =
        if (value == "overlay") value else DefaultData.TOAST_STYLE

    private val toastStyleKey = key(Setting.TOAST_STYLE, DefaultData.TOAST_STYLE)
    var toastStyle: String
        get() = validToastStyle(toastStyleKey.get())
        set(value) = toastStyleKey.set(validToastStyle(value))

    /** 提醒位置 - top/center/bottom */
    var toastPosition: String by key(Setting.TOAST_POSITION, DefaultData.TOAST_POSITION)

    /** 成功提示弹窗开关 - 记账成功后是否显示提示 */
    var showSuccessPopup: Boolean by key(Setting.SHOW_SUCCESS_POPUP, DefaultData.SHOW_SUCCESS_POPUP)

    var billResultNotification: Boolean by key(Setting.BILL_RESULT_NOTIFICATION, DefaultData.BILL_RESULT_NOTIFICATION)

    private val billResultClickActionKey = key(Setting.BILL_RESULT_CLICK_ACTION, BillResultClickAction.BOOK_APP)
    var billResultClickAction: String
        get() = BillResultClickAction.normalize(billResultClickActionKey.get())
        set(value) = billResultClickActionKey.set(BillResultClickAction.normalize(value))

    var billAttentionNotification: Boolean by key(Setting.BILL_ATTENTION_NOTIFICATION, DefaultData.BILL_ATTENTION_NOTIFICATION)

    var billLiveUpdate: Boolean by key(Setting.BILL_LIVE_UPDATE, DefaultData.BILL_LIVE_UPDATE)

    /** 重复提示弹窗开关 - 检测到重复记录时是否提示 */
    var showDuplicatedPopup: Boolean by key(Setting.SHOW_DUPLICATED_POPUP, DefaultData.SHOW_DUPLICATED_POPUP)

    // -------- OCR识别 --------
    /**
     * 双击背部传感器触发当前页 OCR（[BackTapOcrTriggerService]），
     * 仅依赖 [CoreService] 是否在运行。存储键仍为 [Setting.OCR_BACK_TAP_TRIGGER]（原「翻转触发」开关位）。
     */
    var ocrBackTapTrigger: Boolean by key(Setting.OCR_BACK_TAP_TRIGGER, DefaultData.OCR_BACK_TAP_TRIGGER)

    /** 无障碍模式下页面切换时是否自动触发OCR */
    var ocrAccessibilityAutoTrigger: Boolean by key(Setting.OCR_ACCESSIBILITY_AUTO_TRIGGER, DefaultData.OCR_ACCESSIBILITY_AUTO_TRIGGER)

    /** 是否在OCR识别期间显示动画悬浮窗 */
    var ocrShowAnimation: Boolean by key(Setting.OCR_SHOW_ANIMATION, DefaultData.OCR_SHOW_ANIMATION)

    /** 常驻后台识别：开启时无障碍持续运行；关闭时 OCR 结束后自动停止无障碍 */
    var ocrAccessibilityKeepAlive: Boolean by key(Setting.OCR_ACCESSIBILITY_KEEP_ALIVE, DefaultData.OCR_ACCESSIBILITY_KEEP_ALIVE)

    // -------- 弹窗风格 --------
    /** 圆角风格开关 - 是否使用圆角 UI 设计 */
    var uiRoundStyle: Boolean by key(Setting.USE_ROUND_STYLE, DefaultData.USE_ROUND_STYLE)

    /** 支出是否显示为红色 - true=支出红色/收入绿色，false=支出绿色/收入红色 */
    var isExpenseRed: Boolean by key(Setting.IS_EXPENSE_RED, DefaultData.IS_EXPENSE_RED)

    /** 收入是否显示向上箭头 - true=收入向上/支出向下，false=收入向下/支出向上 */
    var isIncomeUp: Boolean by key(Setting.IS_INCOME_UP, DefaultData.IS_INCOME_UP)

    // -------- 记账小面板 --------
    /** 记账小面板显示位置 - left/right/top */
    var floatGravityPosition: String by key(Setting.FLOAT_GRAVITY_POSITION, DefaultData.FLOAT_GRAVITY_POSITION)

    /** 悬浮窗超时时间 - 自动关闭时间（秒，如 "10"） */
    var floatTimeoutOff: Int by key(Setting.FLOAT_TIMEOUT_OFF, DefaultData.FLOAT_TIMEOUT_OFF)

    /** 悬浮窗超时操作 - 超时后的动作（如 "dismiss", "minimize"） */
    var floatTimeoutAction: String by key(Setting.FLOAT_TIMEOUT_ACTION, DefaultData.FLOAT_TIMEOUT_ACTION)

    /** 悬浮窗点击事件 - 单击悬浮窗的响应动作 */
    var floatClick: String by key(Setting.FLOAT_CLICK, DefaultData.FLOAT_CLICK)

    /** 悬浮窗长按事件 - 长按悬浮窗的响应动作 */
    var floatLongClick: String by key(Setting.FLOAT_LONG_CLICK, DefaultData.FLOAT_LONG_CLICK)

    // -------- 记账面板 --------
    /** 删除账单二次确认 - 删除前是否弹出确认 */
    var confirmDeleteBill: Boolean by key(Setting.CONFIRM_DELETE_BILL, DefaultData.CONFIRM_DELETE_BILL)

    // ===================================================================
    // AI助理 (settings_ai_assistant.xml)
    // ===================================================================

    // -------- AI配置 --------
    /** AI功能可用性总开关 - 控制AI功能是否可用 */
    var featureAiAvailable: Boolean by key(Setting.FEATURE_AI_AVAILABLE, DefaultData.FEATURE_AI_AVAILABLE)

    /** 旧版 Provider 名称（兼容用） */
    @set:Synchronized
    var apiProvider: String by key(Setting.API_PROVIDER, DefaultData.API_PROVIDER)

    /** 统一 API Key（与核心 SettingUtils.apiKey 对齐） */
    var apiKey: String
        get() = deviceSecret(Setting.API_KEY)
        set(value) = putDeviceSecret(Setting.API_KEY, value)

    private val apiUriKey = key(Setting.API_URI, DefaultData.API_URI)
    /** 直连 API 地址（与核心 SettingUtils.apiUri 对齐） */
    @set:Synchronized
    var apiUri: String
        get() = apiUriKey.get()
        set(value) = apiUriKey.set(AiProfiles.cleanEndpoint(value))

    /** 直连模型（与核心 SettingUtils.apiModel 对齐） */
    var apiModel: String by key(Setting.API_MODEL, DefaultData.API_MODEL)

    // -------- 提示词管理 --------
    // 只持久化规范化存储值，使用方通过 AiPrompt.effective 展开默认文本。
    private val prompts = AiPrompt.entries.associateWith { key(it.key, "") }
    private fun readPrompt(type: AiPrompt) = type.stored(prompts.getValue(type).get())
    @Synchronized
    private fun writePrompt(type: AiPrompt, text: String) = prompts.getValue(type).set(type.stored(text))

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
    var aiMonthlySummary: Boolean by key(Setting.AI_MONTHLY_SUMMARY, DefaultData.AI_MONTHLY_SUMMARY)

    /** 禁用规则参与匹配开关 - 命中禁用规则时跳过AI识别 */
    var ruleMatchIncludeDisabled: Boolean by key(Setting.RULE_MATCH_INCLUDE_DISABLED, DefaultData.RULE_MATCH_INCLUDE_DISABLED)

    // ===================================================================
    // 数据管理 (settings_data_management.xml)
    // ===================================================================

    // -------- 自动备份 --------
    /** 自动备份开关 - 是否定期自动备份数据 */
    var autoBackup: Boolean by key(Setting.AUTO_BACKUP, DefaultData.AUTO_BACKUP)

    /** 备份保留数量 - 本地和WebDAV备份都保留的文件数量 */
    var backupKeepCount: Int by key(Setting.BACKUP_KEEP_COUNT, DefaultData.BACKUP_KEEP_COUNT)

    // -------- 本地备份 --------
    /** 本地备份路径 */
    var localBackupPath: String by key(Setting.LOCAL_BACKUP_PATH, DefaultData.LOCAL_BACKUP_PATH)

    // -------- WebDAV备份 --------
    /** WebDAV 服务开关 - 是否启用 WebDAV 同步 */
    var useWebdav: Boolean by key(Setting.USE_WEBDAV, DefaultData.USE_WEBDAV)

    private val webdavUrlKey = key(Setting.WEBDAV_URL, "")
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
            val url = webdavUrlKey.get().trim()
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
                webdavUrlKey.set(migratedUrl)

                // 清理旧配置
                pref.edit {
                    remove("setting_webdav_host")
                    remove("setting_webdav_path")
                }

                return migratedUrl
            }

            return DefaultData.WEBDAV_URL
        }
        set(value) = DeviceSecretVault.setDestination(webdavUrlKey, value.trim(), Setting.WEBDAV_PASSWORD)

    private val webdavUserKey = key(Setting.WEBDAV_USER, DefaultData.WEBDAV_USER)
    /** WebDAV 用户名 */
    @set:Synchronized
    var webdavUser: String
        get() = webdavUserKey.get()
        set(value) = DeviceSecretVault.setDestination(webdavUserKey, value, Setting.WEBDAV_PASSWORD)

    /** WebDAV 密码 */
    var webdavPassword: String
        get() = deviceSecret(Setting.WEBDAV_PASSWORD)
        set(value) = putDeviceSecret(Setting.WEBDAV_PASSWORD, value)

    // ===================================================================
    // 系统设置 (settings_system.xml)
    // ===================================================================

    // -------- 外观设置 --------
    /** 系统语言设置 - 应用语言（"SYSTEM" 或具体语言代码） */
    var language: String by key(Setting.SYSTEM_LANGUAGE, DefaultData.SYSTEM_LANGUAGE)

    // 主题相关（colorMode/followSystemAccent/themeColor）已迁移至 ThemeManager

    // -------- 更新设置 --------
    /** 自动检查规则更新开关 */
    var autoCheckRuleUpdate: Boolean by key(Setting.CHECK_RULE_UPDATE, DefaultData.CHECK_RULE_UPDATE)

    /** 仅控制用户主动向上游提交样本，独立于规则更新。 */
    var enableUpstreamRuleReport: Boolean by key(Setting.ENABLE_UPSTREAM_RULE_REPORT, DefaultData.ENABLE_UPSTREAM_RULE_REPORT)

    private val appChannelKey = key(Setting.UPDATE_CHANNEL, DefaultData.UPDATE_CHANNEL)
    /**
     * 更新渠道 - 应用更新来源。
     *
     * 读取时自动迁移历史值：Stable/Beta/beta → stable、Canary/canary → preview。
     */
    var appChannel: String
        get() = when (val channel = appChannelKey.get()) {
            "Stable", "Beta", "beta" -> CHANNEL_STABLE
            "Canary", "canary" -> CHANNEL_PREVIEW
            else -> channel
        }
        set(value) = appChannelKey.set(value)

    private val debugModeKey = key(Setting.DEBUG_MODE, BuildConfig.DEBUG)
    // -------- 高级功能 --------
    /** 调试模式开关 - 是否启用调试功能和日志 */
    var debugMode: Boolean
        get() = debugModeKey.get()
        set(value) {
            debugModeKey.set(value)
            CoreRuntime.setDebugMode(value)
            if (!value) App.launchIO { File(autoApp.cacheDir, "images_ocr").deleteRecursively() }
        }

    // -------- 后台与保活 --------
    /** 常驻 1px 透明保活悬浮窗开关 - 关闭可消除系统「正在其他应用上方显示」常驻提醒 */
    var keepAliveOverlay: Boolean by key(Setting.KEEP_ALIVE_OVERLAY, DefaultData.KEEP_ALIVE_OVERLAY)

    /** 隐藏后台开关 - 在系统最近任务（多任务卡片）中隐藏本应用 */
    var hideFromRecents: Boolean by key(Setting.HIDE_FROM_RECENTS, DefaultData.HIDE_FROM_RECENTS)

    /** 无前台服务保活模式 - 不常驻 CoreService 前台服务，依靠通知监听、静态短信广播与进程内核心运行 */
    var noForegroundService: Boolean by key(Setting.NO_FOREGROUND_SERVICE, DefaultData.NO_FOREGROUND_SERVICE)

    // ===================================================================
    // 其他设置（不在设置页面显示，但需要保留）
    // ===================================================================

    // -------- 自动记账相关（内部使用） --------
    /** 记住的页面特征（JSON 数组）- 用于 OCR 精准触发 */
    var pageSignatures: String by key(Setting.PAGE_SIGNATURES, "[]")

    private val appWhiteListKey = key(Setting.LISTENER_APP_LIST, DefaultData.APP_FILTER)
    /** 监听应用白名单 - 允许自动记账的应用包名列表（CSV 格式存储） */
    var appWhiteList: MutableList<String>
        get() = appWhiteListKey.get()
            .split(",").filter { it.isNotEmpty() }.toMutableList()
        set(value) = appWhiteListKey.set(value.joinToString(","))

    private val dataFilterKey = key(Setting.DATA_FILTER, DefaultData.DATA_FILTER)
    /** 数据过滤关键字（白名单） - 匹配任一关键词才进入分析流程（每行一个关键词） */
    var dataFilter: String
        get() = dataFilterKey.get()
            .replace(",", "\n")
        set(value) = dataFilterKey.set(value.lines()
            .map { it.trim() }.filter { it.isNotEmpty() }.joinToString(",")
        )

    private val dataFilterBlacklistKey = key(Setting.DATA_FILTER_BLACKLIST, DefaultData.DATA_FILTER_BLACKLIST)
    /** 数据过滤关键字（黑名单） - 匹配白名单后，再排除包含这些关键词的数据（每行一个关键词） */
    var dataFilterBlacklist: String
        get() = dataFilterBlacklistKey.get()
            .replace(",", "\n")
        set(value) = dataFilterBlacklistKey.set(value.lines()
            .map { it.trim() }.filter { it.isNotEmpty() }.joinToString(",")
        )

    // -------- 备份时间 --------
    /** 最后备份时间 - Unix 时间戳 */
    var lastBackupTime: Long by key(Setting.LAST_BACKUP_TIME, DefaultData.LAST_BACKUP_TIME)

    /** 引导页进度索引 - 用户完成的引导步骤 */
    var introIndex: Int by key(Setting.INTRO_INDEX, DefaultData.INTRO_INDEX)

    /** 本地实例 ID - 设备唯一标识符 */
    var localID: String by key(Setting.LOCAL_ID, DefaultData.LOCAL_ID)

    /** 访问令牌 - 用于服务端认证的 Token */
    var token: String
        get() = deviceSecret(Setting.TOKEN)
        set(value) = putDeviceSecret(Setting.TOKEN, value)

    // -------- 更新设置（其他） --------
    /** 规则版本号 - 当前使用的记账规则版本 */
    var ruleVersion: String by key(Setting.RULE_VERSION, DefaultData.RULE_VERSION)

    /** 规则更新时间 - 最后更新规则的时间标识 */
    var ruleUpdate: String by key(Setting.RULE_UPDATE_TIME, DefaultData.RULE_UPDATE_TIME)

    // -------- 脚本设置 --------
    // -------- 其他 --------
    // ======== Canary版本警告设置 ========
    /** 上次警告的Canary版本 - 记录已经显示过警告的版本号 */
    var lastCanaryWarningVersion: String by key("canary_warning_version", "")

    /** 首页隐私模式 - 是否隐藏首页收支金额 */
    var homePrivacyMode: Boolean by key("home_privacy_mode", false)

    var backupEncrypt: Boolean by key("backup_encrypt", false)

    var backupIncludeCredentials: Boolean by key(Setting.BACKUP_INCLUDE_CREDENTIALS, false)

    var billExportEnabled: Boolean by key("bill_export_enabled", false)

    private val billExportUrlKey = key("bill_export_url", "")
    @set:Synchronized
    var billExportUrl: String
        get() = billExportUrlKey.get()
        set(value) = DeviceSecretVault.setDestination(billExportUrlKey, value.trim(), Setting.BILL_EXPORT_TOKEN)

    var billExportToken: String
        get() = deviceSecret(Setting.BILL_EXPORT_TOKEN)
        set(value) = putDeviceSecret(Setting.BILL_EXPORT_TOKEN, value.trim())

    /**
     * 是否已通过应用内入口打开过帮助文档（与「关于 → 官网」同一地址）。
     * 为 true 时首页不再弹出阅读文档提醒。
     */
    var helpDocumentationOpened: Boolean by key("help_documentation_opened", false)

    // -------- 更新渠道常量 --------
    /** 更新渠道：稳定版 */
    const val CHANNEL_STABLE = "stable"

    /** 更新渠道：预览版 */
    const val CHANNEL_PREVIEW = "preview"

}
