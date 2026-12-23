package com.briqt.moke.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.preferencesDataStoreFile
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.properties.ReadOnlyProperty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

private val startedOverKey = booleanPreferencesKey("recovered_corruption")

/** The file was damaged and replaced by an empty one, and nobody has dealt with it yet. */
internal val Preferences.startedOver: Boolean get() = this[startedOverKey] == true

internal fun MutablePreferences.clearStartedOver() { remove(startedOverKey) }

/** Copies of damaged files, as they were. The system never backs this directory up. */
private val Context.damagedFiles: File get() = File(noBackupFilesDir, "damaged-settings")

/**
 * One store per process and [name], as with `preferencesDataStore`, that starts over when its file is damaged.
 * The damaged file is copied first. Without that copy nothing is replaced: reading fails, and tries again.
 */
internal fun recoverablePreferences(name: String): ReadOnlyProperty<Context, DataStore<Preferences>> {
    val lock = Any()
    var store: DataStore<Preferences>? = null
    return ReadOnlyProperty { context, _ ->
        synchronized(lock) {
            store ?: context.applicationContext.let { app ->
                recoverablePreferences(app.preferencesDataStoreFile(name), app.damagedFiles)
            }.also { store = it }
        }
    }
}

internal fun recoverablePreferences(
    file: File, copies: File, scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
): DataStore<Preferences> = PreferenceDataStoreFactory.create(
    scope = scope,
    corruptionHandler = ReplaceFileCorruptionHandler {
        keepCopy(file.readBytes(), copies.toPath(), file.name)
        preferencesOf(startedOverKey to true)
    },
    produceFile = { file },
)

/** The first copy stays: what is damaged later may hold no more than the empty file this left behind. */
private fun keepCopy(bytes: ByteArray, directory: Path, name: String) {
    Files.createDirectories(directory)
    val first = directory.resolve("$name.first")
    // Also when the process ended between an earlier copy and the replacement.
    if (Files.exists(first) && Files.readAllBytes(first).contentEquals(bytes)) return
    replaceDurably(if (Files.exists(first)) directory.resolve("$name.latest") else first, bytes)
}

/** Removes the copies of a store the user clears, with anything left of an unfinished one, or fails. */
internal fun Context.discardDamaged(name: String) {
    val file = preferencesDataStoreFile(name).name
    for (copy in listOf("first", "latest")) for (part in listOf("", ".tmp")) {
        Files.deleteIfExists(damagedFiles.resolve("$file.$copy$part").toPath())
    }
}

/** Replaces [target] only after the entire new content is durable. */
internal fun replaceDurably(target: Path, bytes: ByteArray) {
    val temp = target.resolveSibling("${target.fileName}.tmp")
    try {
        temp.toFile().outputStream().use {
            it.write(bytes)
            it.fd.sync()
        }
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temp)
    }
}
