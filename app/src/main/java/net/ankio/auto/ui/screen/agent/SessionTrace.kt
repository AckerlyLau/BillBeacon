/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import net.ankio.auto.storage.LogPrivacy

private val toolsByCode = TraceTool.entries.associateBy { it.code }

/** 只记录本轮本地序号、白名单展示码和终态。中途退出没有完成回执，重开时不能显示仍在执行。 */
internal fun List<TraceStep>.encodeTrace() = JsonArray().apply {
    for (step in this@encodeTrace) {
        val row = JsonObject()
        when (step) {
            is TraceStep.Thought -> row.addProperty("text", LogPrivacy.sessionText(step.text))
            is TraceStep.Tool -> {
                row.addProperty("callId", step.callId)
                row.addProperty("code", step.kind.code)
                row.addProperty("status", when (step.status) {
                    ToolStatus.DONE -> "done"
                    ToolStatus.FAILED -> "failed"
                    ToolStatus.RUNNING, ToolStatus.INTERRUPTED -> "interrupted"
                })
            }
        }
        add(row)
    }
}

internal fun JsonObject.readTrace(): List<TraceStep> {
    val steps = get("trace")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
    return steps.mapNotNull { element ->
        if (!element.isJsonObject) return@mapNotNull null
        val row = element.asJsonObject
        fun string(key: String) = row[key]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        string("text")?.let { return@mapNotNull TraceStep.Thought(LogPrivacy.sessionText(it)) }
        val id = row["callId"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.asString?.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        val kind = toolsByCode[string("code")] ?: TraceTool.UNKNOWN
        val status = when (string("status")) {
            "done" -> ToolStatus.DONE
            "failed" -> ToolStatus.FAILED
            else -> ToolStatus.INTERRUPTED
        }
        TraceStep.Tool(id, kind, status)
    }
}
