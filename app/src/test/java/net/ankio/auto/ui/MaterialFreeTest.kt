package net.ankio.auto.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** APK 不再依赖 com.google.android.material：资源不引用其主题属性，构建脚本不声明该依赖 */
class MaterialFreeTest {
    private val root = listOf(File(".."), File(".")).first { File(it, "app/build.gradle.kts").isFile }

    @Test fun resourcesUsePlatformAttrsOnly() {
        val bad = listOf("app", "core", "ocr", "tap").flatMap { m ->
            File(root, "$m/src/main/res").walkTopDown().filter { it.extension == "xml" }
                .filter { f -> Regex(""""\?(attr/)?color(OnBackground|OnSurface|Primary|Surface)\w*"""").containsMatchIn(f.readText()) }
                .map { "$m/${it.name}" }.toList()
        }
        assertEquals(emptyList<String>(), bad)
    }

    @Test fun buildScriptsDoNotDeclareMaterialViews() {
        val scripts = listOf("app/build.gradle.kts", "core/build.gradle.kts", "tap/build.gradle.kts",
            "ocr/build.gradle.kts")
        val bad = scripts.filter { s -> File(root, s).readText().let { "libs.material)" in it || "libs.about)" in it } }
        assertEquals(emptyList<String>(), bad)
    }

    @Test fun appUsesOfficialComposeMaterialLocally() {
        val build = File(root, "app/build.gradle.kts").readText()
        assertTrue("libs.androidx.compose.material3" in build)
        assertTrue("libs.miuix" !in build && ":theme" !in build)
    }
}
