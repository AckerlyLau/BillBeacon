package org.ezbook.server.analysis

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ezbook.server.ai.AiRuntime
import org.ezbook.server.ai.activeAiTarget
import org.ezbook.server.ai.tools.CategoryTool
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.dao.CategorySample
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ai.tools.safeCategoryField
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/** 跨支付通道共享的商户词干。只剥离首尾噪声，保留 7-11、12306 等名称中的数字。 */
object SimilarBillMatcher {
    /** 当前可用的一木镜像起点。关闭双向记账时没有可用镜像。 */
    @Volatile var historyEndpoint: () -> Long? = { null }

    private const val CHANNEL = "支付宝|微信支付|微信|财付通|云闪付|美团支付|京东支付|快捷支付|快捷|扫码付款|免密支付|商户消费|消费|银行卡"
    private val noise = Regex("""^(?:$CHANNEL)[\s\p{P}\p{S}]*|[\s\p{P}\p{S}]*(?:$CHANNEL)$""")
    private val punctuation = Regex("""[\s\p{P}\p{S}]+""")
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

    // 同一地点可能有多家商户。地点只用于展示和去重，不参与任一侧的相似度计算。
    private fun CategorySample.matchKeys(extra: List<String> = emptyList()) =
        (listOf(merchant, item, remark) + extra).filter(String::isNotBlank)
            .map(::key).filter { it.length >= 2 }.distinct()

    private fun CategorySample.displayFields(extra: List<String> = emptyList()) =
        (listOf(merchant, item, remark, location) + extra).map(String::trim).filter(String::isNotEmpty).distinct()

    private fun CategorySample.moment() = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())

    internal fun top(
        current: CategorySample, rows: List<CategorySample>, extra: List<String> = emptyList(), safe: (String) -> String,
    ): List<SimilarBill> {
        val terms = current.matchKeys(extra)
        if (terms.isEmpty()) return emptyList()
        val minute = current.moment().toLocalTime().toSecondOfDay() / 60
        return rows.asSequence().mapNotNull { row ->
            if (row.category.isUnclassified() || !row.money.isFinite()) return@mapNotNull null
            val match = row.matchKeys().maxOfOrNull { b -> terms.maxOf { a -> compareKeys(a, b) } } ?: 0.0
            if (match < 0.65) return@mapNotNull null
            val distance = abs(minute - row.moment().toLocalTime().toSecondOfDay() / 60)
            val minutes = minOf(distance, 1440 - distance)
            val ageDays = abs(current.time - row.time) / 86_400_000.0
            val amount = 1 - abs(current.money - row.money) / maxOf(current.money, row.money, 0.01)
            val score = 0.72 * match + (if (minutes <= 120) 0.14 else 0.0) +
                0.08 / (1 + ageDays / 30) + 0.06 * amount
            Triple(score, row, match)
        }.sortedByDescending { it.first }
            .distinctBy { (_, row) -> listOf(row.time, row.money, row.book, row.category, row.displayFields()) }
            .take(10).map { (_, row, match) ->
                val fields = row.displayFields()
                SimilarBill(dateTime.format(row.moment()), row.money, safe(row.book),
                    fields.joinToString(" · ", transform = safe), safe(row.channel), safe(row.category), match)
            }.toList()
    }

    internal fun details(row: CategorySample, extra: List<String>, safe: (String) -> String) = listOf(
        dateTime.format(row.moment()), row.money, safe(row.book), row.displayFields(extra).joinToString(" · ", transform = safe),
        safe(row.channel),
    ).joinToString(" | ")
}

/** 同一份脱敏样本既用于模型请求，也用于详情页。历史不包含账户字段和原始通知。 */
internal suspend fun classifyWithHistory(
    db: AppDatabase, tool: CategoryTool, processor: CategoryProcessor, bill: BillInfoModel, dataType: DataType,
    categories: List<CategoryModel>, original: ExternalBillModel? = null,
    localId: Long = bill.id, remoteId: String = original?.remoteId.orEmpty(),
    localCategory: String = "", yimuCategory: String = "", extra: List<String> = emptyList(),
): CategoryTrace = withContext(Dispatchers.Default) {
    val direction = CategoryTool.categoryType(bill.type) ?: return@withContext CategoryTrace()
    val target = activeAiTarget()
    val secrets = AiRuntime.registeredSecrets() + target.key
    fun safe(value: String) = safeCategoryField(value, secrets)
    val originalCategory = listOfNotNull(original?.category, original?.subCategory)
        .filter(String::isNotBlank).joinToString(" - ", transform = ::safe)
    val current = CategorySample(bill.time, bill.money, bill.bookName, originalCategory, bill.shopName,
        bill.shopItem, bill.remark, original?.location.orEmpty(),
        bill.channel.ifBlank { if (original != null) "MCP" else bill.app })
    val endpoint = SimilarBillMatcher.historyEndpoint()
    val rows = if (categories.isEmpty()) emptyList() else db.categoryDao().samples(
        if (direction == BillType.Income) "income" else "expense", direction.name, bill.time, remoteId, localId,
        includeYiMu = endpoint != null, endpointChangedAt = endpoint ?: 0L,
    )
    val similar = SimilarBillMatcher.top(current, rows, extra, ::safe)
    val model = safe(target.model.ifBlank { target.profile.name.ifBlank { target.protocol.id } })
    val reply = tool.classify(SimilarBillMatcher.details(current, extra, ::safe), safe(bill.app), dataType, categories,
        similar.map { listOf(it.dateTime, it.amount, it.book, it.detail, it.channel, it.category).joinToString(" | ") },
        originalCategory, localCategory, yimuCategory)
    val result = if (reply.category == null) CategoryTrace(reason = reply.reason)
        else processor.resolve(reply.category, categories, CategoryTrace(method = "ai"))
            ?: CategoryTrace(reason = "invalid_category")
    // 仅仲裁请求携带双侧参考。普通分类也可能只有一方得出了有效结果。
    val arbitration = localCategory.isNotBlank() || yimuCategory.isNotBlank()
    result.copy(
        aiModel = if (result.method == "ai") model else "",
        similar = if (result.method == "ai" || arbitration) similar else emptyList(),
        arbitration = arbitration,
        originalCategory = originalCategory, localCategory = safe(localCategory), yimuCategory = safe(yimuCategory),
    )
}
