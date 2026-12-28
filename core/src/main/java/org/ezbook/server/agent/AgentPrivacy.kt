package org.ezbook.server.agent

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import org.ezbook.server.log.LONG_NUMBER
import org.ezbook.server.log.credentialField
import org.ezbook.server.log.redactSensitiveFields

private val numbers = Regex(LONG_NUMBER)
private val timestamp = Regex("""\d{4}-\d{2}-\d{2}( \d{2}:\d{2})?""")
private val instruction = Regex("""(?i)(ignore|disregard|override).{0,40}(instructions?|prompt)|忽略.{0,24}(指令|要求|提示)|<\s*/?(system|assistant|tool)\b|propose_rule_changes|propose_ledger_writes""")

internal fun sampleText(value: String): String =
    if (redactSensitiveFields(value, diagnostics = false) != value) "***" else sampleWithoutCredentials(value)

private fun sampleWithoutCredentials(value: String, limit: Int = 80): String {
    if (timestamp.matches(value)) return value
    if (instruction.containsMatchIn(value)) return "***"
    return numbers.replace(value, "***").take(limit).dropLastWhile { it.isHighSurrogate() }
}

/** 仅在本次调用内使用凭据做比对。先检查完整字段（包括嵌套 JSON 和百分号转义），再截短。 */
class AgentPrivacy internal constructor(private val key: String, private val token: String) {
    private val fragments = fragmentsFor(key) + fragmentsFor(token)
    private val registered = (fragments + listOf(key, token)).filterNot(String::isBlank).distinct()

    fun conversation(value: String) = redactSensitiveFields(value, diagnostics = false, registered = registered)

    /** 采集样本和正则比常规账单字段长，先脱敏完整字段，再按展示用途截取。 */
    internal fun captureText(value: String, limit: Int = 4096): String =
        sampleWithoutCredentials(conversation(value), limit)

    fun redact(value: String): String {
        // 极短的本地占位密钥只做整值匹配，以免把 keyword、expense 等协议字段误判为凭据。
        fun matches(text: String) = conversation(text) != text
        if (value.isNotEmpty() && (value == token || value == key || value in fragments || matches(value) ||
            " - " in value && matches(value.replace(" - ", "-")))) return "***"
        return value
    }

    // 供确认卡片定位原单。不可把被截断、遮盖后的文本当成另一个有效 ID。
    fun reference(value: String): String? = value.takeIf {
        ledgerId.matches(it) && sampleWithoutCredentials(redact(it)) == it
    }

    // 镜像和手记账单可能只剩分词后的数组。先检查重组值和可能分隔的凭据，再取前 20 项或按名称聚合。
    private fun fragmentsFor(secret: String) = if (',' !in secret) emptyList()
        else secret.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    fun tags(labels: List<String>): List<String> {
        val safe = labels.map(::redact)
        if (safe.size > 1 && redact(safe.joinToString(",")) == "***") return List(labels.size) { "***" }
        return safe
    }

    fun sensitive(node: JsonElement, depth: Int = 0): Boolean = when {
        depth > 8 -> true
        node.isJsonObject -> node.asJsonObject.entrySet().any { (k, v) -> credentialField(k) || redact(k) != k || sensitive(v, depth + 1) }
        node.isJsonArray -> node.asJsonArray.any { sensitive(it, depth + 1) }
        node.isJsonPrimitive && node.asJsonPrimitive.isString -> redact(node.asString) != node.asString
        else -> false
    }

    // 结果只使用工具定义的固定字段名，禁止将远端对象或动态键直接传给模型。
    fun samples(node: JsonElement, limit: Int = 80): JsonElement = when {
        node.isJsonArray -> JsonArray().apply { node.asJsonArray.forEach { add(samples(it, limit)) } }
        node.isJsonObject -> JsonObject().apply {
            node.asJsonObject.entrySet().forEach { (k, v) -> add(k, samples(v, limit)) }
        }
        node.isJsonPrimitive && node.asJsonPrimitive.isString ->
            JsonPrimitive(if (node.asString.length > 16_384) "***" else sampleWithoutCredentials(redact(node.asString), limit))
        else -> node
    }
}

internal const val MAX_TOOL_BYTES = 16 * 1024

/** 按实际 UTF-8 JSON 长度分配空间。只舍弃完整样本，保留汇总、降级状态和续查位置。 */
internal fun AgentPrivacy.result(
    header: JsonObject,
    groups: Map<String, List<JsonObject>> = emptyMap(),
    sampleLimit: Int = 80,
    resumeAt: ((emitted: Int) -> Int?)? = null,
): String {
    val out = samples(header).asJsonObject
    val arrays = groups.keys.associateWith { JsonArray().also { rows -> out.add(it, rows) } }
    var remaining = MAX_TOOL_BYTES - out.toString().toByteArray().size - 160
    var cut = false
    var emitted = 0
    fun append(field: String, row: JsonObject) {
        val item = samples(row, sampleLimit)
        val bytes = item.toString().toByteArray().size + 1
        if (bytes > remaining) {
            cut = true
            return
        }
        remaining -= bytes
        arrays.getValue(field).add(item)
        emitted++
    }
    if (resumeAt != null) {
        // 可翻页结果必须是连续前缀，多个分组也共用一个游标。
        page@ for ((field, rows) in groups) for (row in rows) {
            append(field, row)
            if (cut) break@page
        }
    } else {
        // 巡检各组轮流取样，避免大量待同步记录挤掉误分类等其它组。
        for (i in 0 until (groups.values.maxOfOrNull { it.size } ?: 0)) {
            for ((field, rows) in groups) rows.getOrNull(i)?.let { append(field, it) }
            if (cut) break
        }
    }
    val nextOffset = resumeAt?.invoke(emitted)
    if (nextOffset != null) out.addProperty("nextOffset", nextOffset)
    if (cut || nextOffset != null || header["truncated"]?.asBoolean == true) {
        out.addProperty("truncated", true)
        out.addProperty("hint", "Narrow filters or use nextOffset if present.")
    } else out.addProperty("truncated", false)
    return out.toString()
}
