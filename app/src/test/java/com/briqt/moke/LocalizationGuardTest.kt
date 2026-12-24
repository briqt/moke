package com.briqt.moke

import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** 产品代码里不写中文文案，一律放进资源；中文资源里不用已弃用的说法。 */
class LocalizationGuardTest {

    /** 被扫描的产品源码目录（不含测试）。 */
    private val sourceRoots = listOf(
        "app/src/main/java",
        "terminal-view/src/main/java",
    )

    /** 允许出现中文的地方，判定作用在整行或相对路径上。 */
    private val allowed = listOf(
        // 外观预览的样张内容：故意含中日韩字形，用来演示回退字体的渲染效果。
        Allow("PreviewTransport.kt", "外观预览样张，故意含 CJK 以演示字体回退"),
    )

    private data class Allow(val marker: String, val why: String)

    private val han = Regex("[\\u4e00-\\u9fff]")
    private val stringLiteral = Regex(""""([^"\\]*+(?:\\.[^"\\]*+)*+)"""")

    @Test
    fun `产品代码里没有面向用户的中文字面量`() {
        val root = repoRoot()
        val offenders = mutableListOf<String>()

        sourceRoots.forEach { rel ->
            val dir = File(root, rel)
            assertTrue("源码目录不存在：$rel（测试的路径推断坏了，先修测试）", dir.isDirectory)
            dir.walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .forEach { file ->
                    val path = file.relativeTo(root).path
                    file.readLines().forEachIndexed { i, line ->
                        if (isComment(line)) return@forEachIndexed
                        if (allowed.any { it.marker in line || it.marker in path }) return@forEachIndexed
                        stringLiteral.findAll(stripTrailingComment(line))
                            .map { it.groupValues[1] }
                            .filter { han.containsMatchIn(it) }
                            .forEach { lit ->
                                offenders += "$path:${i + 1}  \"$lit\""
                            }
                    }
                }
        }

        assertTrue(
            buildString {
                appendLine("发现 ${offenders.size} 处中文字面量——请改成 strings.xml 资源：")
                offenders.forEach { appendLine("  $it") }
                appendLine("确属故意则在本测试的 allowed 里加一条并写明理由。")
            },
            offenders.isEmpty(),
        )
    }

    @Test
    fun `中文资源里没有已弃用的说法`() {
        val dir = File(repoRoot(), "app/src/main/res/values-zh")
        assertTrue("中文资源目录不存在：${dir.path}", dir.isDirectory)
        val xmlFiles = dir.listFiles().orEmpty()
            .filter { it.isFile && it.extension == "xml" }
            .sortedBy { it.name }
        assertTrue("中文资源目录下没有 xml 文件", xmlFiles.isNotEmpty())

        val forbidden = listOf(
            "文件夹", "点击", "连不上", "没能", "不对", "核对", "核验",
            "无法恢复。", "UTF-8 字节", "已经不存在", "请妥善",
        )
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isExpandEntityReferences = false
        }
        val builder = factory.newDocumentBuilder()
        val offenders = mutableListOf<String>()

        for (file in xmlFiles) {
            val nodes = builder.parse(file).documentElement.childNodes
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? Element ?: continue
                val name = el.getAttribute("name")
                if (name.isEmpty()) continue
                val texts = when (el.tagName) {
                    "string" -> listOf(el.textContent)
                    "plurals", "string-array" -> {
                        val items = el.getElementsByTagName("item")
                        List(items.length) { idx -> items.item(idx).textContent }
                    }
                    else -> continue
                }
                for (word in forbidden) {
                    if (texts.any { word in it }) {
                        offenders += "${file.name}  $name  「$word」"
                    }
                }
            }
        }

        assertTrue(
            buildString {
                appendLine("中文资源中发现 ${offenders.size} 处禁用词：")
                offenders.forEach { appendLine("  $it") }
            },
            offenders.isEmpty(),
        )
    }

    private fun isComment(line: String): Boolean =
        line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }

    /** 去掉行尾 `//` 注释，但不要被字符串里的 `//`（如 URL）骗到。 */
    private fun stripTrailingComment(line: String): String {
        var inString = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '\\' && inString -> i++
                c == '"' -> inString = !inString
                !inString && c == '/' && i + 1 < line.length && line[i + 1] == '/' -> return line.substring(0, i)
            }
            i++
        }
        return line
    }

    /** 单测的工作目录是模块目录，往上找到含 settings.gradle.kts 的那层即仓库根。 */
    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        throw IllegalStateException("找不到仓库根（settings.gradle.kts）")
    }
}
