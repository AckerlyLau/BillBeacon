/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.bill

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.google.gson.JsonParser
import net.ankio.auto.R
import net.ankio.auto.http.api.AppDataAPI
import net.ankio.auto.ui.screen.billeditor.BillSources
import net.ankio.auto.ui.screen.billeditor.billTypeLabel
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.SheetTitle
import net.ankio.auto.ui.screen.common.displayCurrencyCode
import net.ankio.auto.ui.screen.intro.ai.AiNotice
import net.ankio.auto.ui.screen.sheet.FormSheetLayout
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.DateUtils
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.sheet.ThemeBottomSheet
import org.ezbook.server.analysis.CategoryTrace
import org.ezbook.server.analysis.decisionTrace
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import kotlin.math.roundToInt

/** 显示当时的决策，不用现在的规则重算，也不从另一侧的账单取原文。 */
internal class DecisionBill(
    val bill: BillInfoModel,
    val remote: ExternalBillModel? = null,
    val sourceId: Long = bill.appDataId,
    val trace: CategoryTrace? = null,
)

internal fun BufferEntry.decisionBill() = when (this) {
    is BufferEntry.Local -> DecisionBill(bill)
    is BufferEntry.DuplicateReview -> DecisionBill(displayBill, external, appDataId, categoryTrace)
    is BufferEntry.CategoryReview -> DecisionBill(displayBill, external, appDataId, suggestedPatch.categoryTrace)
}

internal fun BufferEntry.Merged.mergedSide(winner: Boolean): DecisionBill {
    val bill = if (winner) audit.winnerSnapshot else audit.loserSnapshot
    val remote = (audit.winnerSide == "remote") == winner
    if (!remote) return DecisionBill(bill)
    return DecisionBill(bill, external, bill.appDataId.takeIf { it > 0 } ?: appDataId,
        if (winner) suggestedPatch.categoryTrace else null)
}

@Composable
internal fun BillDecisionDetailSheet(item: DecisionBill, onDismiss: () -> Unit) {
    val d = AnkioTheme.design
    val bill = item.bill
    val trace = remember(item) {
        item.trace ?: bill.takeIf { it.categoryTrace.isNotBlank() }?.decisionTrace()
    }
    ThemeBottomSheet(onDismissRequest = onDismiss) {
        FormSheetLayout(actions = {
            ThemeSecondaryButton(onDismiss, stringResource(R.string.close),
                Modifier.fillMaxWidth().testTag("buffer:detail:close"))
        }, spacing = 10.dp) {
            // 弹窗有独立的组合。让来源查询与读取它的正文同时挂载和销毁。
            val source by produceState<AppDataModel?>(null, item.sourceId) {
                if (item.sourceId > 0) value = AppDataAPI.get(item.sourceId)
            }
            SheetTitle(stringResource(R.string.buffer_details), Modifier.testTag("buffer:detail"))
            val amount = BillTool.formatAmount(bill.money) + " " + bill.displayCurrencyCode()
            ThemeText(listOf(stringResource(billTypeLabel(bill.type)), amount, bill.cateName)
                .filter(String::isNotBlank).joinToString(" · "), d.type.rowTitle, d.colors.text)
            ThemeText(listOf(DateUtils.stampToDate(bill.time), bill.bookName)
                .filter(String::isNotBlank).joinToString(" · "), d.type.rowSub, d.colors.muted)
            val details = listOf(bill.shopName, bill.shopItem, bill.remark).filter(String::isNotBlank).distinct()
            if (details.isNotEmpty()) ThemeText(details.joinToString(" · "),
                d.type.rowSub.copy(lineBreak = LineBreak.Heading), d.colors.text)
            RowDivider(0.dp)
            ThemeText(stringResource(R.string.decision_source, sourceLabel(item, source)), d.type.body, d.colors.text,
                Modifier.testTag("buffer:detail:source"))
            val model = trace?.recognitionModel.orEmpty().ifBlank {
                if (bill.generateByAi()) bill.ruleName.removeSuffix(" 生成") else ""
            }
            val rule = bill.ruleName.ifBlank { if (item.remote == null) source?.rule.orEmpty() else "" }
            if (model.isNotBlank()) {
                ThemeText(stringResource(R.string.decision_recognition_model, model), d.type.rowSub, d.colors.text)
            } else if (rule.isNotBlank()) {
                ThemeText(stringResource(R.string.review_match, rule), d.type.rowSub, d.colors.text)
            }
            OriginalBill(item, source)
            RowDivider(0.dp)
            CategoryDecision(trace)
        }
    }
}

@Composable
private fun sourceLabel(item: DecisionBill, data: AppDataModel?): String {
    if (item.remote != null) return stringResource(R.string.buffer_yimu)
    val app = data?.app.orEmpty().ifBlank { item.bill.app }
    val name = when (app) {
        "com.android.phone", "com.android.mms", "com.google.android.apps.messaging" -> stringResource(R.string.rule_app_sms)
        "com.tencent.mm" -> stringResource(R.string.rule_app_wechat)
        "com.eg.android.AlipayGphone" -> stringResource(R.string.rule_app_alipay)
        "cmb.pb" -> stringResource(R.string.rule_app_cmb)
        "com.unionpay" -> stringResource(R.string.rule_app_unionpay)
        else -> item.bill.channel.ifBlank { app }
    }
    val medium = when {
        data?.type == DataType.OCR -> stringResource(R.string.data_type_ocr)
        data?.type == DataType.NOTICE && name != stringResource(R.string.rule_app_sms) -> stringResource(R.string.data_type_notice)
        else -> ""
    }
    return listOf(name, medium, item.bill.channel).filter(String::isNotBlank).distinct().joinToString(" · ")
        .ifBlank { stringResource(R.string.buffer_recognition) }
}

