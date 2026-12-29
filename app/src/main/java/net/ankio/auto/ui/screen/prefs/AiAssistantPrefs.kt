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

package net.ankio.auto.ui.screen.prefs

import android.content.Context
import androidx.annotation.StringRes
import net.ankio.auto.R
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.settings.AiPrompt

enum class PromptEntry(val key: String, val type: AiPrompt, @StringRes val title: Int) {
    BILL("aiBillRecognitionPrompt", AiPrompt.BILL, R.string.setting_ai_bill_recognition_prompt),
    ASSET("aiAssetMappingPrompt", AiPrompt.ASSET, R.string.setting_ai_asset_mapping_prompt),
    CATEGORY("aiCategoryRecognitionPrompt", AiPrompt.CATEGORY, R.string.setting_ai_category_recognition_prompt),
    SUMMARY("aiSummaryPrompt", AiPrompt.SUMMARY, R.string.setting_ai_summary_prompt),
    AGENT("aiAgentExtraPrompt", AiPrompt.AGENT, R.string.setting_ai_agent_extra_prompt);

    fun status(text: String) =
        if (type.stored(text).isEmpty()) R.string.prompt_default else R.string.prompt_custom
}

internal fun Context.promptStats(text: String): String {
    val lines = if (text.isEmpty()) 0 else text.lineSequence().count()
    val chars = text.codePointCount(0, text.length)
    return resources.getQuantityString(R.plurals.prompt_lines, lines, lines) + " · " +
        resources.getQuantityString(R.plurals.prompt_chars, chars, chars)
}

/** AI 助理设置 */
object AiAssistantPrefs {
    fun store(): PrefStore = TablePrefStore(
        bools = mapOf(
            "yimuMcpEnabled" to ({ PrefManager.yimuMcpEnabled } to { v: Boolean -> PrefManager.yimuMcpEnabled = v }),
            "yimuRefundAiEnabled" to ({ PrefManager.yimuRefundAiEnabled } to { v: Boolean -> PrefManager.yimuRefundAiEnabled = v }),
            "ruleMatchIncludeDisabled" to ({ PrefManager.ruleMatchIncludeDisabled } to { v: Boolean -> PrefManager.ruleMatchIncludeDisabled = v }),
            "featureAiAvailable" to ({ PrefManager.featureAiAvailable } to { v: Boolean -> PrefManager.featureAiAvailable = v }),
            "aiBillRecognition" to ({ PrefManager.aiBillRecognition } to { v: Boolean -> PrefManager.aiBillRecognition = v }),
            "aiVisionRecognition" to ({ PrefManager.aiVisionRecognition } to { v: Boolean -> PrefManager.aiVisionRecognition = v }),
            "aiCategoryRecognition" to ({ PrefManager.aiCategoryRecognition } to { v: Boolean -> PrefManager.aiCategoryRecognition = v }),
            "aiAssetMapping" to ({ PrefManager.aiAssetMapping } to { v: Boolean -> PrefManager.aiAssetMapping = v }),
            "aiMonthlySummary" to ({ PrefManager.aiMonthlySummary } to { v: Boolean -> PrefManager.aiMonthlySummary = v }),
        ),
        strs = mapOf(
            PromptEntry.BILL.key to ({ PrefManager.aiBillRecognitionPrompt } to { v: String -> PrefManager.aiBillRecognitionPrompt = v }),
            PromptEntry.ASSET.key to ({ PrefManager.aiAssetMappingPrompt } to { v: String -> PrefManager.aiAssetMappingPrompt = v }),
            PromptEntry.CATEGORY.key to ({ PrefManager.aiCategoryRecognitionPrompt } to { v: String -> PrefManager.aiCategoryRecognitionPrompt = v }),
            PromptEntry.SUMMARY.key to ({ PrefManager.aiSummaryPrompt } to { v: String -> PrefManager.aiSummaryPrompt = v }),
            PromptEntry.AGENT.key to ({ PrefManager.aiAgentExtraPrompt } to { v: String -> PrefManager.aiAgentExtraPrompt = v }),
        ),
    )

    fun controller(
        store: PrefStore, openAiConfig: () -> Unit,
        openChat: () -> Unit = {}, openPrompt: (PromptEntry) -> Unit = {},
    ): PrefsController {
        val available = { store.bool("featureAiAvailable") }
        fun feature(key: String, icon: Int, title: Int, summary: Int, enabled: () -> Boolean = available) =
            SwitchPref(key, icon, title, summary, { store.bool(key) }, { store.setBool(key, it) }, enabled = enabled)
        return PrefsController(listOf(
            PrefSection(R.string.agent_title, listOf(
                ClickPref("aiConfig", R.drawable.ic_ai, R.string.setting_ai_config,
                    { it.getString(R.string.setting_ai_config_summary) }, openAiConfig),
                SettingPresets.ai(store),
                ClickPref("agentOpen", R.drawable.ic_ai, R.string.agent_open,
                    { it.getString(R.string.agent_privacy) }, openChat),
            )),
            PrefSection(R.string.setting_ai, listOf(
                SwitchPref("featureAiAvailable", R.drawable.ic_ai, R.string.setting_ai_feature_available,
                    R.string.setting_ai_feature_available_summary, available, { store.setBool("featureAiAvailable", it) }),
                feature("aiBillRecognition", R.drawable.ic_ai, R.string.setting_ai_bill_recognition, R.string.setting_ai_bill_recognition_summary),
                feature("ruleMatchIncludeDisabled", R.drawable.setting2_icon_rule,
                    R.string.setting_rule_match_include_disabled, R.string.setting_rule_match_include_disabled_summary) { true },
                feature("aiVisionRecognition", R.drawable.ic_ai, R.string.setting_ai_vision_recognition, R.string.setting_ai_vision_recognition_summary) {
                    available() && store.bool("aiBillRecognition")
                },
                feature("aiCategoryRecognition", R.drawable.setting2_icon_category, R.string.setting_ai_category_recognition, R.string.setting_ai_category_recognition_summary),
                feature("aiAssetMapping", R.drawable.setting_icon_ai_map, R.string.setting_ai_asset_mapping, R.string.setting_ai_asset_mapping_summary),
                feature("aiMonthlySummary", R.drawable.ic_ai, R.string.setting_ai_monthly_summary, R.string.setting_ai_monthly_summary_summary),
            )),
            PrefSection(R.string.setting_category_prompt_management, PromptEntry.entries.map { entry ->
                ClickPref(entry.key, R.drawable.icon_edit, entry.title, summary = { context ->
                    val text = entry.type.effective(store.str(entry.key))
                    context.getString(entry.status(text)) + "  ·  " + context.promptStats(text)
                }, onClick = { openPrompt(entry) })
            }),
        ))
    }
}
