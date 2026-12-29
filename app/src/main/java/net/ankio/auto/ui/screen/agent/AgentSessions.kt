/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.autoApp
import net.ankio.auto.storage.LogPrivacy
import org.json.JSONArray
import org.json.JSONObject

internal data class SessionInfo(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "",
    val period: String = "",
)

// 只保存问题、已结束的回答或提案摘要。工具参数、计划、选中状态、推理和流式预览均不进入文件。
internal data class Exchange(val question: String, val answer: String?)
internal data class ChatSession(
    val info: SessionInfo = SessionInfo(),
    val messages: List<Exchange> = emptyList(),
    val summary: String = "",
    val compacted: Int = 0,
    val analysis: String = "",
    val tokens: Int = 0,
)

/** 索引首项就是当前会话。与 .pk 的数据库和偏好快照完全分开。 */
internal object AgentSessions {
    // 按 UI 发起顺序串行读写，避免旧快照晚于切换、清空或删除落盘。
    private val storage = Dispatchers.IO.limitedParallelism(1)

    // 在调用方线程捕获目标目录，避免跨测试或进程重建切换 autoApp 后，在途 NonCancellable 写入落入新目录。
    suspend fun <T> access(block: AgentSessionStore.() -> T): T {
        val dir = File(autoApp.filesDir, "agent_sessions")
        return withContext(storage) { AgentSessionStore(dir).block() }
    }
}

internal class AgentSessionStore(private val folder: File) {
    private val index get() = AtomicFile(File(folder, "index.json"))
    private fun file(id: String): AtomicFile {
        require(UUID.fromString(id).toString() == id)
        return AtomicFile(File(folder, "$id.json"))
    }

    private fun AtomicFile.write(json: String) {
        val stream = startWrite()
        try {
            stream.write(json.toByteArray())
            finishWrite(stream)
        } catch (e: Throwable) {
            failWrite(stream)
            throw e
        }
    }

    fun list(): List<SessionInfo> {
        val rows = try {
            JSONArray(index.readFully().decodeToString())
        } catch (_: FileNotFoundException) {
            return emptyList()
        }
        return List(rows.length()) {
            val row = rows.getJSONObject(it)
            SessionInfo(row.getString("id"), row.getString("title"), row.optString("period"))
        }
    }

    private fun publish(rows: List<SessionInfo>) {
        val json = JSONArray()
        for (row in rows) {
            json.put(JSONObject().put("id", row.id).put("title", LogPrivacy.sessionText(row.title)).put("period", LogPrivacy.sessionText(row.period)))
        }
        index.write(json.toString())
    }

    fun read(info: SessionInfo): ChatSession {
        val json = JSONObject(file(info.id).readFully().decodeToString())
        val rows = json.getJSONArray("messages")
        val messages = List(rows.length()) {
            val row = rows.getJSONObject(it)
            Exchange(row.getString("question"), row.optString("answer").takeIf(String::isNotBlank))
        }
        val summary = json.optString("summary")
        val count = if (summary.isBlank()) 0 else json.optInt("compacted")
        require(count in 0..messages.count { it.answer != null })
        return ChatSession(info, messages, summary, count, json.optString("analysis"), json.optInt("tokens"))
    }

    fun save(session: ChatSession) {
        val rows = list()
        val transcript = JSONArray()
        for (message in session.messages) {
            val row = JSONObject().put("question", LogPrivacy.sessionText(message.question))
            message.answer?.let { row.put("answer", LogPrivacy.sessionText(it)) }
            transcript.put(row)
        }
        val json = JSONObject().put("messages", transcript)
            .put("summary", LogPrivacy.sessionText(session.summary)).put("compacted", session.compacted)
            .put("analysis", LogPrivacy.sessionText(session.analysis)).put("tokens", session.tokens)
        file(session.info.id).write(json.toString())
        if (rows.firstOrNull() != session.info) {
            publish(listOf(session.info) + rows.filterNot { it.id == session.info.id })
        }
    }

    fun select(info: SessionInfo): ChatSession {
        val session = read(info)
        publish(listOf(info) + list().filterNot { it.id == info.id })
        return session
    }

    fun rename(info: SessionInfo): List<SessionInfo> {
        val updated = list().map { if (it.id == info.id) info else it }
        publish(updated)
        return updated
    }

    fun delete(id: String): List<SessionInfo> {
        val remaining = list().filterNot { it.id == id }
        publish(remaining)
        file(id).delete()
        return remaining
    }
}