@Composable
private fun OriginalBill(item: DecisionBill, source: AppDataModel?) {
    val d = AnkioTheme.design
    if (item.remote == null && item.sourceId <= 0) {
        if (item.bill.id > 0) BillSources(listOf(item.bill), "buffer:detail:original")
        return
    }
    var expanded by remember(item) { mutableStateOf(false) }
    CompactActionButton(if (expanded) R.string.review_hide_sources else R.string.review_sources,
        ActionTone.SECONDARY, "buffer:detail:original") { expanded = !expanded }
    if (!expanded) return
    val raw = source?.data.orEmpty()
    item.remote?.let { row ->
        // 两笔均已写入一木时，复核记录可能转存到保留的镜像。旧单编号要从原始来源取。
        val remote = remember(item, raw) {
            val original = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
            fun field(key: String) = original?.get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val id = field("remoteId")
            if (id.isBlank() || id == row.remoteId) row
            else row.copy(remoteId = id, location = field("location"), refundedAmount = 0.0)
        }
        RemoteDetails(remote, item.bill)
    }
    if (raw.isNotBlank()) {
        ThemeText(stringResource(R.string.decision_raw), d.type.caption, d.colors.muted)
        SelectionContainer {
            ThemeText(raw, d.type.rowSub, d.colors.text, Modifier.testTag("buffer:detail:raw"))
        }
    } else if (item.remote == null) ThemeText(stringResource(R.string.buffer_missing_source), d.type.rowSub, d.colors.muted)
}

@Composable
private fun CategoryDecision(trace: CategoryTrace?) {
    val d = AnkioTheme.design
    val mapped = trace != null && trace.mappedFrom.isNotBlank() && trace.mappedTo.isNotBlank()
    val arbitration = trace?.arbitration == true
    val label = when (trace?.method) {
        "rule" -> if (mapped) R.string.decision_rule_mapped else R.string.decision_rule
        "cloud_rule" -> if (mapped) R.string.decision_cloud_mapped else R.string.decision_cloud_rule
        "mapping" -> R.string.decision_mapping
        "ai" -> if (arbitration) R.string.decision_arbitration else R.string.decision_ai
        "manual" -> R.string.decision_manual
        "uncertain" -> R.string.uncertain_bill_decision
        "fallback" -> R.string.decision_fallback
        else -> R.string.decision_unknown
    }
    ThemeText(stringResource(label), d.type.rowTitle, d.colors.accent, Modifier.testTag("buffer:detail:method"))
    if (trace == null) return
    if (trace.method != "uncertain" && trace.rule.isNotBlank()) {
        val conditions = trace.rule.replace(" && ", " ${stringResource(R.string.and)} ")
            .replace(" || ", " ${stringResource(R.string.or)} ")
        ThemeText(conditions, d.type.body.copy(lineBreak = LineBreak.Heading), d.colors.text)
    }
    if (mapped) {
        ThemeText("${trace.mappedFrom} → ${trace.mappedTo}", d.type.body, d.colors.text)
    }
    if (trace.aiModel.isNotBlank()) {
        ThemeText(stringResource(R.string.decision_model, trace.aiModel), d.type.rowSub, d.colors.text)
    }
    if (arbitration) {
        Column(Modifier.fillMaxWidth().testTag("buffer:detail:directions")
            .background(d.colors.tonalLow, RoundedCornerShape(12.dp)).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val missing = stringResource(R.string.bill_uncategorized)
            ThemeText(stringResource(R.string.decision_local_category, trace.localCategory.ifBlank { missing }), d.type.body, d.colors.text)
            ThemeText(stringResource(R.string.decision_yimu_category, trace.yimuCategory.ifBlank { missing }), d.type.body, d.colors.text)
        }
    }
    if (trace.originalCategory.isNotBlank() && (!arbitration || trace.originalCategory != trace.yimuCategory)) {
        ThemeText(stringResource(if (trace.method == "ai") R.string.decision_reference else R.string.decision_original,
            trace.originalCategory), d.type.rowSub, d.colors.muted)
    }
    if (trace.result.isNotBlank()) {
        ThemeText(stringResource(R.string.decision_result, trace.result), d.type.body, d.colors.text)
    }
    if (trace.reason.isNotBlank()) {
        val explanation = when (trace.reason) {
            "empty_catalog" -> stringResource(R.string.decision_empty_catalog)
            "invalid_category" -> stringResource(R.string.decision_invalid_category)
            else -> AiNotice.from(trace.reason, R.string.ai_failure_service).text()
        }
        ThemeText(explanation, d.type.rowSub.copy(lineBreak = LineBreak.Heading), d.colors.text)
    }
    if (trace.similar.isEmpty()) {
        if (trace.method == "ai") ThemeText(stringResource(R.string.decision_no_similar), d.type.rowSub, d.colors.muted)
        return
    }
    ThemeText(stringResource(R.string.decision_similar), d.type.rowTitle, d.colors.text)
    trace.similar.take(10).forEachIndexed { index, row ->
        Column(Modifier.fillMaxWidth().testTag("buffer:similar:$index")
            .background(d.colors.bg, RoundedCornerShape(10.dp)).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ThemeText(listOf(row.category, stringResource(R.string.decision_similarity, (row.similarity * 100).roundToInt()))
                .filter(String::isNotBlank).joinToString(" · "), d.type.body, d.colors.accent)
            ThemeText(listOf(row.detail, BillTool.formatAmount(row.amount)).filter(String::isNotBlank).joinToString(" · "),
                d.type.body, d.colors.text)
            ThemeText(listOf(row.dateTime, row.book, row.channel).filter(String::isNotBlank).joinToString(" · "),
                d.type.rowSub, d.colors.muted)
        }
    }
}
