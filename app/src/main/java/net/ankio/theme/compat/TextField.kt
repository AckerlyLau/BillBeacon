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

package net.ankio.theme.compat

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.SecureTextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.TextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldLabelScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.inputText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import net.ankio.theme.AnkioTheme

/**
 * 桥接以 String 为数据源的编辑器。正常输入不重置光标或输入法组词；
 * 仅外部替换、校验拒绝或修正时回填。用 remember 避免密码随 SavedState 落盘。
 */
@Composable
fun rememberBoundTextFieldState(value: String, onValueChange: (String) -> Unit): TextFieldState {
    val field = remember { TextFieldState(value) }
    val onEdit by rememberUpdatedState(onValueChange)
    var delivered by remember { mutableStateOf(value) }
    LaunchedEffect(field) {
        snapshotFlow { field.text.toString() }.collect { text ->
            if (text != delivered) {
                delivered = text
                onEdit(text)
            }
        }
    }
    if (value != delivered) {
        SideEffect {
            delivered = value
            if (field.text.toString() != value) field.setTextAndPlaceCursorAtEnd(value)
        }
    }
    return field
}

@Composable
fun ThemeTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String = "",
    placeholder: String = "",
    supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    enabled: Boolean = true,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    secure: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    singleLine: Boolean = true,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    textStyle: TextStyle = AnkioTheme.textStyles.main,
    containerColor: Color = AnkioTheme.design.colors.tonalLow,
) {
    val state = rememberBoundTextFieldState(value, onValueChange)
    val title: (@Composable TextFieldLabelScope.() -> Unit)? = if (label.isEmpty()) null else ({ Text(label) })
    val hint: (@Composable () -> Unit)? = if (placeholder.isEmpty()) null else ({ Text(placeholder) })
    val d = AnkioTheme.design
    val shape = RoundedCornerShape(d.dimens.fieldRadius)
    val colors = TextFieldDefaults.colors(
        focusedContainerColor = d.colors.tonal,
        unfocusedContainerColor = containerColor,
        errorContainerColor = d.colors.dangerSoft,
        focusedIndicatorColor = d.colors.accent,
        unfocusedIndicatorColor = Color.Transparent,
        disabledIndicatorColor = Color.Transparent,
    )
    if (secure) {
        SecureTextField(
            state = state,
            modifier = modifier.semantics {
                // SecureTextField 负责视觉遮盖，同时避免辅助语义树回显原始输入。
                val mask = AnnotatedString("•".repeat(state.text.length))
                inputText = mask
                editableText = mask
            },
            shape = shape,
            colors = colors,
            label = title,
            placeholder = hint,
            supportingText = supportingText,
            isError = isError,
            enabled = enabled,
            leadingIcon = leadingIcon,
            trailingIcon = trailingIcon,
            textObfuscationMode = TextObfuscationMode.Hidden,
            keyboardOptions = KeyboardOptions(
                keyboardType = if (keyboardOptions.keyboardType == KeyboardType.NumberPassword)
                    KeyboardType.NumberPassword else KeyboardType.Password,
                autoCorrectEnabled = false,
            ),
            textStyle = textStyle,
        )
    } else {
        TextField(
            state = state,
            modifier = modifier,
            shape = shape,
            colors = colors,
            label = title,
            placeholder = hint,
            supportingText = supportingText,
            isError = isError,
            enabled = enabled,
            leadingIcon = leadingIcon,
            trailingIcon = trailingIcon,
            keyboardOptions = keyboardOptions,
            lineLimits = if (singleLine) TextFieldLineLimits.SingleLine
                else TextFieldLineLimits.MultiLine(minLines, maxLines),
            textStyle = textStyle,
        )
    }
}
