/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import com.google.gson.JsonParser
import org.ezbook.server.db.model.ExternalBillModel
import org.junit.Assert.*
import org.junit.Test

/** 线格式断言直接检查原始存储，不透过业务解码验证自身。 */
internal fun ExternalBillModel.reviewData() = JsonParser.parseString(suggestedPatchJson).asJsonObject

class ExternalReviewPayloadTest {
    @Test fun legacyRowsKeepSqlKeysEvidenceAndExplicitSubcategoryClear() {
        val raw = """{"localBillId":42,"appDataId":61,"recommended":"local","category":"出行","sub_category":"",
            "tags":["通勤"],"baseline":{"type":"expense","category":"出行","sub_category":"地铁","account":"钱包","book":"日常"}}"""
        val payload = requireNotNull(ExternalReviewPayload.decode(raw))
        assertEquals(JsonParser.parseString(raw), JsonParser.parseString(payload.encode()))
        assertEquals("", payload.fields.subCategory)
        assertEquals("地铁", payload.baseline?.subCategory)
        assertEquals("""{"appDataId":61}""", payload.evidence().encode())
        assertFalse(payload.evidence().hasChanges)
        assertNull(ExternalReviewPayload.decode(""))
        assertNull(ExternalReviewPayload.decode("not json"))
        assertEquals(1L, ExternalReviewPayload.decode("""{"appDataId":1,"mergeAudit":{}}""")?.appDataId)
        assertTrue(ExternalReviewPayload.decode("""{"initialHistory":true}""")!!.initialHistory)
    }
}
