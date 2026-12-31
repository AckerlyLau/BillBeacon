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

package net.ankio.auto.ui.dialog

import android.content.Context
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import net.ankio.auto.App
import net.ankio.auto.R
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.http.api.AssetsAPI
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.BookNameAPI
import net.ankio.auto.http.api.RuleManageAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.ui.api.BaseSheetDialog
import net.ankio.auto.ui.api.ComposeSheetDialog
import net.ankio.auto.ui.screen.billeditor.BillEditor
import net.ankio.auto.ui.screen.billeditor.BillEditorFeatures
import org.ezbook.server.currency.CurrencyService
import net.ankio.auto.ui.screen.billeditor.BillEditorHost
import net.ankio.auto.ui.screen.billeditor.BillEditorLogic
import net.ankio.auto.ui.screen.billeditor.BillEditorState
import net.ankio.auto.ui.screen.billeditor.canRememberRemote
import net.ankio.auto.ui.screen.billeditor.rememberBillSettings
import net.ankio.auto.ui.screen.billeditor.withRecognition
import net.ankio.auto.ui.screen.common.BookUrlIcon
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.DateUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.BillAction
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Currency
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.RemoteBillRef
import org.ezbook.server.tools.runCatchingExceptCancel

/** 账单编辑弹窗（Compose 内容）；API 与旧版一致，悬浮窗与页面共用 */
class BillEditorDialog internal constructor(context: Context) : ComposeSheetDialog(context), BillEditorHost {
    private var remote: RemoteBillRef? = null
    private var updating = false
    private var parents = emptyList<BillInfoModel>()
    private var original: BillInfoModel? = null
    private val billInfoModel get() = state?.bill ?: original
    private var onCancelClick: ((BillInfoModel) -> Unit)? = null
    private var onConfirmClick: ((BillInfoModel) -> Unit)? = null
    private var state: BillEditorState? = null

    fun setBillInfo(billInfo: BillInfoModel) = apply {
        val editor = state
        if (editor != null && editor.bill.id != billInfo.id) return@apply
        original = if (remote == null) billInfo else billInfo.copy()
        editor?.reload(billInfo)
    }
    fun setOnCancel(callback: (BillInfoModel) -> Unit) = apply { onCancelClick = callback }
    fun setOnConfirm(callback: (BillInfoModel) -> Unit) = apply { onConfirmClick = callback }

    private fun features(): BillEditorFeatures {
        val writableFlags = remote == null && AppAdapterManager.supportsBillFlags()
        return BillEditorFeatures(
            yiMu = remote == null && PrefManager.refundConfig() != null,
            remoteEdit = remote != null, remoteInfo = remote,
            assetManage = PrefManager.featureAssetManage, debt = PrefManager.featureDebt,
            reimbursement = PrefManager.featureAssetManage && PrefManager.featureReimbursement, tag = PrefManager.featureTag,
            fee = remote == null && PrefManager.featureFee,
            multiCurrency = remote == null && PrefManager.featureMultiCurrency,
            flagNotCount = writableFlags, flagNotBudget = writableFlags, showRuleName = PrefManager.showRuleName,
        )
    }

    @Composable
    override fun Content() {
        val initial = original ?: return
        val s = remember(initial.id) {
            BillEditorState(initial, features(), PrefManager.rememberCategory, PrefManager.autoAssetMapping).also { state = it }
        }
        val bill = s.bill.also { s.version }
        LaunchedEffect(s, bill.currency) {
            val base = PrefManager.baseCurrency
            s.fillMissingRate(base) { draft ->
                PrefManager.featureMultiCurrency && PrefManager.syncCurrencySettings() &&
                    CurrencyService.ensureRate(draft, base, persist = false) &&
                    PrefManager.featureMultiCurrency && PrefManager.baseCurrency == base
            }
        }
        val sources by produceState(emptyList<BillInfoModel>(), remote) {
            val link = remote ?: return@produceState
            val linked = runCatchingExceptCancel {
                YiMuMcpAPI.linkedLocalBills(link.remoteId, link.endpointChangedAt).distinctBy { it.id }
            }.getOrDefault(emptyList())
            value = linked
            parents = linked
        }
        LaunchedEffect(s) { refreshEvent.collect { s.reload() } }
        LaunchedEffect(s, s.refundInput) {
            if (!s.beginMatch() || !s.canMatch || !PrefManager.yimuRefundAiEnabled ||
                !bill.money.isFinite() || bill.money <= 0) return@LaunchedEffect
            val snapshot = bill.copy()
            val config = PrefManager.refundConfig() ?: return@LaunchedEffect
            s.matching = true
            try {
                delay(350)
                val result = runCatchingExceptCancel { YiMuMcpAPI.matchRefund(snapshot, config) }.getOrNull()
                if (result != null && PrefManager.refundConfig() != null) {
                    s.recommend(snapshot, result)
                }
            } finally {
                s.matching = false
            }
        }
        val suggestions by produceState(emptyList<String>(), s.bill.type) {
            val wanted = when (s.bill.type) {
                BillType.ExpendLending, BillType.IncomeRepayment -> AssetsType.BORROWER
                BillType.ExpendRepayment, BillType.IncomeLending -> AssetsType.CREDITOR
                else -> null
            }
            value = if (wanted == null) emptyList() else runCatching { AssetsAPI.list().filter { it.type == wanted }.map { it.name } }.getOrDefault(emptyList())
        }
        val currencyName = runCatching { Currency.valueOf(s.bill.currencyCode()).name(ctx) }.getOrDefault(s.bill.currencyCode())
        val conversion = if (remote == null) BillTool.getConversionText(bill) else null
        BillEditor(s, this, suggestions, currencyName, conversion, sources) {
            val name = s.bill.bookName
            val book by produceState<BookNameModel?>(null, name) {
                value = BookNameAPI.getBook(name).takeIf { name.isBlank() || it.name == name }
            }
            BookUrlIcon(book?.icon, book?.name ?: name, Modifier.size(28.dp))
        }
    }

