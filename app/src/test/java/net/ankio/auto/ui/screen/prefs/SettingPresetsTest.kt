package net.ankio.auto.ui.screen.prefs

import net.ankio.auto.R
import net.ankio.auto.service.YiMuSentinelCoordinator
import org.junit.Assert.*
import org.junit.Test

class SettingPresetsTest {
    private val store = MapPrefStore()
    private val effects = mutableListOf<String>()
    private val system = SystemPrefs.controller(store, object : SystemPrefs.Effects {
        override fun clearDatabase() = error("unexpected")
        override fun applyNoForegroundService(enabled: Boolean) { effects += "service:$enabled" }
        override fun applyKeepAliveOverlay(enabled: Boolean) { effects += "overlay:$enabled" }
        override fun configureSync() { effects += "periodic:${store.bool("yimuSyncWorkEnabled")}" }
    })
    private val recording = RecordingPrefs.controller(store, object : RecordingPrefs.Effects {
        override fun openYiMuMcp() = Unit
        override fun pickBookApp() = Unit
        override fun pickDefaultBook() = Unit
        override fun pickBaseCurrency() = Unit
        override fun pickCurrencies() = Unit
        override fun openRemarkFormat() = Unit
        override fun onAutoRecordBillChanged(enabled: Boolean) { effects += "record:$enabled" }
    })
    private val ai = AiAssistantPrefs.controller(store, {})
    private fun interaction(api36: Boolean, allowed: Boolean = false) =
        InteractionPrefs.controller(store, {}, {}, supportsLiveUpdates = api36, canPromote = { allowed },
            openLiveSettings = { effects += "live:${store.bool("billLiveUpdate")}" })

    private val PrefsController.preset get() = sections.flatMap { it.items }.filterIsInstance<PresetPref>().single()
    private fun PrefsController.select(id: String) {
        val before = store.map.toMap()
        click(preset)
        assertNull(choosePreset(id))
        assertEquals(before, store.map)
    }
    private fun PrefsController.applyLevel(id: String, expected: String = id) {
        val revision = version
        select(id)
        assertNull(confirmPreset())
        assertEquals(revision + 1, version)
        assertEquals(expected, preset.current()?.id)
        assertNull(choosing)
        assertNull(preview)
    }

    @Test fun backgroundChangesOnlyActiveKeysAndRunsEffectsOnceAfterConfirmation() {
        for (key in listOf("yimuMcpEnabled", "hideFromRecents", "ocrBackTapTrigger")) store.setBool(key, true)
        system.select("maximum")
        assertEquals(listOf("keepAliveOverlay", "ocrAccessibilityKeepAlive", "yimuSyncWorkEnabled"),
            system.preview!!.changes.map { it.key })
        system.closePreset()
        system.confirmPreset()
        assertTrue(effects.isEmpty())
        assertFalse(store.bool("keepAliveOverlay"))
        system.applyLevel("maximum")
        assertEquals(listOf("service:false", "overlay:true", "periodic:true"), effects)
        assertTrue(store.bool("ocrBackTapTrigger"))
        store.setBool("ocrBackTapTrigger", false)
        assertEquals("maximum", system.preset.current()?.id)
        store.setBool("ocrBackTapTrigger", true)
        system.applyLevel("standard")
        assertTrue(store.bool("noForegroundService"))
        assertTrue(store.bool("yimuSyncWorkEnabled"))
        assertFalse(store.bool("ocrBackTapTrigger"))
        assertFalse(store.bool("keepAliveOverlay"))
        assertFalse(store.bool("ocrAccessibilityKeepAlive"))
        system.applyLevel("minimal")
        assertFalse(store.bool("yimuSyncWorkEnabled"))
        assertEquals(listOf("service:true", "periodic:false"), effects.takeLast(2))
        assertTrue(store.bool("hideFromRecents"))
        system.click(system.find("keepAliveOverlay"))
        assertNull(system.preset.current())
    }

    @Test fun changedPrerequisitesRequireFreshApprovalAndNeverModifyInactiveSettings() {
        store.setBool("yimuMcpEnabled", true)
        system.select("standard")
        assertEquals(2, system.preview!!.changes.size)
        store.setBool("yimuMcpEnabled", false)
        assertEquals(R.string.preset_changed, system.confirmPreset())
        assertTrue(effects.isEmpty())
        assertEquals(listOf("noForegroundService"), system.preview!!.changes.map { it.key })
        system.confirmPreset()
        assertFalse(store.map.containsKey("yimuSyncWorkEnabled"))
        assertEquals("standard", system.preset.current()?.id)
        val before = store.map.toMap()
        val applied = effects.toList()
        system.click(system.preset)
        assertEquals(R.string.preset_already, system.choosePreset("minimal"))
        system.click(system.preset)
        assertEquals(R.string.preset_custom_hint, system.choosePreset("custom"))
        assertNull(system.choosing)
        assertEquals(before, store.map)
        assertEquals(applied, effects)
    }

