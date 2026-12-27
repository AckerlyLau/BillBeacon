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

import net.ankio.ai.AiConfigSource
import net.ankio.ai.AiEnv
import net.ankio.ai.providers.BaseAIProvider
import org.ezbook.server.platform.CoreProcess
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.log.ServerLog
import org.ezbook.server.tools.runCatchingExceptCancel
import kotlinx.coroutines.withContext
import net.ankio.ai.AiLog
import net.ankio.ai.providers.BaseOpenAIProvider
import net.ankio.ai.providers.GeminiProvider
import net.ankio.ai.providers.MiMoProvider
import net.ankio.ai.providers.QWenProvider

/**
 * AI 管理器（核心门面）。
 *
 * Provider 注册表与在线/本地请求逻辑已拆至 [:ai](https://github.com/AnkioTomas/ai)
 * 子模块（[net.ankio.ai.AiManager]）；这里保留同名单例与旧 API，
 * 把 [SettingUtils] 的设置存储适配为 [AiConfigSource] 注入。
 */
class AiManager(private val source: AiConfigSource? = null) {
    private val delegate = net.ankio.ai.AiManager(source ?: Snapshot("", "", "", ""))

    /** 提供商会分多次读取配置。一次请求从同一个不可变快照取端点和与之匹配的凭据。 */
    private suspend fun requestManager(provider: String? = null): net.ankio.ai.AiManager {
        if (source != null) return delegate
        val name = provider ?: SettingUtils.apiProvider()
        val uri = SettingUtils.apiUri("")
        val model = SettingUtils.apiModel("")
        val key = SettingUtils.boundApiKey(name, uri)
        return net.ankio.ai.AiManager(Snapshot(name, uri, model, key))
    }

    private suspend fun <T> checked(stage: String, block: suspend () -> T): T {
        var status: Int? = null
        val capture = AiLog.capture { http, error ->
            if (http != null) status = http
            if (ServerLog.debugMode || CoreProcess.debugPackage) {
                val code = http?.let { "http_$it" } ?: error?.let { AiFailure.from(it).code } ?: "response"
                ServerLog.d("AI SDK $stage: $code")
            }
        }
        return runCatchingExceptCancel { withContext(capture) { block() } }.getOrElse {
            val failure = AiFailure.from(it, status)
            ServerLog.w("AI $stage: ${failure.message}")
            throw failure
        }
    }

    /** 获取所有可用的AI提供者名称 */
    fun getProviderNames(): List<String> = delegate.getProviderNames()

    /** 获取指定名称的AI提供者实例 */
    suspend fun getProvider(providerName: String): BaseAIProvider = requestManager(providerName).getProvider(providerName)

    suspend fun getAvailableModels(providerName: String): List<String> =
        checked("models") {
            val provider = getProvider(providerName)
            // SDK 的在线列表会将 HTTP 错误变成空列表。复用助手请求通道，静态目录仍由 SDK 提供。
            if (provider is GeminiProvider || provider is BaseOpenAIProvider &&
                provider !is QWenProvider && provider !is MiMoProvider) {
                AiHttp.listModels(provider.getApiUri(), provider.getApiKey(), provider is GeminiProvider)
            } else provider.getAvailableModels()
        }

    suspend fun getProviderInfo(providerName: String): HashMap<String, String> =
        delegate.getProviderInfo(providerName)

    /**
     * 发送请求到AI服务
     * @param image 可选，图片 Base64 或 data:image/xxx;base64,xxx，非空时以视觉模式调用
     */
    suspend fun request(
        system: String,
        user: String,
        provider: BaseAIProvider? = null,
        image: String = ""
    ): Result<String> = runCatchingExceptCancel {
        checked("completion") {
            (if (provider == null) requestManager() else delegate).request(system, user, provider, image).getOrThrow()
        }
    }

    /** 发送流式请求到当前AI服务 */
    suspend fun requestStream(
        system: String,
        user: String,
        provider: BaseAIProvider? = null,
        image: String = "",
        onChunk: (String) -> Unit
    ) {
        checked("stream") {
            (if (provider == null) requestManager() else delegate).requestStream(system, user, provider, image, onChunk)
        }
    }

    companion object {
        @Volatile
        private var instance: AiManager? = null

        /** 获取AiManager单例实例 */
        fun getInstance(): AiManager {
            return instance ?: synchronized(this) {
                instance ?: AiManager().also {
                    // 供 provider 的 User-Agent 使用
                    AiEnv.versionCode = CoreProcess.versionCode
                    instance = it
                }
            }
        }
    }
}

private class Snapshot(
    private val provider: String, private val uri: String, private val model: String, private val key: String,
) : AiConfigSource {
    override suspend fun providerName() = provider
    override suspend fun apiKey() = key
    override suspend fun apiUri(fallback: String) = uri.ifBlank { fallback }
    override suspend fun apiModel(fallback: String) = model.ifBlank { fallback }
    override suspend fun thinkingOff() = true
}
