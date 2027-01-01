/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import net.ankio.auto.R
import net.ankio.auto.http.api.AppDataAPI
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.service.NotificationService
import net.ankio.auto.service.YiMuSentinelCoordinator
import net.ankio.auto.ui.screen.common.displayCurrencyCode
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.yimu.belongsToEndpoint
import org.ezbook.server.ledger.yimu.reviewStatus
import org.ezbook.server.ledger.yimu.toDisplayBill
import org.ezbook.server.tools.LedgerTime

internal enum class PickerFilter(val label: Int) {
    ALL(R.string.data_filter_all),
    UNMATCHED(R.string.data_status_unmatched),
    MATCHED(R.string.data_status_matched),
    MESSAGE(R.string.data_type_app),
    NOTICE(R.string.data_type_notice),
    OCR(R.string.data_type_ocr),
    LOCAL(R.string.picker_local),
    WAITING(R.string.picker_waiting),
    REVIEW(R.string.buffer_reviews),
    EDITED(R.string.buffer_retry_pending),
    SYNCED(R.string.picker_synced),
    YIMU(R.string.picker_yimu),
}

internal fun pickerFilters(kind: RefKind) = when (kind) {
    RefKind.RAW -> listOf(
        PickerFilter.ALL, PickerFilter.UNMATCHED, PickerFilter.MATCHED,
        PickerFilter.MESSAGE, PickerFilter.NOTICE, PickerFilter.OCR
    )
    RefKind.BILL -> listOf(
        PickerFilter.ALL, PickerFilter.LOCAL, PickerFilter.WAITING, PickerFilter.REVIEW,
        PickerFilter.EDITED, PickerFilter.SYNCED, PickerFilter.YIMU
    )
    else -> emptyList()
}

internal class PickerRow(val key: String, val ref: ContextRef) {
    fun matches(query: String): Boolean = query.isBlank() || ref.title.contains(query, true) ||
        ref.text.contains(query, true) || ref.source.contains(query, true)
}

internal class PickerPage(val rows: List<PickerRow>, val more: Boolean = false)

internal fun Context.canReadSms() =
    checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED

/** 仅在用户进入对应来源时调用。界面、搜索与选择全程使用清洗后的引用。 */
internal fun Context.inboxRows(): List<PickerRow> {
    check(canReadSms())
    val sms = Telephony.Sms.Inbox.CONTENT_URI
    val columns = arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.DATE, Telephony.Sms.BODY)
    return checkNotNull(contentResolver.query(sms, columns, null, null, "${Telephony.Sms.DATE} DESC")).use {
        buildList {
            while (size < 100 && it.moveToNext()) {
                val body = it.getString(3).orEmpty()
                if (body.isBlank()) continue
                val sender = it.getString(1).orEmpty().ifBlank { getString(R.string.picker_sms) }
                val ref = ContextRef.text(RefKind.SMS, sender, body, LedgerTime.MINUTE.format(it.getLong(2)))
                add(PickerRow("sms:${it.getLong(0)}", ref))
            }
        }
    }
}

internal fun notificationRows(): List<PickerRow> = checkNotNull(NotificationService.pickerNotifications()).map {
    val ref = ContextRef.text(RefKind.NOTIFICATION, it.title.ifBlank { it.app }, it.body.ifBlank { it.title },
        "${it.app} · ${LedgerTime.MINUTE.format(it.time)}")
    PickerRow("notice:${it.key}:${it.time}", ref)
}

private const val PAGE_SIZE = 24

internal suspend fun Context.rawPage(filter: PickerFilter, query: String, page: Int): PickerPage {
    val type = when (filter) {
        PickerFilter.MESSAGE -> DataType.DATA.name
        PickerFilter.NOTICE -> DataType.NOTICE.name
        PickerFilter.OCR -> DataType.OCR.name
        else -> null
    }
    val matched = when (filter) {
        PickerFilter.MATCHED -> true
        PickerFilter.UNMATCHED -> false
        else -> null
    }
    val samples = AppDataAPI.referenceSamples(type = type, matched = matched, keyword = query,
        limit = PAGE_SIZE + 1, offset = (page - 1) * PAGE_SIZE)
    val rows = samples.take(PAGE_SIZE).map { sample ->
        val status = getString(if (sample.match) R.string.data_status_matched else R.string.data_status_unmatched)
        val channel = captureChannel(sample.type)
        val source = "appDataId=${sample.id} · ${LedgerTime.MINUTE.format(sample.time)} · $channel"
        val ref = ContextRef.text(RefKind.RAW, "${sample.app.ifBlank { channel }} · $status", sample.data, source)
        PickerRow("raw:${sample.id}", ref)
    }
    return PickerPage(rows, samples.size > PAGE_SIZE)
}

internal fun Context.captureChannel(type: String) = getString(when (type) {
    DataType.NOTICE.name -> R.string.data_type_notice
    DataType.OCR.name -> R.string.data_type_ocr
    else -> R.string.data_type_app
})

