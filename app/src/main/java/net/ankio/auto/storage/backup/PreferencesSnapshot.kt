/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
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

package net.ankio.auto.storage.backup

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.ezbook.server.constant.Setting
import net.ankio.auto.utils.AiProfiles
import org.w3c.dom.Element

/**
 * 备份包中用户配置（shared_prefs 与 MMKV）的读写，纯文件操作，不依赖 Context，便于单元测试。
 *
 * 备份包结构：
 * - 旧版（MMKV）：data_dir/files/mmkv/... + data_dir/shared_prefs/...
 * - 当前版本（XML 快照）：data_dir/shared_prefs/...
 * - 旧版：根目录 settings.xml
 */
object PreferencesSnapshot {

    const val SNAPSHOT_PREFS_PATH = "data_dir/shared_prefs"
    const val SNAPSHOT_MMKV_PATH = "data_dir/files/mmkv"
    const val LEGACY_SETTINGS_FILE = "settings.xml"

    enum class RestoreResult { Snapshot, Legacy, Nothing }

    /** 只打包活跃设置和独立的 XML 偏好，不复制 MMKV 空闲页、旧 settings.xml 或 .bak。 */
    fun backup(dataDir: File, backupDir: File, settings: Map<String, Any>) {
        val snapshot = backupDir.resolve(SNAPSHOT_PREFS_PATH)
        check(snapshot.mkdirs())
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val writer = TransformerFactory.newInstance().newTransformer()
        val document = builder.newDocument()
        val root = document.createElement("map")
        document.appendChild(root)
        for ((key, raw) in settings) {
            if (key in Setting.credentialKeys) continue
            val value = if (raw is String) sanitize(key, raw) else raw
            val tag = when (value) {
                is String -> "string"
                is Int -> "int"
                is Long -> "long"
                is Boolean -> "boolean"
                else -> error("Unsupported preference type")
            }
            val node = document.createElement(tag)
            node.setAttribute("name", key)
            if (value is String) node.textContent = value else node.setAttribute("value", value.toString())
            root.appendChild(node)
        }
        writer.transform(DOMSource(document), StreamResult(snapshot.resolve(LEGACY_SETTINGS_FILE)))

        for (file in dataDir.resolve("shared_prefs").listFiles().orEmpty()) {
            if (!file.isFile || file.extension != "xml" || file.name == LEGACY_SETTINGS_FILE) continue
            val target = snapshot.resolve(file.name)
            val prefs = builder.parse(file)
            val map = prefs.documentElement
            var removed = false
            for (i in map.childNodes.length - 1 downTo 0) {
                val child = map.childNodes.item(i) as? Element ?: continue
                val key = child.getAttribute("name")
                if (key in Setting.credentialKeys) {
                    map.removeChild(child)
                    removed = true
                } else if (child.tagName == "string") {
                    val safe = sanitize(key, child.textContent)
                    if (safe != child.textContent) {
                        child.textContent = safe
                        removed = true
                    }
                }
            }
            if (removed) writer.transform(DOMSource(prefs), StreamResult(target)) else file.copyTo(target)
        }
    }

    /**
     * 从备份包恢复配置到 [dataDir]：
     * - 含 MMKV 快照：恢复 files/mmkv 与 shared_prefs（清理残留 .bak，不删除其它运行时文件）
     * - 仅含 shared_prefs 或旧版 settings.xml：恢复 XML 并清空现有 files/mmkv，
     *   让重启后的 PrefManager 重新执行一次性 XML → MMKV 迁移，避免因已有迁移标记导致静默丢配置。
     */
    internal fun stage(backupDir: File, dataDir: File, workspace: File): Replacement {
        val prefs = backupDir.resolve(SNAPSHOT_PREFS_PATH)
        val kv = backupDir.resolve(SNAPSHOT_MMKV_PATH)
        val legacy = backupDir.resolve(LEGACY_SETTINGS_FILE)
        require(!prefs.exists() || prefs.isDirectory)
        require(!kv.exists() || kv.isDirectory)
        require(!legacy.exists() || legacy.isFile)
        val result = when {
            prefs.isDirectory || kv.isDirectory -> RestoreResult.Snapshot
            legacy.isFile -> RestoreResult.Legacy
            else -> RestoreResult.Nothing
        }
        val moves = mutableListOf<Pair<File, File>>()
        fun target(path: String): File {
            val live = dataDir.resolve(path)
            val parent = requireNotNull(live.parentFile)
            check((parent.isDirectory || parent.mkdirs()) && parent.canWrite())
            check(!live.exists() || live.isDirectory && live.canRead() && live.canWrite())
            check(!java.nio.file.Files.isSymbolicLink(live.toPath()))
            val candidate = workspace.resolve("new-${live.name}")
            moves += live to candidate
            return candidate
        }
        if (prefs.isDirectory || result == RestoreResult.Legacy) {
            val candidate = target("shared_prefs")
            val current = dataDir.resolve("shared_prefs")
            if (current.exists()) current.copyRecursively(candidate) else check(candidate.mkdir())
            if (result == RestoreResult.Legacy) legacy.copyTo(candidate.resolve(legacy.name), true)
            else prefs.copyRecursively(candidate, overwrite = true)
            deleteBackupXmlFiles(candidate)
        }
        if (result != RestoreResult.Nothing) {
            val candidate = target("files/mmkv")
            if (kv.isDirectory) kv.copyRecursively(candidate)
        }
        return Replacement(result, moves)
    }

    internal class Replacement(
        val result: RestoreResult,
        private val moves: List<Pair<File, File>>,
    ) {
        private val installed = mutableListOf<Pair<File, File>>()

        fun install() {
            try {
                for ((live, next) in moves) {
                    val old = next.resolveSibling("old-${live.name}")
                    if (live.exists()) check(live.renameTo(old))
                    installed += live to old
                    if (next.exists()) check(next.renameTo(live))
                }
            } catch (e: Throwable) {
                rollback()
                throw e
            }
        }

        fun rollback() {
            for ((live, old) in installed.asReversed()) {
                if (live.exists()) check(live.deleteRecursively())
                if (old.exists()) check(old.renameTo(live))
            }
            installed.clear()
        }
    }

    fun restore(backupDir: File, dataDir: File): RestoreResult {
        val workspace = java.nio.file.Files.createTempDirectory(dataDir.toPath(), "prefs-").toFile()
        try {
            val replacement = stage(backupDir, dataDir, workspace)
            replacement.install()
            if (replacement.result == RestoreResult.Legacy) backupDir.resolve(LEGACY_SETTINGS_FILE).delete()
            return replacement.result
        } finally {
            workspace.deleteRecursively()
        }
    }

    private fun sanitize(key: String, value: String) = when (key) {
        Setting.API_URI, Setting.AGENT_API_URI, Setting.WEBDAV_URL, "setting_webdav_host", "bill_export_url" ->
            AiProfiles.cleanEndpoint(value)
        Setting.AI_PROFILES -> AiProfiles.encode(AiProfiles.decode(value))
        else -> value
    }

    private fun deleteBackupXmlFiles(prefsDir: File) {
        prefsDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".xml.bak")) {
                check(file.delete())
            }
        }
    }

}
