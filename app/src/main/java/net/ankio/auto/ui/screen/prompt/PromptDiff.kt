package net.ankio.auto.ui.screen.prompt

/** 单侧缺少行号表示增加或删除。行号从 1 开始，保留空行和末尾换行。 */
internal data class PromptLine(val original: Int?, val draft: Int?, val text: String) {
    val changed get() = original == null || draft == null
}

/** 首尾共同段直接复用；中间用一行 LCS 长度和每格一位的回溯方向。 */
internal fun diffLines(original: String, draft: String): List<PromptLine> {
    val a = if (original.isEmpty()) emptyList() else original.lines()
    val b = if (draft.isEmpty()) emptyList() else draft.lines()
    var start = 0
    while (start < minOf(a.size, b.size) && a[start] == b[start]) start++
    var endA = a.size
    var endB = b.size
    while (endA > start && endB > start && a[endA - 1] == b[endB - 1]) {
        endA--
        endB--
    }

    val remove = Array(endA - start) { java.util.BitSet(endB - start) }
    val lengths = IntArray(endB - start + 1)
    for (i in endA - 1 downTo start) {
        var diagonal = 0
        for (j in endB - 1 downTo start) {
            val column = j - start
            val below = lengths[column]
            val right = lengths[column + 1]
            if (a[i] == b[j]) {
                lengths[column] = diagonal + 1
            } else if (below >= right) {
                remove[i - start].set(column)
            } else {
                lengths[column] = right
            }
            diagonal = below
        }
    }

    return buildList {
        repeat(start) { add(PromptLine(it + 1, it + 1, a[it])) }
        var i = start
        var j = start
        while (i < endA || j < endB) {
            when {
                i < endA && j < endB && a[i] == b[j] -> {
                    add(PromptLine(i + 1, j + 1, a[i]))
                    i++
                    j++
                }
                j >= endB || (i < endA && remove[i - start][j - start]) -> add(PromptLine(i + 1, null, a[i++]))
                else -> add(PromptLine(null, j + 1, b[j++]))
            }
        }
        repeat(a.size - endA) { add(PromptLine(endA + it + 1, endB + it + 1, a[endA + it])) }
    }
}
