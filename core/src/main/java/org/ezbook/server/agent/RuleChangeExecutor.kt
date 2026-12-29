package org.ezbook.server.agent

import androidx.room.withTransaction
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.RuleChangeAuditModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.BillQuery
import org.ezbook.server.ledger.yimu.belongsToEndpoint
import org.ezbook.server.ledger.yimu.YiMuConnection
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.settings.CaptureConfigMirror

/** 只由确认按钮调用。工具注册表没有对该执行器的引用。 */
class RuleChangeExecutor(
    private val db: AppDatabase = Db.get(),
    private val validator: RuleChangeValidator = RuleChangeValidator(db),
) {
    suspend fun history(offset: Int = 0, limit: Int = 50) =
        db.ruleChangeAuditDao().list(limit = limit, offset = offset)

    fun details(row: RuleChangeAuditModel): List<String> = buildList {
        val privacy = AgentPrivacy("", "")
        val before = snapshot(row.beforeJson).associateBy { it.key }
        val after = snapshot(row.afterJson).associateBy { it.key }
        for (key in before.keys + after.keys) {
            before[key]?.let { add("−  ${privacy.captureText(it.description(after[key]))}") }
            after[key]?.let { add("+  ${privacy.captureText(it.description(before[key]))}") }
        }
    }

    suspend fun apply(plan: RuleChangePlan, selectedIds: Set<Int>): AppliedChanges {
        val approved = plan.mutations.filter { it.index in selectedIds }
        if (approved.isEmpty() || approved.size != selectedIds.size) invalid("selection")
        val scope = RuleScope(approved.map { it.key }.toSet())
        val state = db.withTransaction { scope.state(db) }
        val changes = validator.revalidate(state.rows, state.catalog, approved)
        // 取消勾选可能改变覆盖关系，不能沿用整份草案的一木候选。
        val preview = validator.evaluator.compare(db, state, changes)
        return commit {
            if (!state.matches(scope.state(db))) invalid("stale")
            val before = changes.mapNotNull { it.before }
            val after = replace(before, changes.mapNotNull { it.after })
            val audit = RuleChangeAuditModel(
                summary = plan.appliedSummary(selectedIds),
                operationsJson = json.toJson(changes.map { JsonParser.parseString(it.input) }),
                beforeJson = json.toJson(before), afterJson = json.toJson(after),
            )
            AppliedChanges(db.ruleChangeAuditDao().insert(audit), preview.corrections) to after
        }
    }

    suspend fun rollback(auditId: Long) = commit {
        val dao = db.ruleChangeAuditDao()
        val audit = dao.get(auditId) ?: invalid("audit")
        if (audit.undone) return@commit Unit to emptyList()
        val before = snapshot(audit.beforeJson)
        val after = snapshot(audit.afterJson)
        // 回滚不会覆盖之后的人工作业，也不允许 REPLACE 悄悄挤掉同名资产。
        val affected = (before + after).map { it.key }.toSet()
        val rows = RuleScope(affected).rows(db)
        if (rows.filter { it.key in affected }.toSet() != after.toSet()) invalid("stale")
        if (before.any { original -> original.table.isMapping && rows.any {
                it.key !in affected && it.table == original.table && original.name == it.name
            } }) invalid("duplicate")
        replace(after, before)
        check(dao.markUndone(auditId) == 1)
        Unit to before
    }

    private suspend fun replace(before: List<RuleRow>, after: List<RuleRow>): List<RuleRow> {
        val originals = before.associateBy { it.key }
        val targets = after.map { it.key }.toSet()
        before.filterNot { it.table == RuleTable.DATA_RULE && it.key in targets }.forEach { it.remove(db) }
        return after.map { row ->
            val state = row.recognition
            val old = originals[row.key]
            if (state == null) {
                row.copy(id = row.insert(db))
            } else if (old?.recognition != null && old.copy(enabled = row.enabled,
                    recognition = old.recognition.copy(autoRecord = state.autoRecord)) == row) {
                check(db.ruleDao().updateFlags(row.id.toInt(), row.enabled, state.autoRecord) == 1)
                row
            } else {
                // 事务内复核同一应用、来源与名称是否已被另一条本地规则占用。
                if (row.creator != "user") invalid("creator")
                val same = db.ruleDao().query(state.type, state.app, row.name, "user")
                if (same != null && same.id.toLong() != row.id) invalid("duplicate")
                if (old == null) row.copy(id = row.insert(db)) else {
                    check(db.ruleDao().update(row.recognitionModel()) == 1)
                    row
                }
            }
        }
    }

    /** Room 成功后再同步实际变更的采集键。只串行提交与发布，不在持锁时试跑或联网。 */
    private suspend fun <T> commit(write: suspend () -> Pair<T, List<RuleRow>>): T = CaptureConfigMirror.serialized {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            val (result, changed) = db.withTransaction { write() }
            val values = changed.filter { it.table == RuleTable.CAPTURE_CONFIG }.associate {
                CaptureKey.parse(it.name).setting to it.mapName
            }
            if (values.isNotEmpty()) CaptureConfigMirror.publish(values)
            result
        }
    }

    private fun snapshot(value: String) = json.fromJson(value, Array<RuleRow>::class.java).toList()

    /** 单独确认后才联网；按试跑时的输入分别核对镜像、远端和本地识别上下文。 */
    suspend fun correctHistory(applied: AppliedChanges, config: YiMuMcpConfig): HistoryResult {
        var updated = 0
        var processed = 0
        var inFlight = 0
        try {
            val client = YiMuConnection.client(config)
            for (group in applied.corrections.chunked(50)) {
                inFlight = group.size
                val bills = client.queryAllBills(BillQuery(ids = group.map { it.remoteId }, includeExcluded = true))
                inFlight = 1
                for (target in group) {
                    run {
                        val mirror = db.externalBillDao().byId(target.mirrorId) ?: return@run
                        val remote = bills.singleOrNull { it.remoteId == target.remoteId } ?: return@run
                        val now = System.currentTimeMillis()
                        if (target.time !in (now - 7 * DAY)..now || mirror.source != "yimu_mcp" ||
                            !mirror.belongsToEndpoint(config.endpointChangedAt) || !target.matches(mirror) || !target.matches(remote)) return@run
                        suspend fun contextCurrent(): Boolean {
                            val context = db.mcpWriteAuditDao().contexts(listOf(target.remoteId), config.endpointChangedAt).firstOrNull()?.local
                            return target.matchesContext(context)
                        }
                        var stale = false
                        try {
                            client.forSync {
                                val audit = db.ruleChangeAuditDao().get(applied.auditId)
                                stale = audit == null || audit.undone || target.time < System.currentTimeMillis() - 7 * DAY ||
                                    db.externalBillDao().byId(target.mirrorId) != mirror || !contextCurrent()
                                !stale
                            }.correctCategory(mirror, target.category)
                            updated++
                        } catch (e: McpException) {
                            // 仅跳过本地写前校验已经淘汰的候选，远端失败仍须报告。
                            if (!stale) throw e
                        }
                    }
                    processed++
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            // 查询失败只计本组，写入失败只计当笔。还没尝试的目标和失败项一起保留供下次确认。
            org.ezbook.server.log.ServerLog.w("History correction interrupted: ${error.javaClass.simpleName}")
            val remaining = AppliedChanges(applied.auditId, applied.corrections.drop(processed))
            return HistoryResult(updated, processed - updated, inFlight, remaining)
        }
        return HistoryResult(updated, processed - updated, 0, AppliedChanges(applied.auditId, emptyList()))
    }
}

class HistoryResult internal constructor(
    val updated: Int, val skipped: Int, val failed: Int, val remaining: AppliedChanges,
)
