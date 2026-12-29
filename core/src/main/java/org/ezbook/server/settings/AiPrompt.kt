package org.ezbook.server.settings

import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.Setting

/** 偏好、Room 与备份用空串表示跟随内置版本。自定义文本保留原有缩进和空行。 */
enum class AiPrompt(val key: String, val defaultText: String, val appendOnly: Boolean = false) {
    BILL(Setting.AI_BILL_RECOGNITION_PROMPT, DefaultData.AI_BILL_RECOGNITION_PROMPT),
    ASSET(Setting.AI_ASSET_MAPPING_PROMPT, DefaultData.AI_ASSET_MAPPING_PROMPT),
    CATEGORY(Setting.AI_CATEGORY_RECOGNITION_PROMPT, DefaultData.AI_CATEGORY_RECOGNITION_PROMPT),
    SUMMARY(Setting.AI_SUMMARY_PROMPT, DefaultData.AI_SUMMARY_PROMPT),
    AGENT(Setting.AI_AGENT_EXTRA_PROMPT, "", appendOnly = true);

    fun stored(text: String): String = if (text.isBlank() || text == defaultText) "" else text

    fun effective(text: String): String = text.ifBlank { defaultText }
}
