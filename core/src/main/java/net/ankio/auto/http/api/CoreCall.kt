package net.ankio.auto.http.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.http.ClientLogger
import org.ezbook.server.tools.runCatchingExceptCancel

/** 统一保持门面的失败默认值，协程取消仍由调用方处理。 */
internal suspend inline fun <T> coreCall(
    fallback: T,
    crossinline block: suspend () -> T
): T = withContext(Dispatchers.IO) {
    runCatchingExceptCancel { block() }.getOrElse {
        ClientLogger.e(coreFailure(it))
        fallback
    }
}

/** SDK 和数据库异常消息可能含服务器响应或 SQL 绑定值，只记录操作、异常种类和已知状态。 */
internal fun coreFailure(error: Throwable): String {
    val frame = error.stackTrace.firstOrNull { it.className.startsWith("net.ankio.auto.http.api.") }
    val operation = frame?.let {
        val name = it.className.substringAfterLast('.').split('$')
        name.first() + "." + (name.getOrNull(1) ?: it.methodName)
    } ?: "core"
    val reason = when (error) {
        is org.ezbook.server.ai.AiFailure -> error.message
        is java.io.InterruptedIOException -> "timeout"
        is java.net.UnknownHostException -> "DNS lookup failed"
        is javax.net.ssl.SSLException -> "TLS handshake failed"
        is com.google.gson.JsonParseException -> "invalid response"
        is android.database.sqlite.SQLiteException -> "database operation failed"
        is java.io.IOException -> "I/O failed"
        is IllegalArgumentException -> "invalid argument"
        else -> "operation failed"
    }
    return "Core $operation: $reason (${error.javaClass.simpleName})"
}
