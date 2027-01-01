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

package net.ankio.auto.ui.screen.ruleedit

import org.ezbook.server.tools.runCatchingExceptCancel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.launch
import net.ankio.auto.ui.screen.common.PageEvents
import net.ankio.auto.R
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.rule.LocalRuleCompiler
import org.ezbook.server.ai.AiFailure
import net.ankio.auto.storage.LogPrivacy

interface RuleEditRepository {
    suspend fun save(rule: RuleModel)
    suspend fun run(js: String): String
    suspend fun aiRegex(testData: String, existingRegex: String): JsonObject?
}

sealed interface RuleEditEvent {
    data class Toast(val res: Int, val arg: String? = null, val error: Boolean = true) : RuleEditEvent
    data class Result(val text: String, val uncertain: Boolean = false) : RuleEditEvent
    data object Saved : RuleEditEvent
}

class RuleEditV3ViewModel(
    val rule: RuleModel,
    private val repo: RuleEditRepository,
    onEvent: ((RuleEditEvent) -> Unit)? = null,
) : ViewModel() {
    internal val events = PageEvents(onEvent)
    /** 进行中操作的提示（字符串资源），null 表示空闲 */
    var busy by mutableStateOf<Int?>(null); private set
    var runJs: ((String) -> Unit)? = null; private set
    private var pendingAiFields: JsonObject? = null

    fun onWebReleased() { runJs = null }

    var action by mutableStateOf(LocalRuleCompiler.actionOf(rule))
        private set

    fun selectAction(value: String) {
        if (value == action || value !in LocalRuleCompiler.actions) return
        action = value
        runJs?.invoke("webviewCallback.setAction('$value')")
    }

    fun onWebReady(js: (String) -> Unit) {
        runJs = js
        val fields = pendingAiFields ?: (RuleJsBuilder.parseForm(rule.struct) ?: JsonObject()).apply {
            if (has("autoRecord") || rule.autoRecord) addProperty("autoRecord", rule.autoRecord.toString())
        }
        if (fields.has("action") || action != "record") fields.addProperty("action", action)
        pendingAiFields = null
        js("webviewCallback.setData($fields)")
    }

    private fun form(raw: String?): JsonObject? {
        if (raw == null || raw == "null") { events.send(RuleEditEvent.Toast(R.string.error_text)); return null }
        val fields = RuleJsBuilder.parseForm(raw)
            ?: run { events.send(RuleEditEvent.Toast(R.string.rule_parse_form_failed)); return null }
        // 动作由原生分段选择器控制，旧表单、异步正则结果都不能覆盖用户选择。
        fields.addProperty("action", action)
        if (action != "record") fields.addProperty("autoRecord", "false")
        return fields
    }

    private var saving = false

    fun save(raw: String?) {
        if (saving) return
        val f = form(raw) ?: return
        val js = runCatching { RuleJsBuilder.ruleJs(f) }.getOrElse { events.send(RuleEditEvent.Toast(R.string.rule_save_failed)); return }
        rule.systemRuleName = f.get("systemRuleName").asString
        rule.struct = Gson().toJson(f)
        rule.name = f.get("name")?.takeIf { it.isJsonPrimitive }?.asString ?: rule.name
        rule.autoRecord = f.get("autoRecord")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: rule.autoRecord
        rule.js = js
        saving = true
        viewModelScope.launch {
            runCatchingExceptCancel { repo.save(rule) }
                .onSuccess { events.send(RuleEditEvent.Toast(R.string.js_saved, error = false)); events.send(RuleEditEvent.Saved) }
                .onFailure {
                    saving = false
                    events.send(RuleEditEvent.Toast(if (rule.id > 0) R.string.rule_update_not_saved else R.string.rule_save_failed))
                }
        }
    }

    fun test(raw: String?) {
        if (busy != null) return
        val f = form(raw) ?: return
        val exec = runCatching {
            RuleJsBuilder.executableJs(f.get("systemRuleName").asString, f.get("testData").asString, RuleJsBuilder.ruleJs(f))
        }.getOrElse { events.send(RuleEditEvent.Toast(R.string.rule_test_failed)); return }
        busy = R.string.js_executing
        viewModelScope.launch {
            runCatchingExceptCancel { repo.run(exec) }
                .onSuccess {
                    if (it.isBlank()) events.send(RuleEditEvent.Toast(R.string.no_rule_hint))
                    else events.send(RuleEditEvent.Result(RuleJsBuilder.pretty(it), f["action"].asString == "uncertain"))
                }
                .onFailure { events.send(RuleEditEvent.Toast(R.string.rule_test_failed)) }
            busy = null
        }
    }

    fun ai(raw: String?) {
        if (busy != null) return
        val f = form(raw) ?: return
        val testData = f.get("testData")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
            ?: run { events.send(RuleEditEvent.Toast(R.string.rule_test_data_required)); return }
        val regex = f.get("regex")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
        busy = R.string.rule_ai_generating
        viewModelScope.launch {
            val result = runCatchingExceptCancel { repo.aiRegex(testData, regex) }
            busy = null
            val r = result.getOrNull()
            val reason = (result.exceptionOrNull() as? AiFailure)?.message
                ?: r?.get("error")?.takeIf { it.isJsonPrimitive }?.asString
                    ?.let { LogPrivacy.clean(it).take(120) }
            when {
                !reason.isNullOrBlank() -> events.send(RuleEditEvent.Toast(R.string.rule_ai_generate_failed_with_reason, reason))
                r == null || r.has("error") -> events.send(RuleEditEvent.Toast(R.string.rule_ai_generate_failed))
                else -> {
                    r.addProperty("testData", testData)
                    r.remove("autoRecord")
                    r.addProperty("action", action)
                    val js = runJs
                    if (js == null) {
                        // 页面重建期间保留本次请求的表单，补上 AI 返回的字段后只回填一次。
                        r.entrySet().forEach { (key, value) -> f.add(key, value) }
                        pendingAiFields = f
                    } else {
                        js("webviewCallback.setData($r)")
                    }
                    events.send(RuleEditEvent.Toast(R.string.rule_ai_generate_success, error = false))
                }
            }
        }
    }
}
