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

package net.ankio.auto.ui.screen.billeditor

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.gson.Gson
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.utils.BillTool
import org.ezbook.server.analysis.CategoryTrace
import org.ezbook.server.analysis.decisionTrace
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.baseAmountOrNull
import org.ezbook.server.db.model.BookBillModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.refund.RefundDetector
import org.ezbook.server.refund.RefundMatchDecision
import org.ezbook.server.refund.RefundTier

/**
 * 草稿、展示和提交各自持有快照。只在新副本上修改字段，旧快照供弹窗和异步任务核对。
 */
class BillEditorState(bill: BillInfoModel, val features: BillEditorFeatures, rememberCategory: Boolean, rememberAsset: Boolean) {
    private var baseline = bill.copy()
    var bill by mutableStateOf(bill.copy())
        private set

    // 匹配只依赖这些识别字段。备注、分类和标签编辑不应打断在途匹配。
    data class RefundInput(
        val type: BillType, val money: Double, val time: Long, val from: String,
        val to: String, val shop: String, val item: String, val currency: String,
    )
    private fun BillInfoModel.matchInput() = RefundInput(
        type, money, time, accountNameFrom, accountNameTo, shopName, shopItem, currency,
    )

    val refundInput: RefundInput get() = bill.matchInput()

    var rememberCategory by mutableStateOf(rememberCategory)
    private val rememberedByDefault = rememberCategory
    var rememberTime by mutableStateOf(false)
    private val assetRememberedByDefault = rememberAsset
    var rememberAsset by mutableStateOf(features.assetManage && rememberAsset)
    /** 金额/手续费输入框文本（允许中间态如 "12."） */
    var amountText by mutableStateOf(fmt(bill.money)); private set
    var feeText by mutableStateOf(formatFee(bill.fee)); private set
    val initialCateName: String get() = baseline.cateName
    /** 已禁用规则后隐藏关闭按钮 */
    var ruleDisabled by mutableStateOf(false)

    var refund by mutableStateOf<RefundMatchDecision?>(null)
        private set
    // 缓存的推荐与最终采纳的选择分开。旧账单的 extendData 只能用于展示，不能签发选择来源。
    var selectionFingerprint by mutableStateOf("")
        private set
    val refundMatchId: Long get() = refund?.takeIf {
        val row = it.matchedCandidate
        row != null && row.remoteId == bill.extendData && selectionFingerprint == YiMuMcpAPI.refundFingerprint(row)
    }?.matchId ?: 0L

    fun recommendationFor() =
        refund?.takeIf { matchInput == refundInput }

    private fun resetSelection() {
        selectionFingerprint = ""
        selectedRefund = null
        autoLinked = null
        manualExpense = null
        manualOrigin = null
        refund = null
    }

    var matching by mutableStateOf(false)
    private var matchInput = bill.matchInput()
    // null 表示未选，空字符串表示用户已经明确解绑。独立于可能被合并替换的账单对象。
    private var selectedRefund by mutableStateOf(bill.extendData.takeIf { it.isNotBlank() })
    val chosenByUser get() = selectedRefund != null
    var manualOrigin by mutableStateOf<ExternalBillModel?>(null)
        private set
    var manualExpense by mutableStateOf<BookBillModel?>(null)
        private set
    private var autoLinked: String? = null
    var saving by mutableStateOf(false)
        private set
    val canMatch get() = features.yiMu && (RefundDetector.isRefundSignal(bill) ||
        bill.type == BillType.Income && (refund != null || bill.extendData.isNotBlank()))

