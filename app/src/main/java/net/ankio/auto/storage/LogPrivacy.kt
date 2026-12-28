package net.ankio.auto.storage

import org.ezbook.server.log.redactSensitiveFields
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/** 日志线程无需读取偏好或打开 MMKV。只对受信的诊断保留完整异常栈。 */
internal object LogPrivacy {
    private val secrets = ConcurrentHashMap<String, String>()

    @Volatile private var profileKeys: Collection<String> = emptyList()

    fun protectProfiles(keys: Collection<String>) {
        profileKeys = keys.filter(String::isNotBlank)
    }

    fun clearForTest() {
        profileKeys = emptyList()
        secrets.clear()
    }

    fun protect(slot: String, secret: String) {
        if (secret.isBlank()) secrets.remove(slot) else secrets[slot] = secret
    }

    fun clean(text: String): String =
        redactSensitiveFields(text, diagnostics = true, registered = secrets.values + profileKeys)

    /** 会话要保留用户给出的账户、商户和备注，只遮盖凭据及其常见转义。 */
    fun sessionText(text: String): String =
        redactSensitiveFields(text, diagnostics = false, registered = secrets.values + profileKeys)

    fun trace(error: Throwable): String {
        // 遇到敏感异常时只从 Throwable 的结构化字段重建，不把正文中的换行当作栈帧。
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        return buildString {
            var current: Throwable? = error
            while (current != null && seen.add(current)) {
                if (current !== error) append("Caused by: ")
                append(current.javaClass.name)
                current.message?.let { append(": ").append(clean(it)) }
                appendLine()
                current.stackTrace.forEach { appendLine("\tat $it") }
                current = current.cause
            }
        }
    }
}
