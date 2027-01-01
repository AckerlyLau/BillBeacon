/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.service.NotificationService
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.sheet.ThemeBottomSheet
import org.ezbook.server.tools.runCatchingExceptCancel

private enum class PickerSource(val kind: RefKind, val label: Int, val icon: ImageVector) {
    PHOTOS(RefKind.IMAGE, R.string.picker_photos, Icons.Outlined.Image),
    FILE(RefKind.FILE, R.string.agent_ref_file, Icons.Outlined.Description),
    SMS(RefKind.SMS, R.string.picker_sms, Icons.Outlined.Sms),
    NOTIFICATIONS(RefKind.NOTIFICATION, R.string.picker_notifications, Icons.Outlined.Notifications),
    RAW(RefKind.RAW, R.string.agent_ref_raw, Icons.Outlined.Inbox),
    BILLS(RefKind.BILL, R.string.picker_bills, Icons.AutoMirrored.Outlined.ReceiptLong),
}

@Composable
internal fun AgentAttachmentPicker(
    scenes: List<ContextRef>,
    remaining: Int,
    remainingImages: Int,
    onAdd: (List<ContextRef>) -> Unit,
    onDismiss: () -> Unit,
) {
    val d = AnkioTheme.design
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val slots = remaining.coerceIn(0, MAX_REFS)
    val photos = remainingImages.coerceIn(0, minOf(slots, MAX_IMAGES))
    var page by remember { mutableStateOf<PickerSource?>(null) }
    var error by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }

    fun read(message: Int, block: () -> List<ContextRef>) {
        loading = true
        scope.launch {
            val result = runCatchingExceptCancel { withContext(Dispatchers.IO) { block() } }
            loading = false
            result.onSuccess(onAdd).onFailure { error = message }
        }
    }
    fun importImages(uris: List<Uri>) {
        if (uris.isEmpty() || photos == 0) return
        read(R.string.picker_photo_error) {
            uris.distinct().take(photos).mapIndexed { index, uri ->
                val title = context.getString(R.string.picker_photo_name, MAX_IMAGES - remainingImages + index + 1)
                AgentPickerMedia.image(context.contentResolver, uri, title)
            }
        }
    }
    val single = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) {
        if (it != null) importImages(listOf(it))
    }
    val multiple = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(photos.coerceAtLeast(2)), ::importImages
    )
    val document = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && slots > 0) read(R.string.picker_file_error) {
            listOf(AgentPickerMedia.document(context.contentResolver, uri, context.getString(R.string.agent_ref_file)))
        }
    }
    val sms = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        page = PickerSource.SMS
    }
    fun open(source: PickerSource) {
        error = 0
        runCatching {
            when (source) {
                PickerSource.PHOTOS -> {
                    val request = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    if (photos == 1) single.launch(request) else multiple.launch(request)
                }
                PickerSource.FILE -> document.launch(AgentPickerMedia.mimeTypes)
                PickerSource.SMS -> if (!context.canReadSms()) {
                    sms.launch(Manifest.permission.READ_SMS)
                } else page = source
                else -> page = source
            }
        }.onFailure { error = R.string.picker_unavailable }
    }

    ThemeBottomSheet(onDismissRequest = onDismiss) { dismiss ->
        val current = page
        Column(
            Modifier.fillMaxWidth().fillMaxHeight(.84f).testTag("agent:picker"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (current != null) {
                    ThemeIconButton({ page = null }, Modifier.testTag("agent:picker:back")) {
                        ThemeIcon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.a11y_back), tint = d.colors.text)
                    }
                }
                Column(Modifier.weight(1f)) {
                    ThemeText(stringResource(current?.label ?: R.string.agent_ref_add), d.type.subPageTitle, d.colors.text)
                    if (current == null) ThemeText(
                        if (slots == 0) stringResource(R.string.picker_limit)
                        else stringResource(R.string.picker_capacity, slots, photos), d.type.rowSub, d.colors.muted
                    )
                }
                ThemeIconButton(dismiss, Modifier.testTag("agent:picker:close")) {
                    ThemeIcon(Icons.Filled.Close, stringResource(R.string.close), tint = d.colors.muted)
                }
            }
            if (current == null) {
                if (loading) ThemeText(stringResource(R.string.loading), d.type.body, d.colors.accent)
                if (error != 0) ThemeText(stringResource(error), d.type.body, d.colors.danger,
                    Modifier.testTag("agent:picker:error"))
                PickerMenu(scenes, !loading && slots > 0, photos > 0, ::open) { onAdd(listOf(it)) }
            } else key(current) {
                PickerAccess(current.kind) { PickerRecords(current.kind, slots, onAdd) }
            }
        }
    }
}

