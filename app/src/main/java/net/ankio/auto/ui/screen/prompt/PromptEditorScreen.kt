package net.ankio.auto.ui.screen.prompt

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.*
import net.ankio.auto.ui.screen.prefs.PromptEntry
import net.ankio.auto.ui.screen.prefs.promptStats
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeText

private enum class ViewMode(val label: Int, val tag: String) {
    EDIT(R.string.prompt_edit, "prompt:edit"),
    DIFF(R.string.prompt_compare, "prompt:diff"),
    PREVIEW(R.string.prompt_preview, "prompt:preview"),
}

private enum class Confirmation { DISCARD, RESET }

@Composable
internal fun PromptEditorScreen(
    entry: PromptEntry,
    initial: String,
    onBack: () -> Unit,
    onCopy: (String) -> Unit,
    onSave: (String) -> Unit,
) {
    val d = AnkioTheme.design
    val prompt = entry.type
    val start = prompt.effective(initial)
    val field = rememberTextFieldState(start, TextRange.Zero)
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val text = field.text.toString()
    val dirty = text != start
    val stats = LocalContext.current.promptStats(text)
    var mode by rememberSaveable { mutableStateOf(ViewMode.EDIT) }
    var confirmation by rememberSaveable { mutableStateOf<Confirmation?>(null) }
    val focus = LocalFocusManager.current
    fun back() {
        focus.clearFocus()
        if (dirty) confirmation = Confirmation.DISCARD else onBack()
    }
    BackHandler(onBack = ::back)

    Column(Modifier.fillMaxSize().background(d.colors.bg).imePadding()) {
        BackTopBar(stringResource(entry.title), ::back) {
            CompactActionButton(R.string.btn_save, ActionTone.PRIMARY, "prompt:save", enabled = dirty) {
                focus.clearFocus()
                onSave(prompt.stored(text))
            }
            Spacer(Modifier.width(10.dp))
        }
        Column(Modifier.weight(1f).padding(horizontal = d.dimens.pageMargin).padding(bottom = 12.dp)) {
            Segmented(
                ViewMode.entries, mode,
                onSelect = {
                    focus.clearFocus()
                    mode = it
                },
                label = { stringResource(it.label) }, tag = { it.tag },
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                StatusTag(
                    stringResource(if (dirty) R.string.prompt_unsaved else entry.status(text)),
                    if (dirty) d.colors.warm else d.colors.accent,
                    if (dirty) d.colors.warmSoft else d.colors.accentSoft,
                )
                ThemeText(stats, d.type.rowSub, d.colors.muted, Modifier.weight(1f).padding(start = 8.dp))
                val canReset = text != prompt.defaultText
                ThemeIconButton(
                    onClick = {
                        focus.clearFocus()
                        confirmation = Confirmation.RESET
                    },
                    modifier = Modifier.testTag("prompt:reset"), enabled = canReset,
                ) {
                    ThemeIcon(Icons.Outlined.Restore, stringResource(R.string.prompt_reset),
                        tint = if (canReset) d.colors.accent else d.colors.muted.copy(alpha = 0.45f))
                }
                ThemeIconButton(
                    onClick = { onCopy(text) },
                    modifier = Modifier.testTag("prompt:copy"), enabled = text.isNotEmpty(),
                ) {
                    ThemeIcon(Icons.Outlined.ContentCopy, stringResource(R.string.prompt_copy),
                        tint = if (text.isNotEmpty()) d.colors.accent else d.colors.muted.copy(alpha = 0.45f))
                }
            }
            when (mode) {
                ViewMode.EDIT -> NumberedEditor(field, scroll, prompt.appendOnly)
                ViewMode.DIFF -> PromptComparison(prompt, text)
                ViewMode.PREVIEW -> PromptPreview(prompt, text)
            }
        }
    }

    when (confirmation) {
        Confirmation.DISCARD -> ConfirmSheet(
            title = stringResource(R.string.prompt_discard_title),
            message = stringResource(R.string.prompt_discard_message),
            onConfirm = {
                confirmation = null
                onBack()
            },
            onDismiss = { confirmation = null },
            confirmText = stringResource(R.string.prompt_discard),
            cancelText = stringResource(R.string.prompt_keep_editing),
        )
        Confirmation.RESET -> ConfirmSheet(
            title = stringResource(R.string.prompt_reset),
            message = stringResource(if (prompt.appendOnly) R.string.prompt_agent_reset_message else R.string.prompt_reset_message),
            onConfirm = {
                confirmation = null
                mode = ViewMode.EDIT
                field.edit {
                    replace(0, length, prompt.defaultText)
                    selection = TextRange.Zero
                }
                scope.launch { scroll.scrollTo(0) }
            },
            onDismiss = { confirmation = null },
            confirmText = stringResource(R.string.prompt_reset),
            cancelText = stringResource(R.string.prompt_keep_editing),
        )
        null -> Unit
    }
}

@Composable
private fun NumberedEditor(field: TextFieldState, scroll: ScrollState, appendOnly: Boolean) {
    val d = AnkioTheme.design
    val numbers = rememberTextMeasurer(cacheSize = 64)
    val numberStyle = d.type.caption.copy(fontFamily = FontFamily.Monospace, color = d.colors.muted)
    val style = d.type.body.copy(fontFamily = FontFamily.Monospace, lineHeight = 22.sp, color = d.colors.text)
    var readLayout by remember { mutableStateOf<() -> TextLayoutResult?>({ null }) }
    Row(Modifier.fillMaxSize().clip(RoundedCornerShape(d.dimens.cardRadius)).background(d.colors.card)) {
        // 使用正文的实际排版基线，软换行不产生新行号，滚动只重绘可见区域。
        Canvas(Modifier.width(40.dp).fillMaxHeight().background(d.colors.tonalLow)
            .padding(vertical = 14.dp).clipToBounds()) {
            val layout = readLayout() ?: return@Canvas
            val top = scroll.value.toFloat()
            val first = layout.getLineForVerticalPosition(top)
            val last = layout.getLineForVerticalPosition(top + size.height)
            var number = 0
            for (i in 0..last) {
                val offset = layout.getLineStart(i)
                if (offset > 0 && layout.layoutInput.text[offset - 1] != '\n') continue
                number++
                if (i < first) continue
                val label = numbers.measure(number.toString(), numberStyle)
                drawText(label, topLeft = Offset(
                    size.width - 8.dp.toPx() - label.size.width,
                    layout.getLineBaseline(i) - top - label.firstBaseline,
                ))
            }
        }
        Box(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 14.dp)) {
            if (field.text.isBlank()) {
                ThemeText(
                    stringResource(if (appendOnly) R.string.prompt_agent_placeholder else R.string.prompt_blank),
                    d.type.body, d.colors.muted,
                )
            }
            BasicTextField(
                state = field,
                modifier = Modifier.fillMaxSize().testTag("prompt:field"),
                scrollState = scroll,
                textStyle = style,
                cursorBrush = SolidColor(d.colors.accent),
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                onTextLayout = { readLayout = it },
            )
        }
    }
}
