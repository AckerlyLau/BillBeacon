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

package net.ankio.auto.ui.screen.intro.ai

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.ai.AgentDraft
import net.ankio.auto.http.api.AiAPI
import net.ankio.auto.utils.PrefManager
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import net.ankio.auto.utils.AiProfiles
import net.ankio.auto.utils.safeMetadata
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.ai.AiUsageLedger
import org.ezbook.server.ai.AiUsageSnapshot
import org.ezbook.server.log.redactSensitiveFields

/** 测试结果，UI 层负责本地化文案 */
sealed class AiTestResult {
    object NoConfig : AiTestResult()
    data class Success(val response: String) : AiTestResult()
    data class Tools(val native: Boolean) : AiTestResult()
    data class Failed(val issue: AiNotice) : AiTestResult()
    /** 已连通，但回复未描述测试图片：模型不支持视觉 */
    data class VisionUnsupported(val response: String) : AiTestResult()
}

/** The editor owns a disposable draft. Only Save (or Next during onboarding) publishes it. */
class AiViewModel : ViewModel() {
    var profiles by mutableStateOf(PrefManager.aiProfiles)
        private set
    var activeId by mutableStateOf(PrefManager.activeAiProfileId)
        private set
    var agentId by mutableStateOf(PrefManager.agentAiProfileId)
        private set
    val assistantProfile: AiModelProfile?
        get() = profiles.find { it.id == agentId.ifEmpty { activeId } }
    var editing by mutableStateOf(false)
        private set
    internal var draft by mutableStateOf(current())
        private set
    private var hasOriginalKey = draft.apiKey.isNotEmpty()
    private var originalTarget: Pair<String, String>? =
        if (hasOriginalKey) draft.provider to draft.effectiveApiUri else null
    var targetChanged by mutableStateOf(false)
        private set
    val provider get() = draft.provider
    val token get() = draft.apiKey
    val apiUri get() = draft.apiUri
    val model get() = draft.model
    var models by mutableStateOf<List<String>>(emptyList())
        private set
    var fetchError by mutableStateOf<AiNotice?>(null)
        private set
    var testResult by mutableStateOf<AiTestResult?>(null)
        private set
    private enum class Request { Models, Test }
    private var pending by mutableStateOf<Request?>(null)
    val isLoading get() = pending != null
    internal val testing get() = pending == Request.Test
    private var connectionTested = false
    internal var usage by mutableStateOf<Map<AiModelProfile, AiUsageSnapshot>>(emptyMap())
        private set
    private var requestJob: Job? = null
    private var usageJob: Job? = null

    private fun current() = PrefManager.activeAiProfile()?.let { (profile, key) -> AiSavedConfig(profile, key) }
        ?: AiSavedConfig()

    fun beginNew() {
        loadDraft(AiSavedConfig())
        editing = true
    }

    fun edit(id: String) {
        val row = profiles.find { it.id == id } ?: return
        loadDraft(AiSavedConfig(row, PrefManager.aiProfileKey(id)))
        editing = true
    }

    fun cancelEdit() {
        profiles = PrefManager.aiProfiles
        activeId = PrefManager.activeAiProfileId
        agentId = PrefManager.agentAiProfileId
        loadDraft(current())
        editing = false
    }

    fun activate(id: String) {
        if (id == activeId) return
        PrefManager.activateAiProfile(id)
        cancelEdit()
    }

    fun selectAssistant(id: String) {
        PrefManager.selectAgentAiProfile(id)
        agentId = PrefManager.agentAiProfileId
    }

    fun delete(id: String) {
        PrefManager.deleteAiProfile(id)
        cancelEdit()
    }

    fun save(): Boolean {
        if (!draft.billing.valid) return false
        draft.endpointError()?.let {
            fetchError = AiNotice(it)
            return false
        }
        if (draft.model.trim().isBlank()) {
            fetchError = AiNotice(R.string.ai_model_required)
            return false
        }
        val profile = draft.profile()
        if (!profile.safeMetadata(PrefManager.aiSecrets() + token)) {
            fetchError = AiNotice(R.string.ai_metadata_contains_secret)
            return false
        }
        PrefManager.saveAiProfile(profile, token)
        if (connectionTested && PrefManager.activeAiProfileId == profile.id) PrefManager.featureAiAvailable = true
        cancelEdit()
        return true
    }

