package org.ezbook.server.ledger

import android.net.Uri
import net.ankio.auto.constant.BookFeatures
import org.ezbook.server.constant.BillAction
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BookBillModel

data class LedgerCapabilities(
    val supportsCatalogSync: Boolean = false,
    val supportsBillQuery: Boolean = false,
    val supportsSilentWrite: Boolean = false,
    val supportsRefundUpdate: Boolean = false,
    val supportsUriFallback: Boolean = false,
) {
    val isBidirectionalMcp: Boolean get() = supportsBillQuery && supportsSilentWrite
    val supportsDirectRemoteEdit: Boolean get() = supportsBillQuery && supportsRefundUpdate
}

enum class DuplicateResolution { KEEP_REMOTE, UPDATE_REMOTE_WITH_LOCAL, KEEP_BOTH, DISCARD_BOTH }

fun interface UriLauncher {
    suspend fun launch(uri: Uri): Boolean
}

data class LedgerSyncOptions(
    val featureMultiBook: Boolean = false,
    val featureAssetManage: Boolean = false,
    val featureFee: Boolean = false,
    val featureMultiCurrency: Boolean = false,
    val featureTag: Boolean = false,
    val billFlagNotCount: Boolean = false,
    val billFlagNotBudget: Boolean = false,
    val showSuccessPopup: Boolean = false,
    val bookCount: suspend () -> Int = { 1 },
    val isCreditAccount: suspend (String) -> Boolean = { false },
    /** 异步等待后、发出实际写入前，由宿主核对本地原始账单是否仍有效。 */
    val isCurrent: (suspend () -> Boolean)? = null,
    /** 写入关联前核对原始字段，包括发送前按用户偏好移除的账户。 */
    val receiptIdFilter: ReceiptIdFilter? = null,
    val skipDuplicateCheck: Boolean = false,
)

/** 仅供回执保护使用。不要把原始账单或字段放进 LedgerSyncOptions 的 toString。 */
class ReceiptIdFilter(
    private val source: BillInfoModel,
    private val related: List<String> = emptyList(),
) {
    internal fun echoesText(id: String): Boolean = with(source) {
        sequenceOf(shopName, shopItem, remark, accountNameFrom, accountNameTo,
            rawAccountNameFrom, rawAccountNameTo, bookName, cateName, tags)
            .any { echoes(id, it) } || related.any { echoes(id, it) }
    }

    internal companion object {
        // 只拒绝整段文本原样回显。年份、卡尾及标签可能恰好构成正常数字编号。
        fun echoes(id: String, text: String): Boolean =
            id.any { !it.isDigit() } && id.equals(text.trim(), ignoreCase = true)
    }
}

enum class LedgerChannel { LOCAL, MCP, URI }

data class LedgerSyncResult(
    val success: Boolean,
    val channel: LedgerChannel? = null,
    val remoteId: String = "",
    val reason: String = "",
    val bills: List<BookBillModel> = emptyList(),
    val defaultBook: String = "",
    /** 本次只清理了不存在的远端关联；不得在同一次同步中自动新增。 */
    val remoteMissing: Boolean = false,
    val duplicateSuspected: Boolean = false,
) {
    companion object {
        fun uri(started: Boolean) = LedgerSyncResult(
            started, LedgerChannel.URI, reason = if (started) "" else "无法调起记账应用",
        )
        fun failed(reason: String, channel: LedgerChannel? = null) = LedgerSyncResult(false, channel, reason = reason)
    }
}

interface ExternalLedger {
    val pkg: String
    val name: String
    val link: String
    val icon: String
    val desc: String
    val features: List<BookFeatures>
    val sleepMs: Long
    val capabilities: LedgerCapabilities

    /** URI 模式只能报告能否调起应用，最终的同步标记由宿主负责。 */
    suspend fun syncBill(billInfoModel: BillInfoModel, options: LedgerSyncOptions, launcher: UriLauncher): LedgerSyncResult
    suspend fun syncCatalog(): LedgerSyncResult = LedgerSyncResult.failed("不支持目录同步")
    suspend fun queryPendingBills(billAction: BillAction, bookName: String): LedgerSyncResult =
        LedgerSyncResult.failed("不支持查询账单")
}
