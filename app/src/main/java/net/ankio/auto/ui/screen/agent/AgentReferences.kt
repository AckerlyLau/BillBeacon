/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Receipt
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.sheet.ThemeBottomSheet

private val RefKind.display get() = when (this) {
    RefKind.IMAGE -> R.string.agent_ref_image to Icons.Outlined.Image
    RefKind.FILE -> R.string.agent_ref_file to Icons.Outlined.Description
    RefKind.SMS -> R.string.agent_ref_sms to Icons.Outlined.Sms
    RefKind.NOTIFICATION -> R.string.agent_ref_notification to Icons.Outlined.Notifications
    RefKind.RAW -> R.string.agent_ref_raw to Icons.Outlined.Inbox
    RefKind.BILL -> R.string.agent_ref_bill to Icons.Outlined.Receipt
    RefKind.ANALYSIS -> R.string.agent_ref_analysis to Icons.Outlined.BarChart
    RefKind.SCENE -> R.string.agent_ref_scene to Icons.Outlined.Layers
}

@Composable
private fun ReferenceImage(bytes: ByteArray, thumbnail: Boolean) {
    val bitmap by produceState<ImageBitmap?>(null, bytes, thumbnail) {
        value = withContext(Dispatchers.Default) {
            val options = BitmapFactory.Options().apply { inSampleSize = if (thumbnail) 8 else 1 }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
        }
    }
    val shape = RoundedCornerShape(if (thumbnail) 8.dp else 14.dp)
    val frame = if (thumbnail) Modifier.size(30.dp) else Modifier.fillMaxWidth().heightIn(max = 540.dp)
    Box(frame.clip(shape).background(AnkioTheme.design.colors.tonalLow)) {
        bitmap?.let {
            Image(it, stringResource(R.string.agent_ref_image), Modifier.fillMaxWidth()
                .testTag(if (thumbnail) "agent:ref:thumb" else "agent:ref:photo"),
                contentScale = if (thumbnail) ContentScale.Crop else ContentScale.Fit)
        }
    }
}

/** 记录 ID 仍按工具约定传递，界面使用用户熟悉的来源名称。 */
@Composable
internal fun ContextRef.displaySource(): String = when (kind) {
    RefKind.BILL, RefKind.RAW -> source
        .replace("appDataId=", stringResource(R.string.entry_ref_sample) + " #")
        .replace("localBillId=", stringResource(R.string.buffer_local) + " #")
        .replace("remoteBillId=", stringResource(R.string.buffer_remote) + " #")
        .replace("externalBillId=", stringResource(R.string.agent_ref_mirror) + " #")
        .replace("refundId=", stringResource(R.string.refund) + " #")
    else -> source
}

/** 草稿与历史气泡共用同一预览。仅草稿提供移除动作。 */
@Composable
internal fun ReferenceStrip(refs: List<ContextRef>, remove: ((ContextRef) -> Unit)? = null) {
    if (refs.isEmpty()) return
    val d = AnkioTheme.design
    val focus = LocalFocusManager.current
    val draft = remove != null
    val prefix = if (draft) "agent:ref" else "agent:sent-ref"
    var preview by remember { mutableStateOf<ContextRef?>(null) }
    preview?.takeIf { it in refs }?.let { ref -> ReferencePreview(ref) { preview = null } }
    LazyRow(
        Modifier.fillMaxWidth().testTag("$prefix:strip"),
        horizontalArrangement = Arrangement.spacedBy(8.dp, if (draft) Alignment.Start else Alignment.End),
    ) {
        itemsIndexed(refs) { i, ref ->
            val (kind, icon) = ref.kind.display
            val title = ref.title.ifBlank { stringResource(kind) }
            Row(Modifier.clip(RoundedCornerShape(16.dp)).background(d.colors.tonal),
                verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.testTag("$prefix:$i").clickable(role = Role.Button,
                        onClickLabel = stringResource(R.string.agent_ref_view)) {
                        focus.clearFocus()
                        preview = ref
                    }.heightIn(min = 46.dp).padding(start = 10.dp, end = if (draft) 0.dp else 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (ref.jpeg != null) ReferenceImage(ref.jpeg, thumbnail = true)
                    else ThemeIcon(icon, null, Modifier.size(18.dp), d.colors.accent)
                    ThemeText(title, d.type.rowSub, d.colors.text, Modifier.widthIn(max = 156.dp)
                        .padding(vertical = 5.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (remove != null) ThemeIconButton({ remove(ref) },
                    Modifier.size(46.dp).testTag("agent:ref:remove:$i")) {
                    ThemeIcon(Icons.Filled.Close, stringResource(R.string.agent_ref_remove, title),
                        Modifier.size(17.dp), d.colors.muted)
                }
            }
        }
    }
}

@Composable
private fun ReferencePreview(ref: ContextRef, dismiss: () -> Unit) {
    val d = AnkioTheme.design
    val (kind, icon) = ref.kind.display
    val maxHeight = LocalConfiguration.current.screenHeightDp.dp * .72f
    ThemeBottomSheet(onDismissRequest = dismiss) { close ->
        Row(Modifier.fillMaxWidth().testTag("agent:ref:preview"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ThemeIcon(icon, null, Modifier.size(21.dp), d.colors.accent)
            ThemeText(stringResource(kind), d.type.sectionLabel, d.colors.accent, Modifier.weight(1f))
            ThemeIconButton(close, Modifier.testTag("agent:ref:close")) {
                ThemeIcon(Icons.Filled.Close, stringResource(R.string.close), Modifier.size(22.dp), d.colors.text)
            }
        }
        Column(Modifier.fillMaxWidth().heightIn(max = maxHeight).verticalScroll(rememberScrollState())
            .padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (ref.title.isNotBlank()) ThemeText(ref.title, d.type.cardTitle, d.colors.text)
            if (ref.source.isNotBlank()) ThemeText(ref.displaySource(), d.type.rowSub, d.colors.muted)
            if (ref.truncated) ThemeText(stringResource(R.string.agent_ref_limited), d.type.rowSub, d.colors.warm)
            if (ref.jpeg != null) ReferenceImage(ref.jpeg, thumbnail = false)
            val content = when {
                ref.missingImage -> stringResource(R.string.agent_ref_missing_image)
                ref.jpeg != null -> stringResource(R.string.agent_ref_image_notice)
                else -> ref.text
            }
            ThemeText(content, d.type.body, d.colors.text, Modifier.fillMaxWidth()
                .background(d.colors.tonalLow, RoundedCornerShape(14.dp)).padding(14.dp))
        }
    }
}