    @Test fun recordingSyncsAllRulesOnlyWhenAutomaticRecordingChanges() {
        store.setStr("bookApp", YiMuSentinelCoordinator.PACKAGE)
        store.setBool("yimuMcpEnabled", true)
        store.setStr("yimuReviewMode", "suggest")
        store.setStr("yimuAutoMergeLevel", "conservative")
        store.setInt("delayedSyncThreshold", 7)
        recording.select("semi")
        assertEquals(listOf("autoRecordBill", "delayedSyncThreshold", "yimuMcpSilentWrite", "yimuAutoMergeLevel"),
            recording.preview!!.changes.map { it.key })
        assertTrue(effects.isEmpty())
        recording.confirmPreset()
        assertEquals("semi", recording.preset.current()?.id)
        assertTrue(store.bool("yimuMcpSilentWrite"))
        assertEquals("standard", store.str("yimuAutoMergeLevel"))
        assertEquals(0, store.int("delayedSyncThreshold"))
        recording.applyLevel("auto")
        assertEquals("auto_apply", store.str("yimuReviewMode"))
        assertEquals("aggressive", store.str("yimuAutoMergeLevel"))
        assertEquals(listOf("record:true"), effects)
        recording.applyLevel("check")
        assertEquals("suggest", store.str("yimuReviewMode"))
        assertEquals("conservative", store.str("yimuAutoMergeLevel"))
        assertFalse(store.bool("yimuMcpSilentWrite"))
        assertEquals(listOf("record:true", "record:false"), effects)
        recording.click(recording.find("manualSync"))
        assertNull(recording.preset.current())
    }

    @Test fun otherLedgersAndDisabledMcpLeaveYiMuPreferencesAlone() {
        store.setBool("yimuMcpEnabled", true)
        store.setStr("bookApp", "another.ledger")
        store.setBool("manualSync", true)
        store.setStr("yimuAutoMergeLevel", "off")
        recording.applyLevel("auto", expected = "semi")
        assertFalse(store.bool("manualSync"))
        store.setStr("bookApp", YiMuSentinelCoordinator.PACKAGE)
        assertNull(recording.preset.current())
        store.setBool("yimuMcpEnabled", false)
        recording.applyLevel("check")
        assertEquals("off", store.str("yimuAutoMergeLevel"))
        assertFalse(store.map.containsKey("yimuMcpSilentWrite"))
        assertFalse(store.map.containsKey("yimuReviewMode"))
    }

    @Test fun api35IgnoresLivePreferenceAndHasNoCapsulePreset() {
        val c = interaction(false)
        store.setBool("billLiveUpdate", true)
        assertEquals(listOf("quiet", "full"), c.preset.levels().map { it.id })
        c.applyLevel("quiet")
        assertTrue(store.bool("billLiveUpdate"))
        assertTrue(store.bool("billAttentionNotification"))
        assertTrue(store.bool("landscapeDnd"))
        assertFalse(store.bool("billResultNotification"))
        c.applyLevel("full")
        assertTrue(store.bool("billLiveUpdate"))
        assertTrue(store.bool("billResultNotification"))
        assertTrue(store.bool("showSuccessPopup"))
        assertTrue(store.bool("showDuplicatedPopup"))
        assertFalse(store.bool("landscapeDnd"))
        assertTrue(effects.isEmpty())
    }

    @Test fun capsuleAsksOnlyWhenPermissionIsMissingAndAfterTheWrite() {
        val c = interaction(true)
        c.select("live")
        c.closePreset()
        assertTrue(effects.isEmpty())
        c.applyLevel("live")
        assertEquals(listOf("live:true"), effects)
        assertTrue(store.bool("billResultNotification") && store.bool("billAttentionNotification"))
        assertFalse(store.bool("showSuccessPopup") || store.bool("showDuplicatedPopup"))
        c.click(c.find("landscapeDnd"))
        assertNull(c.preset.current())
        c.applyLevel("full")
        assertFalse(store.bool("billLiveUpdate"))
        interaction(true, allowed = true).applyLevel("live")
        assertEquals(listOf("live:true"), effects)
    }

    @Test fun aiOffIgnoresRetainedSubOptionsButRespectsAnActiveRefundSetting() {
        store.setBool("yimuMcpEnabled", true)
        store.setBool("yimuRefundAiEnabled", true)
        assertNull(ai.preset.current())
        val detail = listOf("aiBillRecognition", "aiVisionRecognition", "aiCategoryRecognition", "aiAssetMapping", "aiMonthlySummary")
        ai.applyLevel("manual")
        assertTrue(store.bool("featureAiAvailable"))
        assertFalse(store.bool("yimuRefundAiEnabled"))
        assertFalse(detail.any(store::bool))
        ai.applyLevel("assist")
        assertEquals(listOf("aiCategoryRecognition", "aiAssetMapping"), detail.filter(store::bool))
        assertTrue(store.bool("yimuRefundAiEnabled"))
        ai.applyLevel("full")
        assertTrue(detail.all(store::bool))
        ai.applyLevel("off")
        assertTrue(detail.all(store::bool))
        assertFalse(store.bool("featureAiAvailable") || store.bool("yimuRefundAiEnabled"))
        store.setBool("yimuMcpEnabled", false)
        store.setBool("yimuRefundAiEnabled", true)
        assertEquals("off", ai.preset.current()?.id)
        ai.applyLevel("manual")
        assertTrue(store.bool("yimuRefundAiEnabled"))
        ai.click(ai.find("aiBillRecognition"))
        assertNull(ai.preset.current())
    }
}
