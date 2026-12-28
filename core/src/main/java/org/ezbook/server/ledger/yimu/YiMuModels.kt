package org.ezbook.server.ledger.yimu

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.ledger.mcp.invalidResponse
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class YiMuBook(val id: String, val name: String, val isDefault: Boolean, val icon: String)
data class YiMuCategory(val id: String, val name: String, val type: String, val parentId: String, val icon: String)
data class YiMuAccount(
    val name: String, val type: String, val creditLimit: Double, val billDay: Int, val icon: String,
)
/** 实时余额与目录分开。未报告的余额或额度不能当作零。 */
data class AccountBalance(
    val name: String, val type: String, val balance: Double?, val currency: String,
    val creditLimit: Double?, val billDay: Int?,
)
data class CurrencyTotal(
    val currency: String, val total: Double?, val assets: Double?, val liabilities: Double?,
)
data class AccountsSnapshot(
    val accounts: List<AccountBalance>, val debtAccounts: List<AccountBalance>,
    val currencyTotals: List<CurrencyTotal>, val investmentMarketValue: Double?,
)
data class YiMuTag(val name: String, val group: String)

data class BillQuery(
    val month: YearMonth? = null,
    val startDate: LocalDate? = null,
    val endDate: LocalDate? = null,
    val book: String? = null,
    val type: String = "all",
    val category: String? = null,
    val tag: String? = null,
    val account: String? = null,
    val keyword: String? = null,
    val minAmount: Double? = null,
    val maxAmount: Double? = null,
    val ids: List<String>? = null,
    val includeExcluded: Boolean = false,
    val sort: String? = null,
    val limit: Int = 500,
    val offset: Int = 0,
) {
    init {
        require(type in listOf("all", "expense", "income"))
        require(sort == null || sort in listOf("time_desc", "time_asc", "amount_desc", "amount_asc"))
        require(limit in 1..500 && offset >= 0)
        require(startDate == null || endDate == null || !startDate.isAfter(endDate))
    }
}

data class BillPage(
    val bills: List<ExternalBillModel>, val truncated: Boolean, val nextOffset: Int?, val total: Int? = null,
)
data class BillInput(
    val type: String,
    val amount: Double,
    val time: Long,
    val category: String,
    val subCategory: String = "",
    val account: String = "",
    val book: String = "",
    val remark: String = "",
    val tags: List<String> = emptyList(),
    // 本地账本和读取模型共享这些字段，一木写接口不支持它们。
    val excluded: Boolean = false,
    val notBudget: Boolean = false,
    val location: String = "",
    val currency: String = "",
) {
    init { require(type == "income" || type == "expense") }

    internal fun params() = args(
        "type" to type, "amount" to amount, "time" to minute(time), "category" to category.ifBlank { null },
        "sub_category" to subCategory.takeIf { type == "expense" && it.isNotBlank() },
        "account" to account.ifBlank { null }, "book" to book.ifBlank { null }, "remark" to remark,
        "tags" to tags, "create_tags" to true,
    )
}

// tags 缺省时保留原标签，显式空列表才清空。增删个别标签仍用 set_bill_tags。
data class BillPatch(
    val type: String? = null,
    val amount: Double? = null,
    val time: Long? = null,
    val category: String? = null,
    val subCategory: String? = null,
    val account: String? = null,
    val book: String? = null,
    val remark: String? = null,
    val excluded: Boolean? = null,
    val reimburse: Boolean? = null,
    val tags: List<String>? = null,
    val createTags: Boolean? = null,
) {
    init {
        if (type != null) require(type in setOf("expense", "income") && !category.isNullOrBlank())
    }
}

data class WriteResult(val remoteIds: List<String>, val writeLogId: String = "") {
    val remoteId get() = remoteIds.firstOrNull().orEmpty()
}

