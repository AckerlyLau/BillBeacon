/*
 * Copyright (C) 2023 ankio(ankio@ankio.net)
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

package org.ezbook.server.analysis

import androidx.room.withTransaction
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.models.BillResultModel
import org.ezbook.server.tools.roundAmount

/** 识别与落库之间的本地去重边界。一个父单只有最终提交时才会看到新渠道。 */
internal class BillManager(private val db: AppDatabase) {
    private data class Match(val original: BillInfoModel, val transfer: Boolean)

    private suspend fun find(bill: BillInfoModel): Match? =
        TransferRecognizer.recognize(bill, db)?.let { Match(it, transfer = true) }
            ?: DuplicateDetector.find(bill, db)?.let { Match(it, transfer = false) }

    suspend fun save(
        bill: BillInfoModel,
        source: AppDataModel,
        categorizeParent: suspend (BillInfoModel) -> Unit,
    ): BillResultModel {
        bill.money = bill.money.roundAmount()
        bill.fee = bill.fee.roundAmount()

        // 首次无匹配时，在同一短事务直接保存独立单。并发到达的第二个渠道必然能看到它。
        val match = deduplicationMutex.withLock {
            db.withTransaction {
                val candidate = find(bill)
                if (candidate == null) insert(bill, source)
                candidate
            }
        } ?: return BillResultModel(bill)

        val parent = match.original.copy()
        val assets = db.assetsDao().load()
        val child = if (match.transfer) {
            bill.copy().also { TransferRecognizer.merge(it, parent, assets) }
        } else BillMerger.mergeBillData(bill.copy(), parent, assets)
        // 确定通知消解存疑父单时，保留下来作子单的是旧来源；分类判断仍以新通知为准。
        if (needsRecategorize(parent, bill)) categorizeParent(parent)
        if (!child.isUncertain()) parent.ruleName = "由多个账单合并生成"
        if (!bill.isUncertain()) {
            parent.money = parent.money.roundAmount()
            parent.fee = parent.fee.roundAmount()
        }

        return deduplicationMutex.withLock {
            db.withTransaction {
                val dao = db.billInfoDao()
                if (dao.queryId(parent.id) != match.original ||
                    (child.isUncertain() && db.refundMatchDao().hasActiveLink(parent.id, ""))
                ) {
                    // 分类期间父单被编辑、删除、同步或再次合并。保留原始单侧信息，交给用户确认。
                    bill.auto = false
                    insert(bill, source)
                    BillResultModel(bill)
                } else {
                    check(dao.update(parent) == 1)
                    insert(child, source, parent)
                    BillResultModel(
                        child, parent,
                        resolvedUncertain = match.original.isUncertain() && !parent.isUncertain(),
                    )
                }
            }
        }
    }

    private suspend fun insert(bill: BillInfoModel, source: AppDataModel, parent: BillInfoModel? = null) {
        bill.groupId = parent?.id ?: -1L
        bill.state = when (parent?.state) {
            null -> BillState.Wait2Edit
            BillState.Synced -> BillState.Synced
            else -> BillState.Edited
        }
        bill.id = db.billInfoDao().insert(bill)
        db.dataDao().update(source)
    }

    private companion object {
        val deduplicationMutex = Mutex()
    }
}

/** 独立单已完成分类；已同步或手动确认的父单保留原值。 */
internal fun needsRecategorize(finalBill: BillInfoModel, categorized: BillInfoModel): Boolean =
    finalBill !== categorized && !categorized.isUncertain() && !finalBill.isUncertain() &&
        !BillMerger.isUserLocked(finalBill)
