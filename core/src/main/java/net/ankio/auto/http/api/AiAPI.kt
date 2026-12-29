package net.ankio.auto.http.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import org.ezbook.server.ai.AiManager
import org.ezbook.server.ai.AiFailure
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.tools.runCatchingExceptCancel

object AiAPI {
    /** 旧入口仅枚举四种协议，不再返回厂商预设。 */
    fun getProviders(): List<String> = AiProtocol.entries.map { it.id }

    suspend fun getModels(provider: String, apiKey: String, apiUri: String? = null): List<String> =
        withContext(Dispatchers.IO) {
            runCatchingExceptCancel { AiManager.preview(provider, apiKey, apiUri, "").models() }
                .getOrElse { throw AiFailure.from(it) }
        }

    suspend fun request(
        systemPrompt: String,
        userPrompt: String,
        provider: String? = null,
        apiKey: String? = null,
        apiUri: String? = null,
        model: String? = null,
        image: String? = null,
        profile: AiModelProfile? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatchingExceptCancel {
            AiManager.preview(provider, apiKey, apiUri, model, profile)
                .request(systemPrompt, userPrompt, image = image.orEmpty()).getOrThrow()
        }.fold({ Result.success(it) }, { Result.failure(AiFailure.from(it)) })
    }

    fun requestStreamFlow(
        systemPrompt: String,
        userPrompt: String,
        provider: String? = null,
        apiKey: String? = null,
        apiUri: String? = null,
        model: String? = null,
    ): Flow<String> = flow {
        AiManager.preview(provider, apiKey, apiUri, model).requestStream(systemPrompt, userPrompt) { emit(it) }
    }.catch { throw AiFailure.from(it) }.flowOn(Dispatchers.IO)

    suspend fun requestStream(
        systemPrompt: String,
        userPrompt: String,
        onChunk: (String) -> Unit,
        onComplete: () -> Unit = {},
        onError: (String) -> Unit = {},
        provider: String? = null,
        apiKey: String? = null,
        apiUri: String? = null,
        model: String? = null,
    ) = withContext(Dispatchers.IO) {
        runCatchingExceptCancel {
            requestStreamFlow(systemPrompt, userPrompt, provider, apiKey, apiUri, model).collect(onChunk)
        }.fold({ onComplete() }, { onError(AiFailure.from(it).message.orEmpty()) })
    }
}
