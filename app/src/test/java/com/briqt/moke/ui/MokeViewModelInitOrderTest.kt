package com.briqt.moke.ui

import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.emptyPreferences
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.update.UpdateInfo
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MokeViewModelInitOrderTest {
    private val vmFile: File = listOf(
        File("src/main/java/com/briqt/moke/ui/MokeViewModel.kt"),
        File("app/src/main/java/com/briqt/moke/ui/MokeViewModel.kt"),
    ).first { it.isFile }

    private data class PropertyDecl(
        val name: String,
        val startLine: Int,
        val endLine: Int,
        val isLazy: Boolean,
        val hasCustomGetterOnly: Boolean,
        val initializerText: String,
    )

    @Test
    fun `eager property initializers in MokeViewModel never forward-reference properties declared later`() {
        // Strip block/KDoc comments while preserving exact line numbers, then strip single-line comments.
        val withoutBlockComments = vmFile.readText().replace(Regex("/\\*[\\s\\S]*?\\*/")) { m ->
            m.value.filter { it == '\n' }
        }
        val codeLines = withoutBlockComments.lines().map { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }

        val memberStart = Regex(
            "^    (?:(?:private|internal|protected|public|suspend|inline|override)\\s+)*" +
                "(val|var|fun|init|data\\s+class|sealed\\s+interface|class|object)\\b(.*)$",
        )
        val propHeader = Regex(
            "^    (?:(?:private|internal|protected|public)\\s+)*(?:val|var)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b(.*)$",
        )

        val memberStarts = mutableListOf<Int>()
        codeLines.forEachIndexed { idx, line ->
            if (memberStart.matches(line)) {
                memberStarts.add(idx)
            }
        }

        val properties = mutableListOf<PropertyDecl>()
        for (i in memberStarts.indices) {
            val startIdx = memberStarts[i]
            val endIdx = if (i + 1 < memberStarts.size) memberStarts[i + 1] - 1 else codeLines.lastIndex
            val match = propHeader.matchEntire(codeLines[startIdx]) ?: continue
            val name = match.groupValues[1]
            val block = codeLines.subList(startIdx, endIdx + 1).joinToString("\n")
            val isLazy = Regex("\\bby\\s+lazy\\b").containsMatchIn(block)
            val hasEquals = block.contains("=")
            val hasGetterOnNextOrSameLine = Regex("\\bget\\s*\\(").containsMatchIn(block) && !block.substringBefore("get(").contains("=")
            val initBody = if (hasEquals) block.substringAfter("=") else ""
            properties.add(
                PropertyDecl(
                    name = name,
                    startLine = startIdx + 1,
                    endLine = endIdx + 1,
                    isLazy = isLazy,
                    hasCustomGetterOnly = hasGetterOnNextOrSameLine || !hasEquals,
                    initializerText = initBody,
                ),
            )
        }

        assertTrue("Expected to parse MokeViewModel properties", properties.size >= 25)

        val violations = mutableListOf<String>()
        for (i in properties.indices) {
            val prop = properties[i]
            if (prop.isLazy || prop.hasCustomGetterOnly) continue
            for (j in i + 1 until properties.size) {
                val later = properties[j]
                // Ignore custom-getter-only properties that have no backing field to initialize.
                if (later.hasCustomGetterOnly) continue
                val identifierPattern = Regex("(?<![A-Za-z0-9_.])${Regex.escape(later.name)}(?![A-Za-z0-9_])")
                if (identifierPattern.containsMatchIn(prop.initializerText)) {
                    violations.add(
                        "${prop.name} (L${prop.startLine}-L${prop.endLine}) forward-references ${later.name} (declared later at L${later.startLine})",
                    )
                }
            }
        }

        assertTrue(
            "MokeViewModel contains property initializers referencing fields declared later (causes NPE under SharingStarted.Eagerly / Main.immediate):\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun `observeUpdateInfo emits synchronously on pre-warmed DataStore without throwing`() = runBlocking {
        val tempDir = Files.createTempDirectory("moke-vm-update-test").toFile()
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val vmScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val dataStore = PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = dsScope,
                produceFile = { File(tempDir, "moke_settings.preferences_pb") },
            )
            val settings = SettingsStore(tempDir, dataStore)
            settings.recordUpdateCheck(
                1_700_000_000_000L,
                "v0.2.6-rc.4",
                "https://github.com/briqt/moke/releases/tag/v0.2.6-rc.4",
            )
            // Pre-warm DataStore cache just like MokeApplication.mirrorHostKeyPolicy() does before MokeViewModel.<init>().
            assertEquals("v0.2.6-rc.4", settings.latestSeenTag.first())

            val flowOlder = observeUpdateInfo(
                settings,
                vmScope,
                currentVersion = "0.2.6-rc.3",
                computeDispatcher = Dispatchers.Unconfined,
            )
            assertEquals(
                UpdateInfo("v0.2.6-rc.4", "https://github.com/briqt/moke/releases/tag/v0.2.6-rc.4"),
                flowOlder.value,
            )

            val flowCurrent = observeUpdateInfo(
                settings,
                vmScope,
                currentVersion = "0.2.6-rc.4",
                computeDispatcher = Dispatchers.Unconfined,
            )
            assertNull(flowCurrent.value)

            val flowNullVersion = observeUpdateInfo(
                settings,
                vmScope,
                currentVersion = null,
                computeDispatcher = Dispatchers.Unconfined,
            )
            assertNull(flowNullVersion.value)
        } finally {
            vmScope.cancel()
            dsScope.cancel()
            tempDir.deleteRecursively()
        }
    }
}
