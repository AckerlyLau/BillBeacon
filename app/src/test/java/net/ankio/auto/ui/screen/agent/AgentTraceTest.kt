/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTraceTest {
    @Test fun sameToolFinishesOutOfOrderAndEarlierSnapshotDoesNotChange() {
        val turn = ChatTurn("对比两个月")
        turn.appendThinking("核对")
        turn.appendThinking("两期。")
        turn.startTool(1, "query_yimu_stats")
        turn.startTool(2, "query_yimu_stats")
        val snapshot = turn.trace
        turn.finishTool(2, failed = false)
        turn.finishTool(1, failed = true)
        assertEquals(listOf(
            TraceStep.Thought("核对两期。"),
            TraceStep.Tool(1, TraceTool.STATS, ToolStatus.FAILED),
            TraceStep.Tool(2, TraceTool.STATS, ToolStatus.DONE),
        ), turn.trace)
        assertTrue(snapshot.filterIsInstance<TraceStep.Tool>().all { it.status == ToolStatus.RUNNING })
    }

    @Test fun lateIntermediateTextPrecedesItsCallsAndRetryStartsWithEmptyTrace() {
        val turn = ChatTurn("核对这笔账")
        turn.text = "准备生成预览。"
        turn.startTool(1, "propose_rule_changes")
        turn.finishTool(1, failed = true)
        turn.moveIntermediate(turn.text, beforeCallId = 1)
        turn.appendThinking("重新核对。")
        turn.startTool(2, "query_yimu_bills")
        turn.endPendingTools(ToolStatus.INTERRUPTED)
        assertEquals("", turn.text)
        assertEquals(listOf(
            TraceStep.Thought("准备生成预览。"),
            TraceStep.Tool(1, TraceTool.RULE_PLAN, ToolStatus.FAILED),
            TraceStep.Thought("重新核对。"),
            TraceStep.Tool(2, TraceTool.BILLS, ToolStatus.INTERRUPTED),
        ), turn.trace)
        turn.resetForRetry()
        assertTrue(turn.trace.isEmpty())
        assertTrue(turn.thinking.isEmpty())
    }
}
