/*
 * Copyright (C) 2023 ankio(ankio@ankio.net)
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

package net.ankio.auto.ui.activity

import android.content.Intent
import android.os.Bundle
import org.ezbook.server.runtime.CoreRuntime
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import net.ankio.auto.ui.api.LocalAppNavigator
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import kotlinx.coroutines.launch
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import net.ankio.auto.service.BillNotification
import net.ankio.auto.service.YiMuSentinelCoordinator
import net.ankio.auto.R
import net.ankio.auto.ui.page.BillBufferPage
import net.ankio.auto.ui.page.launchExternalLedger
import net.ankio.auto.ui.api.BaseComposeActivity
import net.ankio.auto.ui.api.BaseSheetDialog
import net.ankio.auto.ui.dialog.UpdateDialog
import net.ankio.auto.ui.nav.AppNavigator
import net.ankio.auto.ui.nav.AppNavigatorOwner
import net.ankio.auto.ui.nav.ComposeNavigator
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import net.ankio.auto.ui.screen.bill.BufferFilter
import net.ankio.auto.ui.screen.home.HomeScreen
import net.ankio.auto.ui.screen.home.HomeTabs
import net.ankio.auto.ui.vm.HomeActivityVm
import net.ankio.auto.update.RuleUpdateHelper
import net.ankio.auto.utils.BillResultClickAction
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager

class HomeActivity : BaseComposeActivity(), AppNavigatorOwner {
    private var navController: NavHostController? = null
    override val navigator: AppNavigator = ComposeNavigator { navController }

    private val vm: HomeActivityVm by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (CoreRuntime.recoveryBlocked) return
        setupUpdateListeners()
        if (savedInstanceState == null) readNotification(intent, coldStart = true)
    }

    private var syncRequested = false

    private sealed interface Destination {
        data class Tab(val tab: HomeTabs) : Destination
        data class Buffer(val filter: BufferFilter) : Destination
        data object AiConfig : Destination
    }

    private var navigationToken = 0
    private var pendingNavigation by mutableStateOf<Pair<Int, Destination>?>(null)

    private fun readNotification(intent: Intent, coldStart: Boolean = false) {
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val destination = when (intent.action) {
            BillNotification.ACTION_AI_CONFIG -> {
                BillNotification.cancelAiNotice(this, intent)
                Destination.AiConfig
            }
            BillNotification.ACTION_RESULT -> {
                BillNotification.cancelResult(this)
                val action = PrefManager.billResultClickAction
                if (action == BillResultClickAction.BOOK_APP && launchExternalLedger(this, PrefManager.bookApp)) {
                    intent.action = null
                    pendingNavigation = null
                    if (coldStart && isTaskRoot) finish()
                    return
                }
                if (action == BillResultClickAction.BILLS) Destination.Tab(HomeTabs.ORDER)
                else Destination.Buffer(BufferFilter.COMMITTED)
            }
            BillNotification.ACTION_REVIEW -> Destination.Buffer(BufferFilter.PENDING_REVIEW)
            BillNotification.ACTION_UNCOMMITTED -> {
                BillNotification.cancelSyncFailed(this)
                Destination.Buffer(BufferFilter.UNCOMMITTED)
            }
            BillNotification.ACTION_PENDING_SYNC -> null
            else -> return
        }
        intent.action = null
        if (destination == null) syncRequested = true
        else pendingNavigation = ++navigationToken to destination
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (CoreRuntime.recoveryBlocked) return
        setIntent(intent)
        readNotification(intent)
        if (lifecycle.currentState == Lifecycle.State.RESUMED) syncIfRequested()
    }

    override fun onPostResume() {
        super.onPostResume()
        syncIfRequested()
    }

    private fun syncIfRequested() {
        if (!syncRequested) return
        syncRequested = false
        BillTool.syncBills()
    }

    /** 注册 VM 的 LiveData 观察，用于展示规则更新弹窗 */
    private fun setupUpdateListeners() {
        vm.ruleUpdateModel.observe(this) { model ->
            if (model == null) return@observe
            vm.consumeRuleUpdate()
            BaseSheetDialog.create<UpdateDialog>(this)
                .setUpdateModel(model)
                .setRuleTitle(getString(R.string.rule))
                .setOnClickUpdate {
                    lifecycleScope.launch {
                        RuleUpdateHelper.updateRule(this@HomeActivity, model)
                    }
                }
                .show()
        }
    }

    @Composable
    override fun Content() {
        val lifecycleOwner = LocalLifecycleOwner.current

        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> {
                        vm.startSyncUpdateTask()
                        YiMuSentinelCoordinator.shared.onResume()
                    }
                    Lifecycle.Event.ON_STOP -> vm.startAutoBackup()
                    else -> {}
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        val controller = rememberNavController()
        navController = controller
        CompositionLocalProvider(LocalAppNavigator provides navigator) {
            HomeScreen(controller) { switchTab -> HandleNotification(switchTab) }
        }
    }

    /** 仅前台消费最新一次点击，递增序号让相同目的地也可再次到达。 */
    @Composable
    private fun HandleNotification(switchTab: (HomeTabs) -> Unit) {
        val request = pendingNavigation ?: return
        LaunchedEffect(request) {
            lifecycle.withResumed {
                if (pendingNavigation != request) return@withResumed
                when (val target = request.second) {
                    Destination.AiConfig -> {
                        if (navController?.currentBackStackEntry?.arguments?.getInt("dest") != R.id.aiConfigPage) {
                            navigator.navigate(R.id.aiConfigPage)
                        }
                    }
                    is Destination.Tab -> switchTab(target.tab)
                    is Destination.Buffer -> navigator.navigate(R.id.billBufferPage, BillBufferPage.filterArgs(target.filter))
                }
                pendingNavigation = null
            }
        }
    }
}