@Composable
private fun PickerMenu(
    scenes: List<ContextRef>, enabled: Boolean, allowImages: Boolean,
    open: (PickerSource) -> Unit, addScene: (ContextRef) -> Unit,
) {
    val d = AnkioTheme.design
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (pair in PickerSource.entries.chunked(2)) {
            val heading = when (pair.first()) {
                PickerSource.PHOTOS -> R.string.picker_device
                PickerSource.RAW -> R.string.picker_records
                else -> null
            }
            if (heading != null) ThemeText(stringResource(heading), d.type.sectionLabel, d.colors.muted,
                Modifier.padding(top = 6.dp))
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (item in pair) {
                    PickerTile(item.kind.key, stringResource(item.label), item.icon,
                        enabled && (allowImages || item != PickerSource.PHOTOS)) { open(item) }
                }
            }
        }
        if (scenes.isNotEmpty()) {
            ThemeText(stringResource(R.string.picker_scenes), d.type.sectionLabel, d.colors.muted, Modifier.padding(top = 6.dp))
            scenes.chunked(2).forEachIndexed { index, pair ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    pair.forEachIndexed { pos, scene ->
                        PickerTile("scene:${index * 2 + pos}", scene.title, null, enabled) { addScene(scene) }
                    }
                }
            }
        }
    }
}

@Composable
private fun RowScope.PickerTile(tag: String, label: String, icon: ImageVector?, enabled: Boolean, click: () -> Unit) {
    val d = AnkioTheme.design
    val foreground = if (enabled) d.colors.accent else d.colors.muted
    Row(
        Modifier.weight(1f).fillMaxHeight().heightIn(min = 52.dp)
            .clip(RoundedCornerShape(d.dimens.fieldRadius))
            .background(if (icon == null) d.colors.tonal else d.colors.tonalLow)
            .testTag("agent:picker:$tag").clickable(enabled = enabled, role = Role.Button, onClick = click)
            .padding(horizontal = if (icon == null) 6.dp else 10.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) ThemeIcon(icon, null, Modifier.size(20.dp), foreground)
        ThemeText(label, d.type.body,
            if (enabled && icon != null) d.colors.text else foreground)
    }
}

@Composable
private fun PickerAccess(kind: RefKind, content: @Composable () -> Unit) {
    val context = LocalContext.current
    fun allowed() = when (kind) {
        RefKind.SMS -> context.canReadSms()
        RefKind.NOTIFICATION -> NotificationService.hasPermission()
        else -> true
    }
    var granted by remember { mutableStateOf(allowed()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { granted = allowed() }
    if (granted) {
        content()
        return
    }
    val d = AnkioTheme.design
    var failed by remember { mutableStateOf(false) }
    Column(Modifier.verticalScroll(rememberScrollState()).testTag("agent:picker:permission"),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        ThemeText(stringResource(if (kind == RefKind.SMS) R.string.picker_sms_permission else R.string.picker_notice_permission),
            d.type.body, d.colors.text)
        if (failed) ThemeText(stringResource(R.string.picker_unavailable), d.type.body, d.colors.danger)
        ThemeSecondaryButton({
            failed = runCatching {
                if (kind == RefKind.NOTIFICATION) NotificationService.startPermissionActivity(context)
                else context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null)))
            }.isFailure
        }, stringResource(R.string.picker_settings), Modifier.testTag("agent:picker:settings"))
    }
}