    fun beginMatch(): Boolean {
        val input = refundInput
        if (saving) return false
        if (chosenByUser && (matchInput == input || features.yiMu &&
                input.type in listOf(BillType.IncomeRefund, BillType.Income) &&
                matchInput.type in listOf(BillType.IncomeRefund, BillType.Income))) {
            // 手选（含显式解绑）优先于自动匹配。输入变化后仅作废旧建议，不丢失手选凭据。
            if (matchInput != input) refund = null
            matchInput = input
            return false
        }
        if (autoLinked == bill.extendData || chosenByUser && matchInput != input && features.yiMu &&
            matchInput.type in listOf(BillType.IncomeRefund, BillType.Income)) {
            edit { extendData = "" }
        }
        matchInput = input
        resetSelection()
        matching = false
        return true
    }

    fun recommend(snapshot: BillInfoModel, result: RefundMatchDecision) {
        if (saving || chosenByUser || !features.yiMu || !RefundDetector.isRefundSignal(snapshot) ||
            snapshot.id != bill.id || snapshot.matchInput() != refundInput) return
        refund = result
        if (result.tier == RefundTier.HIGH && bill.extendData.isBlank()) {
            val row = result.matchedCandidate ?: return
            autoLinked = row.remoteId
            selectionFingerprint = YiMuMcpAPI.refundFingerprint(row)
            edit { extendData = row.remoteId }
        }
    }

    fun chooseRefund(
        id: String, expense: BookBillModel? = null,
        selectionFingerprint: String = "", origin: ExternalBillModel? = null,
    ) {
        if (saving) return
        if (matchInput != refundInput) resetSelection()
        this.selectionFingerprint = if (id.isBlank()) "" else selectionFingerprint
        matchInput = refundInput
        selectedRefund = id
        manualOrigin = origin?.takeIf { id.isNotBlank() && it.remoteId == id }
        manualExpense = expense?.takeIf { id.isNotBlank() && it.remoteId == id }
        matching = false
        autoLinked = null
        edit { extendData = id }
    }

    /** 保存被拒后保留草稿和解绑入口，强制下次选单重查，不得反复复用失效的推荐。 */
    fun requireReselection() {
        if (selectionFingerprint.isBlank()) return
        selectionFingerprint = ""
        refund = null
        manualExpense = null
        manualOrigin = null
    }

    fun finishSave() { saving = false }

    fun prepareSave() {
        // 输入改变与确认可能发生在同一帧，不能只依赖下一次重组来清除过期选择。
        if (matchInput != refundInput) beginMatch()
        saving = true
        if (bill.cateName != initialCateName) {
            val trace = CategoryTrace(
                method = "manual", originalCategory = initialCateName, result = bill.cateName,
                recognitionModel = bill.decisionTrace().recognitionModel,
            )
            edit { categoryTrace = Gson().toJson(trace) }
        }
        if (canMatch && bill.extendData.isNotBlank()) {
            edit { type = BillType.IncomeRefund }
            matchInput = bill.matchInput()
        }
    }

    private fun fmt(d: Double) = if (d % 1.0 == 0.0) d.toLong().toString() else d.toString()
    private fun formatFee(fee: Double) = if (fee == 0.0) "" else fmt(fee)

    fun edit(block: BillInfoModel.() -> Unit) {
        bill = bill.copy().apply(block)
    }

    /** 报价到达时只改原币快照，避免覆盖等待期间的输入或用户另选的币种。 */
    internal suspend fun fillMissingRate(base: String, load: suspend (BillInfoModel) -> Boolean) {
        if (!features.multiCurrency || features.remoteEdit || bill.id < 0 ||
            bill.currency.isBlank() || bill.baseAmountOrNull(base) != null
        ) return
        val original = bill.currency
        val draft = bill.copy()
        if (load(draft) && bill.currency == original && draft.baseAmountOrNull(base) != null) {
            edit { currency = draft.currency }
        }
    }

