/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.billeditor

import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.AssetsMapAPI
import net.ankio.auto.http.api.CategoryRuleAPI
import net.ankio.auto.ui.utils.ToastUtils
import org.ezbook.server.db.model.AssetsMapModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.tools.runCatchingExceptCancel

/** 保存后的值决定映射目标。商户、原始账户等匹配条件来自修改前的识别记录。 */
internal fun BillInfoModel.withRecognition(original: BillInfoModel, parents: List<BillInfoModel>): BillInfoModel {
    val captured = parents.firstOrNull { it.shopName.isNotBlank() || it.shopItem.isNotBlank() }
    val merchant = captured?.shopName ?: original.shopName
    val item = captured?.shopItem ?: original.shopItem
    val raw = parents.firstNotNullOfOrNull { it.rawAccountNameFrom.takeIf(String::isNotBlank) }
    return copy(
        shopName = if (merchant.isBlank() && item.isBlank()) original.remark.ifBlank { remark } else merchant,
        shopItem = item,
        rawAccountNameFrom = raw ?: original.rawAccountNameFrom.ifBlank {
            original.accountNameFrom.ifBlank { parents.firstOrNull()?.accountNameFrom.orEmpty() }
        },
    )
}

/** 只在账单操作成功后调用，记忆失败不重发已完成的远端写入。 */
internal suspend fun rememberBillSettings(bill: BillInfoModel, createRule: Boolean, rememberAsset: Boolean, rememberTime: Boolean = false) {
    if (createRule && bill.hasValidCategory()) {
        runCatchingExceptCancel {
            val rule = BillEditorLogic.autoCategoryRule(bill, rememberTime) ?: return@runCatchingExceptCancel
            check(CategoryRuleAPI.put(rule, prepend = true) > 0)
            ToastUtils.info(autoApp.getString(R.string.remember_category_success, bill.cateName))
        }.onFailure { ToastUtils.error(R.string.update_error) }
    }
    if (rememberAsset) for ((raw, account) in BillEditorLogic.assetMapPairs(bill)) {
        runCatchingExceptCancel {
            val mapping = AssetsMapAPI.getByName(raw) ?: AssetsMapModel().apply { name = raw }
            if (mapping.mapName != account) {
                mapping.mapName = account
                check(AssetsMapAPI.put(mapping, keepOrder = true) > 0)
            }
        }.onFailure { ToastUtils.error(R.string.update_error) }
    }
}

internal fun canRememberRemote(bill: BillInfoModel, parents: List<BillInfoModel>) =
    parents.isNotEmpty() || bill.shopName.isNotBlank() || bill.shopItem.isNotBlank() || bill.remark.isNotBlank()
