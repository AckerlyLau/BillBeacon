package org.ezbook.server.agent

import androidx.room.withTransaction
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db

/** 未知键（包括 js、element、jsPre）一律拒绝，不从模型反序列化任何数据库实体。 */
class RuleChangeValidator(
    private val db: AppDatabase = Db.get(),
    internal val evaluator: DryRunEvaluator = DryRunEvaluator(),
) {
    suspend fun propose(
        summary: String, operations: List<JsonObject>, privacy: AgentPrivacy = AgentPrivacy("", ""),
    ): RuleChangePlan {
        if (summary.isBlank() || summary.length > 300) invalid("summary")
        if (operations.size !in 1..50) invalid("operations")
        val types = operations.map { it.changeType() }.toSet()
        if (types.any { it.isIcon }) {
            if (types.size != 1) invalid("operations")
        } else if (operations.size > 20) invalid("operations")
        val scope = RuleScope.forOperations(operations)
        val snapshot = db.withTransaction { scope.state(db) }
        val (rows, catalog) = snapshot
        val changes = validate(rows, catalog, operations.mapIndexed { i, o -> i + 1 to o })
        val result = evaluator.compare(db, snapshot, changes, privacy)
        fun describe(row: ManagedEntity?, other: ManagedEntity?) = row?.description(other)?.let { privacy.captureText(it) }
        val title = if (ChangeType.UPDATE_ASSET_ICON in types) summary.iconDisplayName() else summary
        return RuleChangePlan(privacy.captureText(title), changes.mapIndexed { i, change ->
            PlannedChange(change.index, change.type,
                describe(change.before, change.after), describe(change.after, change.before),
                change.type.isDelete || change.disablesRule(), result.impacts[i],
                categoryIcon = change.iconPreview(privacy), bookIcon = change.bookIconPreview(privacy),
                assetIcon = change.assetIconPreview(privacy))
        }, result.corrections, changes)
    }

    /** 重新解析已预览的输入，拒绝丢失、被外部修改或重定向到另一行的操作。 */
    internal suspend fun revalidate(
        rows: List<ManagedEntity>, catalog: Catalog, approved: List<Mutation>,
    ): List<Mutation> {
        val current = validate(rows, catalog, approved.map { it.index to JsonParser.parseString(it.input).asJsonObject },
            approved.associateBy { it.index })
        if (current != approved) invalid("stale")
        return current
    }

    private fun Mutation.disablesRule() = when (val row = after) {
        is RecognitionRule -> !row.enabled
        is CategoryRule -> !row.enabled
        else -> false
    }

    private suspend fun validate(
        rows: List<ManagedEntity>, catalog: Catalog, operations: List<Pair<Int, JsonObject>>,
        approved: Map<Int, Mutation> = emptyMap(),
    ): List<Mutation> {
        val tables = rows.groupBy { it.table }
        val changes = operations.map { (index, input) ->
            val op = ChangeRequest(index, input)
            val table = tables[op.type.table].orEmpty()
            when (op.type.table) {
                RuleTable.RULE -> op.categoryChange(table.filterIsInstance<CategoryRule>(), catalog)
                RuleTable.CATEGORY, RuleTable.ASSET -> op.mappingChange(table.filterIsInstance<Mapping>(), catalog)
                RuleTable.DATA_RULE -> op.recognitionChange(table, approved[index]?.after as? RecognitionRule)
                RuleTable.CAPTURE_CONFIG -> op.captureChange(table)
                RuleTable.CATEGORY_ICON, RuleTable.BOOK_ICON, RuleTable.ASSET_ICON -> op.iconChange(table)
            }
        }
        // 每条变更都必须可单独勾选、单独复验，重叠目标请模型合并后再提议。
        if (changes.distinctBy { it.key }.size != changes.size) invalid("duplicate")
        val after = changes.mapNotNull { it.after }
        val mappings = after.filterIsInstance<Mapping>()
        if (mappings.distinctBy { it.table to it.name }.size != mappings.size) invalid("duplicate")
        val rules = after.filterIsInstance<CategoryRule>()
        val added = rules.filter { it.id < 0 }
        if (added.distinctBy { it.js }.size != added.size) invalid("duplicate")
        db.checkRecognitionNames(changes)
        evaluator.check(rules)
        return changes
    }
}

/** 单条请求保留原始操作和预览顺序，目标只允许在该域的快照中查找。 */
internal class ChangeRequest(val index: Int, val input: JsonObject) {
    val type = input.changeType()
    fun <T : ManagedEntity> find(table: List<T>): T? = input.integer("id")?.let { id ->
        table.singleOrNull { it.id == id } ?: invalid("id")
    }

    fun build(before: ManagedEntity?, after: ManagedEntity?) = Mutation(index, type, input.toString(), before, after)

    fun delete(old: ManagedEntity?): Mutation {
        input.fields("type", "id")
        return build(old ?: invalid("id"), null)
    }
}

/** 只反馈当前目录中距离最近的几个合法值，不回显模型提供的错误值。 */
internal fun requireKnown(field: String, value: String, legal: Collection<String>) {
    if (value.isNotBlank() && value in legal) return
    val needle = value.take(128)
    fun distance(other: String): Int {
        val d = IntArray(needle.length + 1) { it }
        other.take(128).forEachIndexed { i, c ->
            var diag = d[0]
            d[0] = i + 1
            for (j in needle.indices) {
                val prev = d[j + 1]
                d[j + 1] = minOf(prev + 1, d[j] + 1, diag + if (needle[j] == c) 0 else 1)
                diag = prev
            }
        }
        return d.last()
    }
    throw RuleValidationError(field, legal.sortedBy(::distance).take(6))
}
