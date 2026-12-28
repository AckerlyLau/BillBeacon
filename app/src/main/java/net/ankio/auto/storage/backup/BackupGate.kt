package net.ankio.auto.storage.backup

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.ankio.auto.utils.AiProfiles
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.nio.file.Files

/** One job owns its workspace through upload/restore and cleanup, including automatic backups. */
internal object BackupGate {
    private val mutex = Mutex()
    @Volatile var closed = false

    suspend fun <T> run(context: Context, action: suspend (File) -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            check(!closed)
            val dir = Files.createTempDirectory(context.cacheDir.toPath(), "backup-").toFile()
            try {
                action(dir)
            } finally {
                dir.deleteRecursively()
            }
        }
    }
}

private val backupFile = Regex("""backup_[A-Za-z0-9._-]+\(\d+\)_(\d{10,16})\.pk""")
private fun backupTime(name: String) =
    backupFile.matchEntire(name)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0 }

internal fun isBackup(name: String) = backupTime(name) != null
internal val backupOrder = compareBy<String>(::backupTime).thenBy { it }

/** Credentials have their own device-only fields. DNS and private network ranges are user choices. */
internal fun configuredHttpUrl(raw: String): okhttp3.HttpUrl? {
    val value = raw.trim()
    if (!value.startsWith("http://", true) && !value.startsWith("https://", true)) return null
    return value.toHttpUrlOrNull()?.takeIf { AiProfiles.cleanEndpoint(value) == value }
}

internal fun validWebDAVUrl(raw: String) = configuredHttpUrl(raw) != null

internal fun warnCleartext(url: okhttp3.HttpUrl): Boolean =
    !url.isHttps && url.host != "localhost" && url.host != "::1" &&
        !url.host.matches(Regex("""127(\.\d{1,3}){3}"""))
