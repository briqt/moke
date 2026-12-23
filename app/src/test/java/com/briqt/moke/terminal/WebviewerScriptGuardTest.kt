package com.briqt.moke.terminal

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WebviewerScriptGuardTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun repoRoot(): File =
        generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }

    private fun copyRepoWebviewerFixture(): File {
        val src = repoRoot()
        val dst = temporary.newFolder()
        listOf("scripts/build-webviewer.sh", "scripts/notices.py", "scripts/verify-webviewer.sh", "webviewer/.npmrc", "webviewer/package.json", "webviewer/package-lock.json", "webviewer/build.mjs")
            .forEach { rel ->
                val target = File(dst, rel)
                target.parentFile?.mkdirs()
                File(src, rel).copyTo(target, overwrite = true)
            }
        File(src, "webviewer/src").copyRecursively(File(dst, "webviewer/src"), overwrite = true)
        File(src, "app/src/main/assets/viewer").copyRecursively(File(dst, "app/src/main/assets/viewer"), overwrite = true)
        return dst
    }

    private fun runVerify(root: File, vararg args: String): Int {
        val process = ProcessBuilder(listOf("bash", File(root, "scripts/verify-webviewer.sh").path) + args)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val status = process.waitFor()
        if (status != 0) System.out.print(output)
        return status
    }

    @Test
    fun `real repository webviewer bundle passes check without dotfiles or fonts`() {
        val root = repoRoot()
        assertEquals(0, runVerify(root, "check"))
        val viewerDir = File(root, "app/src/main/assets/viewer")
        val files = viewerDir.listFiles().orEmpty()
        assertEquals(
            setOf("NOTICES.txt", "viewer.css", "viewer.html", "viewer.js", "viewer.fingerprint"),
            files.map { it.name }.toSet(),
        )
        files.forEach { f ->
            assertFalse("Unexpected dotfile in viewer assets: ${f.name}", f.name.startsWith("."))
            assertFalse("Unexpected font in viewer assets: ${f.name}", f.extension.lowercase() in setOf("ttf", "otf"))
        }
    }

    @Test
    fun `stale source or tampered bundle or unexpected file is rejected`() {
        // Without an accepted copy to start from, the rejections below would prove nothing.
        assertEquals(0, runVerify(copyRepoWebviewerFixture(), "check"))

        val staleSource = copyRepoWebviewerFixture()
        File(staleSource, "webviewer/src/viewer.css").appendText("\n/* modified */\n")
        assertEquals(1, runVerify(staleSource, "check"))

        val tamperedBundle = copyRepoWebviewerFixture()
        File(tamperedBundle, "app/src/main/assets/viewer/viewer.js").appendText("// tampered")
        assertEquals(1, runVerify(tamperedBundle, "check"))

        val extraFile = copyRepoWebviewerFixture()
        File(extraFile, "app/src/main/assets/viewer/extra.ttf").writeText("forbidden")
        assertEquals(1, runVerify(extraFile, "check"))
    }
}
