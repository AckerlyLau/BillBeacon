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

package net.ankio.auto.ui.screen.intro.ai

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.ai.AgentSettings
import net.ankio.auto.autoApp
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.agent.LimitsSource
import org.ezbook.server.agent.ModelLimitsResult
import org.ezbook.server.agent.compactTriggerTokens
import org.ezbook.server.ai.AiModelProfile

/** 编辑期间允许暂时留空或超出范围，只有整组合法时才替换已生效的值。 */
internal data class BudgetDraft(
    val context: String = PrefManager.agentContextLength.toString(),
    val output: String = PrefManager.agentMaxOutputTokens.toString(),
    val threshold: String = PrefManager.agentCompactThreshold.toString(),
) {
    val length = context.toIntOrNull()?.takeIf { it in PrefManager.agentContextRange }
    private val outputValue = output.ifBlank { "0" }.toIntOrNull()
    val limit = outputValue?.takeIf { it >= 0 && (length == null || it < length) }
    val percent = threshold.toIntOrNull()?.takeIf { it in PrefManager.agentThresholdRange }
    val trigger = if (length != null && limit != null && percent != null)
        compactTriggerTokens(length, limit, percent) else null

    fun withLimits(length: Int, suggested: Int?): BudgetDraft {
        val current = output.takeIf { outputValue != null && outputValue in 0 until length }
        return copy(context = length.toString(), output = suggested?.toString() ?: current ?: "0")
    }

    fun saveIfValid() {
        if (length != null && limit != null && percent != null) PrefManager.saveAgentBudget(length, limit, percent)
    }
}

/** 页级状态。配置重建继续在途请求，切换档案、进入编辑或修改参数才使旧结果失效。 */
internal class AgentParamsViewModel : ViewModel() {
    var temperature by mutableStateOf(PrefManager.agentTemperature)
        private set
    val validTemperature get() = temperature.toDoubleOrNull()?.let { it in 0.0..1.5 } == true
    var thinking by mutableStateOf(PrefManager.agentThinkingEnabled)
        private set
    var mode by mutableStateOf(PrefManager.agentToolMode)
        private set
    var budget by mutableStateOf(BudgetDraft())
        private set
    var expanded by mutableStateOf(false)
        private set
    var loadingLimits by mutableStateOf(false)
        private set
    var issue by mutableStateOf<AiNotice?>(null)
        private set
    var status by mutableIntStateOf(R.string.agent_probe_note)
        private set

    private var probeJob: Job? = null
    private var limitsJob: Job? = null
    private var target: AiModelProfile? = null

    fun bind(profile: AiModelProfile?, editing: Boolean) {
        val next = profile.takeUnless { editing }
        if (target == next && !editing) return
        target = next
        if (editing) expanded = false
        cancelLimits()
        resetProbe()
    }

    fun editTemperature(value: String) {
        temperature = value.trim().replace(',', '.')
        if (validTemperature) PrefManager.agentTemperature = temperature
        resetProbe()
    }

    fun toggleThinking(enabled: Boolean) {
        thinking = enabled
        PrefManager.agentThinkingEnabled = enabled
        resetProbe()
    }

    fun selectMode(value: String) {
        mode = value
        PrefManager.agentToolMode = value
        resetProbe()
    }

    fun toggleAdvanced() {
        expanded = !expanded
        if (!expanded) cancelLimits()
    }

    fun editBudget(next: BudgetDraft) {
        cancelLimits()
        updateBudget(next)
    }

    private fun updateBudget(next: BudgetDraft) {
        budget = next
        next.saveIfValid()
        resetProbe()
    }

    private fun cancelLimits() {
        limitsJob?.cancel()
        loadingLimits = false
    }

    private fun resetProbe() {
        probeJob?.cancel()
        status = R.string.agent_probe_note
        issue = null
    }

    fun fetchLimits() {
        if (loadingLimits || target == null) return
        loadingLimits = true
        limitsJob = viewModelScope.launch {
            val limits = try {
                AgentSettings.client().fetchModelLimits()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ModelLimitsResult(null, null, LimitsSource.NONE)
            }
            ensureActive()
            loadingLimits = false
            val length = limits.contextLength
            if (limits.source == LimitsSource.NONE || length == null || length !in PrefManager.agentContextRange) {
                ToastUtils.warn(R.string.agent_limits_none)
                return@launch
            }
            updateBudget(budget.withLimits(length, limits.maxOutputTokens))
            val source = if (limits.source == LimitsSource.API) R.string.agent_limits_api else R.string.agent_limits_spec
            ToastUtils.info(autoApp.getString(source, length))
        }
    }

    fun probe(onComplete: () -> Unit) {
        if (status == R.string.loading || target == null || !validTemperature || budget.trigger == null) return
        issue = null
        status = R.string.loading
        probeJob = viewModelScope.launch {
            try {
                val native = AgentSettings.client().probe()
                ensureActive()
                status = if (native) R.string.agent_native_ok else R.string.agent_react_ok
                ToastUtils.info(status)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                status = R.string.agent_connection_error
                val failure = AiNotice.from(e)
                issue = failure
                ToastUtils.warn(failure.text(autoApp))
            }
            onComplete()
        }
    }
}