data class WriteLog(
    val id: String, val summary: String, val action: String, val time: Long?, val undone: Boolean,
)
data class DetailPage<T>(
    val items: List<T>, val nextOffset: Int?, val total: Int?, val balance: Double? = null,
)
data class AccountFlow(
    val id: String, val time: Long, val amount: Double, val balance: Double?, val remark: String,
    val type: String = "", val category: String = "", val currency: String = "",
)
data class Debt(val id: String, val account: String, val type: String, val amount: Double?, val remaining: Double?)
data class DebtSummary(
    val items: List<Debt>,
    val totalReceivable: Double? = null,
    val totalPayable: Double? = null,
    val homeLoanRemainingPrincipal: Double? = null,
    val instalmentRemaining: Double? = null,
    val note: String = "",
)
data class Reimbursement(
    val billId: String, val amount: Double, val status: String, val remark: String,
    val reimbursed: Double? = null, val pending: Double? = null, val time: Long? = null,
    val category: String = "", val account: String = "",
)
data class Investment(
    val id: String, val name: String, val balance: Double, val profit: Double?,
    val shares: Double? = null, val cost: Double? = null, val currentPrice: Double? = null,
    val priceTime: String = "", val marketValue: Double? = null, val currency: String = "",
)
data class InvestmentRecord(
    val id: String, val time: Long, val type: String, val amount: Double,
    val investment: String = "", val shares: Double? = null, val price: Double? = null,
    val fee: Double? = null, val remark: String = "",
)
data class Period(val startDate: LocalDate, val endDate: LocalDate, val book: String? = null) {
    init { require(!endDate.isBefore(startDate)) }
}
data class Overview(
    val expense: Double, val income: Double, val balance: Double, val count: Int? = null,
    val hasExpense: Boolean = true, val hasIncome: Boolean = true, val dailyAverage: Double? = null,
)
data class Stat(
    val name: String, val amount: Double, val count: Int?, val expense: Double?, val income: Double?,
    val hasAmount: Boolean = true,
)
data class CustomBudget(val name: String, val total: Double?, val spent: Double?, val remaining: Double?)
data class Budget(
    val total: Double, val spent: Double, val remaining: Double,
    val configured: Boolean = true, val tip: String = "", val customBudgets: List<CustomBudget> = emptyList(),
)
data class Comparison(
    val current: Overview, val previous: Overview, val type: String = "expense",
    val diff: Double? = null, val changePercent: Double? = null, val note: String = "",
    val categories: List<CategoryComparison> = emptyList(),
)
data class CategoryComparison(
    val name: String, val a: Double?, val b: Double?, val diff: Double?, val changePercent: Double?,
    val subCategory: String = "",
)
data class Upcoming(val name: String, val time: Long, val amount: Double?, val type: String)

private val minuteFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
internal fun minute(time: Long): String =
    Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(minuteFormat)

internal fun parseTime(value: String): Long? {
    value.toLongOrNull()?.let { return if (it in 1_000_000_000..9_999_999_999) it * 1000 else it }
    val text = value.trim().replace(' ', 'T')
    val zone = ZoneId.systemDefault()
    return runCatching {
        if ('T' in text) LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
        else LocalDate.parse(text).atStartOfDay(zone).toInstant().toEpochMilli()
    }.getOrNull()
}

/** 一木的数字账单编号按 integer 发送，兼容使用字符串编号的旧服务。 */
internal fun mcpId(id: String): Any =
    if (id.all { it in '0'..'9' }) id.toLongOrNull() ?: id else id

internal fun args(vararg pairs: Pair<String, Any?>) = JsonObject().apply {
    pairs.forEach { (name, value) ->
        if (value != null) add(name, McpJsonRpc.gson.toJsonTree(value))
    }
}

internal fun JsonElement.field(vararg keys: String): JsonElement? =
    if (!isJsonObject) null else keys.firstNotNullOfOrNull { asJsonObject[it]?.takeUnless { v -> v.isJsonNull } }

