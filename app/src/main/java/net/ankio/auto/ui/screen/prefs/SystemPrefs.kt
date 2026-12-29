/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.ui.screen.prefs

import net.ankio.auto.R
import net.ankio.auto.utils.PrefManager

/** 系统设置 */
object SystemPrefs {

    /** 平台副作用 */
    interface Effects {
        fun clearDatabase()
        fun applyHideFromRecents(enabled: Boolean) {}
        fun applyKeepAliveOverlay(enabled: Boolean) {}
        fun applyNoForegroundService(enabled: Boolean) {}
        fun configureSync() {}
        fun applyBackgroundPolicy(noForeground: Boolean, overlay: Boolean) {
            applyNoForegroundService(noForeground)
            if (!noForeground) applyKeepAliveOverlay(overlay)
            configureSync()
        }
    }

    fun store(): PrefStore = TablePrefStore(
        bools = mapOf(
            "ocrAccessibilityKeepAlive" to ({ PrefManager.ocrAccessibilityKeepAlive } to { v: Boolean -> PrefManager.ocrAccessibilityKeepAlive = v }),
            "ocrBackTapTrigger" to ({ PrefManager.ocrBackTapTrigger } to { v: Boolean -> PrefManager.ocrBackTapTrigger = v }),
            "yimuMcpEnabled" to ({ PrefManager.yimuMcpEnabled } to { v: Boolean -> PrefManager.yimuMcpEnabled = v }),
            "yimuSyncWorkEnabled" to ({ PrefManager.yimuSyncWorkEnabled } to { v: Boolean -> PrefManager.yimuSyncWorkEnabled = v }),
            "enableUpstreamRuleReport" to ({ PrefManager.enableUpstreamRuleReport } to { v: Boolean -> PrefManager.enableUpstreamRuleReport = v }),
            "autoCheckRuleUpdate" to ({ PrefManager.autoCheckRuleUpdate } to { v: Boolean -> PrefManager.autoCheckRuleUpdate = v }),
            "hideFromRecents" to ({ PrefManager.hideFromRecents } to { v: Boolean -> PrefManager.hideFromRecents = v }),
            "keepAliveOverlay" to ({ PrefManager.keepAliveOverlay } to { v: Boolean -> PrefManager.keepAliveOverlay = v }),
            "noForegroundService" to ({ PrefManager.noForegroundService } to { v: Boolean -> PrefManager.noForegroundService = v }),
            "debugMode" to ({ PrefManager.debugMode } to { v: Boolean -> PrefManager.debugMode = v }),
        ),
    )

    fun controller(store: PrefStore, fx: Effects): PrefsController {
        fun sw(key: String, icon: Int, title: Int, summary: Int?, after: (Boolean) -> Unit = {}) =
            SwitchPref(key, icon, title, summary, { store.bool(key) }, { store.setBool(key, it); after(it) })
        return PrefsController(listOf(
            PrefSection(R.string.setting_category_background_keep_alive, listOf(
                SettingPresets.background(store, fx),
                sw("hideFromRecents", R.drawable.setting2_icon_anonymous, R.string.setting_hide_from_recents, R.string.setting_hide_from_recents_summary, fx::applyHideFromRecents),
                sw("keepAliveOverlay", R.drawable.ic_notifications, R.string.setting_keep_alive_overlay, R.string.setting_keep_alive_overlay_summary, fx::applyKeepAliveOverlay),
                sw("noForegroundService", R.drawable.setting2_icon_debug, R.string.setting_no_foreground_service, R.string.setting_no_foreground_service_summary, fx::applyNoForegroundService),
            )),
            PrefSection(R.string.setting_category_update, listOf(
                sw("autoCheckRuleUpdate", R.drawable.setting2_icon_rule, R.string.setting_auto_check_rule_update, R.string.setting_auto_check_rule_update_summary),
                sw("enableUpstreamRuleReport", R.drawable.setting2_icon_rule,
                    R.string.setting_enable_upstream_rule_report, R.string.setting_enable_upstream_rule_report_summary),
            )),
            PrefSection(R.string.setting_category_advanced_features_settings, listOf(
                sw("debugMode", R.drawable.setting2_icon_debug, R.string.setting_debug_mode, R.string.setting_debug_mode_summary),
                ClickPref("clearDatabase", R.drawable.icon_delete, R.string.setting_clear_database,
                    { it.getString(R.string.clear_db_desc) }, fx::clearDatabase),
            )),
        ))
    }
}
