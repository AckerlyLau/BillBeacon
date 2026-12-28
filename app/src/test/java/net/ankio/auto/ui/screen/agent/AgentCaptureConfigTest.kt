/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import com.google.gson.JsonParser
import net.ankio.auto.service.AnalysisUtils
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.screen.datafilter.DataFilterViewModel
import net.ankio.auto.ui.screen.remark.RemarkFormatViewModel
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.agent.RuleChangeExecutor
import org.ezbook.server.agent.RuleChangeValidator
import org.ezbook.server.constant.Setting
import org.ezbook.server.settings.CaptureConfigMirror
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class AgentCaptureConfigTest : AppServerTestBase() {
    @Test fun confirmationAndUndoUpdateServicesEditorsAndRoomTogether() = drive {
        PrefManager.dataFilter = "支付"
        PrefManager.dataFilterBlacklist = "广告"
        PrefManager.appWhiteList = mutableListOf("example.first")
        PrefManager.noteFormat = "【商户名称】"
        PrefManager.syncCaptureSettings()
        val filters = DataFilterViewModel()
        val format = RemarkFormatViewModel()
        filters.onBlacklistChange("未保存草稿")
        filters.refresh()
        assertEquals("未保存草稿", filters.blacklist)
        val executor = RuleChangeExecutor()
        val operations = JsonParser.parseString("""[
            {"type":"UPDATE_CAPTURE_CONFIG","key":"dataFilterWhitelist","add":["到账"]},
            {"type":"UPDATE_CAPTURE_CONFIG","key":"dataFilterBlacklist","add":["活动"]},
            {"type":"UPDATE_CAPTURE_CONFIG","key":"listenerApps","add":["example.second"]},
            {"type":"UPDATE_CAPTURE_CONFIG","key":"noteFormat","value":"【金额】"}
        ]""").asJsonArray.map { it.asJsonObject }

        suspend fun verify(changed: Boolean) {
            val expected = mapOf(
                Setting.DATA_FILTER to if (changed) "支付,到账" else "支付",
                Setting.DATA_FILTER_BLACKLIST to if (changed) "广告,活动" else "广告",
                Setting.LISTENER_APP_LIST to if (changed) "example.first,example.second" else "example.first",
                Setting.NOTE_FORMAT to if (changed) "【金额】" else "【商户名称】",
            )
            expected.forEach { (key, value) -> assertEquals(value, db.settingDao().query(key)?.value) }
            assertEquals(changed, AnalysisUtils.inWhitelist("到账"))
            assertEquals(changed, AnalysisUtils.inBlackList("活动"))
            assertEquals(expected[Setting.LISTENER_APP_LIST], PrefManager.appWhiteList.joinToString(","))
            assertEquals(expected[Setting.NOTE_FORMAT], PrefManager.noteFormat)
            filters.refresh()
            format.refresh()
            assertEquals(PrefManager.dataFilter, filters.whitelist)
            assertEquals(PrefManager.noteFormat, format.template)
        }
        val plan = RuleChangeValidator().propose("更改采集设置", operations)
        verify(false)
        val applied = executor.apply(plan, plan.changes.map { it.id }.toSet())
        verify(true)
        assertEquals("广告\n活动", filters.blacklist)
        PrefManager.syncAllToBackend()
        executor.rollback(applied.auditId)
        verify(false)
        assertEquals("广告", filters.blacklist)
    }

    @Test fun mirrorRejectsUnknownKeysBeforeWritingAnyValue() {
        val before = PrefManager.dataFilter
        assertTrue(runCatching {
            CaptureConfigMirror.publish(mapOf(Setting.DATA_FILTER to "不应生效", Setting.API_KEY to ""))
        }.isFailure)
        assertFalse(Setting.API_KEY in CaptureConfigMirror.keys)
        assertEquals(before, PrefManager.dataFilter)
    }
}
