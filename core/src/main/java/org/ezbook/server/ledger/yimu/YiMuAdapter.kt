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

package org.ezbook.server.ledger.yimu

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import net.ankio.auto.constant.BookFeatures
import org.ezbook.server.constant.BillAction
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.YiMuBillType
import org.ezbook.server.currency.CurrencyService
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BookBillModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.ExternalLedger
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.UriLauncher
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.log.ServerLog
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.CategoryPath
import org.ezbook.server.tools.LedgerTime
import org.ezbook.server.tools.projectAmount

/**
 * 一木记账适配接口
 *
 * 文档：https://www.yimuapp.com/doc/import/scheme-url.html
 *
 * 收支：yimu://api/addbill?money=...&parentCategory=...&asset=...
 * 转账：yimu://api/addbill?type=transfer&money=...&fromAsset=...&toAsset=...
 * 还款：yimu://api/addbill?type=repayment&money=...&fromAsset=...&toAsset=...
 */
class YiMuAdapter(private val config: () -> YiMuMcpConfig = { YiMuMcpConfig() }) : ExternalLedger {
    override val capabilities: LedgerCapabilities get() = YiMuConnection.capabilities(config())

    override val pkg: String
        get() = "com.wangc.bill"
    override val link: String
        get() = "https://www.yimuapp.com/doc/index.html"
    override val icon: String
        get() = "https://pp.myapp.com/ma_icon/0/icon_54055885_1749720845/256"
    override val desc: String
        get() = "一木记账提供轻便、智能的记账服务。说话、打字即可快速录入、智能分类；按月查看分类统计，消费走向一目了然；支持Android、iOS、微信公众号等平台，数据实时互通，省心放心；一木记账，记录精彩生活！"
    override val name: String
        get() = "一木记账"

    override val features: List<BookFeatures> get() {
        return listOf(
            BookFeatures.MULTI_BOOK,
            // BookFeatures.FEE,
            BookFeatures.TAG, //标签
            // BookFeatures.LEADING, //债务
            BookFeatures.ASSET_MANAGE,
            //  BookFeatures.MULTI_CURRENCY, //币种
            //   BookFeatures.REIMBURSEMENT ,//报销
        )
    }

    override suspend fun syncCatalog() = mcpResult {
        val result = YiMuCatalogSyncer(it).sync()
        LedgerSyncResult(true, LedgerChannel.MCP, defaultBook = result.defaultBook)
    }

    override suspend fun queryPendingBills(billAction: BillAction, bookName: String) = mcpResult { client ->
        val book = bookName.ifBlank { null }
        val rows = when (billAction) {
            BillAction.SYNC_REIMBURSE_BILL -> client.listReimbursements().map { item ->
                BookBillModel().apply {
                    remoteId = item.billId
                    money = item.amount
                    remark = item.remark
                }
            }
            BillAction.SYNC_RECENT_EXPENSE_BILL -> client.queryBills(BillQuery(book = book, type = "expense")).bills.map { item ->
                BookBillModel().apply {
                    remoteId = item.remoteId
                    money = item.money
                    remark = item.remark
                    time = item.time
                    category = listOf(item.category, item.subCategory).filter(String::isNotBlank).joinToString("-")
                }
            }
            else -> emptyList()
        }
        LedgerSyncResult(true, LedgerChannel.MCP, bills = rows)
    }

