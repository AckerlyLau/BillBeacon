/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.rememberBoundTextFieldState

@Composable
internal fun AgentComposer(vm: AgentChatViewModel, editor: MutableState<String>, ready: Boolean) {
    val d = AnkioTheme.design
    val c = d.colors
    val state = key(vm.active.id, editor) {
        rememberBoundTextFieldState(editor.value) { editor.value = it.take(8000) }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = d.dimens.pageMargin, vertical = 10.dp)
        .background(c.tonalLow, RoundedCornerShape(26.dp)).heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically) {
        key(vm.active.id) { VoiceInput(ready) { editor.value = (editor.value + it).take(8000) } }
        BasicTextField(
            state = state,
            modifier = Modifier.weight(1f).testTag("agent:input").heightIn(min = 48.dp),
            textStyle = d.type.body.copy(color = c.text),
            cursorBrush = SolidColor(c.accent),
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 4),
            decorator = { inner ->
                Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.CenterStart) {
                    if (state.text.isEmpty()) {
                        val hint = if (vm.turns.isEmpty()) R.string.agent_placeholder else R.string.tonal_agent_followup
                        ThemeText(stringResource(hint), d.type.body, c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    inner()
                }
            },
        )
        val running = vm.running
        val enabled = running || (ready && editor.value.isNotBlank())
        ThemeIconButton({ if (running) vm.stop() else vm.send(editor) },
            Modifier.size(48.dp).testTag(if (running) "agent:stop" else "agent:send"), enabled) {
            Box(Modifier.size(34.dp).background(when {
                running -> c.dangerSoft
                enabled -> c.accent
                else -> c.accentSoft
            }, CircleShape), contentAlignment = Alignment.Center) {
                ThemeIcon(if (running) Icons.Filled.Stop else Icons.Filled.ArrowUpward,
                    stringResource(if (running) R.string.agent_stop else R.string.agent_send),
                    Modifier.size(21.dp), tint = when {
                        running -> c.danger
                        enabled -> c.onAccent
                        else -> c.muted
                    })
            }
        }
    }
}
