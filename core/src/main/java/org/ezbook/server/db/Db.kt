/*
 * Copyright (C) 2023 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * You may not use this file except in compliance with the License.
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

package org.ezbook.server.db

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.AtomicFile
import androidx.room.Room.databaseBuilder
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ezbook.server.constant.Setting
import org.ezbook.server.preferences.SettingsProvider
import java.io.File
import java.io.IOException

object Db {
    private const val DATABASE_NAME = "autoAccount.db"
    private const val STAGING_NAME = "db_backup.db"
    private const val SNAPSHOT_NAME = "db_export.db"
    private const val ROLLBACK_NAME = "$DATABASE_NAME.backup"
    private val dbMutex = Mutex()

    @Volatile private lateinit var db: AppDatabase

    private fun build(context: Context, name: String = DATABASE_NAME): AppDatabase =
        databaseBuilder(context, AppDatabase::class.java, name)
            .apply {
                // 老版本的破坏性重建只适用于原有安装，不能把不可迁移的备份恢复为空库。
                if (name == DATABASE_NAME) fallbackToDestructiveMigrationFrom(false, 1)
            }
            .addMigrations(MIGRATION_2_3)
            .addMigrations(MIGRATION_3_4) // 注册迁移
            .addMigrations(MIGRATION_4_5)
            .addMigrations(MIGRATION_5_6)
            .addMigrations(MIGRATION_6_7)
            .addMigrations(MIGRATION_7_8)
            .addMigrations(MIGRATION_8_9)
            .addMigrations(MIGRATION_9_10)
            .addMigrations(MIGRATION_10_11)
            .addMigrations(MIGRATION_11_12)
            .addMigrations(MIGRATION_12_13)
            .addMigrations(MIGRATION_13_14)
            .addMigrations(MIGRATION_14_15)
            .addMigrations(MIGRATION_15_16)
            .addMigrations(MIGRATION_16_17)
            .addMigrations(MIGRATION_17_18)
            .addMigrations(MIGRATION_18_19)
            .addMigrations(MIGRATION_19_20)
            .addMigrations(MIGRATION_20_21)
            .addMigrations(MIGRATION_21_22)
            .addMigrations(MIGRATION_22_23)
            .addMigrations(MIGRATION_23_24)
            .addMigrations(MIGRATION_24_25)
            .addMigrations(MIGRATION_25_26)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    if (SettingsProvider.current != null) {
                        db.execSQL(REMOVE_OLD_PREFERENCES, Setting.coreStateKeys.toTypedArray())
                        return
                    }
                    val keys = Setting.credentialKeys + unsafeAiMirrors(db.query(AI_MIRRORS, aiFields))
                    db.execSQL("DELETE FROM SettingModel WHERE `key` IN (${keys.joinToString { "?" }})", keys.toTypedArray())
                }
            })
            .build()

    @Synchronized
    fun initIfNeeded(context: Context) {
        // Room 延迟打开，isOpen == false 不代表未初始化，尤其不能覆盖注入的内存库。
        if (!::db.isInitialized) init(context)
    }

    @Synchronized
    fun init(context: Context) {
        recoverInterruptedReplace(context)
        db = build(context)
    }

    class RecoveryRequired(cause: Exception) : IOException("Interrupted database restore", cause)

    /** replace 已完成 checkpoint，改名间隙退出时旧库应是独立完整文件。先核对再让 Room 打开。 */
    private fun recoverInterruptedReplace(context: Context) {
        val current = context.getDatabasePath(DATABASE_NAME)
        val backup = context.getDatabasePath(ROLLBACK_NAME)
        if (current.exists() || !backup.exists()) return
        try {
            check(backup.isFile && backup.length() > 0)
            // 两次改名之间不应存在未合并的日志。无法确认来源时不得重放或删除。
            for (file in listOf(current, backup)) {
                check(listOf("-wal", "-journal").none { File(file.path + it).length() > 0 })
            }
            // 覆盖 SQLite 默认的损坏处理器，禁止检查失败时删除唯一的回滚文件。
            SQLiteDatabase.openDatabase(backup.path, null, SQLiteDatabase.OPEN_READONLY) {
                throw IOException("Damaged rollback database")
            }.use { old ->
                check(old.version in 2..26)
                old.rawQuery("PRAGMA quick_check(1)", null).use {
                    check(it.moveToFirst() && it.getString(0) == "ok")
                }
                old.rawQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='table' " +
                    "AND name IN ('BillInfoModel', 'SettingModel')", null).use {
                    check(it.moveToFirst() && it.getInt(0) == 2)
                }
            }
            check(backup.renameTo(current))
        } catch (e: Exception) {
            throw RecoveryRequired(e)
        }
    }

    @Synchronized
    @androidx.annotation.VisibleForTesting
    fun useForTest(database: AppDatabase) {
        db = database
    }

    internal fun currentOrNull(): AppDatabase? = if (::db.isInitialized) db else null

    fun get(): AppDatabase = checkNotNull(currentOrNull()) { "CoreRuntime.init must run first" }

    fun isAvailable(): Boolean = ::db.isInitialized && db.isOpen

    suspend fun cleanupResidualBackups(context: Context) = dbMutex.withLock {
        cleanup(context)
    }

    private fun cleanup(context: Context) {
        // 只清理由本模块保留的确切路径。filesDir 下任何命名的文件都可能是用户的备份。
        context.deleteDatabase(SNAPSHOT_NAME)
        context.deleteDatabase(STAGING_NAME)
    }

    private fun requireExternalFile(context: Context, file: File) {
        val path = file.canonicalFile
        for (name in listOf(DATABASE_NAME, ROLLBACK_NAME, STAGING_NAME, SNAPSHOT_NAME)) {
            val reserved = context.getDatabasePath(name).canonicalFile
            require(path != reserved && !path.path.startsWith("${reserved.path}-")) {
                "Reserved database path"
            }
        }
    }

    // 旧版用户偏好只是一份可能过期的副本。不可将其写回宿主，尤其是刚恢复的备份。
    private val REMOVE_OLD_PREFERENCES =
        "DELETE FROM SettingModel WHERE `key` NOT IN (${Setting.coreStateKeys.joinToString { "?" }}) " +
            "AND `key` NOT GLOB '${Setting.RATE_PREFIX}*'"

    // Older gateways could store authentication in the URL itself. Drop unsafe mirrors on
    // both sides of a restore, including the detached database before it goes into an archive.
    private const val AI_MIRRORS = "SELECT `key`, value FROM SettingModel WHERE `key` IN (?, ?, ?)"
    private val aiFields = arrayOf(Setting.API_URI, Setting.AGENT_API_URI, Setting.AI_PROFILES)

    private fun unsafeAiMirrors(cursor: Cursor) = cursor.use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val value = rows.getString(1) ?: continue
                if (org.ezbook.server.log.redactSensitiveFields(value, diagnostics = false) != value) {
                    add(rows.getString(0))
                }
            }
        }
    }

    private fun compact(file: File) {
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { copy ->
            check(copy.version > 0 && copy.isDatabaseIntegrityOk) { "Invalid database" }
            copy.execSQL("DELETE FROM LogModel")
            // Only the detached snapshot is compacted. Never export or import device credentials.
            if (SettingsProvider.current != null) {
                copy.execSQL(REMOVE_OLD_PREFERENCES, Setting.coreStateKeys.toTypedArray())
            } else {
                val keys = (Setting.credentialKeys + unsafeAiMirrors(copy.rawQuery(AI_MIRRORS, aiFields))).toTypedArray()
                copy.delete("SettingModel", "`key` IN (${keys.joinToString { "?" }})", keys)
            }
            copy.execSQL("VACUUM")
        }
    }

    /** 只在快照上清日志。导出失败时不覆盖调用方已有的备份。 */
    suspend fun export(context: Context, target: File) = dbMutex.withLock {
        requireExternalFile(context, target)
        cleanup(context)
        val snapshot = context.getDatabasePath(SNAPSHOT_NAME)
        try {
            db.openHelper.writableDatabase.execSQL("VACUUM INTO ?", arrayOf(snapshot.path))
            compact(snapshot)
            target.parentFile?.mkdirs()
            val destination = AtomicFile(target)
            val output = destination.startWrite()
            try {
                snapshot.inputStream().use { it.copyTo(output) }
                destination.finishWrite(output)
            } catch (error: Throwable) {
                destination.failWrite(output)
                throw error
            }
        } finally {
            SQLiteDatabase.deleteDatabase(snapshot)
        }
        Unit
    }

    /** 始终先处理独立副本。新库经 Room 实际打开、校验及迁移后才丢弃原库。 */
    suspend fun import(context: Context, file: File, installPreferences: () -> Unit = {}) =
        withContext(Dispatchers.IO) {
            dbMutex.withLock { install(context, file, installPreferences) }
        }

    private fun install(context: Context, file: File, installPreferences: () -> Unit) {
        if (!file.isFile || file.length() == 0L) throw IOException("Missing or empty database")
        val current = context.getDatabasePath(DATABASE_NAME)
        val stage = context.getDatabasePath(STAGING_NAME)
        requireExternalFile(context, file)
        cleanup(context)
        try {
            file.copyTo(stage, overwrite = true)
            compact(stage)
            validateStaging(context)
            replace(context, current, stage, installPreferences)
        } finally {
            context.deleteDatabase(STAGING_NAME)
        }
    }

    /**
     * 第一次打开保留 Room 身份检查与迁移。身份哈希可能在删表或删列后仍然有效，
     * 因此只在暂存副本中移除身份表，重新打开时由 Room 生成的校验器逐表检查
     * 列、主键、外键和索引并重建身份表。两个步骤都通过之前不关闭当前数据库。
     */
    private fun validateStaging(context: Context) {
        fun openStagedCopy(resetIdentity: Boolean) {
            val staging = build(context, STAGING_NAME)
            try {
                val connection = staging.openHelper.writableDatabase
                if (resetIdentity) connection.execSQL("DROP TABLE IF EXISTS room_master_table")
                else checkpoint(connection)
            } finally {
                staging.close()
            }
        }
        openStagedCopy(resetIdentity = true)
        openStagedCopy(resetIdentity = false)
    }

    private fun checkpoint(connection: SupportSQLiteDatabase) {
        connection.query("PRAGMA wal_checkpoint(TRUNCATE)").use { result ->
            check(result.moveToFirst() && result.getInt(0) == 0) { "Database checkpoint busy" }
        }
    }

    private fun clearSidecars(database: File) {
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            val file = File(database.path + suffix)
            if (file.exists() && !file.delete()) throw IOException("Cannot remove database $suffix")
        }
    }

    private fun replace(context: Context, current: File, stage: File, installPreferences: () -> Unit) {
        val backup = context.getDatabasePath(ROLLBACK_NAME)
        // 仍有读者使 WAL 无法回写时停止替换，保留现库和日志完整可用。
        if (current.exists()) checkpoint(db.openHelper.writableDatabase)
        db.close()
        var moved = false
        var installed = false
        try {
            clearSidecars(current)
            clearSidecars(stage)
            if (current.exists()) {
                check(current.renameTo(backup)) { "Cannot preserve current database" }
                moved = true
            }
            check(stage.renameTo(current)) { "Cannot install database" }
            installed = true
            val replacement = build(context)
            try {
                replacement.openHelper.writableDatabase
                // 两个存储都安装成功后才发布句柄，偏好失败仍能恢复完整的旧库。
                installPreferences()
                db = replacement
            } catch (error: Throwable) {
                replacement.close()
                throw error
            }
        } catch (error: Throwable) {
            if (installed) {
                context.deleteDatabase(DATABASE_NAME)
                clearSidecars(current)
            }
            if (moved) check(backup.renameTo(current)) { "Cannot restore original database" }
            init(context)
            throw error
        }
        if (moved) try {
            backup.delete()
        } catch (_: SecurityException) {
            // The replacement is already committed. Stale rollback files are retried on the next restore.
        }
    }

    suspend fun clear(context: Context) = dbMutex.withLock {
        // 主动清空不能在下次启动时意外恢复一份早已完成替换的旧库。
        val rollback = context.getDatabasePath(ROLLBACK_NAME)
        if (rollback.exists()) check(context.deleteDatabase(ROLLBACK_NAME))
        db.close()
        try {
            context.deleteDatabase(DATABASE_NAME)
        } finally {
            init(context)
        }
        Unit
    }
}
