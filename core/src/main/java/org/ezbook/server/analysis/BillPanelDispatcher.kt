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

/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.analysis

import android.content.res.Configuration
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.ezbook.server.intent.BillInfoIntent
import org.ezbook.server.log.ServerLog
import org.ezbook.server.models.BillResultModel
import org.ezbook.server.platform.CoreProcess
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.runCatchingExceptCancel

/** 已提交的账单在主线程依次分发，面板、横屏提示和宿主回调均不占用去重锁。 */
internal object BillPanelDispatcher {
    @Volatile
    var handler: ((BillInfoIntent) -> Boolean)? = null

    private val queue = Channel<BillInfoIntent>(Channel.UNLIMITED)

    fun enqueue(result: BillResultModel) {
        queue.trySend(BillInfoIntent(result.billInfoModel, "JsAPI", result.parentInfoModel, result.resolvedUncertain))
    }

    init {
        CoroutineScope(Dispatchers.Main.immediate + SupervisorJob()).launch {
            var lastStart = 0L
            for (intent in queue) {
                runCatchingExceptCancel {
                    val app = CoreProcess.application
                    if (app.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                        SettingUtils.landscapeDnd()
                    ) {
                        Toast.makeText(app, "账单金额：${intent.billInfoModel.money}，横屏状态下为您自动暂存。",
                            Toast.LENGTH_SHORT).show()
                        return@runCatchingExceptCancel
                    }
                    check(handler?.invoke(intent) == true) { "No bill overlay host" }
                }.onFailure {
                    ServerLog.e("In-process bill dispatch failed (${it.javaClass.simpleName})")
                }
                if (System.currentTimeMillis() - lastStart <= 300) delay(300)
                lastStart = System.currentTimeMillis()
            }
        }
    }
}
