/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import android.util.AtomicFile
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.autoApp
import net.ankio.auto.storage.LogPrivacy
import org.ezbook.server.agent.PlanSnapshots

internal data class SessionInfo(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "",
    val period: String = "",
)

// answer 是可进入下一轮上下文的精简答复。思考和审核快照只在本机展示。
internal data class Exchange(
    val question: String,
    val answer: String?,
    val thinking: String = "",
    val body: String? = null,
    val ruleCard: JsonObject? = null,
    val writeCard: JsonObject? = null,
    val errorCode: String? = null,
    val trace: List<TraceStep> = emptyList(),
    val references: List<ContextRef> = emptyList(),
)

private val safeErrorCode = Regex("^[a-z0-9_]{1,40}$")
private fun sanitizeErrorCode(code: String?): String? =
    code?.trim()?.takeIf { safeErrorCode.matches(it) }

/** 在主线程捕获本次操作对应的不可变选择和回执，序列化与脱敏留在串行存储线程。 */
internal fun ChatTurn.snapshot(): () -> Exchange {
    val question = question
    val answer = pair?.answer
    val trace = trace
    val metadata = references.map(ContextRef::metadataOnly)
    val rule = ruleCard
    val writes = writeCard
    val body = if (rule != null || writes != null || (answer == null && text.isNotBlank())) text else null
    val code = if (answer == null) sanitizeErrorCode(errorCode) else null
    return {
        Exchange(question, answer, body = body,
            ruleCard = rule?.let { PlanSnapshots.encodeRuleJson(it.plan, it.selected, it.applied, it.undone, LogPrivacy::sessionText) },
            writeCard = writes?.let { PlanSnapshots.encodeWritesJson(it.plan, it.selected, it.states, LogPrivacy::sessionText) },
            errorCode = code, trace = trace, references = metadata)
    }
}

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
    private companion object {
        val gson = GsonBuilder().disableHtmlEscaping().serializeNulls().create()
    }

    private val index get() = AtomicFile(File(folder, "index.json"))
    private fun file(id: String): AtomicFile {
        require(UUID.fromString(id).toString() == id)
        return AtomicFile(File(folder, "$id.json"))
    }

    private fun AtomicFile.read(): JsonElement =
        openRead().bufferedReader().use { JsonParser.parseReader(it) }

    private fun AtomicFile.write(json: JsonElement) {
        val stream = startWrite()
        try {
            val writer = stream.bufferedWriter()
            gson.toJson(json, writer)
            writer.flush()
            finishWrite(stream)
        } catch (e: Throwable) {
            failWrite(stream)
            throw e
        }
    }

    private fun JsonObject.text(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.display(key: String) = text(key)?.let(LogPrivacy::sessionText)

    private fun JsonObject.card(key: String) = get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    fun list(): List<SessionInfo> {
        val rows = try {
            index.read().asJsonArray
        } catch (_: FileNotFoundException) {
            return emptyList()
        }
        return rows.map {
            val row = it.asJsonObject
            SessionInfo(row["id"].asString, row.display("title").orEmpty(), row.display("period").orEmpty())
        }
    }

    private fun publish(rows: List<SessionInfo>) {
        val json = JsonArray()
        for (row in rows) {
            json.add(JsonObject().apply {
                addProperty("id", row.id)
                addProperty("title", LogPrivacy.sessionText(row.title))
                addProperty("period", LogPrivacy.sessionText(row.period))
            })
        }
        index.write(json)
    }

    // 预置任务重试时仍需要完整的本地指令。磁盘仅记技能 ID 与前置范围/样本行。
    private fun JsonObject.putQuestion(question: String) {
        if ('_' in question) {
            for (skill in AgentSkill.entries) {
                val template = skill.prompt(autoApp)
                if (question == template || question.endsWith("\n$template")) {
                    addProperty("skill", skill.id)
                    addProperty("question", LogPrivacy.sessionText(question.removeSuffix(template)))
                    return
                }
            }
        }
        addProperty("question", LogPrivacy.sessionText(question))
    }

    private fun JsonObject.question(): String {
        val prefix = LogPrivacy.sessionText(get("question").asString)
        val id = text("skill") ?: return prefix
        val skill = AgentSkill.entries.find { it.id == id } ?: return prefix
        return prefix + skill.prompt(autoApp)
    }

    fun read(info: SessionInfo): ChatSession {
        val json = file(info.id).read().asJsonObject
        val messages = json.getAsJsonArray("messages").map {
            val row = it.asJsonObject
            val trace = row.readTrace()
            Exchange(
                row.question(), row.display("answer")?.takeIf(String::isNotBlank),
                trace.thinkingText().ifBlank { row.display("thinking").orEmpty() },
                row.display("body"), row.card("plan"), row.card("writePlan"),
                sanitizeErrorCode(row.display("error")), trace,
                row.get("references")?.takeIf { it.isJsonArray }?.asJsonArray?.take(MAX_REFS)?.mapNotNull { ref ->
                    if (ref.isJsonObject) ContextRef.read(ref.asJsonObject) else null
                }.orEmpty(),
            )
        }
        val summary = json.display("summary").orEmpty()
        val count = if (summary.isBlank()) 0 else json.text("compacted")?.toIntOrNull() ?: 0
        require(count in 0..messages.count { it.answer != null })
        return ChatSession(info, messages, summary, count, json.display("analysis").orEmpty(),
            json.text("tokens")?.toIntOrNull() ?: 0)
    }

    fun save(session: ChatSession) {
        val rows = list()
        val transcript = JsonArray()
        for (message in session.messages) {
            transcript.add(JsonObject().apply {
                putQuestion(message.question)
                if (message.references.isNotEmpty()) add("references", JsonArray().apply {
                    message.references.forEach { add(it.toJson()) }
                })
                message.answer?.let { addProperty("answer", LogPrivacy.sessionText(it)) }
                if (message.trace.isNotEmpty()) add("trace", message.trace.encodeTrace())
                else if (message.thinking.isNotBlank()) addProperty("thinking", LogPrivacy.sessionText(message.thinking))
                message.body?.let { addProperty("body", LogPrivacy.sessionText(it)) }
                // 快照已逐字段脱敏，直接嵌入旧格式的对象，始终保留金额精度和转义。
                message.ruleCard?.let { add("plan", it) }
                message.writeCard?.let { add("writePlan", it) }
                sanitizeErrorCode(message.errorCode)?.let { addProperty("error", it) }
            })
        }
        file(session.info.id).write(JsonObject().apply {
            add("messages", transcript)
            addProperty("summary", LogPrivacy.sessionText(session.summary))
            addProperty("compacted", session.compacted)
            addProperty("analysis", LogPrivacy.sessionText(session.analysis))
            addProperty("tokens", session.tokens)
        })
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