internal fun JsonElement.str(vararg keys: String): String {
    val value = if (isJsonPrimitive && "name" in keys) this else field(*keys) ?: return ""
    return when {
        value.isJsonPrimitive -> value.asString.trim()
        value.isJsonObject -> value.asJsonObject["name"]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        else -> ""
    }
}
/** 查账必须区分真正的 0 元和缺失、溢出等无效金额。非查询的可选字段仍允许缺失。 */
private fun JsonElement.decimal(): BigDecimal {
    val value = takeIf { it.isJsonPrimitive }?.asString?.trim()?.toBigDecimalOrNull() ?: invalidResponse()
    val number = value.toDouble()
    if (!number.isFinite() || number == 0.0 && value.signum() != 0) invalidResponse()
    return value.stripTrailingZeros()
}

internal fun JsonElement.requiredMoney(vararg keys: String): Double =
    field(*keys)?.decimal()?.toDouble() ?: invalidResponse()

internal fun JsonElement.optionalMoney(vararg keys: String): Double? =
    field(*keys)?.let { requiredMoney(*keys) }

internal fun JsonElement.billCount(): Int? = field("count", "bill_count")?.let {
    str("count", "bill_count").toIntOrNull()?.takeIf { n -> n >= 0 } ?: invalidResponse()
}

internal fun JsonElement.number(vararg keys: String) = str(*keys).toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
internal fun JsonElement.flag(vararg keys: String) = str(*keys).lowercase() in listOf("1", "true", "是")
internal fun JsonElement.date() = parseTime(str("time", "date", "created_at", "due_date")) ?: 0L
internal fun JsonElement.items(vararg keys: String): List<JsonElement> {
    val list = if (isJsonArray) this else field(*keys, "items", "list", "data", "records")
    return list?.takeIf { it.isJsonArray }?.asJsonArray?.toList() ?: invalidResponse()
}

internal fun fingerprint(vararg fields: Any): String {
    val bytes = McpJsonRpc.gson.toJson(fields).toByteArray()
    return MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
}

internal fun ExternalBillModel.withFingerprint() = copy(
    fingerprint = fingerprint(bookName, type, money, time / 60_000, account, toAccount, remark),
)

internal fun JsonElement.bill(
    amount: Double = number("amount", "money"), protectTags: (String) -> String = { it },
): ExternalBillModel = BillFields(this, exact = false).read(amount, protectTags)

internal fun JsonElement.queryBill(exact: Boolean, defaultBook: String = "", protectTags: (String) -> String) =
    BillFields(this, exact).read(null, protectTags, defaultBook)

/** 只对调用方声明的同义字段比较解析值，null 视为未提供，不搜索其他对象。 */
private inline fun <T : Any> JsonElement.agreed(vararg keys: String, parse: (JsonElement) -> T): T? {
    if (!isJsonObject) invalidResponse()
    var value: T? = null
    for (key in keys) {
        val raw = asJsonObject[key]?.takeUnless { it.isJsonNull } ?: continue
        val next = parse(raw)
        if (value != null && value != next) invalidResponse()
        value = next
    }
    return value
}

private fun scalar(value: JsonElement): String =
    value.takeIf { it.isJsonPrimitive && !it.asJsonPrimitive.isBoolean }?.asString?.trim() ?: invalidResponse()

internal fun JsonElement.agreedId(vararg keys: String) = agreed(*keys, parse = ::scalar)

/** 只在按 ID 确认版本时要求同组所有非 null 的值可解析且等价。快照和展示仍允许缺字段。 */
private class BillFields(private val row: JsonElement, private val exact: Boolean) {
    private fun text(value: JsonElement): String =
        value.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim() ?: invalidResponse()

    private fun name(value: JsonElement): String {
        if (!exact) return value.str("name")
        return text(if (value.isJsonObject) value.asJsonObject["name"] ?: invalidResponse() else value)
    }

    private fun label(vararg keys: String) = optionalLabel(*keys).orEmpty()

