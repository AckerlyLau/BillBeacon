/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

/** 会话用稳定的展示类别，工具协议名和上游调用 ID 都不用于落盘。 */
enum class TraceTool(val code: String, val function: String) {
    CATALOG("catalog", org.ezbook.server.agent.CATALOG),
    CATEGORY_RULES("categoryRules", org.ezbook.server.agent.CATEGORY_RULES),
    CATEGORY_MAPS("categoryMaps", "search_category_maps"),
    ASSET_MAPS("assetMaps", "search_asset_maps"),
    RECENT_BILLS("recentBills", "search_recent_bills"),
    RAW_DATA("capture", org.ezbook.server.agent.RAW_DATA),
    RECOGNITION_RULES("recognitionRules", org.ezbook.server.agent.RECOGNITION_RULES),
    CAPTURE_CONFIG("captureConfig", org.ezbook.server.agent.CAPTURE_CONFIG),
    BUFFER_PENDING("pending", org.ezbook.server.agent.BUFFER_PENDING),
    STATS("stats", org.ezbook.server.agent.STATS),
    BILLS("bills", org.ezbook.server.agent.BILLS),
    RECONCILE("check", org.ezbook.server.agent.RECONCILE),
    RULE_PLAN("rules", PROPOSE),
    WRITE_PLAN("writes", PROPOSE_WRITES),
    BUILTIN_ICONS("categoryLibrary", org.ezbook.server.agent.BUILTIN_ICONS),
    CATEGORY_ICONS("categoryIcons", org.ezbook.server.agent.CATEGORY_ICONS),
    BUILTIN_BOOK_ICONS("bookLibrary", org.ezbook.server.agent.BUILTIN_BOOK_ICONS),
    BOOK_ICONS("bookIcons", org.ezbook.server.agent.BOOK_ICONS),
    BUILTIN_ASSET_ICONS("assetLibrary", org.ezbook.server.agent.BUILTIN_ASSET_ICONS),
    ASSET_ICONS("assetIcons", org.ezbook.server.agent.ASSET_ICONS),
    UNKNOWN("other", "");

    companion object {
        fun fromFunction(name: String) = entries.find { it.function == name } ?: UNKNOWN
    }
}