    fun finishIntro(): Boolean {
        if (draft == current()) return true
        if (draft.billing == AiBillingDraft() && listOf(token, apiUri, model, draft.name).all(String::isBlank)) return true
        return save()
    }

    internal fun refreshUsage() {
        usageJob?.cancel()
        val rows = profiles
        usageJob = viewModelScope.launch {
            usage = withContext(Dispatchers.IO) { rows.associateWith(AiUsageLedger::snapshot) }
        }
    }

    internal fun resetUsage(profile: AiModelProfile) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { AiUsageLedger.reset(profile) }
            refreshUsage()
        }
    }

    internal fun cancelRequest() {
        requestJob?.cancel()
        pending = null
    }

    private fun request(kind: Request, onFailure: (Exception) -> Unit, block: suspend () -> Unit) {
        if (isLoading) return
        pending = kind
        requestJob = viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (error: Exception) {
                if (isActive) onFailure(error)
            } finally {
                if (isActive) pending = null
            }
        }
    }

    private fun change(value: AiSavedConfig, clearModels: Boolean = true) {
        cancelRequest()
        connectionTested = false
        testResult = null
        fetchError = null
        if (clearModels) models = emptyList()
        draft = value
    }

    private fun loadDraft(value: AiSavedConfig) {
        hasOriginalKey = value.apiKey.isNotEmpty()
        originalTarget = if (hasOriginalKey) value.provider to value.effectiveApiUri else null
        targetChanged = false
        change(value)
    }

    private fun changeTarget(value: AiSavedConfig) {
        // 修改协议或地址时保留原 API 密钥，只做温和提醒，避免误删或反复重填。
        targetChanged = originalTarget?.let { (origProvider, origUri) ->
            hasOriginalKey && (origProvider != value.provider ||
                origUri.toHttpUrlOrNull() != value.effectiveApiUri.toHttpUrlOrNull())
        } == true
        change(value)
    }

    fun updateProvider(value: String) {
        if (value != provider) changeTarget(draft.copy(provider = value))
    }

    fun updateName(value: String) = change(draft.copy(name = value), clearModels = false)

    fun updateToken(value: String) {
        if (value.trim() == token) return
        hasOriginalKey = false
        targetChanged = false
        change(draft.copy(apiKey = value.trim()))
    }

    fun updateApiUri(value: String) = changeTarget(draft.copy(apiUri = value.trim()))

    fun updateModel(value: String) = change(draft.copy(model = value), clearModels = false)

    internal fun updateBilling(value: AiBillingDraft) {
        draft = draft.copy(billing = value)
    }

    fun fetchModels() {
        if (isLoading) return
        models = emptyList()
        fetchError = null
        val config = draft
        config.endpointError()?.let {
            fetchError = AiNotice(it)
            return
        }
        request(Request.Models, onFailure = { fetchError = AiNotice.from(it) }) {
            models = withContext(Dispatchers.Default) {
                AiAPI.getModels(config.provider, config.apiKey, config.effectiveApiUri)
                    .filter { it.isNotBlank() && config.redact(it) == it }.distinct()
            }
            if (models.isEmpty()) fetchError = AiNotice(R.string.ai_models_unavailable)
        }
    }

    /** 测试文本能力：纯文本对话 */
    fun testTextAi() {
        performTest(
            userPrompt = "Hello, please respond with a simple greeting to confirm the connection is working.",
            image = null
        )
    }

    /** 测试视觉能力：发送小图，验证模型是否支持视觉 */
    fun testVisionAi() {
        // 32x32 纯红色 PNG：要求模型说出颜色，回复中包含"红/red"才算支持视觉
        performTest(
            userPrompt = VISION_TEST_PROMPT,
            image = VISION_TEST_IMAGE,
            validate = ::visionReplyMatches
        )
    }

    internal fun testTools(probe: suspend (AiSavedConfig) -> Boolean) {
        test { AiTestResult.Tools(probe(it)) }
    }

    private fun performTest(userPrompt: String, image: String?, validate: ((String) -> Boolean)? = null) {
        test { config ->
            connectionTested = false
            val result = AiAPI.request(
                systemPrompt = "You are a helpful assistant. Please respond briefly.",
                userPrompt = userPrompt,
                provider = config.provider,
                apiKey = config.apiKey,
                apiUri = config.effectiveApiUri,
                model = config.model.trim(),
                image = image,
                profile = config.savedProfile(),
            )
            val response = config.redact(result.getOrThrow())
            val short = response.take(100) + if (response.length > 100) "..." else ""
            if (validate != null && !validate(response)) AiTestResult.VisionUnsupported(short)
            else AiTestResult.Success(short)
        }
    }

    /** 三项能力测试共用一份快照与可取消请求，改动连接字段或离开表单即失效。 */
    private fun test(run: suspend (AiSavedConfig) -> AiTestResult) {
        val config = draft
        config.endpointError()?.let {
            testResult = AiTestResult.Failed(AiNotice(it))
            return
        }
        if (!canTestAi(config.provider, config.model)) {
            testResult = AiTestResult.NoConfig
            return
        }
        request(Request.Test, onFailure = { testResult = AiTestResult.Failed(AiNotice.from(it)) }) {
            fetchError = null
            testResult = null
            val result = run(config)
            currentCoroutineContext().ensureActive()
            testResult = result
            if (result is AiTestResult.Success || result is AiTestResult.VisionUnsupported) {
                connectionTested = true
                if (!editing && config == current()) PrefManager.featureAiAvailable = true
            }
            refreshUsage()
        }
    }

    fun clearTestResult() {
        testResult = null
    }
}

