/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

/** 事件归 ViewModel 持有。两次组合之间的结果先排队，只交给恢复前台的宿主一次。 */
internal class PageEvents<T>(private val listener: ((T) -> Unit)? = null) {
    private val queue = Channel<T>(Channel.BUFFERED)
    val flow = queue.receiveAsFlow()

    fun send(event: T) {
        if (listener != null) listener(event) else queue.trySend(event)
    }
}

@Composable
internal fun <T> PageEventEffect(vm: ViewModel, events: PageEvents<T>, handle: (T) -> Unit) {
    val owner = LocalLifecycleOwner.current
    val current by rememberUpdatedState(handle)
    LaunchedEffect(vm, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            events.flow.collect { current(it) }
        }
    }
}
