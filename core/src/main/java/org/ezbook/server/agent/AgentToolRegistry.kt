package org.ezbook.server.agent

import org.ezbook.server.tools.LedgerTime
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.db.model.baseAmountOrNull

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.log.ServerLog
import org.ezbook.server.rule.CategoryRuleCompiler
import org.ezbook.server.rule.CategoryRuleSpec

data class AgentToolResult(
    val content: String, val plan: RuleChangePlan? = null, val writePlan: LedgerWritePlan? = null,
)

class AgentToolRegistry(
    private val db: AppDatabase = Db.get(),
    private val validator: RuleChangeValidator = RuleChangeValidator(db),
    private val ledger: () -> McpLedgerAdapter = { LocalLedgerMcpAdapter() },
) {
    suspend fun call(name: String, args: JsonObject): AgentToolResult = call(name, args, adapter(), "")

    internal fun adapter() = ledger()

    internal suspend fun call(
        name: String, args: JsonObject, adapter: McpLedgerAdapter, key: String,
    ): AgentToolResult {
        val privacy = adapter.privacy(key)
        if (privacy.sensitive(args)) return AgentToolResult("""{"error":"invalid_arguments"}""")
        return try {
            val tool = agentTools[name] ?: invalid("unknown_tool")
            tool.execute(ToolCall(db, validator, adapter, privacy, name, args))
        } catch (e: McpException) {
            ServerLog.w("AgentToolRegistry MCP ${e.diagnostic()}")
            val (error, hint) = when (e.kind) {
                McpException.Kind.AUTH -> "yimu_mcp_auth" to "一木认证失败，请检查令牌和 AI 记账权限"
                McpException.Kind.TOOL -> "yimu_mcp_tool" to e.toolFailure.message
                McpException.Kind.PROTOCOL -> "yimu_mcp_protocol" to "一木返回的账单数据不完整，请刷新重试"
                McpException.Kind.CONNECTION -> "yimu_mcp_unavailable" to "无法回读账单，请检查一木连接"
            }
            AgentToolResult(privacy.samples(obj("error" to error, "reason" to e.reason, "hint" to hint)).toString())
        } catch (_: SecurityException) {
            AgentToolResult("""{"error":"connection_settings","hint":"请检查连接设置"}""")
        } catch (e: RuleValidationError) {
            if (e.field == "unsupported_by_ledger" || e.field == "yimu_mcp_unavailable") {
                val hint = if (e.field == "yimu_mcp_unavailable") "请先启用一木 MCP 并允许 AI 记账"
                    else "当前记账应用不支持此操作。外部 URI 应用仅支持新增，本地账本可从已执行卡片撤销。"
                return AgentToolResult(obj("error" to e.field, "reason" to e.field, "hint" to hint).toString())
            }
            AgentToolResult(privacy.samples(obj("error" to "validation", "field" to e.field,
                "candidates" to e.candidates, "retry" to true)).toString())
        }
    }
}

private const val PREVIEW = """{"preview":true,"applied":false}"""

