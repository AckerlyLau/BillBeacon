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

/** 单轮识账、分类、资产、退款和总结共用入口。单例本身不缓存用户配置。 */
class AiManager private constructor(private val draft: AiTarget? = null) {
    private suspend fun target() = draft ?: activeAiTarget()

    private suspend fun <T> checked(stage: String, block: suspend () -> T): T =
        runCatchingExceptCancel { block() }.getOrElse {
            val failure = AiFailure.from(it)
            ServerLog.w("AI $stage: ${failure.code}")
            throw failure
        }

    internal suspend fun models(): List<String> = checked("models") { AiHttp.listModels(target()) }

    suspend fun request(system: String, user: String, image: String = ""): Result<String> =
        runCatchingExceptCancel { complete(system, user, image, null) }

    suspend fun requestStream(system: String, user: String, image: String = "", onChunk: suspend (String) -> Unit) {
        complete(system, user, image, onChunk)
    }

    private suspend fun complete(
        system: String, user: String, image: String, onChunk: (suspend (String) -> Unit)?,
    ): String = checked(if (onChunk == null) "completion" else "stream") {
        val target = target()
        val stream = onChunk != null
        val secrets = AiRuntime.registeredSecrets() + target.key
        fun clean(value: String) = redactSensitiveFields(value, diagnostics = false, registered = secrets)
        val payload = ModelRequest(target.model, clean(system), listOf(Turn("user", clean(user))), stream, image = image)
            .encode(target.protocol)
        val reply = ModelReply(thinking = false)
        AiWire.exchange(target, payload, reply, streaming = stream).collect { delta ->
            if (delta is ModelDelta.Text) onChunk?.invoke(delta.text)
        }
        reply.body.toString().trim().ifBlank { throw AiFailure("empty") }
    }

    companion object {
        private val shared = AiManager()
        fun getInstance(): AiManager = shared

        /** 表单测试不修改配置。仅协议与地址同时未变，才可在没有指定密钥时沿用当前密钥。 */
        internal suspend fun preview(provider: String?, key: String?, uri: String?, model: String?): AiManager {
            if (provider == null && key == null && uri == null && model == null) return shared
            if (!provider.isNullOrBlank() && uri != null && key != null && model != null) {
                val draft = AiModelProfile("", "", AiProtocol.from(provider), uri.trim(), model.trim())
                return AiManager(AiTarget(draft, key.trim()))
            }
            val active = activeAiTarget()
            val protocol = provider?.takeIf { it.isNotBlank() }?.let(AiProtocol::from) ?: active.protocol
            val base = uri?.trim() ?: active.profile.baseUrl.takeIf { protocol == active.protocol }.orEmpty()
            val same = protocol == active.protocol && base.trimEnd('/') == active.profile.baseUrl.trimEnd('/')
            val credential = key?.trim() ?: active.key.takeIf { same }.orEmpty()
            val name = model?.trim() ?: active.model.takeIf { same }.orEmpty()
            return AiManager(AiTarget(AiModelProfile("", "", protocol, base, name), credential))
        }
    }
}