    private suspend fun mcpResult(block: suspend (YiMuMcpClient) -> LedgerSyncResult): LedgerSyncResult =
        try {
            block(YiMuConnection.client(config()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LedgerSyncResult.failed((e as? McpException)?.message ?: "一木同步失败", LedgerChannel.MCP)
        }

    override suspend fun syncBill(
        billInfoModel: BillInfoModel, options: LedgerSyncOptions, launcher: UriLauncher,
    ): LedgerSyncResult = YiMuBillLocks.run(localId = billInfoModel.id) {
        sync(billInfoModel, options, launcher, config())
    }

    private suspend fun sync(
        billInfoModel: BillInfoModel, options: LedgerSyncOptions, launcher: UriLauncher, settings: YiMuMcpConfig,
    ): LedgerSyncResult {
        if (billInfoModel.id < 0) return LedgerSyncResult.failed("请从一木账单页直接编辑原单")
        val base = if (billInfoModel.currency.isBlank()) null else SettingUtils.baseCurrency()
        if (base != null && !CurrencyService.ensureRate(billInfoModel, base)) {
            return LedgerSyncResult.failed(CurrencyService.MISSING_RATE)
        }
        val amount = projectAmount(billInfoModel.money, billInfoModel.currency, base)
            ?: return LedgerSyncResult.failed(CurrencyService.MISSING_RATE)
        val fee = projectAmount(billInfoModel.fee, billInfoModel.currency, base)
            ?: return LedgerSyncResult.failed(CurrencyService.MISSING_RATE)
        val normalized = billInfoModel.standaloneRefund(settings)
        val bill = normalized.copy(money = amount, fee = fee, currency = "")
        val id = billInfoModel.id
        if (id > 0) {
            if (YiMuSyncBatch.detached(id)) {
                return LedgerSyncResult(false, LedgerChannel.MCP, remoteMissing = true,
                    reason = "关联已解除，本批次不再写入。请核对后再次保存。")
            }
            // 已关联的父单也可能有另一笔待核对记录，不能在人工裁决前把它当成普通重试。
            if (!options.skipDuplicateCheck && pendingDuplicate(id, settings.endpointChangedAt)) return duplicateResult()
            val links = Db.get().mcpWriteAuditDao()
            val link = links.activeForBill(id, settings.endpointChangedAt).firstOrNull()
            // 仅旧端点有归属时既不能回写同号账单，也不能把它当作未提交的新单。
            if (link == null && settings.endpointChangedAt > 0 && links.activeForBill(id).isNotEmpty()) {
                return LedgerSyncResult.failed("一木连接已切换，请重新核对账单关联", LedgerChannel.MCP)
            }
            if (link != null) {
                // 等待期间哨兵或另一提交已收口，不能再把旧识别字段覆盖到一木。
                if (!options.skipDuplicateCheck && billInfoModel.state != BillState.Synced &&
                    Db.get().billInfoDao().queryId(id) == billInfoModel.copy(state = BillState.Synced, syncError = "")
                ) {
                    return LedgerSyncResult(true, LedgerChannel.MCP, link.remoteBillId)
                }
                if (!settings.enabled || !settings.silentWrite || normalized.type !in listOf(BillType.Expend, BillType.Income)) {
                    return LedgerSyncResult.failed("已有一木账单，请在一木中修改或启用 MCP 静默更新", LedgerChannel.MCP)
                }
                return YiMuBillLocks.run(remoteIds = listOf(link.remoteBillId)) {
                    if (YiMuSyncBatch.detached(id) || links.activeForBill(id, settings.endpointChangedAt).firstOrNull() != link) {
                        LedgerSyncResult.failed("关联已变更，请核对后再保存", LedgerChannel.MCP)
                    } else updateExisting(settings, normalized, link.remoteBillId, options)
                }
            }
        }
        if (bill.type !in listOf(BillType.Expend, BillType.Income, BillType.Transfer, BillType.ExpendRepayment)) {
            return LedgerSyncResult.failed("一木暂不支持该账单类型")
        }
        if (settings.enabled) {
            try {
                val client = YiMuConnection.client(settings).forSync(options.isCurrent, options.receiptIdFilter ?: ReceiptIdFilter(bill))
                if (id > 0 && !options.skipDuplicateCheck) {
                    // 查询发起前完成的另一渠道补全可正常使用，查询途中的改删则不采纳。
                    YiMuSyncBatch.run(fresh = true) {
                        checkBeforeInsert(client, billInfoModel, settings, options.isCurrent)
                    }?.let { return it }
                }
                if (settings.silentWrite) {
                    val result = silentWrite(client, bill)
                    ServerLog.i("YiMu syncBill MCP ok localBillId=$id")
                    return LedgerSyncResult(true, LedgerChannel.MCP, result.remoteId)
                }
            } catch (e: McpException) {
                val fallback = e.safeToFallback && settings.fallbackUri
                ServerLog.w("YiMu syncBill MCP localBillId=${bill.id} fallback=${if (fallback) "URI" else "none"} " +
                    "${e.diagnostic()}${e.logDetail(settings.token)}")
                if (!fallback) return LedgerSyncResult.failed(e.message.orEmpty(), LedgerChannel.MCP)
            } catch (_: SecurityException) {
                return LedgerSyncResult.failed("请检查一木 MCP 地址及回环限制", LedgerChannel.MCP)
            }
        } else if (!settings.enabled && !settings.fallbackUri) {
            return LedgerSyncResult.failed("一木 MCP 未启用，账单待同步")
        }

        if (options.isCurrent?.invoke() == false) return LedgerSyncResult.failed("账单已变更，请刷新后重试")
        val uri = when (bill.type) {
            BillType.Expend, BillType.Income -> buildIncomeExpendUri(bill)
            else -> buildTransferRepaymentUri(bill, options.isCreditAccount)
        }
        val launched = launcher.launch(uri)
        if (launched) {
            YiMuSelfWrites.remember(bill, uri.getQueryParameter("type"))
            YiMuLedgerReader.resetReports()
        }
        return LedgerSyncResult.uri(launched)
    }

    private suspend fun silentWrite(client: YiMuMcpClient, bill: BillInfoModel): WriteResult = with(bill) {
        if (type == BillType.Transfer || type == BillType.ExpendRepayment) {
            client.addTransfer(accountNameFrom, accountNameTo, money, if (fee < 0) -fee else 0.0, time, remark, id, bookName,
                repayment = type == BillType.ExpendRepayment)
        } else {
            client.addBill(bill.asInput(), id)
        }
    }

    private suspend fun updateExisting(
        settings: YiMuMcpConfig, bill: BillInfoModel, remoteId: String, options: LedgerSyncOptions,
    ): LedgerSyncResult = try {
        val client = YiMuConnection.client(settings).forSync(options.isCurrent, options.receiptIdFilter ?: ReceiptIdFilter(bill))
        val target = client.originalForUpdate(remoteId)
        val input = bill.asInput().forTarget(bill, target, SettingUtils.baseCurrency())
        client.updateLinkedBill(remoteId, bill.id, input, options.featureAssetManage, target)
        LedgerSyncResult(true, LedgerChannel.MCP, remoteId)
    } catch (e: McpException) {
        ServerLog.w("YiMu update localBillId=${bill.id} ${e.diagnostic()} failure=${e.toolFailure}${e.logDetail(settings.token)}")
        if (e.toolFailure == McpException.ToolFailure.NOT_FOUND) {
            withContext(NonCancellable) { removeRemote(remoteId, settings.endpointChangedAt) }
            LedgerSyncResult(false, LedgerChannel.MCP, remoteMissing = true,
                reason = "原账单已在一木中删除，已解除关联。如需重新入账，请再次保存。")
        } else LedgerSyncResult.failed(e.message.orEmpty(), LedgerChannel.MCP)
    } catch (_: SecurityException) {
        LedgerSyncResult.failed("请检查一木 MCP 地址及回环限制", LedgerChannel.MCP)
    }

    private fun Uri.Builder.appendIfNotBlank(key: String, value: String) {
        if (value.isNotBlank()) appendQueryParameter(key, value)
    }

    /**
     * 构建收支账单 URI（不传 type，沿用原协议）。
     */
    private fun buildIncomeExpendUri(billInfoModel: BillInfoModel): Uri {
        // 分类（父/子）：收入场景将父类固定为"收入"，子类使用原父类；支出保持原父/子
        val (rawParent, rawChild) = billInfoModel.categoryPair()
        val (parentCategory, childCategory) = if (billInfoModel.type == BillType.Income) {
            "收入" to rawParent
        } else {
            rawParent to rawChild
        }

        // 账户：收支只需单账户，优先转出再转入
        val asset = sequenceOf(billInfoModel.accountNameFrom, billInfoModel.accountNameTo)
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()

        return Uri.Builder()
            .scheme("yimu")
            .authority("api")
            .appendPath("addbill")
            .appendQueryParameter("money", billInfoModel.money.toString())
            .apply {
                appendIfNotBlank("parentCategory", parentCategory)
                appendIfNotBlank("childCategory", childCategory)
                appendIfNotBlank("time", formatTimeOrEmpty(billInfoModel.time))
                appendIfNotBlank("remark", billInfoModel.remark)
                appendIfNotBlank("asset", asset)
                appendIfNotBlank("bookName", billInfoModel.bookName)
                appendIfNotBlank("tags", billInfoModel.tags.trim(',', ' '))
            }
            .build()
    }

    /**
     * 构建转账/还款 URI。
     *
     * - Transfer：默认 type=transfer；目标账户为信用卡时改为 repayment
     * - ExpendRepayment：固定 type=repayment
     */
    internal fun buildTransferRepaymentUri(
        billInfoModel: BillInfoModel,
        isCredit: (String) -> Boolean = { false },
    ): Uri {
        val type = when {
            billInfoModel.type == BillType.ExpendRepayment -> "repayment"
            isCredit(billInfoModel.accountNameTo) -> "repayment"
            else -> "transfer"
        }

        return Uri.Builder()
            .scheme("yimu")
            .authority("api")
            .appendPath("addbill")
            .appendQueryParameter("type", type)
            .appendQueryParameter("money", billInfoModel.money.toString())
            .apply {
                appendIfNotBlank("fromAsset", billInfoModel.accountNameFrom)
                appendIfNotBlank("toAsset", billInfoModel.accountNameTo)
                appendIfNotBlank("bookName", billInfoModel.bookName)
                appendIfNotBlank("tags", billInfoModel.tags.trim(',', ' '))
                appendIfNotBlank("time", formatTimeOrEmpty(billInfoModel.time))
                appendIfNotBlank("remark", billInfoModel.remark)
            }
            .build()
    }

    /**
     * 将毫秒时间戳格式化为 yyyy-MM-dd HH:mm:ss；无效时间返回空串。
     */
    private fun formatTimeOrEmpty(timeMillis: Long): String {
        if (timeMillis <= 0) return ""
        return LedgerTime.SECOND.format(timeMillis)
    }

    override val sleepMs = 0L
}

internal fun BillInfoModel.asInput(): BillInput {
    val (parent, child) = CategoryPath.split(cateName, type == BillType.Income)
    return BillInput(
        requireNotNull(YiMuBillType.direction(type)).code, money, time, parent, child,
        accountNameFrom.ifBlank { accountNameTo }, bookName, remark, getTagList().distinct(),
        excluded = hasFlag(BillInfoModel.FLAG_NOT_COUNT),
        notBudget = hasFlag(BillInfoModel.FLAG_NOT_BUDGET),
        currency = if (currency.isBlank()) "" else currencyCode(),
    )
}

/** 未关联原消费的退款走普通收入，首次写入、重试和疑重处理保持同一表示。 */
internal fun BillInfoModel.standaloneRefund(config: YiMuMcpConfig): BillInfoModel {
    if (type != BillType.IncomeRefund || extendData.isNotBlank()) return this
    return copy(
        type = BillType.Income, cateName = config.refundCategory.ifBlank { "退款" },
        remark = "退款 $remark".trim(),
        tags = (getTagList() + config.refundTag.ifBlank { "退款" }).distinct().joinToString(","),
    )
}

/** update_bill 没有币种参数，传入金额必须使用目标单的币种。 */
internal fun BillInput.forTarget(
    source: BillInfoModel, target: ExternalBillModel, base: String,
): BillInput {
    val targetCode = target.currency.trim().ifBlank { base }
    val amount = when {
        targetCode.equals(base, true) -> projectAmount(source.money, source.currency, base)
            ?: throw McpException(McpException.Kind.TOOL, CurrencyService.MISSING_RATE)
        targetCode.equals(currency.ifBlank { base }, true) -> source.money
        else -> throw McpException(McpException.Kind.TOOL, "账单币种不一致，请在一木中核对")
    }
    return copy(amount = amount, currency = target.currency)
}
