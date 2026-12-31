package org.ezbook.server.agent

import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ezbook.server.analysis.AssetsMap
import org.ezbook.server.analysis.categoryRuleInput
import org.ezbook.server.analysis.formatRuleName
import org.ezbook.server.analysis.isUnclassified
import org.ezbook.server.analysis.pickRuleCategory
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.YiMuBillType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.engine.JsExecutor
import org.ezbook.server.engine.RuleGenerator
import org.ezbook.server.ledger.yimu.YiMuEndpoint
import org.ezbook.server.ledger.yimu.belongsToEndpoint
import org.ezbook.server.ledger.yimu.ruleInput
import org.ezbook.server.rule.CategoryRuleSpec
import org.ezbook.server.rule.LocalRuleCompiler
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.CategoryPath
import org.ezbook.server.tools.DataConvert

internal const val DAY = 86_400_000L
internal data class Sample(val bill: BillInfoModel, val external: ExternalBillModel? = null)

/** 关联的本地识别记录与一木镜像算一笔。原始备注只在内存试跑时用作无识别上下文的匹配输入。 */
internal suspend fun AppDatabase.samples(days: Int, now: Long): List<Sample> {
    val start = now - days * DAY
    val boundary = YiMuEndpoint.lastChange()
    val external = externalBillDao().ledgerRange(start, now).filter { it.belongsToEndpoint(boundary) }
    val contexts = external.filter { it.source == "yimu_mcp" }.map { it.remoteId }.chunked(400)
        .flatMap { mcpWriteAuditDao().contexts(it, boundary) }.distinctBy { it.remoteBillId }
    val linked = contexts.associate { it.remoteBillId to it.local }
    val localIds = linked.values.map { it.id }.toSet()
    val local = billInfoDao().getBillsByTimeRange(start, now).filterNot { it.id in localIds }.map { Sample(it) }
    val mirrors = external.map { row ->
        val info = linked[row.remoteId].takeIf { row.source == "yimu_mcp" } ?: BillInfoModel()
        row.sample(info)
    }
    return (local + mirrors).sortedByDescending { it.bill.time }
}

internal fun ExternalBillModel.sample(info: BillInfoModel = BillInfoModel()): Sample =
    Sample(info.copy(
        type = YiMuBillType.from(this.type)?.local ?: BillType.Transfer,
        money = this.money, time = this.time,
        bookName = this.bookName, accountNameFrom = this.account, accountNameTo = this.toAccount,
        cateName = CategoryPath.join(this.category, this.subCategory),
    ), this)

internal data class Preview(val impacts: List<ChangeImpact>, val corrections: List<HistoryCorrection>)

fun interface RuleScriptEngine {
    suspend fun evaluate(code: String, data: String): String
}

