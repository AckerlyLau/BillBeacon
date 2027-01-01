package org.ezbook.server.agent

import com.google.gson.Gson
import com.google.gson.JsonObject
import org.ezbook.server.ai.tools.CategoryTool
import org.ezbook.server.analysis.CategoryBooks
import org.ezbook.server.analysis.validCategoryPath
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.IconDomain
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.AssetsModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.CategoryPath

internal val json = Gson()

enum class ChangeType(internal val table: RuleTable) {
    CREATE_CATEGORY_RULE(RuleTable.RULE),
    UPDATE_CATEGORY_RULE(RuleTable.RULE),
    TOGGLE_CATEGORY_RULE(RuleTable.RULE),
    DELETE_CATEGORY_RULE(RuleTable.RULE),
    REORDER_CATEGORY_RULE(RuleTable.RULE),
    UPSERT_CATEGORY_MAP(RuleTable.CATEGORY),
    DELETE_CATEGORY_MAP(RuleTable.CATEGORY),
    UPSERT_ASSET_MAP(RuleTable.ASSET),
    DELETE_ASSET_MAP(RuleTable.ASSET),
    CREATE_LOCAL_RULE(RuleTable.DATA_RULE),
    UPDATE_LOCAL_RULE(RuleTable.DATA_RULE),
    DELETE_LOCAL_RULE(RuleTable.DATA_RULE),
    TOGGLE_RECOGNITION_RULE(RuleTable.DATA_RULE),
    UPDATE_CAPTURE_CONFIG(RuleTable.CAPTURE_CONFIG),
    UPDATE_CATEGORY_ICON(RuleTable.CATEGORY_ICON),
    UPDATE_BOOK_ICON(RuleTable.BOOK_ICON),
    UPDATE_ASSET_ICON(RuleTable.ASSET_ICON);

    val isDelete get() = name.startsWith("DELETE_")
    internal val isIcon get() = table.iconDomain != null
}

internal enum class RuleTable(val iconDomain: IconDomain? = null) {
    RULE, CATEGORY, ASSET, DATA_RULE, CAPTURE_CONFIG,
    CATEGORY_ICON(IconDomain.CATEGORY), BOOK_ICON(IconDomain.BOOK), ASSET_ICON(IconDomain.ASSET);

    val appliesToBills get() = this == RULE || this == CATEGORY || this == ASSET
}

internal suspend fun AppDatabase.ruleRows(): List<BillEntity> = buildList {
    categoryRuleDao().loadAll().forEach {
        add(CategoryRule(it.id, it.sort, it.enabled, it.creator, it.js, it.element))
    }
    categoryMapDao().loadWithoutLimit().forEach { add(CategoryMapping(it.id, it.name, it.mapName)) }
    assetsMapDao().list().forEach { add(AssetMapping(it.id, it.name, it.mapName, it.regex, it.sort)) }
}

/** 变更的只读依赖。历史样本只是评估依据，不把有新账单入队当成配置冲突。 */
internal data class RuleState(
    val rows: List<ManagedEntity>, val catalog: Catalog, val common: String,
    val cloud: String = "", val assetsEnabled: Boolean = false,
) {
    fun matches(current: RuleState) = rows == current.rows && common == current.common &&
        cloud == current.cloud && assetsEnabled == current.assetsEnabled && catalog.sameDirectory(current.catalog)
}

/** 只为分类/映射评估加载账单依赖。识别规则按 ID、采集项按白名单键做快照。 */
internal class RuleScope(private val keys: Set<Pair<RuleTable, Long>>) {
    private val usesBills = keys.any { it.first.appliesToBills }

    suspend fun rows(db: AppDatabase): List<ManagedEntity> = buildList {
        if (usesBills) addAll(db.ruleRows())
        val ids = keys.filter { it.first == RuleTable.DATA_RULE && it.second > 0 }.map { it.second.toInt() }
        if (ids.isNotEmpty()) db.ruleDao().byIds(ids).forEach { add(it.recognitionRow()) }
        val categories = keys.filter { it.first == RuleTable.CATEGORY_ICON }.map { it.second }
        if (categories.isNotEmpty()) db.categoryDao().iconTargets(categories).forEach {
            add(CategoryIcon(it.id, it))
        }
        val assets = keys.filter { it.first == RuleTable.ASSET_ICON }.map { it.second }
        if (assets.isNotEmpty()) db.assetsDao().getByIds(assets).sortedBy { it.id }.forEach {
            add(AssetIcon(it.id, it.iconState()))
        }
        for ((table, id) in keys) if (table == RuleTable.BOOK_ICON) {
            val book = db.bookNameDao().getById(id) ?: continue
            add(BookIcon(id, BookIconState(book.name, book.remoteId, book.icon)))
        }
        for (key in CaptureKey.entries) if ((RuleTable.CAPTURE_CONFIG to key.id) in keys) add(key.row(db))
    }