    private fun optionalAmount(vararg keys: String): Double {
        if (!exact) return row.number(*keys)
        val number = row.agreed(*keys, parse = JsonElement::decimal) ?: return 0.0
        if (number.signum() < 0) invalidResponse()
        return number.toDouble()
    }

    // 展示、快照和写前比对必须将同一个有效值读成同一标志。
    private fun flagValue(value: JsonElement): Boolean? {
        val text = value.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase() ?: return null
        return when (text) {
            "true", "是" -> true
            "false", "否" -> false
            else -> text.toBigDecimalOrNull()?.let {
                when {
                    it.signum() == 0 -> false
                    it.compareTo(BigDecimal.ONE) == 0 -> true
                    else -> null
                }
            }
        }
    }

    private fun flag(vararg keys: String): Boolean? =
        if (exact) row.agreed(*keys) { flagValue(it) ?: invalidResponse() }
        else row.field(*keys)?.let(::flagValue)

    private fun optionalLabel(vararg keys: String): String? =
        if (exact) row.agreed(*keys, parse = ::name) else row.field(*keys)?.let(::name)

    fun read(amount: Double?, protectTags: (String) -> String, defaultBook: String = ""): ExternalBillModel {
        val id = arrayOf("bill_id", "id", "remoteId", "remote_id")
        val remoteId = if (exact) row.agreedId(*id)?.takeIf { it.isNotBlank() } ?: invalidResponse()
            else row.str(*id)
        val money = amount ?: if (exact)
            row.agreed("amount", "money", parse = JsonElement::decimal)?.toDouble() ?: invalidResponse()
            else row.requiredMoney("amount", "money")
        // 发生时间优先。创建时间和到期时间不是交易时间，不能用来确认用户当时选择的版本。
        val time = if (exact) parseTime(scalar(row.field("time", "date") ?: invalidResponse()))
            ?.takeIf { it > 0 } ?: invalidResponse() else row.date()
        val tags = row.field("tags")
        val names = if (tags?.isJsonArray == true) tags.asJsonArray.map {
            if (it.isJsonNull) "" else name(it)
        } else {
            val joined = if (exact && tags != null) text(tags) else row.str("tags")
            protectTags(joined).split(',')
        }
        val type = if (exact) row.agreed("type", parse = ::text)?.ifBlank { null } ?: invalidResponse() else row.str("type")
        var category = label("category")
        var child = label("sub_category", "subCategory")
        // 部分一木版本把路径合并成一个字段。收入分类名和显式提供的父子名称按原样保留。
        if (type != "income" && child.isBlank() && '-' in category) {
            val parent = category.substringBefore('-').trim()
            val sub = category.substringAfter('-').trim()
            if (parent.isNotEmpty() && sub.isNotEmpty()) {
                category = parent
                child = sub
            }
        }
        val notBudget = flag("not_into_budget", "is_not_budget", "isNotBudget", "notIntoBudget")
        val location = optionalLabel("location", "address", "place")
        val currency = optionalLabel("currency")
        return ExternalBillModel(
            source = "yimu_mcp", remoteId = remoteId, time = time, money = money, type = type,
            bookName = label("book", "book_name").ifBlank { defaultBook }, category = category,
            subCategory = child, account = label("account", "from_account"),
            toAccount = label("to_account"), fee = optionalAmount("fee"),
            refundedAmount = optionalAmount("refunded_amount", "refundedAmount"),
            remark = if (exact) row.agreed("remark", parse = ::text).orEmpty() else row.str("remark"),
            tagsJson = McpJsonRpc.gson.toJson(names.cleanTags()),
            isExcluded = flag("not_into_total", "is_excluded", "excluded", "isExcluded") ?: false,
            isReimburse = flag("is_reimburse", "reimburse") ?: false, syncedAt = System.currentTimeMillis(),
            isNotBudget = notBudget ?: false, location = location.orEmpty(), currency = currency.orEmpty(),
        ).withFingerprint()
    }
}