internal fun selectedMirrorEndpoint(): Long? =
    if (PrefManager.bookApp == YiMuSentinelCoordinator.PACKAGE) PrefManager.yimuEndpointChangedAt else null

// 先分批读、脱敏，再在可见字段中查找。取够一页就停止读取，避免一次加载多年账单。
private fun <T> batches(load: suspend (size: Int, offset: Int) -> List<T>) = flow {
    var offset = 0
    val size = PAGE_SIZE * 2
    do {
        val rows = load(size, offset)
        for (row in rows) emit(row)
        offset += rows.size
    } while (rows.size == size)
}

/** 本地只取父单。一木仅查当前端点的镜像，复核与普通流水分开标注，不向一木发请求。 */
internal suspend fun Context.billPage(filter: PickerFilter, query: String, page: Int, endpoint: Long?): PickerPage {
    val limit = PAGE_SIZE * page + 1
    val local = if (filter == PickerFilter.YIMU || filter == PickerFilter.REVIEW) emptyList() else {
        batches { size, offset -> BillAPI.bufferBills(0, size, offset).getOrThrow() }.mapNotNull { bill ->
            val state = when (bill.state) {
                BillState.Wait2Edit -> PickerFilter.WAITING
                BillState.Edited -> PickerFilter.EDITED
                BillState.Synced -> PickerFilter.SYNCED
            }
            if (filter != PickerFilter.ALL && filter != PickerFilter.LOCAL && filter != state) return@mapNotNull null
            val id = "localBillId=${bill.id}" + if (bill.appDataId > 0) " · appDataId=${bill.appDataId}" else ""
            val row = billRow(bill, "bill:${bill.id}", getString(state.label), id)
            if (row.matches(query)) bill.time to row else null
        }.take(limit).toList()
    }
    val showMirror = endpoint != null && (filter == PickerFilter.ALL || filter == PickerFilter.REVIEW ||
        filter == PickerFilter.YIMU || filter == PickerFilter.SYNCED)
    val mirror = if (showMirror) {
        batches { size, offset -> YiMuMcpAPI.mirroredBills(0L, Long.MAX_VALUE, size, offset) }
            .mapNotNull { item ->
                if (!item.belongsToEndpoint(endpoint)) return@mapNotNull null
                val review = item.reviewStatus?.awaitingReview == true
                if ((filter == PickerFilter.REVIEW && !review) || (filter == PickerFilter.SYNCED && review)) {
                    return@mapNotNull null
                }
                val state = if (review) R.string.buffer_reviews else R.string.picker_synced
                val label = "${getString(R.string.picker_yimu)} · ${getString(state)}"
                val row = billRow(item.toDisplayBill(), "yimu:${item.id}", label, "remoteBillId=${item.remoteId}")
                if (row.matches(query)) item.time to row else null
            }.take(limit).toList()
    } else emptyList()
    val rows = (local + mirror).sortedByDescending { it.first }.drop((page - 1) * PAGE_SIZE)
    return PickerPage(rows.take(PAGE_SIZE).map { it.second }, rows.size > PAGE_SIZE)
}

private fun Context.billRow(bill: BillInfoModel, key: String, status: String, ids: String): PickerRow {
    val title = "${billHeading(bill)} · $status"
    val details = listOf(
        bill.cateName.ifBlank { getString(R.string.bill_uncategorized) }, bill.shopName, bill.shopItem, bill.remark, bill.bookName,
        listOf(bill.accountNameFrom, bill.accountNameTo).filter(String::isNotBlank).joinToString(" → "),
        bill.tags,
        if (bill.hasFlag(BillInfoModel.FLAG_NOT_COUNT)) getString(R.string.bill_flag_not_count) else "",
        if (bill.hasFlag(BillInfoModel.FLAG_NOT_BUDGET)) getString(R.string.bill_flag_not_budget) else "",
    ).filter(String::isNotBlank).distinct().joinToString(" · ")
    val source = "${LedgerTime.MINUTE.format(bill.time)} · $ids"
    return PickerRow(key, ContextRef.text(RefKind.BILL, title, details, source))
}

internal fun Context.billHeading(bill: BillInfoModel): String {
    val direction = getString(when (bill.type) {
        BillType.Expend -> R.string.type_for_pay
        BillType.Income -> R.string.type_for_income
        BillType.ExpendReimbursement -> R.string.expend_reimbursement
        BillType.IncomeReimbursement -> R.string.income_reimbursement
        BillType.ExpendLending -> R.string.expend_lending
        BillType.IncomeLending -> R.string.income_lending
        BillType.ExpendRepayment -> R.string.expend_repayment
        BillType.IncomeRepayment -> R.string.income_repayment
        BillType.IncomeRefund -> R.string.refund
        BillType.Transfer -> R.string.bill_result_transfer
    })
    val currency = if (bill.currency.isBlank()) PrefManager.baseCurrency else bill.displayCurrencyCode()
    return "$direction ${BillTool.formatAmount(bill.money)} $currency"
}