    suspend fun state(db: AppDatabase) = if (usesBills) {
        RuleState(rows(db), db.catalog(), SettingUtils.jsCommon(), SettingUtils.jsCategory(),
            SettingUtils.featureAssetManager())
    } else {
        RuleState(rows(db), Catalog(emptyMap(), emptyMap(), emptyList(), emptyList(), "", emptyMap()), "")
    }

    companion object {
        fun forOperations(operations: List<JsonObject>) = RuleScope(operations.map { input ->
            val table = input.changeType().table
            val id = when (table) {
                RuleTable.CATEGORY_ICON, RuleTable.BOOK_ICON, RuleTable.ASSET_ICON ->
                    input.integer("id")?.takeIf { it > 0 } ?: invalid("id")
                RuleTable.CAPTURE_CONFIG -> CaptureKey.parse(input.string("key")).id
                RuleTable.DATA_RULE -> input.integer("id")?.also { if (it !in 1..Int.MAX_VALUE.toLong()) invalid("id") } ?: 0L
                else -> 0L
            }
            table to id
        }.toSet())
    }
}

internal fun JsonObject.changeType() =
    ChangeType.entries.firstOrNull { it.name == string("type") } ?: invalid("type")

internal data class Catalog(
    val books: Map<String, String>,
    val categories: Map<String, Map<String, List<String>>>,
    val assetRows: List<AssetsModel>,
    val tags: List<String>,
    private val defaultName: String,
    private val source: Map<Pair<String, BillType>, List<CategoryModel>>,
) {
    val assets = assetRows.map { it.name }.toSet()

    // Room 目录实体没有值相等语义。比较影响规则的字段，不序列化图标等大字段。
    fun sameDirectory(other: Catalog) = books == other.books && books.keys.toList() == other.books.keys.toList() &&
        categories == other.categories && defaultName == other.defaultName &&
        assetRows.map { it.name to it.extras } == other.assetRows.map { it.name to it.extras }

    val ruleBooks = CategoryBooks(books.keys, defaultName)

    fun effectiveBook(name: String) = ruleBooks.target(name)

    fun resolve(book: String, type: BillType, category: String): String? {
        val direction = CategoryTool.categoryType(type) ?: return null
        val bookId = books[book] ?: return null
        return validCategoryPath(category, source[bookId to direction].orEmpty())
    }

    fun checkMapping(book: String, type: BillType, target: String, legacy: Boolean) {
        val direction = CategoryTool.categoryType(type) ?: return
        val legal = categories[book]?.get(direction.name) ?: invalid("book")
        // 存量映射允许唯一子类简写。助手新写入的映射一律使用目录完整路径。
        if (legacy && CategoryTool.resolveCategoryPath(target, source[books.getValue(book) to direction].orEmpty()) != null) return
        requireKnown("mapName", target, legal)
    }

    fun paths(book: String?, direction: String?): List<String> = categories.entries
        .filter { book == null || it.key == book }.flatMap { (_, group) ->
            group.filterKeys { direction == null || direction == it }.values.flatten()
        }.distinct()
}

internal suspend fun AppDatabase.catalog(): Catalog {
    val books = bookNameDao().load().associate { it.name to it.remoteId }
    val categories = categoryDao().all().filterNot { it.isAddBtn() || it.isPanel() }
        .sortedWith(compareBy({ it.sort }, { it.id }))
        .groupBy { it.remoteBookId to it.type }
    val paths = books.mapValues { (_, book) ->
        listOf(BillType.Expend, BillType.Income).associate { type ->
            type.name to CategoryTool.categoryPaths(categories[book to type].orEmpty())
        }
    }
    return Catalog(books, paths, assetsDao().load(), tagDao().list().map { it.name },
        SettingUtils.bookName(), categories)
}