/** 每次工具调用只持有本轮的账本和隐私上下文，不持有写执行器。 */
internal class ToolCall(
    val db: AppDatabase,
    private val validator: RuleChangeValidator,
    private val adapter: McpLedgerAdapter,
    val privacy: AgentPrivacy,
    private val name: String,
    val args: JsonObject,
) {
    suspend fun capture() = CaptureReads(db, privacy).read(name, args)
    suspend fun ledgerRead() = AgentLedger(db, validator.evaluator, adapter, privacy).read(name, args)

    suspend fun writePlan(): AgentToolResult {
        val plan = AgentLedger(db, validator.evaluator, adapter, privacy).propose(args)
        return AgentToolResult(PREVIEW, writePlan = plan)
    }

    suspend fun rulePlan(): AgentToolResult {
        args.fields("summary", "operations")
        val operations = args["operations"]?.takeIf { it.isJsonArray }?.asJsonArray ?: invalid("operations")
        val plan = validator.propose(args.string("summary") ?: invalid("summary"),
            operations.map { if (it.isJsonObject) it.asJsonObject else invalid("operations") }, privacy)
        return AgentToolResult(PREVIEW, plan)
    }

    private val keyword by lazy { args.string("keyword").orEmpty() }
    private fun match(vararg values: String) = values.any { it.contains(keyword, true) }

    suspend fun catalog(): String {
        val catalog = db.catalog()
        return page(buildList {
            add(mapOf("books" to catalog.books.keys))
            for ((book, paths) in catalog.categories) {
                for ((direction, categories) in paths) {
                    categories.filter { match(it, book) }.chunked(30).forEach {
                        add(mapOf("book" to book, "billType" to direction, "categories" to it))
                    }
                }
            }
            catalog.assets.filter { match(it) }.chunked(30).forEach { add(mapOf("assets" to it)) }
            catalog.tags.filter { match(it) }.chunked(30).forEach { add(mapOf("tags" to it)) }
        })
    }

    suspend fun categoryRules(): String {
        val enabledOnly = args.flag("enabledOnly") ?: false
        val category = args.string("category").orEmpty()
        val catalog = db.catalog()
        return page(db.categoryRuleDao().loadAll().mapNotNull { rule ->
            val spec = CategoryRuleSpec.parse(rule.element)
            if (enabledOnly && !rule.enabled || !spec.category.contains(category, true)) return@mapNotNull null
            val conditions = spec.conditions.mapIndexedNotNull { i, condition ->
                val fields = runCatching { CategoryRuleCompiler.normalize(condition) }.getOrNull()
                    ?: return@mapIndexedNotNull null
                val details = fields.filterKeys { it !in listOf("js", "text", "select") }.toMutableMap()
                if ("select" in fields) details["regex"] = fields["select"] == 1
                details["connector"] = if (spec.isAnd(i)) "AND" else "OR"
                details
            }
            if (!match(spec.book, spec.category, spec.remark, conditions.toString())) return@mapNotNull null
            mapOf("id" to rule.id, "enabled" to rule.enabled, "sort" to rule.sort, "creator" to rule.creator,
                "conditions" to conditions, "book" to spec.book, "category" to spec.category, "remark" to spec.remark,
                "effectiveBook" to catalog.effectiveBook(spec.book),
                "conditionsComplete" to (conditions.size == spec.conditions.size && conditions.isNotEmpty()))
        })
    }

    suspend fun categoryMaps(): String {
        val items = db.categoryMapDao().loadWithoutLimit().filter { match(it.name, it.mapName) }
        return page(items, if (items.size <= 40) 40 else limit())
    }

    suspend fun assetMaps(): String {
        val empty = args.flag("emptyOnly") ?: false
        return page(db.assetsMapDao().list().filter { (!empty || it.mapName.isBlank()) && match(it.name, it.mapName) })
    }

    suspend fun recentBills(): String {
        val account = args.string("account").orEmpty()
        val category = args.string("category").orEmpty()
        val days = args.integer("days")?.coerceIn(1, 90)?.toInt() ?: 30
        val base = SettingUtils.baseCurrency()
        val items = db.samples(days, System.currentTimeMillis()).mapNotNull { (b, remote) ->
            val remark = remote?.remark ?: b.remark
            if (!b.cateName.contains(category, true) ||
                !b.accountNameFrom.contains(account, true) && !b.accountNameTo.contains(account, true) ||
                !match(b.shopName, b.shopItem, b.cateName, b.accountNameFrom, b.accountNameTo, b.ruleName, remark)
            ) return@mapNotNull null
            val amount = remote?.money ?: b.baseAmountOrNull(base)
            mapOf("time" to LedgerTime.MINUTE.format(b.time), "amount" to amount, "missingRate" to (amount == null),
                "type" to b.type.name,
                "shopName" to b.shopName, "shopItem" to b.shopItem,
                "account" to b.accountNameFrom, "toAccount" to b.accountNameTo, "remark" to remark,
                "category" to b.cateName, "ruleName" to b.ruleName)
        }
        return page(items, limit(30, 50))
    }

    private fun limit(default: Long = 50, max: Long = 100) =
        (args.integer("limit") ?: default).coerceIn(1, max).toInt()

    private fun page(list: List<Any>, limit: Int = limit()): String {
        val offset = args.integer("offset")?.coerceIn(0, list.size.toLong())?.toInt() ?: 0
        val page = mutableListOf<JsonElement>()
        var length = 0
        for (item in list.drop(offset).take(limit)) {
            val safe = privacy.samples(json.toJsonTree(item))
            val size = safe.toString().toByteArray().size
            if (length + size > 16_000 && page.isNotEmpty()) break
            page.add(if (size > 16_000) obj("truncated" to true) else safe)
            length += size
        }
        val more = offset + page.size < list.size
        return obj("items" to page, "total" to list.size, "truncated" to more,
            "offset" to if (more) offset + page.size else null,
            "hint" to if (more) "Narrow by keyword or use the next offset." else null).toString()
    }
}
