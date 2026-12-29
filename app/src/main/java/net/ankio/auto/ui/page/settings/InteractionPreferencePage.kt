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

package net.ankio.auto.ui.page.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import net.ankio.auto.R
import net.ankio.auto.service.BillNotification
import net.ankio.auto.service.CoreService
import net.ankio.auto.ui.api.PrefsPage
import net.ankio.auto.ui.screen.prefs.InteractionPrefs
import net.ankio.auto.ui.utils.ToastUtils

/** 交互设置 */
class InteractionPreferencePage : PrefsPage() {
    override val titleRes = R.string.setting_title_interaction
    override fun createController() = InteractionPrefs.controller(
        InteractionPrefs.store(),
        onBackTapChanged = { CoreService.refreshChildServices(requireContext()) },
        openPageSignatures = { appNav().navigate(R.id.pageSignaturesPage) },
        supportsLiveUpdates = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA,
        // PrefsPage.onResume 会刷新动态摘要，返回页面时重新读取系统授权。
        canPromote = { BillNotification.canPromote(requireContext()) },
        openLiveSettings = { openLiveUpdateSettings(requireContext()) },
        testLiveUpdate = { BillNotification.testLiveUpdate(requireContext())?.let { ToastUtils.info(it) } },
    )
}

internal fun openLiveUpdateSettings(context: Context) {
    fun open(action: String): Boolean = try {
        context.startActivity(Intent(action).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
        open(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)) return
    if (!open(Settings.ACTION_APP_NOTIFICATION_SETTINGS)) ToastUtils.info(R.string.bill_live_settings_unavailable)
}