internal data class Mutation(
    val index: Int, val type: ChangeType, val input: String, val before: ManagedEntity?, val after: ManagedEntity?,
) {
    val key get() = (before ?: requireNotNull(after)).key
}

data class ChangeSample(val time: Long, val label: String, val before: String, val after: String)
data class RecognitionPreview(
    val targetMatched: Boolean?, val ignored: Boolean, val extracted: Map<String, String>,
    val tested: Int, val hits: Int, val possibleFalsePositives: Int, val examples: List<String>,
    val uncertain: Boolean = false,
)
data class ChangeImpact(
    val hits: Int, val changed: Int, val samples: List<ChangeSample>, val categoryChanges: Int,
    val recognition: RecognitionPreview? = null,
)
data class CategoryIconPreview(val path: String, val book: String, val before: String, val after: String)
data class BookIconPreview(val book: String, val before: String, val after: String)
data class AssetIconPreview(val asset: String, val before: String, val after: String)
data class PlannedChange(
    val id: Int, val type: ChangeType, val before: String?, val after: String?,
    val destructive: Boolean, val impact: ChangeImpact,
    val categoryIcon: CategoryIconPreview? = null,
    val bookIcon: BookIconPreview? = null,
    val assetIcon: AssetIconPreview? = null,
)
/** 只在当前会话中保留试跑依据，不把一木备注、金额或商家写入规则审计。 */
class HistoryCorrection internal constructor(row: ExternalBillModel, sample: BillInfoModel, val category: String) {
    val remoteId = row.remoteId
    val time = row.time
    val book = row.bookName
    val type = row.type
    val previous = sample.cateName
    internal val mirrorId = row.id
    private val amount = row.money
    private val remark = row.remark
    private val contextId = sample.id
    private val merchant = sample.shopName
    private val item = sample.shopItem
    private val rule = sample.ruleName
    private val channel = sample.channel

    internal fun matches(bill: ExternalBillModel) =
        bill.remoteId == remoteId && bill.time == time && bill.bookName == book && bill.type == type &&
            bill.money == amount && bill.remark == remark &&
            CategoryPath.join(bill.category, bill.subCategory) == previous

    internal fun matchesContext(bill: BillInfoModel?) =
        if (bill == null) contextId == 0L
        else bill.id == contextId && bill.shopName == merchant && bill.shopItem == item &&
            bill.ruleName == rule && bill.channel == channel
}

class RuleChangePlan internal constructor(
    val summary: String, val changes: List<PlannedChange>, val corrections: List<HistoryCorrection>,
    internal val mutations: List<Mutation>,
) {
    /** 部分采纳时，模型的原提案摘要可能包含未选项或错误总数。卡片和撤销历史共用实际选择。 */
    fun appliedSummary(selected: Set<Int>): String {
        if (selected.size == changes.size || changes.firstOrNull()?.type?.isIcon != true) return summary
        val icons = changes.filter { it.id in selected }.mapNotNull {
            it.categoryIcon?.path ?: it.bookIcon?.book ?: it.assetIcon?.asset
        }
        val paths = icons.joinToString(" · ", limit = 2, truncated = "…")
        return "${icons.size}/${changes.size} · $paths"
    }
}
class AppliedChanges internal constructor(
    val auditId: Long, val corrections: List<HistoryCorrection>,
    internal val appliedAt: Long,
) {
    internal fun remaining(processed: Int) = AppliedChanges(auditId, corrections.drop(processed), appliedAt)
}

class RuleValidationError(val field: String, val candidates: List<String> = emptyList()) :
    IllegalArgumentException("Invalid rule change: $field")

internal fun invalid(field: String): Nothing = throw RuleValidationError(field)

internal fun JsonObject.string(key: String): String? = get(key)?.let {
    if (it.isJsonPrimitive && it.asJsonPrimitive.isString) it.asString else invalid(key)
}
internal fun JsonObject.flag(key: String): Boolean? = get(key)?.let {
    if (it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) it.asBoolean else invalid(key)
}
internal fun JsonObject.integer(key: String): Long? = get(key)?.let {
    if (it.isJsonPrimitive && it.asJsonPrimitive.isNumber) it.asString.toLongOrNull() ?: invalid(key) else invalid(key)
}
internal fun JsonObject.fields(vararg keys: String) {
    if (!keys.toSet().containsAll(keySet())) invalid("unexpected_field")
}
