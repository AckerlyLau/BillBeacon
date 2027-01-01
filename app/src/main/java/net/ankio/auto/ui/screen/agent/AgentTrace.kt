/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

internal typealias TraceTool = org.ezbook.server.agent.TraceTool

internal enum class ToolStatus { RUNNING, DONE, FAILED, INTERRUPTED }

/** 每一项均为不可变展示快照，不保留请求参数、工具返回值或模型生成的调用 ID。 */
internal sealed interface TraceStep {
    data class Thought(val text: String) : TraceStep
    data class Tool(val callId: Int, val kind: TraceTool, val status: ToolStatus) : TraceStep
}

internal fun List<TraceStep>.thinkingText(): String =
    filterIsInstance<TraceStep.Thought>().joinToString("\n\n") { it.text }
