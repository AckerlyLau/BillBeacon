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
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.utils.PrefStoreBackend.key
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.ai.AiUsageLedger
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.Setting
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.runtime.CoreRuntime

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

/** 单进程偏好门面。按领域委托给独立存储对象，核心直接读取同一后端，无需启动同步或后台复制。 */
object PrefManager :
    RecordingPrefDomain by RecordingPrefStore,
    YiMuPrefDomain by YiMuPrefStore,
    InteractionPrefDomain by InteractionPrefStore,
    AiPrefDomain by AiPrefStore,
    BackupAndSystemPrefDomain by BackupAndSystemPrefStore {

    internal const val LEGACY_PACKAGE_NAME = "net.ankio.auto"
    const val CHANNEL_STABLE = "stable"
    const val CHANNEL_PREVIEW = "preview"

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

    internal val yimuEndpointChangedAt get() = YiMuPrefStore.yimuEndpointChangedAt
    internal val agentContextRange get() = AiPrefStore.agentContextRange
    internal val agentThresholdRange get() = AiPrefStore.agentThresholdRange

    internal fun refundConfig(): YiMuMcpConfig? = YiMuPrefStore.refundConfig()
    internal fun saveAgentBudget(length: Int, output: Int, threshold: Int) =
        AiPrefStore.saveAgentBudget(length, output, threshold)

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
        for ((prompt, entry) in AiPrefStore.prompts) {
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
}