    /** 迟到的来源只更新未编辑字段，来源编号、原始卡号和识别轨迹始终取新父单。 */
    fun reload(source: BillInfoModel = baseline) {
        val draft = bill
        if (source.id != draft.id) return
        val old = baseline
        // 金额相同时也可能正在输入小数点、负号或清空文本。
        val keepMoney = draft.money != old.money || amountText != fmt(old.money)
        val keepFee = draft.fee != old.fee || feeText != formatFee(old.fee)
        val changedFlags = draft.flag xor old.flag
        // 对草稿与比较基线做同一次合并。保留用户改动前的值，避免下一次刷新抹掉改动，
        // 也避免将后台补全的分类、账户当作手工选择。
        fun merge(keep: BillInfoModel) = source.copy(
            money = if (keepMoney) keep.money else source.money,
            fee = if (keepFee) keep.fee else source.fee,
            remark = if (draft.remark != old.remark) keep.remark else source.remark,
            shopName = if (draft.shopName != old.shopName) keep.shopName else source.shopName,
            shopItem = if (draft.shopItem != old.shopItem) keep.shopItem else source.shopItem,
            cateName = if (draft.cateName != old.cateName) keep.cateName else source.cateName,
            tags = if (draft.tags != old.tags) keep.tags else source.tags,
            accountNameFrom = if (draft.accountNameFrom != old.accountNameFrom) keep.accountNameFrom else source.accountNameFrom,
            accountNameTo = if (draft.accountNameTo != old.accountNameTo) keep.accountNameTo else source.accountNameTo,
            bookName = if (draft.bookName != old.bookName) keep.bookName else source.bookName,
            time = if (draft.time != old.time) keep.time else source.time,
            type = if (draft.type != old.type) keep.type else source.type,
            currency = if (draft.currency != old.currency) keep.currency else source.currency,
            extendData = if (!canMatch && draft.extendData != old.extendData) keep.extendData else source.extendData,
            flag = (keep.flag and changedFlags) or (source.flag and changedFlags.inv()),
        )
        val merged = merge(draft)
        baseline = merge(old)
        val sameInput = merged.matchInput() == matchInput
        val linked = selectedRefund ?: autoLinked
        if (features.yiMu && linked != null && matchInput.type in listOf(BillType.IncomeRefund, BillType.Income)) {
            if (sameInput || chosenByUser && merged.type in listOf(BillType.IncomeRefund, BillType.Income)) merged.extendData = linked
            else if (merged.extendData == linked) merged.extendData = ""
        }
        bill = merged
        if (!sameInput) beginMatch()
        if (!keepMoney) amountText = fmt(bill.money)
        if (!keepFee) feeText = formatFee(bill.fee)
    }

    val mainType: BillType get() = BillTool.getType(bill.type)

    private fun changeType(next: BillType) {
        val clearSelection = features.yiMu && bill.type != next && (canMatch || next == BillType.IncomeRefund)
        if (clearSelection) resetSelection()
        edit {
            type = next
            if (clearSelection) extendData = ""
        }
    }
    fun setMainType(t: BillType) { if (t != mainType) changeType(t) }
    /** 再次点击已选子类型则回到主类型 */
    fun toggleSubType(t: BillType) = changeType(if (bill.type == t) BillTool.getType(t) else t)

    fun onAmount(t: String) {
        val value = if (t.isEmpty()) 0.0 else t.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: return
        amountText = t
        edit { money = value }
    }

    fun onFee(t: String) {
        val value = if (t.isEmpty() || t == "-") 0.0 else t.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return
        feeText = t
        edit { fee = value }
    }

    fun setFlag(flag: Int, on: Boolean) = edit { setFlag(flag, on) }
    fun setAccount(first: Boolean, name: String) = edit { BillEditorLogic.setAccount(this, first, name) }
    fun swap() = edit { BillEditorLogic.swap(this) }

    /** 确认时需要写入的"记住"副作用 */
    fun shouldRememberCategory() = rememberCategory && bill.hasValidCategory() &&
        (initialCateName != bill.cateName || rememberTime || !rememberedByDefault)

    fun shouldRememberAsset() = features.assetManage && rememberAsset &&
        (!assetRememberedByDefault || baseline.accountNameFrom != bill.accountNameFrom || baseline.accountNameTo != bill.accountNameTo)
}
