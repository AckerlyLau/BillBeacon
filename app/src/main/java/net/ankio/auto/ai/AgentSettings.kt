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

package net.ankio.auto.ai

import net.ankio.auto.utils.PrefManager
import org.ezbook.server.agent.AgentCapabilities
import org.ezbook.server.agent.AgentLlmClient
import org.ezbook.server.agent.AgentOptions
import org.ezbook.server.agent.AgentProfileResolver
import org.ezbook.server.ai.AiModelProfile

/** 配置页临时探测所需的最小字段。客户端不依赖页面或表单类型。 */
internal interface AgentDraft {
    val provider: String
    val apiKey: String
    val apiUri: String
    val effectiveApiUri: String get() = apiUri
    val model: String
    fun savedProfile(): AiModelProfile?
}

internal object AgentSettings {
    private val cache = AgentCapabilities(
        { PrefManager.agentToolsCapabilityCache }, { PrefManager.agentToolsCapabilityCache = it },
    )

    // 聊天读已生效的配置。设置页探测使用当前表单快照，不保存通用模型草稿。
    suspend fun client(draft: AgentDraft? = null): AgentLlmClient = with(PrefManager) {
        val (options, selected) = synchronized(PrefManager) {
            val profile = if (draft == null) effectiveAgentAiProfile() else draft.savedProfile()?.let { it to draft.apiKey }
            AgentOptions(
                custom = draft != null || profile?.first?.id == agentAiProfileId,
                provider = draft?.provider.orEmpty(), uri = draft?.effectiveApiUri.orEmpty(),
                key = draft?.apiKey.orEmpty(), model = draft?.model.orEmpty(),
                temperature = agentTemperature, thinking = agentThinkingEnabled, mode = agentToolMode,
                contextLength = agentContextLength, maxOutputTokens = agentMaxOutputTokens,
                compactThreshold = agentCompactThreshold,
                extraInstructions = aiAgentExtraPrompt,
            ) to profile
        }
        // 草稿即使与已保存档案同名同址，也不能覆盖当前助手的工具能力缓存。
        AgentLlmClient(AgentProfileResolver.resolve(options, selected), if (draft == null) cache else AgentCapabilities())
    }
}
