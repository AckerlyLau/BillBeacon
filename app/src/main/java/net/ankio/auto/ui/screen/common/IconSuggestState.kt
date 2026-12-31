/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.common

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.ui.screen.intro.ai.AiNotice
import org.ezbook.server.tools.runCatchingExceptCancel

/** 名称、类型变更时使候选失效。手选仅取消在途请求，保留同一组候选供切换。 */
internal class IconSuggestState<T>(private val scope: CoroutineScope) {
    var query by mutableStateOf("")
    var loading by mutableStateOf(false)
        private set
    var suggestions by mutableStateOf<List<T>>(emptyList())
        private set
    var issue by mutableStateOf<AiNotice?>(null)
        private set

    private var request: Job? = null

    fun cancel(clear: Boolean = false) {
        request?.cancel()
        request = null
        loading = false
        issue = null
        if (clear) suggestions = emptyList()
    }

    fun suggest(load: suspend () -> List<T>, preview: (T) -> Unit) {
        if (loading) return
        cancel(clear = true)
        loading = true
        request = scope.launch {
            val result = runCatchingExceptCancel { load() }
            ensureActive()
            loading = false
            result.onFailure { issue = AiNotice.from(it) }.onSuccess { candidates ->
                suggestions = candidates
                val first = candidates.firstOrNull()
                if (first == null) issue = AiNotice(R.string.category_icon_no_match) else preview(first)
            }
        }
    }
}
