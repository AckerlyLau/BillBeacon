/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package net.ankio.auto.storage.backup

import android.content.Context
import kotlinx.coroutines.CancellationException
import net.ankio.auto.R
import net.ankio.auto.exceptions.RestoreBackupException
import net.ankio.auto.http.RequestsUtils
import net.ankio.auto.storage.Logger
import net.ankio.auto.storage.ZipUtils
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Only fixed stage names, exception classes and numeric HTTP codes may enter diagnostics. */
internal fun Context.backupFailure(stage: Int, error: Throwable): String {
    if (error is RestoreBackupException) return error.message.orEmpty()
    val code = (error as? RequestsUtils.HttpException)?.code
    if (!BackupGate.closed) {
        Logger.w("Backup stage=${resources.getResourceEntryName(stage)} error=${error.javaClass.simpleName} http=${code ?: 0}")
    }
    val reason = when (error) {
        is ZipUtils.WrongPassword -> return getString(R.string.restore_password_error)
        is RequestsUtils.HttpException -> when (error.code) {
            401, 403 -> getString(R.string.webdav_error_auth, error.code)
            404 -> getString(R.string.webdav_error_path_not_found, error.code)
            else -> "HTTP ${error.code}"
        }
        is UnknownHostException -> getString(R.string.backup_dns_failed)
        is SSLException -> getString(R.string.backup_tls_failed)
        is SocketTimeoutException -> getString(R.string.backup_timeout)
        is ConnectException -> getString(R.string.webdav_error_connect)
        is SecurityException -> getString(R.string.backup_error_permission)
        else -> null
    }
    return listOfNotNull(getString(stage), reason).joinToString(" ")
}

internal inline fun <T> Context.backupStep(failure: Int, block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    throw RestoreBackupException(backupFailure(failure, e))
}