class DryRunEvaluator(
    private val engine: RuleScriptEngine = RuleScriptEngine { code, data ->
        JsExecutor().use { it.evaluateIsolated(code, data) }
    },
    private val days: Int = 30,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** 在无宿主绑定的独立 QuickJS 上下文里校验。正则构造器逐一执行，不能被逻辑短路跳过。 */
    internal suspend fun check(rules: List<CategoryRule>) {
        if (rules.isEmpty()) return
        val code = buildString {
            rules.forEach { row ->
                CategoryRuleSpec.parse(row.element).conditions.forEach { c ->
                    if ((c["select"] as? Number)?.toInt() == 1) {
                        append("new RegExp(").append(json.toJson(c["content"])).append(");\n")
                    }
                }
                append("(function(money,type,shopName,shopItem,time,ruleName){\n${row.js}\n});\n")
            }
            append("'valid'")
        }
        if (evaluate(code, "") != "valid") invalid("syntax")
    }

    private suspend fun evaluate(code: String, data: String): String = try {
        engine.evaluate(code, data)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        invalid("syntax")
    } catch (_: LinkageError) {
        invalid("syntax")
    }

    private data class MappingUse(val row: CategoryMapping, val book: String)

    private data class Outcome(
        val book: String, val category: String, val from: String, val to: String,
        val winners: Set<Pair<RuleTable, Long>>,
        val mappings: Set<MappingUse>,
    )

    private data class Destination(val book: String?, val category: String?)

    private data class Matches(
        val custom: Map<CategoryRule, Map<Int, Destination>>,
        val cloud: Map<Int, Destination>,
    )

    /** 按规则和样本分块执行。云规则与本地规则分开保留，实际优先级由各阶段的目录和映射决定。 */
    private suspend fun matches(
        rules: List<CategoryRule>, samples: List<Sample>, shared: String, cloud: String,
    ): Matches {
        if (samples.none { it.bill.type != BillType.Transfer } || rules.isEmpty() && cloud.isBlank()) {
            return Matches(emptyMap(), emptyMap())
        }
        val inputs = samples.map { (bill, mirror) ->
            if (bill.type == BillType.Transfer) return@map null
            val input = if (mirror != null && bill.id == 0L) mirror.ruleInput() else bill
            categoryRuleInput(input, verbatim = mirror != null)
        }
        val common = RuleGenerator.categoryCommon(shared)
        val programs = rules.map { RuleGenerator.categoryBody("", listOf(it.js)) }.toMutableList()
        if (cloud.isNotBlank()) programs += RuleGenerator.categoryBody(cloud, emptyList())
        val hits = programs.map { mutableMapOf<Int, Destination>() }
        for (chunk in programs.indices.chunked(64)) {
            val scripts = json.toJson(chunk.map { programs[it] })
            val code = """
                (function(){
                    $common
                    var samples = JSON.parse(data);
                    return JSON.stringify($scripts.map(function(script){
                        var hit=[], f;
                        try {
                            f = new Function("common","window",script+"\nreturn categoryInfo;");
                        } catch (_) { return hit; }
                        samples.forEach(function(input,i){
                            if (input == null) return;
                            try {
                                var dest = f(common,input);
                                if (dest) hit.push([i, dest.book, dest.category]);
                            } catch (_) { /* 存量规则报错只影响本次命中。新提案另行强制检查。 */ }
                        });
                        return hit;
                    }));
                })()
            """.trimIndent()
            inputs.chunked(200).forEachIndexed { batch, input ->
                val response = JsonParser.parseString(evaluate(code, json.toJson(input))).asJsonArray
                if (response.size() != chunk.size) invalid("syntax")
                response.forEachIndexed { i, list ->
                    for (match in list.asJsonArray) {
                        val row = match.asJsonArray
                        fun field(n: Int) = row[n].takeIf { it.isJsonPrimitive }?.asString?.trim()?.ifEmpty { null }
                        hits[chunk[i]][batch * 200 + row[0].asInt] = Destination(field(1), field(2))
                    }
                }
            }
        }
        return Matches(rules.zip(hits).toMap(), hits.getOrNull(rules.size).orEmpty())
    }

    private data class Decision(
        val book: String, val category: String, val mappings: Set<MappingUse> = emptySet(), val matched: Boolean = false,
    )

    private fun resolve(
        sample: Sample, i: Int, rules: List<CategoryRule>, categories: List<CategoryMapping>,
        matches: Matches, winners: MutableSet<Pair<RuleTable, Long>>, catalog: Catalog,
    ): Decision {
        val b = sample.bill
        if (b.type == BillType.Transfer) return Decision(b.bookName, "")
        val custom = rules.firstNotNullOfOrNull { row ->
            matches.custom[row]?.get(i)?.also { winners += row.key }
        }
        var requested = ""
        fun book() = catalog.ruleBooks.target(b.bookName, requested, remote = sample.external != null)
        // 即使非法映射被云规则兜底，也必须校验它在实际命中账本及方向下的目标。
        val mappings = mutableSetOf<MappingUse>()
        fun mapping(raw: String) = categories.firstOrNull { it.name == raw && it.mapName.isNotBlank() }?.also {
            winners += it.key
            mappings += MappingUse(it, book())
        }

        // 与正式分类一样，首条命中的自建规则可只指定账本。其分类无效时仍允许云规则补齐。
        for (rule in listOfNotNull(custom, matches.cloud[i])) {
            if (requested.isEmpty()) requested = catalog.ruleBooks.requested(rule.book.orEmpty(), b.bookName)
            val raw = rule.category ?: continue
            // 兜底结果不能把已分类的历史单纳入“其他”映射，也不能挡住后续云规则。
            if (raw.isUnclassified() && !b.cateName.isUnclassified()) continue
            val map = mapping(raw)
            val path = catalog.resolve(book(), b.type, map?.mapName ?: raw) ?: continue
            return Decision(book(), path, mappings, matched = true)
        }

        // 试跑不调用 AI。保留历史分类及其映射证据，不能凭空把无分类的历史单当作“其他”。
        val source = if (custom == null) b.cateName else pickRuleCategory(custom.category.orEmpty(), b.cateName)
        val map = mapping(source)
        val path = if (map != null) catalog.resolve(book(), b.type, map.mapName) else null
        val category = path ?: if (map == null && custom == null) source
            else catalog.resolve(book(), b.type, source) ?: b.cateName.ifBlank { "其他" }
        return Decision(book(), category, mappings)
    }

    /** 对账只报告通过目录校验的规则建议。历史单自身的分类及目录兜底不是新建议。 */
    internal suspend fun predictions(db: AppDatabase, samples: List<Sample>): List<String?> = withContext(Dispatchers.Default) {
        val rules = db.categoryRuleDao().loadEnabled().map {
            CategoryRule(it.id, sort = it.sort, js = it.js, element = it.element)
        }
        val cloud = SettingUtils.jsCategory()
        if (samples.isEmpty() || rules.isEmpty() && cloud.isBlank()) return@withContext List(samples.size) { null }
        val categories = db.categoryMapDao().loadWithoutLimit().filter { it.mapName.isNotBlank() }
            .map { CategoryMapping(it.id, it.name, it.mapName) }
        val catalog = db.catalog()
        val matches = matches(rules, samples, SettingUtils.jsCommon(), cloud)
        samples.mapIndexed { i, sample ->
            val result = resolve(sample, i, rules, categories, matches, mutableSetOf(), catalog)
            result.category.takeIf { result.matched }
        }
    }

    internal suspend fun compare(
        db: AppDatabase, stateAtApproval: RuleState, changes: List<Mutation>,
        privacy: AgentPrivacy = AgentPrivacy("", ""),
    ): Preview = withContext(Dispatchers.Default) {
        val billChanges = changes.filter { it.type.table.appliesToBills }
        val bills = if (billChanges.isEmpty()) Preview(emptyList(), emptyList())
            else compareBills(db, stateAtApproval, billChanges)
        val impacts = bills.impacts.iterator()
        Preview(changes.map { change ->
            when {
                change.type.table.appliesToBills -> impacts.next()
                change.type == ChangeType.CREATE_LOCAL_RULE || change.type == ChangeType.UPDATE_LOCAL_RULE ->
                    recognition(db, change, privacy)
                else -> ChangeImpact(0, 0, emptyList(), 0)
            }
        }, bills.corrections)
    }

    /** 只执行本次从表单重新编译的规则。样本走 data 入参，绝不嵌入脚本或审计。 */
    private suspend fun recognition(db: AppDatabase, change: Mutation, privacy: AgentPrivacy): ChangeImpact {
        val rule = (change.after as RecognitionRule).recognitionModel()
        val spec = LocalRuleCompiler.fromRule(rule)
        val dao = db.dataDao()
        val id = JsonParser.parseString(change.input).asJsonObject.integer("appDataId")
        // 与 BillService 一致，先试原始报文，再试便于用户编写规则的键值文本。
        fun variants(raw: String) = listOf(raw, DataConvert.convert(raw)).distinct()
        val target = if (id != null) {
            val row = dao.captureSamples(rule.app, rule.type, 1, id = id).singleOrNull() ?: invalid("appDataId")
            variants(row.data)
        } else spec.testData.takeIf { it.isNotBlank() }?.let(::variants)
        val recent = dao.captureSamples(rule.app, rule.type, 51).filterNot { it.id == id }.take(50)
        val inputs = listOfNotNull(target) + recent.map { variants(it.data) }
        // 生产引擎会跳过单条失败的脚本，故先显式校验 QuickJS 正则（即使没有样本）。
        val code = """
            (function(inputs) {
                new RegExp(${json.toJson(spec.regex)});
                function test(data) {
                    var output = null;
                    function print(text) { output = JSON.parse(text); }
                    ${RuleGenerator.buildRuleJs("", listOf(rule))}
                    return output;
                }
                return JSON.stringify(inputs.map(variants => {
                    for (const data of variants) {
                        const result = test(data);
                        if (result) return result;
                    }
                    return null;
                }));
            })(JSON.parse(data))
        """.trimIndent()
        val raw = evaluate(code, json.toJson(inputs))
        val results = JsonParser.parseString(raw).asJsonArray
        if (results.size() != inputs.size) invalid("syntax")
        val first = if (target == null) null else results[0].takeIf { it.isJsonObject }?.asJsonObject
        val extracted = buildMap {
            for (field in listOf("type", "money", "shopName", "shopItem", "accountNameFrom",
                "accountNameTo", "fee", "currency", "timeText")) {
                val value = first?.get(field)?.asString?.takeIf { it.isNotBlank() } ?: continue
                put(if (field == "timeText") "time" else field, privacy.captureText(value, 100))
            }
        }
        val start = if (target != null) 1 else 0
        val hits = recent.indices.filter { results[it + start].isJsonObject }
        val ignore = spec.action == "ignore"
        // 采集表只有来源名称。限同一应用、同一渠道，按修改前的名称兼容带前缀及旧裸名。
        val previous = (change.before as? RecognitionRule)?.takeIf {
            it.recognition.app == rule.app && it.recognition.type == rule.type
        }?.name
        val ownNames = if (previous == null) emptySet() else
            setOf(previous, formatRuleName(previous, DataType.valueOf(rule.type)))
        // 前置忽略会截断后续识别，需保留对其他样本的全部风险提示。
        val risks = hits.filter { i -> ignore || recent[i].match && recent[i].rule !in ownNames }
        val examples = (risks + hits).distinct().take(3).map { i ->
            "#${recent[i].id} ${privacy.captureText(inputs[i + start].last(), 96)}"
        }
        val preview = RecognitionPreview(target?.let { first != null }, ignore, extracted,
            recent.size, hits.size, risks.size, examples)
        return ChangeImpact(hits.size, 0, emptyList(), 0, preview)
    }

    private suspend fun compareBills(
        db: AppDatabase, stateAtApproval: RuleState, changes: List<Mutation>,
    ): Preview {
        val (rows, catalog, common, cloud, assetsEnabled) = stateAtApproval
        val time = now()
        val samples = db.samples(days.coerceIn(30, 90), time)
        val candidates = (rows + changes.mapNotNull { it.after }).distinct()
        val compareCategories = changes.any { it.type.table != RuleTable.ASSET }
        val matches = if (compareCategories) {
            matches(candidates.filterIsInstance<CategoryRule>().filter { it.enabled }, samples, common, cloud)
        } else Matches(emptyMap(), emptyMap())
        // 新提案由 RuleChangeValidator 严格校验。对既有手动映射按记账引擎的语义计算，
        // 包括合法的内联标志和前瞻。没有资产变更时无需在历史账户上执行正则。
        val compareAssets = assetsEnabled && changes.any { it.type.table == RuleTable.ASSET }
        val assetsMap = AssetsMap(db)
        val fallbackAssets = mutableMapOf<String, String>()
        val state = rows.associateBy { it.key }.toMutableMap()
        fun outcomes(): List<Outcome> {
            // 负 ID 仅用于预演，自增 ID 的新记录在同 sort 下排在旧记录前。
            val sorted = state.values.filterIsInstance<BillEntity>().filter { it.enabled }.sortedWith(
                compareBy<BillEntity> { it.sort }.thenByDescending { it.id < 0 }.thenByDescending { kotlin.math.abs(it.id) }
            )
            val rules = sorted.filterIsInstance<CategoryRule>()
            val categories = sorted.filterIsInstance<CategoryMapping>().filter { it.mapName.isNotEmpty() }
            val assets = if (compareAssets) sorted.filterIsInstance<AssetMapping>().map { it.assetMapping() }
                else emptyList()
            return samples.mapIndexed { i, sample ->
                val b = sample.bill
                val winners = mutableSetOf<Pair<RuleTable, Long>>()
                val decision = if (compareCategories) resolve(sample, i, rules, categories, matches, winners, catalog)
                    else Decision(b.bookName, b.cateName)
                fun asset(raw: String, original: String, isTo: Boolean): String {
                    if (!compareAssets) return original
                    val source = raw.ifBlank { original }
                    if (source.isBlank() || source in catalog.assets || !assetsMap.shouldMap(source, b.type, isTo)) return source
                    assetsMap.findMapping(source, assets)?.let { mapping ->
                        winners += RuleTable.ASSET to mapping.id
                        return mapping.mapName
                    }
                    return fallbackAssets.getOrPut(source) {
                        if (source.endsWith("支付")) source else assetsMap.findByCardNumber(catalog.assetRows, source) ?: source
                    }
                }
                Outcome(decision.book, decision.category, asset(b.rawAccountNameFrom, b.accountNameFrom, isTo = false),
                    asset(b.rawAccountNameTo, b.accountNameTo, isTo = true), winners, decision.mappings)
            }
        }
        val initial = outcomes()
        var before = initial
        val impacts = changes.map { change ->
            state.remove(change.key)
            change.after?.let { state[it.key] = it }
            val after = outcomes()
            var hits = 0
            var categories = 0
            val examples = mutableListOf<ChangeSample>()
            var changed = 0
            samples.forEachIndexed { i, (b) ->
                val old = before[i]
                val new = after[i]
                if (change.key in old.winners || change.key in new.winners) hits++
                val asset = change.type.table == RuleTable.ASSET
                fun Outcome.label() = if (asset) listOf(from, to).filter(String::isNotBlank).joinToString(" / ")
                    else "$book / $category"
                if (old.category != new.category) categories++
                if (old.label() != new.label()) {
                    changed++
                    if (examples.size < 3) examples += ChangeSample(b.time,
                        sampleText(b.shopName.ifBlank { b.shopItem }), old.label(), new.label())
                }
            }
            before = after
            ChangeImpact(hits, changed, examples, categories)
        }
        // 分步试跑用于解释影响。合法性必须按整批（或实际勾选的子集）最终生效的规则和映射验证。
        // 全局映射会因其它规则被删除、禁用或调序而生效，不能只在处理该映射的那一步检查。
        val final = before
        val proposed = changes.filter { it.type == ChangeType.UPSERT_CATEGORY_MAP }.map { it.key }.toSet()
        val reordered = changes.filter { it.type == ChangeType.REORDER_CATEGORY_RULE }.associateBy { it.key }
        final.forEachIndexed { i, result ->
            val type = samples[i].bill.type
            val newWinner = result.winners.firstOrNull { it.first == RuleTable.RULE && it !in initial[i].winners }
            if (newWinner != null && newWinner in reordered && type in setOf(BillType.Expend, BillType.Income)) {
                val target = CategoryRuleSpec.parse((state.getValue(newWinner) as CategoryRule).element).category
                if (target !in catalog.paths(result.book, type.name)) invalid("rule_requires_update")
            }
            for (mapping in result.mappings) {
                val changed = mapping.row.key in proposed
                if (changed || mapping !in initial[i].mappings) {
                    catalog.checkMapping(mapping.book, type, mapping.row.mapName, legacy = !changed)
                }
            }
        }
        val corrections = samples.mapIndexedNotNull { i, (b, remote) ->
            val target = final[i]
            if (remote == null || remote.source != "yimu_mcp" || remote.remoteId.isBlank() ||
                remote.time < time - 7 * DAY || remote.type !in setOf("expense", "income") ||
                target.book != remote.bookName || target.category == b.cateName ||
                target.category == initial[i].category || target.category !in catalog.paths(target.book, b.type.name)
            ) return@mapIndexedNotNull null
            HistoryCorrection(remote, b, target.category)
        }
        return Preview(impacts, corrections)
    }
}
