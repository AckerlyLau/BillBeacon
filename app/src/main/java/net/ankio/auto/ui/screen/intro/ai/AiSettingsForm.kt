/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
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

package net.ankio.auto.ui.screen.intro.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.inputText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.SectionLabel
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeListPopupColumn
import net.ankio.theme.compat.ThemeListPopupItem
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeSuperListPopup
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.rememberBoundTextFieldState
import org.ezbook.server.ai.AiProtocol

internal val AiProtocol.label: String get() = when (this) {
    AiProtocol.OPENAI_CHAT -> "OpenAI Chat"
    AiProtocol.OPENAI_RESPONSES -> "OpenAI Responses"
    AiProtocol.GEMINI -> "Google Gemini"
    AiProtocol.ANTHROPIC -> "Anthropic Claude"
}

private val AiProtocol.example: String get() = when (this) {
    AiProtocol.OPENAI_CHAT, AiProtocol.OPENAI_RESPONSES -> "https://api.openai.com/v1"
    AiProtocol.GEMINI -> "https://generativelanguage.googleapis.com/v1beta"
    AiProtocol.ANTHROPIC -> "https://api.anthropic.com"
}

@Composable
fun AiSettingsForm(vm: AiViewModel, onTestTools: (() -> Unit)? = null) {
    DisposableEffect(vm) { onDispose { vm.cancelRequest() } }
    AiSettingsFormContent(
        name = vm.draft.name,
        provider = vm.provider,
        token = vm.token,
        apiUri = vm.apiUri,
        model = vm.model,
        models = vm.models,
        testResult = vm.testResult,
        onNameChange = vm::updateName,
        onProviderChange = vm::updateProvider,
        onTokenChange = vm::updateToken,
        onApiUriChange = vm::updateApiUri,
        onModelChange = vm::updateModel,
        onFetchModels = vm::fetchModels,
        onTestTextAi = vm::testTextAi,
        onTestVisionAi = vm::testVisionAi,
        onTestTools = onTestTools,
        loading = vm.isLoading,
        testing = vm.testing,
        fetchError = vm.fetchError,
        keyCleared = vm.keyCleared,
        billing = { AiBillingForm(vm.draft.billing, vm::updateBilling) },
    )
}

@Composable
internal fun AiSettingsFormContent(
    name: String,
    provider: String,
    token: String,
    apiUri: String,
    model: String,
    models: List<String>,
    testResult: AiTestResult?,
    onNameChange: (String) -> Unit,
    onProviderChange: (String) -> Unit,
    onTokenChange: (String) -> Unit,
    onApiUriChange: (String) -> Unit,
    onModelChange: (String) -> Unit,
    onFetchModels: () -> Unit,
    onTestTextAi: () -> Unit,
    onTestVisionAi: () -> Unit,
    loading: Boolean = false,
    fetchError: AiNotice? = null,
    keyCleared: Boolean = false,
    onTestTools: (() -> Unit)? = null,
    testing: Boolean = false,
    billing: @Composable () -> Unit = {},
) {
    val d = AnkioTheme.design
    val protocol = AiProtocol.from(provider)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (onTestTools != null) SectionLabel(stringResource(R.string.ai_profile_details))
        DesignCard {
            Column(Modifier.padding(horizontal = d.dimens.cardPadding)) {
                FormRow(stringResource(R.string.ai_profile_name), AiFormTags.NAME) {
                    InlineField(name, onNameChange, stringResource(R.string.ai_profile_name_hint),
                        label = R.string.ai_profile_name)
                }
                RowDivider(0.dp)
                PopupValue(
                    label = stringResource(R.string.ai_provider_hint),
                    tag = AiFormTags.PROVIDER,
                    value = protocol.label,
                    options = AiProtocol.entries.map { it.label },
                    onValueChange = { selected -> onProviderChange(AiProtocol.entries.first { it.label == selected }.id) },
                )
                RowDivider(0.dp)
                FormRow(stringResource(R.string.setting_bill_one_api_uri), AiFormTags.URI, longValue = true) {
                    InlineField(apiUri, onApiUriChange, protocol.example, keyboard = KeyboardType.Uri,
                        label = R.string.setting_bill_one_api_uri)
                }
                RowDivider(0.dp)
                FormRow(stringResource(R.string.ai_token_hint), AiFormTags.TOKEN) {
                    InlineField(token, onTokenChange, stringResource(R.string.ai_profile_key_hint),
                        password = true, label = R.string.ai_token_hint)
                }
                if (keyCleared || onTestTools != null) {
                    ThemeText(stringResource(if (keyCleared) R.string.ai_key_cleared else R.string.agent_key_note),
                        d.type.caption, d.colors.muted, Modifier.padding(bottom = 10.dp))
                }
                RowDivider(0.dp)
                FormRow(stringResource(R.string.ai_model_hint), AiFormTags.MODEL, longValue = true) {
                    InlineField(model, onModelChange, "model", modifier = Modifier.weight(1f), label = R.string.ai_model_hint)
                    var showModels by remember { mutableStateOf(false) }
                    if (models.isNotEmpty()) {
                        ChoicePopup(showModels, models, onModelChange, { showModels = false }) {
                            ThemeIconButton(onClick = { showModels = true }, modifier = Modifier.size(40.dp)) {
                                ThemeIcon(Icons.Filled.ExpandMore, stringResource(R.string.ai_choose_model),
                                    Modifier.size(20.dp), tint = d.colors.muted)
                            }
                        }
                    }
                    ThemeIconButton(
                        onClick = { showModels = true; onFetchModels() }, enabled = !loading,
                        modifier = Modifier.size(44.dp).testTag(AiFormTags.FETCH)
                            .semantics(mergeDescendants = true) { if (loading) disabled() },
                    ) {
                        ThemeIcon(Icons.Filled.Refresh, stringResource(R.string.ai_fetch_models),
                            Modifier.size(20.dp), tint = d.colors.accent)
                    }
                }
                if (!testing && (loading || fetchError != null)) {
                    ThemeText(fetchError?.text() ?: stringResource(R.string.loading), d.type.caption,
                        if (loading) d.colors.accent else d.colors.danger, Modifier.padding(bottom = 10.dp))
                }
            }
        }
        if (onTestTools == null) {
            TestButtons(loading, onTestTextAi, onTestVisionAi)
            TestResult(testResult, testing)
        } else {
            DesignCard {
                Column(Modifier.padding(d.dimens.cardPadding), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    ThemeText(stringResource(R.string.ai_profile_tests), d.type.cardTitle, d.colors.text)
                    ThemeText(stringResource(R.string.ai_probe_draft), d.type.rowSub, d.colors.muted)
                    TestButtons(loading, onTestTextAi, onTestVisionAi, onTestTools)
                    TestResult(testResult, testing)
                }
            }
        }
        billing()
    }
}