internal data class AiSavedConfig(
    override val provider: String = AiProtocol.OPENAI_CHAT.id,
    override val apiKey: String = "",
    override val apiUri: String = "",
    override val model: String = "",
    val name: String = "",
    val id: String = "",
    val billing: AiBillingDraft = AiBillingDraft(),
) : AgentDraft {
    constructor(p: AiModelProfile, key: String) :
        this(p.protocol.id, key, p.baseUrl, p.model, p.name, p.id, AiBillingDraft(p.budget))

    override val effectiveApiUri: String
        get() = apiUri.trim().ifBlank { AiProtocol.from(provider).defaultBaseUrl }

    fun endpointError(): Int? = when (AiProfiles.endpointError(effectiveApiUri)) {
        null -> null
        AiProfiles.EndpointError.INVALID_FORMAT -> R.string.ai_endpoint_invalid_format
        AiProfiles.EndpointError.CONTAINS_SECRET -> R.string.ai_endpoint_contains_secret
    }

    val valid get() = canTestAi(provider, model) && endpointError() == null
    fun profile() = AiModelProfile(id.ifBlank { UUID.randomUUID().toString() }, name.trim().ifBlank { model.trim() },
        AiProtocol.from(provider), effectiveApiUri, model.trim(), billing.toConfig())

    /** 测试、探测只归属到同一已保存目标，计价使用已生效的价格。 */
    override fun savedProfile(): AiModelProfile? = synchronized(PrefManager) {
        if (id.isBlank()) return null
        val endpoint = effectiveApiUri.toHttpUrlOrNull() ?: return null
        PrefManager.aiProfiles.firstOrNull {
            it.id == id && it.protocol.id == provider && it.model == model.trim() &&
                it.baseUrl.toHttpUrlOrNull() == endpoint && PrefManager.aiProfileKey(id) == apiKey
        }
    }

    fun redact(text: String) = redactSensitiveFields(text, diagnostics = true,
        registered = PrefManager.aiSecrets() + apiKey)
    override fun toString(): String = "AiSavedConfig(redacted)"
}

/** 协议与模型不能为空；令牌可选（本地兼容服务无需密钥） */
internal fun canTestAi(provider: String, model: String): Boolean = provider.isNotBlank() && model.isNotBlank()

internal const val VISION_TEST_PROMPT =
    "What is the single solid color filling this image? Answer with one English color word only."
internal const val VISION_TEST_IMAGE =
    "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAIAAAD8GO2jAAAAOklEQVR4nO3RQREAQAjDwHIa8C8PHSchfPhlBZSZUNOdS+90PR5Y8AfIRMhEyETIRMhEyETIRMhEIR9ZaAFOCBpzygAAAABJRU5ErkJggg=="

/** 视觉测试回复是否正确说出了测试图片的颜色（红色） */
internal fun visionReplyMatches(reply: String): Boolean {
    val r = reply.lowercase()
    if (Regex("(can't|cannot|unable|not able|don't have).{0,40}(see|view|image)").containsMatchIn(r)) return false
    return Regex("\\bred\\b").containsMatchIn(r) || reply.contains("红")
}
