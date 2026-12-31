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
import com.google.gson.JsonObject
import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.utils.DeviceSecretVault.deviceSecret
import net.ankio.auto.utils.DeviceSecretVault.putDeviceSecret
import net.ankio.auto.utils.PrefManager.agentApiKey
import net.ankio.auto.utils.PrefManager.agentApiModel
import net.ankio.auto.utils.PrefManager.agentApiProvider
import net.ankio.auto.utils.PrefManager.agentApiUri
import net.ankio.auto.utils.PrefManager.agentUseCustomModel
import net.ankio.auto.utils.PrefManager.apiKey
import net.ankio.auto.utils.PrefManager.apiModel
import net.ankio.auto.utils.PrefManager.apiUri
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.ai.AiUsageLedger
import org.ezbook.server.constant.Setting
import java.util.UUID

/** 在 PrefManager 的同一把锁下读写档案、所选槽位和凭据。 */
internal object AiProfileStore {
    private val pref get() = PrefStoreBackend.preferences

    internal fun boundApiKey(provider: String, uri: String): String {
        if (!pref.contains(Setting.AI_PROFILES)) return apiKey
        val (profile, key) = activeAiProfile() ?: return ""
        return key.takeIf { provider == profile.protocol.id && uri == profile.baseUrl }.orEmpty()
    }

    internal fun aiSecrets(): Collection<String> = profileKeys().values + listOf(apiKey, agentApiKey)

    private fun profileKeys() = AiProfiles.keys(deviceSecret(Setting.AI_PROFILE_KEYS))

    val aiProfiles: List<AiModelProfile>
        get() = AiProfiles.decode(PrefStoreBackend.get(Setting.AI_PROFILES) ?: "[]")

    val activeAiProfileId: String
        get() = PrefStoreBackend.get(Setting.AI_ACTIVE_PROFILE_ID) ?: ""

    /** 空 ID 表示始终跟随识别模型。显式选择同一档案则固定使用它。 */
    val agentAiProfileId: String
        get() = PrefStoreBackend.get(Setting.AI_AGENT_PROFILE_ID) ?: ""

    fun aiProfileKey(id: String): String = profileKeys()[id].orEmpty()

    /** Read metadata and its key under the same monitor. */
    internal fun activeAiProfile(): Pair<AiModelProfile, String>? = profileWithKey(activeAiProfileId)

    fun agentAiProfile(): Pair<AiModelProfile, String>? = profileWithKey(agentAiProfileId)

    fun effectiveAgentAiProfile(): Pair<AiModelProfile, String>? = agentAiProfile() ?: activeAiProfile()

    private fun profileWithKey(id: String): Pair<AiModelProfile, String>? {
        if (id.isBlank()) return null
        val profile = aiProfiles.find { it.id == id } ?: return null
        return profile to aiProfileKey(id)
    }

    fun selectAgentAiProfile(id: String) {
        if (id == agentAiProfileId || (id.isNotEmpty() && aiProfiles.none { it.id == id })) return
        pref.edit { putString(Setting.AI_AGENT_PROFILE_ID, id) }
    }

    fun saveAiProfile(profile: AiModelProfile, key: String) {
        require(profile.id.isNotBlank() && profile.name.isNotBlank() && profile.model.isNotBlank())
        require(AiProfiles.validEndpoint(profile.baseUrl) && profile.safeMetadata(aiSecrets() + key))
        val profiles = aiProfiles.toMutableList()
        val index = profiles.indexOfFirst { it.id == profile.id }
        if (index < 0) profiles.add(profile) else profiles[index] = profile
        storeProfiles(profiles, activeAiProfileId.ifBlank { profile.id }, profileKeys() + (profile.id to key))
    }

    fun activateAiProfile(id: String) {
        val profiles = aiProfiles
        if (id != activeAiProfileId && profiles.any { it.id == id }) storeProfiles(profiles, id, profileKeys())
    }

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
        assistant: String = agentAiProfileId,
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
    }

    /** Legacy preferences can arrive either on upgrade or after a .pk handoff. Never borrow an
     * existing device's key for a different server imported from a credential-free archive. */
    internal fun migrateAiProfiles(restored: Map<String, String>? = null, previous: List<AiModelProfile> = emptyList()) {
        val stored = aiProfiles
        val noLegacy = apiUri.isBlank() && apiModel.isBlank() && PrefStoreBackend.get(Setting.API_PROVIDER).isNullOrBlank()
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
            storeProfiles(stored, selected, retained)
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
        val base = PrefStoreBackend.get(Setting.API_PROVIDER) ?: ""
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
            storeProfiles(profiles, active, keys, assistant)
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
}