@Composable
private fun TestButtons(
    loading: Boolean, onText: () -> Unit, onVision: () -> Unit, onTools: (() -> Unit)? = null,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stack = maxWidth < 220.dp * LocalDensity.current.fontScale
        val buttons: @Composable (Modifier) -> Unit = { modifier ->
            ThemeSecondaryButton(onText, stringResource(R.string.pref_ai_test_text),
                modifier.testTag(AiFormTags.TEXT), enabled = !loading)
            val vision = modifier.testTag(AiFormTags.VISION)
            if (onTools == null) {
                ThemePrimaryButton(onVision, stringResource(R.string.pref_ai_test_vision), vision, enabled = !loading)
            } else {
                ThemeSecondaryButton(onVision, stringResource(R.string.pref_ai_test_vision), vision, enabled = !loading)
            }
        }
        if (stack) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { buttons(Modifier.fillMaxWidth()) }
        else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { buttons(Modifier.weight(1f)) }
    }
    if (onTools != null) {
        ThemeSecondaryButton(onTools, stringResource(R.string.agent_probe),
            Modifier.fillMaxWidth().testTag(AiFormTags.TOOLS), enabled = !loading)
    }
}

@Composable
private fun TestResult(result: AiTestResult?, testing: Boolean) {
    if (testing) {
        val d = AnkioTheme.design
        ThemeText(stringResource(R.string.loading), d.type.rowSub, d.colors.accent)
    } else if (result != null) {
        AiResultCard(
            title = stringResource(R.string.ai_test_result),
            message = when (result) {
                AiTestResult.NoConfig -> stringResource(R.string.ai_test_no_config)
                is AiTestResult.Success -> stringResource(R.string.ai_test_success_message) + "\n\n" + result.response
                is AiTestResult.Failed -> result.issue.text()
                is AiTestResult.VisionUnsupported ->
                    stringResource(R.string.ai_test_vision_unsupported, result.response)
                is AiTestResult.Tools -> stringResource(if (result.native) R.string.agent_native_ok else R.string.agent_react_ok)
            },
            success = when (result) {
                is AiTestResult.Success -> true
                is AiTestResult.Tools -> if (result.native) true else null
                else -> false
            },
            modifier = Modifier.testTag(AiFormTags.RESULT),
        )
    }
}

