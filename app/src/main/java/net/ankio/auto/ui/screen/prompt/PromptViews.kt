package net.ankio.auto.ui.screen.prompt

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.DesignChip
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.analysis.PromptExamples
import org.ezbook.server.settings.AiPrompt

@Composable
internal fun PromptComparison(original: String, draft: String) {
    val d = AnkioTheme.design
    val lines = remember(original, draft) { diffLines(original, draft) }
    val changes = remember(lines) { lines.filter { it.changed } }
    var onlyChanges by rememberSaveable { mutableStateOf(lines.size > 50) }
    val code = d.type.body.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp)
    if (changes.isEmpty()) {
        Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
            ThemeIcon(Icons.Outlined.CheckCircle, null, Modifier.size(36.dp), d.colors.accent)
            Spacer(Modifier.height(10.dp))
            ThemeText(stringResource(R.string.prompt_no_changes), d.type.body, d.colors.muted)
        }
        return
    }
    Column(Modifier.fillMaxSize().clip(RoundedCornerShape(d.dimens.cardRadius)).background(d.colors.card)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ThemeText("+ ${changes.count { it.original == null }}", d.type.rowTitle, d.colors.success)
            Spacer(Modifier.width(16.dp))
            ThemeText("− ${changes.count { it.draft == null }}", d.type.rowTitle, d.colors.danger)
            Spacer(Modifier.weight(1f))
            DesignChip(stringResource(R.string.prompt_changes_only), onlyChanges, "prompt:changesOnly") {
                onlyChanges = !onlyChanges
            }
        }
        key(onlyChanges) {
            LazyColumn(Modifier.fillMaxSize().testTag("prompt:lines"), contentPadding = PaddingValues(bottom = 10.dp)) {
                items(if (onlyChanges) changes else lines) { line ->
                    val (sign, color, background) = when {
                        line.original == null -> Triple("+", d.colors.success, d.colors.successSoft)
                        line.draft == null -> Triple("−", d.colors.danger, d.colors.dangerSoft)
                        else -> Triple("", d.colors.muted, d.colors.card)
                    }
                    Row(Modifier.fillMaxWidth().background(background).padding(horizontal = 12.dp, vertical = 5.dp)) {
                        ThemeText((line.draft ?: line.original).toString(), code, color, Modifier.widthIn(min = 30.dp))
                        ThemeText(sign, code, color, Modifier.width(16.dp))
                        ThemeText(line.text, code, d.colors.text)
                    }
                }
            }
        }
    }
}

@Composable
internal fun PromptPreview(prompt: AiPrompt, draft: String) {
    val d = AnkioTheme.design
    var expanded by rememberSaveable { mutableStateOf(false) }
    val code = d.type.body.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp)
    val hint = when (prompt) {
        AiPrompt.BILL -> R.string.prompt_bill_fields
        AiPrompt.ASSET -> R.string.prompt_asset_fields
        AiPrompt.CATEGORY -> R.string.prompt_category_fields
        AiPrompt.SUMMARY -> R.string.prompt_summary_fields
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ThemeText(
            stringResource(R.string.prompt_example_hint), d.type.rowSub, d.colors.accent,
            Modifier.fillMaxWidth().background(d.colors.accentSoft, RoundedCornerShape(14.dp)).padding(12.dp),
        )
        DesignCard {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ThemeText(stringResource(R.string.prompt_system), d.type.rowTitle, d.colors.text, Modifier.weight(1f))
                    CompactActionButton(
                        if (expanded) R.string.prompt_collapse else R.string.prompt_expand,
                        ActionTone.SECONDARY, "prompt:expand",
                    ) { expanded = !expanded }
                }
                if (draft.isBlank()) ThemeText(stringResource(R.string.prompt_blank), d.type.rowSub, d.colors.warm)
                ThemeText(
                    prompt.effective(draft), code, d.colors.text, Modifier.testTag("prompt:system"),
                    maxLines = if (expanded) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        InputCard(prompt, hint)
        if (prompt == AiPrompt.BILL) InputCard(prompt, R.string.prompt_image_fields, withImage = true)
    }
}

@Composable
private fun InputCard(prompt: AiPrompt, fields: Int, withImage: Boolean = false) {
    val d = AnkioTheme.design
    val input = remember(prompt, withImage) { PromptExamples.userInput(prompt, withImage) }
    DesignCard {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeText(stringResource(R.string.prompt_user), d.type.rowTitle, d.colors.text)
            ThemeText(stringResource(fields), d.type.rowSub, d.colors.accent)
            ThemeText(
                input, d.type.body.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp), d.colors.text,
                Modifier.testTag(if (withImage) "prompt:ocr" else "prompt:user"),
            )
        }
    }
}