    private fun edit(block: BillInfoModel.() -> Unit) { state?.edit(block) }

    override fun pickBook() {
        BaseSheetDialog.create<BookSelectorDialog>(ctx).setCurrent(billInfoModel?.bookName.orEmpty()).setCallback { book, _ -> edit { bookName = book.name } }.show()
    }

    override fun pickCategory() {
        val bill = billInfoModel ?: return
        BaseSheetDialog.create<CategorySelectorDialog>(ctx).setBookName(bill.bookName).setType(BillTool.getType(bill.type))
            .setCurrentCategory(bill.cateName)
            .setOnTypeChanged { t -> state?.setMainType(t) }
            .setCallback { parent, child -> edit { cateName = BillTool.getCateName(parent?.name ?: "", child?.name) } }.show()
    }

    override fun pickTime() {
        val bill = billInfoModel ?: return
        BaseSheetDialog.create<DateTimePickerDialog>(ctx).setDateTimeFromMillis(bill.time)
            .setOnDateTimeSelected { y, mo, d, h, mi -> edit { time = DateUtils.getTime(y, mo, d, h, mi, 0) } }.show()
    }

    override fun pickTags() {
        val bill = billInfoModel ?: return
        BaseSheetDialog.create<TagSelectorDialog>(ctx).setSelectedTags(bill.getTagList()).setCallback { edit { setTagList(it) } }.show()
    }

    override fun pickCurrency() {
        val bill = billInfoModel ?: return
        BaseSheetDialog.create<CurrencySelectorDialog>(ctx).setSingleSelectMode(true).setBaseCurrency(PrefManager.baseCurrency)
            .setFilterCodes(PrefManager.getSelectedCurrencySet()).setSelectedCodes(setOf(bill.currencyCode()))
            .setCallback { models -> models.firstOrNull()?.let { m -> edit { currency = m.toJson() } } }.show()
    }

    override fun pickAsset(first: Boolean) {
        BaseSheetDialog.create<AssetsSelectorDialog>(ctx).setFilter(listOf(AssetsType.NORMAL, AssetsType.CREDIT))
            .setCurrent(billInfoModel?.let { if (first) it.accountNameFrom else it.accountNameTo }.orEmpty())
            .setCallback { a -> state?.setAccount(first, a.name) }.show()
    }

    override fun pickBills() {
        val bill = billInfoModel ?: return
        val selected = BillEditorLogic.chosenBills(bill).toMutableList()
        val action = if (bill.type == BillType.IncomeReimbursement) BillAction.SYNC_REIMBURSE_BILL else BillAction.SYNC_RECENT_EXPENSE_BILL
        BaseSheetDialog.create<BillSelectorDialog>(ctx).setSelectedBills(selected).setBillType(action, bill.bookName)
            .apply {
                val editor = state
                if (editor != null && editor.canMatch) {
                    setRefundEditor(editor)
                } else setCallback { edit { extendData = selected.joinToString(", ") } }
            }.show()
    }

    override fun disableRule() {
        val bill = billInfoModel ?: return
        BaseSheetDialog.create<BottomSheetDialogBuilder>(ctx).setTitleInt(R.string.disable_rule_title)
            .setMessage(ctx.getString(R.string.disable_rule_message, bill.ruleName))
            .setPositiveButton(R.string.sure_msg) { _, _ ->
                launch {
                    runCatching {
                        val type = when (bill.ruleName.substringBefore('·', "")) {
                            "通知" -> "NOTICE"
                            "数据" -> "DATA"
                            "OCR" -> "OCR"
                            else -> ""
                        }
                        if (!RuleManageAPI.disableExact(bill.app, BillEditorLogic.ruleSearchKey(bill.ruleName), type)) {
                            ToastUtils.error(R.string.rule_not_found)
                            return@launch
                        }
                        ToastUtils.info(R.string.rule_disabled_successfully)
                        state?.ruleDisabled = true
                    }.onFailure { ToastUtils.error(R.string.rule_disable_failed) }
                }
            }.setNegativeButton(R.string.cancel_msg, null).show()
    }

    override fun cancel() {
        if (updating) return
        val bill = original ?: return
        dismiss()
        onCancelClick?.invoke(bill)
    }

