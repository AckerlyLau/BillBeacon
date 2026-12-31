/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package net.ankio.auto.ui.screen.billeditor

import net.ankio.auto.App
import net.ankio.auto.R
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.RemoteBillRef
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.tools.runCatchingExceptCancel

/** 冻结本次确认的账单和记忆选项，只有实际保存成功才更新偏好和规则。 */
internal object BillEditorSaveController {
    fun save(
        editor: BillEditorState,
        original: BillInfoModel,
        parents: List<BillInfoModel>,
        onClose: (BillInfoModel) -> Unit,
    ) {
        if (editor.saving) return
        val bill = editor.bill
        if (!bill.money.isFinite() || !bill.fee.isFinite() || BillAPI.snapshot(bill).money <= 0) {
            ToastUtils.error(R.string.bill_positive_amount)
            return
        }
        val link = editor.features.remoteInfo
        val config = link?.let { PrefManager.yimuConfig() }
        val targetChanged = if (link == null) {
            bill.id < 0 || editor.features.remoteEdit
        } else {
            !AppAdapterManager.adapter().capabilities.supportsDirectRemoteEdit ||
                config?.endpointChangedAt != link.endpointChangedAt
        }
        if (targetChanged) {
            ToastUtils.warn(R.string.yimu_edit_changed)
            return
        }
        if (link != null && bill.type != BillType.Expend && bill.type != BillType.Income) {
            ToastUtils.warn(R.string.yimu_edit_unsupported)
            return
        }

        editor.prepareSave()
        // 本地写入会回填 ID 和同步状态，始终与界面快照分开。
        val snapshot = BillAPI.snapshot(editor.bill)
        val assetEnabled = editor.features.assetManage && PrefManager.featureAssetManage
        val memory = if (link == null || canRememberRemote(snapshot, parents)) {
            Memory(editor, assetEnabled, if (link == null) snapshot.copy() else snapshot.withRecognition(original, parents))
        } else null
        fun saved() {
            memory?.commit()
            onClose(snapshot)
        }

        if (link != null && config != null) {
            App.launch {
                try {
                    when (updateRemote(config, link, snapshot, original, assetEnabled)) {
                        RemoteResult.SAVED -> saved()
                        RemoteResult.GONE -> onClose(snapshot)
                        RemoteResult.FAILED -> Unit
                    }
                } finally {
                    editor.finishSave()
                }
            }
        } else {
            BillTool.saveBill(
                snapshot,
                refundMatchId = editor.refundMatchId,
                selectionFingerprint = editor.selectionFingerprint,
                reuseSelectedRefund = editor.chosenByUser,
                onResult = { result ->
                    when (result) {
                        BillTool.SaveResult.Saved -> saved()
                        BillTool.SaveResult.Changed -> editor.requireReselection()
                        BillTool.SaveResult.Failed -> Unit
                    }
                },
                onComplete = editor::finishSave,
            )
        }
    }

    private enum class RemoteResult { SAVED, GONE, FAILED }

    private suspend fun updateRemote(
        config: YiMuMcpConfig,
        link: RemoteBillRef,
        snapshot: BillInfoModel,
        original: BillInfoModel,
        assetEnabled: Boolean,
    ): RemoteResult {
        val attempt = runCatchingExceptCancel {
            YiMuMcpAPI.updateRemoteBill(
                config, link.remoteId, snapshot, link.initialTags, link.localBillId,
                initialBill = original, assetEnabled = assetEnabled,
            )
        }
        val result = attempt.getOrNull()
        val failure = attempt.exceptionOrNull() as? McpException
        return when {
            result?.success == true -> {
                ToastUtils.info(R.string.yimu_edit_saved)
                RemoteResult.SAVED
            }
            result?.remoteMissing == true || failure?.toolFailure == McpException.ToolFailure.NOT_FOUND -> {
                ToastUtils.warn(R.string.yimu_edit_gone)
                RemoteResult.GONE
            }
            else -> {
                val reason = result?.reason?.takeIf(String::isNotBlank) ?: failure?.message
                if (reason != null) ToastUtils.error(reason) else ToastUtils.error(R.string.yimu_edit_failed)
                RemoteResult.FAILED
            }
        }
    }

    private class Memory(editor: BillEditorState, assetEnabled: Boolean, private val bill: BillInfoModel) {
        private val category = editor.rememberCategory
        private val asset = editor.rememberAsset.takeIf { assetEnabled }
        private val createRule = editor.shouldRememberCategory()
        private val createMapping = assetEnabled && editor.shouldRememberAsset()
        private val rememberTime = editor.rememberTime

        fun commit() {
            PrefManager.rememberCategory = category
            val assetsEnabled = PrefManager.featureAssetManage
            if (asset != null && assetsEnabled) PrefManager.autoAssetMapping = asset
            val learnAsset = assetsEnabled && createMapping
            if (createRule || learnAsset) {
                App.launchIO { rememberBillSettings(bill, createRule, learnAsset, rememberTime) }
            }
        }
    }
}
