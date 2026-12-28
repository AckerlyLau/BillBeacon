/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package net.ankio.auto.storage.backup

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonParser
import net.ankio.auto.R
import net.ankio.auto.storage.Logger
import net.ankio.auto.utils.AiProfiles
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.constant.Setting
import java.io.File

/** The newly installed settings must be opened by the next process, never by a closed MMKV. */
internal class RestoreHandoff(context: Context) {
    private val pending = context.noBackupFilesDir.resolve("restore-pending.json")
    private val rolledBack = context.noBackupFilesDir.resolve("restore-rolled-back")

    companion object {
        const val CREDENTIALS = "device_credentials.json"

        private fun read(file: File): Map<String, String> {
            val json = JsonParser.parseString(file.readText()).asJsonObject
            return buildMap {
                for (key in Setting.credentialKeys) {
                    val item = json.get(key) ?: continue
                    require(item.isJsonPrimitive && item.asJsonPrimitive.isString)
                    if (item.asString.isNotEmpty()) put(key, item.asString)
                }
            }
        }
    }

    // An empty map prevents legacy settings.xml or MMKV secrets from being migrated as device keys.
    fun prepare(workspace: File, credentials: File?): File {
        val values = credentials?.let(::read).orEmpty()
        PrefManager.pinTransferDestinations()
        // Comparing the former server prevents a plain archive from redirecting an existing
        // device key, even if it reuses a profile ID. This snapshot never enters the archive.
        val before = PrefManager.aiProfiles.ifEmpty {
            listOf(AiModelProfile("legacy", "", AiProtocol.from(PrefManager.apiProvider), PrefManager.apiUri, ""))
        }
        return workspace.resolve("handoff.json").apply {
            writeText(Gson().toJson(values + ("previous" to AiProfiles.encode(before))))
        }
    }

    fun install(file: File) {
        check(file.renameTo(pending))
    }

    fun rollback() {
        pending.delete()
        if (BackupGate.closed) rolledBack.createNewFile()
    }

    /** Called before any consumers of the credentials start. Returns a one-shot notice, if needed. */
    fun onStartup(): Int? {
        if (!pending.isFile) {
            PrefManager.migrateCredentials()
            PrefManager.migrateAiProfiles()
            return if (rolledBack.delete()) R.string.restore_rolled_back else null
        }
        try {
            val restored = read(pending)
            val before = JsonParser.parseString(pending.readText()).asJsonObject["previous"]?.asString ?: "[]"
            PrefManager.migrateCredentials(restored)
            PrefManager.migrateAiProfiles(restored, AiProfiles.decode(before))
            if (PrefManager.requiresRebind(Setting.WEBDAV_PASSWORD) ||
                PrefManager.requiresRebind(Setting.BILL_EXPORT_TOKEN)) return R.string.restore_destination_changed
        } catch (e: Exception) {
            Logger.w("Restore credentials failed: ${e.javaClass.simpleName}")
            return R.string.restore_credentials_failed
        } finally {
            pending.delete()
        }
        return null
    }
}
