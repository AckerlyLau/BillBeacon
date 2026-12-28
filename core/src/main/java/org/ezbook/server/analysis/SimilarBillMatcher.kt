package org.ezbook.server.analysis

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ezbook.server.ai.tools.CategoryTool
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.Db
import org.ezbook.server.db.dao.CategorySample
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ai.tools.safeCategoryField
import org.ezbook.server.settings.SettingUtils
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/** 跨支付通道共享的商户词干。只剥离首尾噪声，保留 7-11、12306 等名称中的数字。 */
object SimilarBillMatcher {
    private const val CHANNEL = "支付宝|微信支付|微信|财付通|云闪付|美团支付|京东支付|快捷支付|快捷|扫码付款|免密支付|商户消费|消费|银行卡"
    private val noise = Regex("""^(?:$CHANNEL)[\s\p{P}\p{S}]*|[\s\p{P}\p{S}]*(?:$CHANNEL)$""")
    private val punctuation = Regex("""[\s\p{P}\p{S}]+""")
    private val fallback = setOf("", "其他", "其它", "未分类", "other", "uncategorized")
    private val dateTime = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT)

    fun merchant(value: String): String {
        var text = value.trim().trim { it in "（）()[]【】" }
        while (true) {
            val next = noise.replace(text, "").trim()
            if (next == text) return text
            text = next
        }
    }

    private fun key(value: String) = punctuation.replace(merchant(value), "").lowercase()

    /** 按完整词干包含或字符二元组 Dice 判定，时间和金额不能把不相干的订单抬过阈值。 */
    internal fun similarity(left: String, right: String) = compareKeys(key(left), key(right))

    private fun compareKeys(a: String, b: String): Double {
        if (minOf(a.length, b.length) < 2) return 0.0
        if (a in b || b in a) return 1.0
        val x = a.windowed(2).toSet()
        val y = b.windowed(2).toSet()
        return 2.0 * x.intersect(y).size / (x.size + y.size)
    }

    private fun CategorySample.parts() = listOf(merchant, item, remark, location)
        .map(String::trim).filter(String::isNotEmpty).distinct()

    private fun CategorySample.moment() = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())

    internal fun top(current: CategorySample, rows: List<CategorySample>, safe: (String) -> String): List<SimilarBill> {
        val terms = current.parts().map(::key).filter { it.length >= 2 }.distinct()
        if (terms.isEmpty()) return emptyList()
        val minute = current.moment().toLocalTime().toSecondOfDay() / 60
        return rows.asSequence().mapNotNull { row ->
            if (row.category.substringBefore('-').trim().lowercase() in fallback || !row.money.isFinite()) return@mapNotNull null
            val fields = row.parts().map(::key)
            val match = fields.maxOfOrNull { b -> terms.maxOf { a -> compareKeys(a, b) } } ?: 0.0
            if (match < 0.65) return@mapNotNull null
            val distance = abs(minute - row.moment().toLocalTime().toSecondOfDay() / 60)
            val minutes = minOf(distance, 1440 - distance)
            val ageDays = abs(current.time - row.time) / 86_400_000.0
            val amount = 1 - abs(current.money - row.money) / maxOf(current.money, row.money, 0.01)
            val score = 0.72 * match + (if (minutes <= 120) 0.14 else 0.0) +
                0.08 / (1 + ageDays / 30) + 0.06 * amount
            Triple(score, row, match)
        }.sortedByDescending { it.first }
            .distinctBy { (_, row) -> listOf(row.time, row.money, row.book, row.category, row.parts()) }
            .take(10).map { (_, row, match) ->
                val fields = row.parts()
                SimilarBill(dateTime.format(row.moment()), row.money, safe(row.book),
                    fields.joinToString(" · ", transform = safe), safe(row.channel), safe(row.category), match)
            }.toList()
    }

    internal fun details(row: CategorySample, safe: (String) -> String) = listOf(
        dateTime.format(row.moment()), row.money, safe(row.book), row.parts().joinToString(" · ", transform = safe),
        safe(row.channel),
    ).joinToString(" | ")
}

/** 同一份脱敏样本既用于模型请求，也用于详情页。历史不包含账户字段和原始通知。 */
internal suspend fun classifyWithHistory(
    tool: CategoryTool, bill: BillInfoModel, dataType: DataType, categories: List<CategoryModel>,
    original: ExternalBillModel? = null, localId: Long = 0L,
): String? = withContext(Dispatchers.Default) {
    val direction = CategoryTool.categoryType(bill.type) ?: return@withContext null
    val key = SettingUtils.apiKey("")
    fun safe(value: String) = safeCategoryField(value, key)
    val originalCategory = listOfNotNull(original?.category, original?.subCategory)
        .filter(String::isNotBlank).joinToString(" - ", transform = ::safe)
    val current = CategorySample(bill.time, bill.money, bill.bookName, originalCategory, bill.shopName,
        bill.shopItem, bill.remark, original?.location.orEmpty(),
        bill.channel.ifBlank { if (original != null) "MCP" else bill.app })
    val rows = if (categories.isEmpty()) emptyList() else Db.get().categoryDao().samples(
        if (direction == BillType.Income) "income" else "expense", direction.name, bill.time,
        original?.remoteId.orEmpty(), localId.takeIf { it > 0 } ?: bill.id,
    )
    val similar = SimilarBillMatcher.top(current, rows, ::safe)
    val model = safe(SettingUtils.apiModel("").ifBlank { SettingUtils.apiProvider() })
    val result = tool.classify(SimilarBillMatcher.details(current, ::safe), safe(bill.app), dataType, categories,
        similar.map { listOf(it.dateTime, it.amount, it.book, it.detail, it.channel, it.category).joinToString(" | ") },
        originalCategory)
    bill.recordDecision(if (result.category != null) {
        CategoryTrace("ai", aiModel = model, similar = similar, originalCategory = originalCategory, result = result.category)
    } else {
        CategoryTrace(originalCategory = originalCategory, reason = result.reason)
    })
    result.category
}
