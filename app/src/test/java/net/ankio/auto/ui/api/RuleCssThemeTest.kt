package net.ankio.auto.ui.api

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 规则编辑页 CodeMirror 最终生效的样式必须跟随主题变量（深色模式） */
class RuleCssThemeTest {
    @Test fun codeMirrorUsesThemeVariables() {
        val css = File("src/main/assets/rule/rule.css").readText()
        val last = Regex("""\.CodeMirror \{([^}]*)\}""").findAll(css).last().groupValues[1]
        assertTrue(last, "var(--color-surface-variant" in last && "var(--color-text" in last)
    }

    @Test fun scrollerRemainsIndependentOfTransientWebViewHeight() {
        val css = File("src/main/assets/rule/rule.css").readText()
        val scroller = Regex("""\.CodeMirror-scroll\s*\{([^}]*)\}""").find(css)!!.groupValues[1]
        assertTrue(scroller, "max-height: 22em" in scroller && "height: auto" in scroller)
        assertTrue(scroller, "vh" !in scroller && "-30px" !in scroller)
        val bind = File("src/main/assets/rule/index.html").readText().substringAfter("setData: function")
        for (name in listOf("strEditor", "regexEditor")) {
            val set = bind.indexOf("$name.setValue(")
            assertTrue(set >= 0 && bind.indexOf("$name.refresh()") > set)
        }
    }
}
