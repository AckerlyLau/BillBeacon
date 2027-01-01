/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TraceToolTest {
    @Test fun everyRegisteredToolHasADistinctSafeHistoryCode() {
        val kinds = TraceTool.entries
        assertEquals(agentTools.keys, (kinds - TraceTool.UNKNOWN).map { it.function }.toSet())
        assertEquals(kinds.size, kinds.map { it.code }.distinct().size)
        for (kind in kinds) {
            assertEquals(kind, TraceTool.fromFunction(kind.function))
            assertFalse(kind.code in agentTools)
        }
        assertEquals(TraceTool.UNKNOWN, TraceTool.fromFunction("unsupported"))
    }
}
