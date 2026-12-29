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

package net.ankio.auto.ui.page

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.ui.api.BaseSheetDialog
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.dialog.BillEditorDialog
import net.ankio.auto.ui.dialog.BillMoreDialog
import net.ankio.auto.ui.dialog.DateTimePickerDialog
import net.ankio.auto.ui.screen.bill.BillRepository
import net.ankio.auto.ui.screen.bill.BillScreen
import net.ankio.auto.ui.screen.bill.BillViewModel
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager

private fun isExternalLedger(pkg: String) = pkg.isNotBlank() && pkg != BuildConfig.APPLICATION_ID

/** 账单页与通知共用启动入口，失败后由调用方决定提示或回退。 */
internal fun launchExternalLedger(context: Context, pkg: String): Boolean {
    if (!isExternalLedger(pkg)) return false
    return try {
        val launch = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: RuntimeException) {
        // 查询与启动之间应用可能已卸载，或系统不允许启动该入口。
        false
    }
}

internal fun openLedgerAction(context: Context, pkg: String): (() -> Unit)? {
    if (!isExternalLedger(pkg)) return null
    return {
        if (!launchExternalLedger(context, pkg)) ToastUtils.warn(R.string.bill_open_app_unavailable)
    }
}

/** 账单列表（底部 Tab）—— nav_graph 宿主；编辑/合并账单/月份选择仍用旧弹窗 */
class BillPage : ComposePage() {
    private var vm: BillViewModel? = null

    override fun onResume() {
        super.onResume()
        vm?.reload()
    }

    @Composable
    override fun Content() {
        val viewModel = viewModel<BillViewModel>(factory = viewModelFactory {
            initializer {
                BillViewModel(BillRepository.Default, confirmDelete = { PrefManager.confirmDeleteBill },
                    onError = ToastUtils::error)
            }
        }).also { if (vm == null) { vm = it } }
        BillScreen(
            viewModel, onBack = null,
            onEdit = { bill ->
                BillEditorDialog.showLedgerBill(requireContext(), bill, viewModel.linkFor(bill), viewModel::updated)
            },
            onMore = { bill ->
                BaseSheetDialog.create<BillMoreDialog>(requireContext()).setBillInfo(bill)
                    .setOnReload { it.dismiss(); viewModel.reload() }.show()
            },
            onPickMonth = {
                BaseSheetDialog.create<DateTimePickerDialog>(requireContext())
                    .setTitle(getString(R.string.select_month))
                    .setYearMonthOnly(true)
                    .setOnDateTimeSelected { y, m, _, _, _ -> viewModel.selectMonth(y, m) }
                    .show()
            },
            onSync = { BillTool.syncBills { viewModel.reload() } },
            onOpenLedger = openLedgerAction(requireContext(), viewModel.source.bookApp),
            onBuffer = { appNav().navigate(R.id.billBufferPage) },
            onReview = { appNav().navigate(R.id.billBufferPage, BillBufferPage.pendingArgs()) },
            onEditPending = { editPendingBill(it) { viewModel.reload() } },
        )
    }
}