object AiFormTags {
    const val NAME = "ai_form_name"
    const val PROVIDER = "ai_form_provider"
    const val URI = "ai_form_uri"
    const val TOKEN = "ai_form_token"
    const val MODEL = "ai_form_model"
    const val FETCH = "ai_form_fetch"
    const val TEXT = "ai_form_text"
    const val VISION = "ai_form_vision"
    const val TOOLS = "ai_form_tools"
    const val RESULT = "ai_form_result"
}

@Composable
internal fun AiResultCard(title: String, message: String, success: Boolean?, modifier: Modifier = Modifier) {
    val d = AnkioTheme.design
    val (background, color) = when (success) {
        true -> d.colors.successSoft to d.colors.success
        false -> d.colors.dangerSoft to d.colors.danger
        null -> d.colors.accentSoft to d.colors.accent
    }
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(background).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ThemeText(title, d.type.rowTitle, color)
        ThemeText(message, d.type.rowSub, d.colors.text)
    }
}

@Composable
internal fun FormRow(
    label: String, tag: String, modifier: Modifier = Modifier, longValue: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    val d = AnkioTheme.design
    BoxWithConstraints(modifier.fillMaxWidth().testTag(tag).semantics(mergeDescendants = true) {}) {
        if (longValue && maxWidth < 300.dp * LocalDensity.current.fontScale) {
            Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                ThemeText(label, d.type.rowSub, d.colors.muted)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, content = content)
            }
        } else {
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                ThemeText(label, d.type.body, d.colors.muted, Modifier.width(88.dp))
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically, content = content)
            }
        }
    }
}

@Composable
internal fun InlineField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    label: Int,
    modifier: Modifier = Modifier,
    keyboard: KeyboardType = KeyboardType.Text,
    password: Boolean = false,
) {
    val d = AnkioTheme.design
    val fieldName = stringResource(label)
    val style = d.type.body.copy(color = d.colors.text, textAlign = TextAlign.End)
    val state = rememberBoundTextFieldState(value, onChange)
    val field = modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
        contentDescription = fieldName
        if (password) {
            val mask = AnnotatedString("•".repeat(state.text.length))
            inputText = mask
            editableText = mask
        }
    }
    val decoration: @Composable (@Composable () -> Unit) -> Unit = { inner ->
        Box(contentAlignment = Alignment.CenterEnd) {
            if (state.text.isEmpty()) ThemeText(placeholder, style, d.colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            inner()
        }
    }
    if (password) {
        BasicSecureTextField(
            state = state, modifier = field, textStyle = style, cursorBrush = SolidColor(d.colors.accent),
            textObfuscationMode = TextObfuscationMode.Hidden,
            decorator = { inner -> decoration(inner) },
        )
    } else {
        BasicTextField(
            state = state, modifier = field, textStyle = style, cursorBrush = SolidColor(d.colors.accent),
            lineLimits = TextFieldLineLimits.SingleLine, keyboardOptions = KeyboardOptions(keyboardType = keyboard),
            decorator = { inner -> decoration(inner) },
        )
    }
}

/** 整行可点击，下拉菜单和行内模型选择共用同一套锚点。 */
@Composable
internal fun PopupValue(
    label: String,
    tag: String,
    value: String,
    options: List<String>,
    onValueChange: (String) -> Unit,
    onExpandRequest: () -> Unit = {},
) {
    val d = AnkioTheme.design
    var expanded by remember { mutableStateOf(false) }
    ChoicePopup(expanded, options, onValueChange, { expanded = false }) {
        FormRow(label, tag, Modifier.clickable { onExpandRequest(); expanded = true }) {
            ThemeText(value, d.type.body, d.colors.text, Modifier.weight(1f, fill = false),
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            ThemeIcon(Icons.Filled.ExpandMore, null, Modifier.size(20.dp), tint = d.colors.muted)
        }
    }
}

@Composable
private fun ChoicePopup(
    expanded: Boolean, options: List<String>, onSelect: (String) -> Unit,
    dismiss: () -> Unit, anchor: @Composable () -> Unit,
) {
    var anchorHeightPx by remember { mutableStateOf(0) }
    Box(Modifier.onGloballyPositioned { anchorHeightPx = it.size.height }) {
        anchor()
        ThemeSuperListPopup(
            show = expanded,
            onDismissRequest = dismiss,
            offset = IntOffset(0, anchorHeightPx),
            maxHeight = 300.dp,
            minWidth = 200.dp,
        ) {
            ThemeListPopupColumn {
                options.forEach { option ->
                    ThemeListPopupItem(text = option, onClick = { dismiss(); onSelect(option) })
                }
            }
        }
    }
}
