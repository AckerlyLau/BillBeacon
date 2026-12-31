/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.refund

import org.ezbook.server.db.model.RefundMatchMetadata
import org.junit.Assert.*
import org.junit.Test

class RefundMatchMetadataTest {
    @Test fun legacyProofsRoundTripWithoutSplittingTheHumanReason() {
        val digest = "a".repeat(64)
        val text = "原单|退款\n待确认"
        for (version in 2..4) {
            val stored = "origin-v1:$digest|balance-v1:$digest|selection-v$version:$digest|$text"
            val value = RefundMatchMetadata.decode(stored)
            assertEquals(RefundMatchMetadata.Selection(digest, version), value.selection)
            assertEquals(digest, value.origin)
            assertEquals(digest, value.balance)
            assertEquals(text, value.text)
            assertEquals(stored, value.encode())
            assertEquals(value.selection, RefundMatchMetadata.decode(value.withNote("已核对").encode()).selection)
        }
        for (raw in listOf("", text, "selection-v4:broken|$text")) {
            val value = RefundMatchMetadata.decode(raw)
            assertNull(value.selection)
            assertEquals(raw, value.encode())
        }
    }
}
