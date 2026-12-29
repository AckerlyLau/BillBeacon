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
import net.ankio.auto.ui.screen.common.Segmented
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.agent.systemPrompt
import org.ezbook.server.analysis.PromptExamples
import org.ezbook.server.settings.AiPrompt

@Composable
internal fun PromptComparison(prompt: AiPrompt, draft: String) {
    val d = AnkioTheme.design
    val lines = remember(prompt, draft) {
        diffLines(prompt.defaultText, if (prompt.appendOnly) prompt.stored(draft) else draft)
    }
    val changes = remember(lines) { lines.filter { it.changed } }
    var onlyChanges by rememberSaveable { mutableStateOf(lines.size > 50) }
    val code = d.type.body.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp)
    if (changes.isEmpty()) {
        Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
            ThemeIcon(Icons.Outlined.CheckCircle, null, Modifier.size(36.dp), d.colors.accent)
            Spacer(Modifier.height(10.dp))
            val empty = if (prompt.appendOnly) R.string.prompt_agent_unset else R.string.prompt_no_changes
            ThemeText(stringResource(empty), d.type.body, d.colors.muted)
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
    var native by rememberSaveable { mutableStateOf(true) }
    val effective = prompt.effective(draft)
    val system = remember(prompt, effective, native) {
        if (prompt.appendOnly) systemPrompt(native, effective) else effective
    }
    val code = d.type.body.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp)
    val hint = when (prompt) {
        AiPrompt.BILL -> R.string.prompt_bill_fields
        AiPrompt.ASSET -> R.string.prompt_asset_fields
        AiPrompt.CATEGORY -> R.string.prompt_category_fields
        AiPrompt.SUMMARY -> R.string.prompt_summary_fields
        AiPrompt.AGENT -> R.string.prompt_agent_fields
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ThemeText(
            stringResource(R.string.prompt_example_hint), d.type.rowSub, d.colors.accent,
            Modifier.fillMaxWidth().background(d.colors.accentSoft, RoundedCornerShape(14.dp)).padding(12.dp),
        )
        if (prompt.appendOnly) {
            // 只切换预览，不读取模型配置，也不改变聊天的工具模式。
            Segmented(
                listOf(true, false), native, onSelect = { native = it },
                label = { stringResource(if (it) R.string.prompt_agent_native else R.string.prompt_agent_react) },
                tag = { if (it) "prompt:native" else "prompt:react" },
            )
        }
        DesignCard {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val title = if (prompt.appendOnly) R.string.prompt_agent_system else R.string.prompt_system
                    ThemeText(stringResource(title), d.type.rowTitle, d.colors.text, Modifier.weight(1f))
                    CompactActionButton(
                        if (expanded) R.string.prompt_collapse else R.string.prompt_expand,
                        ActionTone.SECONDARY, "prompt:expand",
                    ) { expanded = !expanded }
                }
                if (draft.isBlank()) {
                    val empty = if (prompt.appendOnly) R.string.prompt_agent_unset else R.string.prompt_blank
                    ThemeText(stringResource(empty), d.type.rowSub, d.colors.warm)
                }
                if (prompt.appendOnly && !expanded) {
                    val scope = if (native) R.string.prompt_agent_native_scope else R.string.prompt_agent_react_scope
                    ThemeText(stringResource(scope), d.type.body, d.colors.text)
                    if (effective.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Column(Modifier.fillMaxWidth().background(d.colors.tonalLow, RoundedCornerShape(12.dp)).padding(12.dp)) {
                            ThemeText(stringResource(R.string.prompt_agent_extra), d.type.rowSub, d.colors.accent)
                            ThemeText(effective, code, d.colors.text, Modifier.testTag("prompt:extra"))
                        }
                    }
                } else {
                    ThemeText(
                        system, code, d.colors.text, Modifier.testTag("prompt:system"),
                        maxLines = if (expanded) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis,
                    )
                }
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
            val title = if (prompt.appendOnly) R.string.prompt_agent_user else R.string.prompt_user
            ThemeText(stringResource(title), d.type.rowTitle, d.colors.text)
            ThemeText(stringResource(fields), d.type.rowSub, d.colors.accent)
            ThemeText(
                input, d.type.body.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp), d.colors.text,
                Modifier.testTag(if (withImage) "prompt:ocr" else "prompt:user"),
            )
        }
    }
}
