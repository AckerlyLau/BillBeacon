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
package net.ankio.auto.utils

import androidx.core.content.edit
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.service.YiMuSentinelCoordinator
import net.ankio.auto.utils.PrefStoreBackend.key
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.BillCacheCleaner
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.YiMuMergeLevel

/** 一木本地 MCP 连接、哨兵同步、复核与退款偏好契约。 */
interface YiMuPrefDomain {
    fun usesYiMuLedger(): Boolean
    var localBillCacheDays: Int
    var yimuMcpEnabled: Boolean
    var yimuMcpUrl: String
    var yimuMcpToken: String
    var yimuMcpLoopbackOnly: Boolean
    var yimuMcpSilentWrite: Boolean
    var yimuMcpFallbackUri: Boolean
    var yimuMcpRefundCategory: String
    var yimuMcpRefundTag: String
    var yimuSentinelNotify: Boolean
    var yimuSentinelPayNotify: Boolean
    var yimuSyncOnAppOpen: Boolean
    var yimuSyncWorkEnabled: Boolean
    var yimuSyncWorkHours: Int
    var yimuReviewMode: String
    var yimuAutoMergeLevel: String
    var yimuRefundAiEnabled: Boolean
    var yimuRefundStrategy: String
    var yimuRefundDoneTag: String
    var yimuPartialRefundTag: String
    fun yimuConfig(): YiMuMcpConfig
}

internal object YiMuPrefStore : YiMuPrefDomain {
    private const val YIMU_ENDPOINT_CHANGED_AT = "yimu_endpoint_changed_at"
    private val pref get() = PrefStoreBackend.preferences

    override fun usesYiMuLedger() = AppAdapterManager.adapter().capabilities.isBidirectionalMcp

    private val localBillCacheDaysKey = key(Setting.LOCAL_BILL_CACHE_DAYS, DefaultData.LOCAL_BILL_CACHE_DAYS)
    override var localBillCacheDays: Int
        get() = BillCacheCleaner.retentionDays(localBillCacheDaysKey.get())
        set(value) = localBillCacheDaysKey.set(BillCacheCleaner.retentionDays(value))

    override var yimuMcpEnabled: Boolean by key(Setting.YIMU_MCP_ENABLED, false)

    private val yimuEndpointChangedAtKey = key(YIMU_ENDPOINT_CHANGED_AT, 0L)
    val yimuEndpointChangedAt get() = yimuEndpointChangedAtKey.get()

    private val yimuMcpUrlKey = key(Setting.YIMU_MCP_URL, McpHttpClient.DEFAULT_ENDPOINT)
    override var yimuMcpUrl: String
        get() = yimuMcpUrlKey.get()
        set(value) = synchronized(PrefManager) {
            val endpoint = value.trim()
            // 首次配置前没有远端记录。切换已使用的服务时隔离旧镜像、关联和复核项。
            val changed = endpoint != yimuMcpUrl &&
                (pref.contains(Setting.YIMU_MCP_URL) || yimuMcpToken.isNotBlank())
            pref.edit {
                if (changed) putLong(YIMU_ENDPOINT_CHANGED_AT, System.currentTimeMillis())
                putString(Setting.YIMU_MCP_URL, endpoint)
            }
        }

    override var yimuMcpToken: String
        get() = synchronized(PrefManager) { DeviceSecretVault.deviceSecret(Setting.YIMU_MCP_TOKEN) }
        set(value) = synchronized(PrefManager) { DeviceSecretVault.putDeviceSecret(Setting.YIMU_MCP_TOKEN, value) }

    override var yimuMcpLoopbackOnly: Boolean by key(Setting.YIMU_MCP_LOOPBACK_ONLY, true)
    override var yimuMcpSilentWrite: Boolean by key(Setting.YIMU_MCP_SILENT_WRITE, true)
    override var yimuMcpFallbackUri: Boolean by key(Setting.YIMU_MCP_FALLBACK_URI, true)
    override var yimuMcpRefundCategory: String by key(Setting.YIMU_MCP_REFUND_CATEGORY, "退款")
    override var yimuMcpRefundTag: String by key(Setting.YIMU_MCP_REFUND_TAG, "退款")
    override var yimuSentinelNotify: Boolean by key(Setting.YIMU_SENTINEL_NOTIFY, true)
    override var yimuSentinelPayNotify: Boolean by key(Setting.YIMU_SENTINEL_PAY_NOTIFY, false)
    override var yimuSyncOnAppOpen: Boolean by key(Setting.YIMU_SYNC_ON_APP_OPEN, true)
    override var yimuSyncWorkEnabled: Boolean by key(Setting.YIMU_SYNC_WORK_ENABLED, false)
    override var yimuSyncWorkHours: Int by key(Setting.YIMU_SYNC_WORK_HOURS, 12)
    override var yimuReviewMode: String by key(Setting.YIMU_REVIEW_MODE, "suggest")

    private val yimuAutoMergeLevelKey = key(Setting.YIMU_AUTO_MERGE_LEVEL, YiMuMergeLevel.STANDARD.value)
    override var yimuAutoMergeLevel: String
        get() = YiMuMergeLevel.parse(yimuAutoMergeLevelKey.get()).value
        set(value) = yimuAutoMergeLevelKey.set(YiMuMergeLevel.parse(value).value)

    override var yimuRefundAiEnabled: Boolean by key(Setting.YIMU_REFUND_AI_ENABLED, true)
    override var yimuRefundStrategy: String by key(Setting.YIMU_REFUND_STRATEGY, "strategy_b")
    override var yimuRefundDoneTag: String by key(Setting.YIMU_REFUND_DONE_TAG, "已退款")
    override var yimuPartialRefundTag: String by key(Setting.YIMU_PARTIAL_REFUND_TAG, "部分退款")

    override fun yimuConfig() = synchronized(PrefManager) {
        YiMuMcpConfig(
            endpoint = yimuMcpUrl, token = yimuMcpToken, enabled = yimuMcpEnabled,
            loopbackOnly = yimuMcpLoopbackOnly, silentWrite = yimuMcpSilentWrite,
            fallbackUri = yimuMcpFallbackUri, refundCategory = yimuMcpRefundCategory, refundTag = yimuMcpRefundTag,
            reviewMode = yimuReviewMode, refundAiEnabled = yimuRefundAiEnabled, refundStrategy = yimuRefundStrategy,
            refundDoneTag = yimuRefundDoneTag, partialRefundTag = yimuPartialRefundTag,
            mergeLevel = yimuAutoMergeLevel,
            endpointChangedAt = yimuEndpointChangedAt,
        )
    }

    fun refundConfig(): YiMuMcpConfig? = synchronized(PrefManager) {
        if (RecordingPrefStore.bookApp == YiMuSentinelCoordinator.PACKAGE) yimuConfig() else null
    }
}