    override fun confirm() {
        if (updating) return
        val s = state ?: return
        val bill = s.bill
        if (!validAmount(bill)) return
        val link = remote
        if (link != null) {
            saveRemote(bill, link)
            return
        }
        if (bill.id < 0) {
            ToastUtils.warn(R.string.yimu_edit_changed)
            return
        }
        s.prepareSave()
        val snapshot = BillAPI.snapshot(bill)
        val category = s.rememberCategory
        val asset = s.rememberAsset
        val createRule = s.shouldRememberCategory()
        val rememberTime = s.rememberTime
        updating = true
        BillTool.saveBill(snapshot, refundMatchId = s.refundMatchId,
            selectionFingerprint = s.selectionFingerprint, reuseSelectedRefund = s.chosenByUser,
            onResult = { result ->
                if (result == BillTool.SaveResult.Saved) {
                    rememberSettings(snapshot, category, asset, createRule, rememberTime)
                    dismiss()
                    onConfirmClick?.invoke(snapshot)
                } else if (result == BillTool.SaveResult.Changed) {
                    s.requireReselection()
                }
            }, onComplete = {
                updating = false
                s.finishSave()
            })
    }

    private fun rememberSettings(
        bill: BillInfoModel, rememberCategory: Boolean, rememberAsset: Boolean, createRule: Boolean, rememberTime: Boolean,
    ) {
        PrefManager.rememberCategory = rememberCategory
        val assetEnabled = PrefManager.featureAssetManage
        if (assetEnabled) PrefManager.autoAssetMapping = rememberAsset
        val createMapping = assetEnabled && rememberAsset
        if (createRule || createMapping) App.launchIO { rememberBillSettings(bill, createRule, createMapping, rememberTime) }
    }

    private fun validAmount(bill: BillInfoModel): Boolean {
        if (bill.money.isFinite() && bill.fee.isFinite() && BillAPI.snapshot(bill).money > 0) return true
        ToastUtils.error(R.string.bill_positive_amount)
        return false
    }

    private fun saveRemote(bill: BillInfoModel, link: RemoteBillRef) {
        val config = PrefManager.yimuConfig()
        if (!AppAdapterManager.adapter().capabilities.supportsDirectRemoteEdit ||
            config.endpointChangedAt != link.endpointChangedAt
        ) {
            ToastUtils.warn(R.string.yimu_edit_changed)
            return
        }
        if (bill.type != BillType.Expend && bill.type != BillType.Income) {
            ToastUtils.warn(R.string.yimu_edit_unsupported)
            return
        }
        val snapshot = BillAPI.snapshot(bill)
        val editor = state ?: return
        val originalBill = original ?: return
        val context = snapshot.withRecognition(originalBill, parents)
        val offerMemory = canRememberRemote(snapshot, parents)
        val category = editor.rememberCategory
        val createRule = editor.shouldRememberCategory()
        val rememberTime = editor.rememberTime
        val asset = editor.rememberAsset
        val assetEnabled = editor.features.assetManage && PrefManager.featureAssetManage
        updating = true
        App.launch {
            try {
                val result = runCatchingExceptCancel {
                    YiMuMcpAPI.updateRemoteBill(config, link.remoteId, snapshot, link.initialTags, link.localBillId,
                        initialBill = originalBill, assetEnabled = assetEnabled)
                }
                val failure = result.exceptionOrNull()
                when {
                    result.getOrNull()?.success == true -> {
                        ToastUtils.info(R.string.yimu_edit_saved)
                        if (offerMemory) rememberSettings(context, category, asset, createRule, rememberTime)
                    }
                    result.getOrNull()?.remoteMissing == true ||
                        (failure as? McpException)?.toolFailure == McpException.ToolFailure.NOT_FOUND ->
                        ToastUtils.warn(R.string.yimu_edit_gone)
                    else -> {
                        val reason = result.getOrNull()?.reason?.takeIf(String::isNotBlank)
                            ?: (failure as? McpException)?.message
                        if (reason != null) ToastUtils.error(reason) else ToastUtils.error(R.string.yimu_edit_failed)
                        return@launch
                    }
                }
                dismiss()
                onConfirmClick?.invoke(snapshot)
            } finally {
                updating = false
            }
        }
    }

    companion object {
        fun showLedgerBill(
            context: Context, bill: BillInfoModel, link: RemoteBillRef?, onConfirm: (BillInfoModel) -> Unit,
        ) {
            if (bill.id < 0 && link == null) {
                ToastUtils.warn(R.string.yimu_edit_changed)
                return
            }
            if (link != null && bill.type != BillType.Income && bill.type != BillType.Expend) {
                ToastUtils.warn(R.string.yimu_edit_unsupported)
                return
            }
            // 编辑投影的独立副本，取消、拒绝和网络失败均不修改列表。
            val editing = bill.copy()
            BaseSheetDialog.create<BillEditorDialog>(context)
                .apply { remote = link }
                .setBillInfo(editing)
                .setOnConfirm(onConfirm)
                .show()
        }

        val refreshEvent = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)
        fun notifyRefresh() { refreshEvent.tryEmit(true) }
    }
}
