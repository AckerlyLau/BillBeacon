package org.ezbook.server.analysis

data class AnalysisParams(
    val app: String,
    val type: String,
    val fromAppData: Boolean,
    val data: String,
    val image: String = "",
    /** 手动触发时为 true，截图 OCR 仍遵循 AI 识账开关 */
    val manual: Boolean = false
)
