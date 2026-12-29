package net.ankio.auto.ui.screen.prompt

import org.ezbook.server.settings.AiPrompt
import org.junit.Assert.*
import org.junit.Test

class PromptDiffTest {
    @Test fun unchangedTextAndEmptyFiles() {
        assertTrue(diffLines("", "").isEmpty())
        assertEquals(listOf(PromptLine(1, 1, "a"), PromptLine(2, 2, "")), diffLines("a\n", "a\n"))
        assertEquals(listOf(PromptLine(1, null, "旧")), diffLines("旧", ""))
        assertEquals(listOf(PromptLine(null, 1, "新")), diffLines("", "新"))
    }

    @Test fun replacementIsRemovalThenAdditionBetweenContextLines() {
        assertEquals(listOf(
            PromptLine(1, 1, "头"), PromptLine(2, null, "旧"),
            PromptLine(null, 2, "新"), PromptLine(3, 3, "尾"),
        ), diffLines("头\n旧\n尾", "头\n新\n尾"))
    }

    @Test fun keepsOriginalAndDraftLineNumbersAcrossEdits() {
        val diff = diffLines("a\nb\nc\nd", "b\nc\n\nd\nd")
        assertEquals(listOf(PromptLine(1, null, "a"), PromptLine(null, 3, ""), PromptLine(null, 4, "d")),
            diff.filter { it.changed })
        assertEquals(PromptLine(2, 1, "b"), diff[1])
        assertEquals(PromptLine(4, 5, "d"), diff.last())
    }

    @Test fun distantEditsAroundRepeatedBlocksReconstructBothVersions() {
        val repeated = List(80) { listOf("账单字段", "金额", "分类", "") }.flatten()
        val original = listOf("任务", "原指令") + repeated + listOf("原格式", "结束", "")
        val draft = listOf("任务", "新指令", "") + repeated + listOf("新格式", "结束", "")
        val diff = diffLines(original.joinToString("\n"), draft.joinToString("\n"))

        assertEquals(original.mapIndexed { i, text -> i + 1 to text },
            diff.mapNotNull { line -> line.original?.let { it to line.text } })
        assertEquals(draft.mapIndexed { i, text -> i + 1 to text },
            diff.mapNotNull { line -> line.draft?.let { it to line.text } })
        assertEquals(listOf("原指令", "原格式"), diff.filter { it.draft == null }.map { it.text })
        assertEquals(listOf("新指令", "", "新格式"), diff.filter { it.original == null }.map { it.text })
    }

    @Test(timeout = 2000L) fun localizedEditToFullMonthlyPrompt() {
        val original = AiPrompt.SUMMARY.defaultText
        val lines = original.lines().toMutableList()
        assertTrue(lines.size >= 300)
        val before = lines[161]
        lines[161] = "补充本月趋势"
        val diff = diffLines(original, lines.joinToString("\n"))
        assertEquals(lines.size + 1, diff.size)
        assertEquals(listOf(PromptLine(162, null, before), PromptLine(null, 162, lines[161])),
            diff.filter { it.changed })
    }
}
