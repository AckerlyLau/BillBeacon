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

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.prefs.AppearancePrefs
import net.ankio.auto.ui.screen.prefs.PrefGroups
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.utils.NightMode
import net.ankio.theme.settings.UiSettingsScreen

class UiSettingsPage : ComposePage() {
    private val controller by lazy { AppearancePrefs.controller(AppearancePrefs.store()) { autoApp.applyLocale(it) } }

    @Composable
    override fun Content() {
        ListPage(getString(R.string.setting_title_appearance), ::navigateUp) {
            UiSettingsScreen(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                moreSettings = { PrefGroups(controller) },
            ) {
                NightMode.apply(requireContext())
                activity?.recreate()
            }
        }
    }
}
