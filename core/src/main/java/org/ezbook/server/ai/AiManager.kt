/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.ezbook.server.ai

import org.ezbook.server.log.ServerLog
import org.ezbook.server.log.redactSensitiveFields
import org.ezbook.server.tools.runCatchingExceptCancel

/** 系统自动任务使用识别模型。主动请求使用调用时选定的助手档案或测试目标。 */
class AiManager private constructor(private val foregroundTarget: AiTarget? = null) {
    private suspend fun <T> checked(
        stage: String, background: Boolean = false, block: suspend (AiTarget) -> T,
    ): T {
        var profileId = ""
        return runCatchingExceptCancel {
            val target = foregroundTarget ?: activeAiTarget()
            profileId = target.profile.id
            if (background) AiUsageLedger.checkBudget(target.profile)
            block(target)
        }.getOrElse {
            val failure = AiFailure.from(it)
            if (background && (failure.code in noticeCodes || failure.code.startsWith("http_5"))) {
                AiRuntime.notify(profileId, failure.code)
            }
            ServerLog.w("AI $stage: ${failure.code}")
            throw failure
        }
    }

    internal suspend fun models(): List<String> = checked("models") { AiHttp.listModels(it) }

    suspend fun request(system: String, user: String, image: String = ""): Result<String> =
        runCatchingExceptCancel { complete(system, user, image, null) }

    suspend fun requestStream(system: String, user: String, image: String = "", onChunk: suspend (String) -> Unit) {
        complete(system, user, image, onChunk)
    }

    private suspend fun complete(
        system: String, user: String, image: String, onChunk: (suspend (String) -> Unit)?,
    ): String = checked(
        if (onChunk == null) "completion" else "stream",
        background = foregroundTarget == null && onChunk == null,
    ) { target ->
        val stream = onChunk != null
        val secrets = AiRuntime.registeredSecrets() + target.key
        fun clean(value: String) = redactSensitiveFields(value, diagnostics = false, registered = secrets)
        // 旧识账接口还接收不带 data URL 前缀的 JPEG。
        val data = image.substringAfter("base64,").trim()
        val media = if (image.startsWith("data:image/")) image.substringBefore(';') else "data:image/jpeg"
        val images = if (data.isEmpty()) emptyList() else listOf("$media;base64,$data")
        val payload = ModelRequest(target.model, clean(system), listOf(Turn("user", clean(user), images = images)),
            stream, includeUsage = stream).encode(target.protocol)
        val reply = ModelReply(thinking = false)
        AiWire.exchange(target, payload, reply, streaming = stream).collect { delta ->
            if (delta is ModelDelta.Text) onChunk?.invoke(delta.text)
        }
        reply.body.toString().trim().ifBlank { throw AiFailure("empty") }
    }

    companion object {
        // 仅后台最终失败通知用户。临时断网走原有兜底，本地预算由账本在触线时通知一次。
        private val noticeCodes = setOf(
            "http_400", "http_401", "http_403", "http_404", "http_429",
            "quota_exceeded", "context_overflow", "configuration", "tls", "redirect",
        )
        private val shared = AiManager()
        fun getInstance(): AiManager = shared

        /** 一次主动操作使用同一份档案和密钥，重试期间不随槽位切换。 */
        suspend fun assistant(): AiManager {
            val selected = AiRuntime.assistant?.invoke()
            return AiManager(selected?.let { (profile, key) -> AiTarget(profile, key.trim()) } ?: activeAiTarget())
        }

        /** 前台调用独立于后台预算开关。未指定密钥时，禁止跨档案、协议或地址继承密钥。 */
        internal suspend fun preview(
            provider: String?, key: String?, uri: String?, model: String?, profile: AiModelProfile? = null,
        ): AiManager {
            if (provider == null && key == null && uri == null && model == null && profile == null) {
                return AiManager(activeAiTarget())
            }
            val needsDefaults = profile == null && (provider.isNullOrBlank() || uri == null || model == null)
            val active = if (key == null || needsDefaults) activeAiTarget() else null
            val source = profile ?: active?.profile
            val protocol = provider?.takeIf { it.isNotBlank() }?.let(AiProtocol::from) ?: requireNotNull(source).protocol
            val base = uri?.trim() ?: source?.takeIf { it.protocol == protocol }?.baseUrl.orEmpty()
            fun matches(target: AiModelProfile) = target.protocol == protocol && base.trimEnd('/') == target.baseUrl.trimEnd('/')
            val credential = key?.trim() ?: active?.takeIf {
                matches(it.profile) && (profile == null || profile.id == it.profile.id)
            }?.key.orEmpty()
            val name = model?.trim() ?: source?.takeIf(::matches)?.model.orEmpty()
            val saved = profile?.takeIf { matches(it) && name == it.model }
            return AiManager(AiTarget(saved ?: AiModelProfile("", "", protocol, base, name), credential))
        }
    }
}
