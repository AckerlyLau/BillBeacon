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

/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.utils

import androidx.core.content.edit
import net.ankio.auto.utils.PrefStoreBackend.key
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.Setting
import org.ezbook.server.settings.AiPrompt

/** AI 识别、助手参数、预算、提示词与功能开关偏好契约。 */
interface AiPrefDomain {
    var featureAiAvailable: Boolean
    var apiProvider: String
    var apiKey: String
    var apiUri: String
    var apiModel: String
    var agentUseCustomModel: Boolean
    var agentApiProvider: String
    var agentApiUri: String
    var agentApiKey: String
    var agentApiModel: String
    var agentTemperature: String
    var agentThinkingEnabled: Boolean
    var agentToolMode: String
    var agentContextLength: Int
    var agentMaxOutputTokens: Int
    var agentCompactThreshold: Int
    var agentToolsCapabilityCache: String
    var aiBillRecognitionPrompt: String
    var aiAssetMappingPrompt: String
    var aiCategoryRecognitionPrompt: String
    var aiSummaryPrompt: String
    var aiAgentExtraPrompt: String
    var aiMonthlySummary: Boolean
    var ruleMatchIncludeDisabled: Boolean
}

internal object AiPrefStore : AiPrefDomain {
    private val pref get() = PrefStoreBackend.preferences
    val agentContextRange = 4096..2_000_000
    val agentThresholdRange = 50..95

    override var featureAiAvailable: Boolean by key(Setting.FEATURE_AI_AVAILABLE, DefaultData.FEATURE_AI_AVAILABLE)

    private val apiProviderKey = key(Setting.API_PROVIDER, DefaultData.API_PROVIDER)
    override var apiProvider: String
        get() = apiProviderKey.get()
        set(value) = synchronized(PrefManager) { apiProviderKey.set(value) }

    override var apiKey: String
        get() = synchronized(PrefManager) { DeviceSecretVault.deviceSecret(Setting.API_KEY) }
        set(value) = synchronized(PrefManager) { DeviceSecretVault.putDeviceSecret(Setting.API_KEY, value) }

    private val apiUriKey = key(Setting.API_URI, DefaultData.API_URI)
    override var apiUri: String
        get() = apiUriKey.get()
        set(value) = synchronized(PrefManager) { apiUriKey.set(AiProfiles.cleanEndpoint(value)) }

    override var apiModel: String by key(Setting.API_MODEL, DefaultData.API_MODEL)

    override var agentUseCustomModel: Boolean by key(Setting.AGENT_USE_CUSTOM_MODEL, DefaultData.AGENT_USE_CUSTOM_MODEL)

    private val agentApiProviderKey = key(Setting.AGENT_API_PROVIDER, DefaultData.AGENT_API_PROVIDER)
    override var agentApiProvider: String
        get() = agentApiProviderKey.get()
        set(value) = synchronized(PrefManager) { agentApiProviderKey.set(value) }

    private val agentApiUriKey = key(Setting.AGENT_API_URI, DefaultData.AGENT_API_URI)
    override var agentApiUri: String
        get() = agentApiUriKey.get()
        set(value) = synchronized(PrefManager) { agentApiUriKey.set(AiProfiles.cleanEndpoint(value)) }

    override var agentApiKey: String
        get() = synchronized(PrefManager) { DeviceSecretVault.deviceSecret(Setting.AGENT_API_KEY) }
        set(value) = synchronized(PrefManager) { DeviceSecretVault.putDeviceSecret(Setting.AGENT_API_KEY, value) }

    override var agentApiModel: String by key(Setting.AGENT_API_MODEL, DefaultData.AGENT_API_MODEL)

    private fun validAgentTemperature(v: String) =
        v.takeIf { it.toDoubleOrNull()?.let { n -> n in 0.0..1.5 } == true } ?: DefaultData.AGENT_TEMPERATURE

    private val agentTemperatureKey = key(Setting.AGENT_TEMPERATURE, DefaultData.AGENT_TEMPERATURE)
    override var agentTemperature: String
        get() = validAgentTemperature(agentTemperatureKey.get())
        set(value) = agentTemperatureKey.set(validAgentTemperature(value))

    override var agentThinkingEnabled: Boolean by key(Setting.AGENT_THINKING_ENABLED, DefaultData.AGENT_THINKING_ENABLED)

    private fun validAgentToolMode(v: String) =
        v.takeIf { it in setOf("auto", "native", "react") } ?: DefaultData.AGENT_TOOL_MODE

