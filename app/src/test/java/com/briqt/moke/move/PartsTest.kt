package com.briqt.moke.move

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whoever adds a private file decides here whether it moves to the app with the other package name. */
class PartsTest {
    /** The places [source] names, or null for an opening whose name cannot be told from this file. */
    private fun places(source: String): List<String?> {
        val constants = Regex("""const val (\w+) = "([^"]+)"""").findAll(source).associate { it.groupValues[1] to it.groupValues[2] }
        fun name(argument: String): String? = argument.trim().let {
            if (it.startsWith('"')) it.trim('"') else constants[it.substringAfterLast('.')]
        }
        return OPENINGS.flatMap { (opening, place) -> opening.findAll(source).map { found -> name(found.groupValues[1])?.let(place) } }
    }

    @Test fun everyPrivatePlaceIsAccountedFor() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
        val known = Part.entries.flatMap { it.places.asList() } + LEFT_BEHIND
        val found = mutableSetOf<String>()
        for (file in File(root, "app/src/main/java").walkTopDown().filter { it.extension == "kt" }) {
            for (place in places(file.readText())) {
                if (place == null) assertTrue("Name the place in ${file.name}, or add the file here", file.name in NAMED_ELSEWHERE)
                else found += place
            }
        }
        assertEquals("Add to Part or to LEFT_BEHIND", emptySet<String>(), found - known.toSet())
        // The search has to find what is there, or it would pass over what is new.
        assertEquals(emptySet<String>(), known.toSet() - found - WRITTEN_WITHOUT_A_NAME)
    }

    @Test fun aNewPlaceIsNoticed() {
        assertEquals(listOf<String?>("files/datastore/moke_new.preferences_pb"), places("""by preferencesDataStore(name = "moke_new")"""))
        assertEquals(listOf<String?>("shared_prefs/new.xml"), places("const val P = \"new\"\ncontext.getSharedPreferences(P, 0)"))
        assertEquals(listOf<String?>("no_backup/new"), places("""File(app.noBackupFilesDir, "new")"""))
        assertEquals(listOf<String?>(null), places("File(context.filesDir, name)"))
    }

    private companion object {
        val OPENINGS: List<Pair<Regex, (String) -> String>> = listOf(
            Regex("""(?:preferencesDataStore|recoverablePreferences|preferencesDataStoreFile)\(\s*(?:name = )?("[^"]+"|[A-Z][\w.]*)\s*[,)]""") to { "files/datastore/$it.preferences_pb" },
            Regex("""getSharedPreferences\(\s*("[^"]+"|[\w.]+)""") to { "shared_prefs/$it.xml" },
            Regex("""File\((?:\w+\.)*filesDir, ("[^"]+"|[\w.]+)\)""") to { "files/$it" },
            Regex("""File\((?:\w+\.)*noBackupFilesDir, ("[^"]+"|[\w.]+)\)""") to { "no_backup/$it" },
            // The files of network identities, which are named by their folder.
            Regex("""(?:path|directory|writeMarker|clearMarker)\(("[^"]+")""") to { "no_backup/$it" },
        )
        val NAMED_ELSEWHERE = setOf("CrashHandler.kt", "CrashActivity.kt", "ExitInfoCollector.kt", "MainActivity.kt", "MokeViewModel.kt")
        /** Next to another file, or from the data folder. */
        val WRITTEN_WITHOUT_A_NAME = setOf("files/datastore/transfer-recovery", "files/moke-oom.hprof", "files/crashes",
            "no_backup/move-in", "no_backup/moved-in")
    }
}
