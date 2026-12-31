/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.billeditor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.google.gson.JsonParser
import net.ankio.auto.R
import net.ankio.auto.http.api.AppDataAPI
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.utils.DateUtils
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.tools.runCatchingExceptCancel

internal suspend fun linkedParents(
    remoteId: String,
    endpointChangedAt: Long = PrefManager.yimuEndpointChangedAt,
) = runCatchingExceptCancel {
    YiMuMcpAPI.linkedLocalBills(remoteId, endpointChangedAt).distinctBy { it.id }
}.getOrDefault(emptyList())

private class Source(val id: Long, val header: String, val rule: String, val text: String)

/** 短信与通知常以 JSON 封装。显示原始字段和换行，不使用列表预览的压缩文本。 */
private fun sourceText(raw: String): String {
    if (!raw.trimStart().startsWith('{')) return raw
    val fields = runCatching { JsonParser.parseString(raw).asJsonObject.entrySet() }.getOrNull() ?: return raw
    return fields.joinToString("\n") { (name, value) ->
        val text = if (value.isJsonPrimitive) value.asString else value.toString()
        "$name  $text"
    }.ifEmpty { raw }
}

private suspend fun readSources(parents: List<BillInfoModel>): List<Source> = buildList {
    val seen = mutableSetOf<Long>()
    for (parent in parents) {
        for (bill in listOf(parent) + BillAPI.getBillByGroup(parent.id)) {
            val id = bill.appDataId
            if (id > 0 && !seen.add(id)) continue
            val data = if (id > 0) AppDataAPI.get(id) else null
            val header = listOf(
                DateUtils.stampToDate(data?.time?.takeIf { it > 0 } ?: bill.time),
                bill.channel.ifBlank { data?.app.orEmpty() },
            ).filter(String::isNotBlank).joinToString(" · ")
            val rules = listOf(bill.ruleName, data?.rule.orEmpty()).filter(String::isNotBlank).distinct()
            add(Source(id, header, rules.joinToString(" · "), sourceText(data?.data.orEmpty())))
        }
    }
}

/** 仅展开时读取原文。父账单没有来源编号时，仍需继续查找其名下的合并子单。 */
@Composable
internal fun BillSources(parents: List<BillInfoModel>, tag: String) {
    if (parents.isEmpty()) return
    var open by remember(parents) { mutableStateOf(false) }
    CompactActionButton(if (open) R.string.review_hide_sources else R.string.review_sources,
        ActionTone.SECONDARY, tag) { open = !open }
    if (!open) return
    val rows by produceState<List<Source>?>(null, parents) { value = readSources(parents) }
    val d = AnkioTheme.design
    if (rows == null) ThemeText(stringResource(R.string.loading), d.type.rowSub, d.colors.muted)
    rows?.forEach { row ->
        RowDivider(0.dp)
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ThemeText(row.header, d.type.caption, d.colors.muted)
            if (row.rule.isNotBlank()) ThemeText(stringResource(R.string.review_match, row.rule), d.type.rowSub, d.colors.accent)
            SelectionContainer {
                ThemeText(row.text.ifBlank { stringResource(R.string.buffer_missing_source) },
                    d.type.body, d.colors.text, Modifier.testTag("source:raw:${row.id}"))
            }
        }
    }
}