    private val agentToolModeKey = key(Setting.AGENT_TOOL_MODE, DefaultData.AGENT_TOOL_MODE)
    override var agentToolMode: String
        get() = validAgentToolMode(agentToolModeKey.get())
        set(value) = agentToolModeKey.set(validAgentToolMode(value))

    private fun validContextLength(value: Int) = value.takeIf { it in agentContextRange } ?: DefaultData.AGENT_CONTEXT_LENGTH
    private fun validOutputLimit(value: Int) = value.takeIf { it in 0 until agentContextLength } ?: 0
    private fun validThreshold(value: Int) = value.takeIf { it in agentThresholdRange } ?: DefaultData.AGENT_COMPACT_THRESHOLD

    private val agentContextLengthKey = key(Setting.AGENT_CONTEXT_LENGTH, DefaultData.AGENT_CONTEXT_LENGTH)
    override var agentContextLength: Int
        get() = validContextLength(agentContextLengthKey.get())
        set(value) = synchronized(PrefManager) {
            val length = validContextLength(value)
            pref.edit {
                if (agentMaxOutputTokens >= length) putInt(Setting.AGENT_MAX_OUTPUT_TOKENS, 0)
                putInt(Setting.AGENT_CONTEXT_LENGTH, length)
            }
        }

    private val agentMaxOutputTokensKey = key(Setting.AGENT_MAX_OUTPUT_TOKENS, DefaultData.AGENT_MAX_OUTPUT_TOKENS)
    override var agentMaxOutputTokens: Int
        get() = validOutputLimit(agentMaxOutputTokensKey.get())
        set(value) = synchronized(PrefManager) { agentMaxOutputTokensKey.set(validOutputLimit(value)) }

    private val agentCompactThresholdKey = key(Setting.AGENT_COMPACT_THRESHOLD, DefaultData.AGENT_COMPACT_THRESHOLD)
    override var agentCompactThreshold: Int
        get() = validThreshold(agentCompactThresholdKey.get())
        set(value) = synchronized(PrefManager) { agentCompactThresholdKey.set(validThreshold(value)) }

    /** 与 AgentSettings 读取快照使用同一把锁，避免读到两次编辑拼接的预算。 */
    fun saveAgentBudget(length: Int, output: Int, threshold: Int) = synchronized(PrefManager) {
        require(length in agentContextRange && output in 0 until length && threshold in agentThresholdRange)
        pref.edit {
            putInt(Setting.AGENT_CONTEXT_LENGTH, length)
            putInt(Setting.AGENT_MAX_OUTPUT_TOKENS, output)
            putInt(Setting.AGENT_COMPACT_THRESHOLD, threshold)
        }
    }

    override var agentToolsCapabilityCache: String by key(Setting.AGENT_TOOLS_CAPABILITY_CACHE, DefaultData.AGENT_TOOLS_CAPABILITY_CACHE)

    // 只持久化规范化存储值，使用方通过 AiPrompt.effective 展开默认文本。
    val prompts = AiPrompt.entries.associateWith { key(it.key, "") }
    private fun readPrompt(type: AiPrompt) = type.stored(prompts.getValue(type).get())
    private fun writePrompt(type: AiPrompt, text: String) = synchronized(PrefManager) {
        prompts.getValue(type).set(type.stored(text))
    }

    override var aiBillRecognitionPrompt: String
        get() = readPrompt(AiPrompt.BILL)
        set(value) = writePrompt(AiPrompt.BILL, value)

    override var aiAssetMappingPrompt: String
        get() = readPrompt(AiPrompt.ASSET)
        set(value) = writePrompt(AiPrompt.ASSET, value)

    override var aiCategoryRecognitionPrompt: String
        get() = readPrompt(AiPrompt.CATEGORY)
        set(value) = writePrompt(AiPrompt.CATEGORY, value)

    override var aiSummaryPrompt: String
        get() = readPrompt(AiPrompt.SUMMARY)
        set(value) = writePrompt(AiPrompt.SUMMARY, value)

    override var aiAgentExtraPrompt: String
        get() = readPrompt(AiPrompt.AGENT)
        set(value) = writePrompt(AiPrompt.AGENT, value)

    override var aiMonthlySummary: Boolean by key(Setting.AI_MONTHLY_SUMMARY, DefaultData.AI_MONTHLY_SUMMARY)
    override var ruleMatchIncludeDisabled: Boolean by key(Setting.RULE_MATCH_INCLUDE_DISABLED, DefaultData.RULE_MATCH_INCLUDE_DISABLED)
}
