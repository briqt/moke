package com.briqt.moke.move

import androidx.datastore.core.CorruptionException
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.data.kernel.documentKeys
import com.briqt.moke.data.replaceDurably
import com.briqt.moke.data.settingsOfThisInstallation
import com.briqt.moke.terminal.isSafeFontId
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** What was taken over, as it is told to the user. */
internal data class Moved(
    val hosts: Int, val keys: Int, val networks: Int, val fonts: Int,
    val unreadable: Set<Part>, val allowed: Set<String>,
    /** The one it came with, as the other app knows it. */
    val id: String,
    /** The networks that have to log in anew. */
    val logins: Set<String> = emptySet(),
    /** The user was told. */
    val seen: Boolean = false,
    /** So was the other app. */
    val told: Boolean = false,
)

/**
 * Takes a parcel in beside what is there. It is put in place by the next process, before that opens any store: open
 * stores would not notice, and write their own state back.
 *
 * Until [accept] nothing counts, and what had arrived is dropped. From then on [settle] finishes the work, as often as
 * it is stopped.
 */
internal class Delivery(
    /** The app's data folder. */
    private val data: File,
    private val encrypt: (String) -> String = { error("Only for taking in") },
    /** Replaced in tests to stop half way. */
    private val move: (Path, Path) -> Unit = { from, to -> Files.move(from, to, StandardCopyOption.ATOMIC_MOVE) },
) {
    private val incoming = File(data, "no_backup/move-in")
    /** Written last, and only once: it lists all that arrived. */
    private val ready = File(incoming, "READY")
    private val done = File(data, "no_backup/moved-in")

    /** What was taken over at some time before. */
    val moved: Moved? get() = done.takeIf { it.isFile }?.let { runCatching { JSONObject(it.readText()).moved() }.getOrNull() }

    fun seen() = noteDone("seen")
    fun told() = noteDone("told")

    /** One at a time, as either would undo what the other one just noted. */
    @Synchronized private fun noteDone(name: String): Moved {
        val list = JSONObject(done.readText()).put(name, true)
        replaceDurably(done.toPath(), list.toString().toByteArray())
        return list.moved()
    }

    /** Whether something waits for the next process, or could not be put in place by this one. */
    val waiting: Boolean get() = ready.isFile

    class Arrived internal constructor(val sum: String, val id: String, internal val list: JSONObject)

    /** Returns when every byte is on the disk. The documents are there only as sealed by this app. */
    fun receive(parcel: InputStream): Arrived {
        check(!waiting)
        discard()
        // Also for a parcel without any file: the list of what arrived goes there.
        Files.createDirectories(incoming.toPath())
        sync(incoming.parentFile!!)
        val files = JSONArray()
        val list = JSONObject().put("files", files)
        fun count(part: Part, n: Int) { list.put(part.name, n) }
        fun beside(place: String) = File(incoming, place).also { Files.createDirectories(it.parentFile!!.toPath()) }
        fun staged(place: String) = beside(place).also { files.put(place) }
        /** Parts that arrived in a state that cannot be read. */
        val damaged = mutableSetOf<Part>()
        val label = unpack(parcel) { name, content ->
            val part = Part.entries.firstOrNull { it.name == name }
            when {
                part != null && part in documents -> {
                    val plain = content.readBytes().decodeToString(throwOnInvalidSequence = true)
                    if (part != Part.SYNC) count(part, entries(plain))
                    preferences(staged(part.places.single())) { it[documentKeys.getValue(documents.getValue(part))] = encrypt(plain) }
                }
                part == Part.TRUST -> list.put(name, JSONObject(content.readBytes().decodeToString()))
                part == Part.LANGUAGE -> list.put(name, content.readBytes().decodeToString())
                name in Part.SETTINGS.places -> {
                    val file = beside(name)
                    write(file, content)
                    try {
                        preferences(file) { it.settingsOfThisInstallation() }
                        files.put(name)
                    } catch (_: CorruptionException) {
                        damaged += Part.SETTINGS
                    }
                }
                isFont(name) -> { write(staged(name), content); count(Part.FONTS, list.optInt(Part.FONTS.name) + 1) }
                isIdentity(name, "tailnet-state", 4) ->
                    write(staged(name), encrypt(content.readBytes().decodeToString()).byteInputStream())
                isIdentity(name, "tailnet-login", 3) -> write(staged(name), content)
                // A name that belongs to a part this version knows is a mistake. Any other one is from a later version.
                Part.entries.any { p -> p.name == name || p.places.any { name == it || name.startsWith("$it/") } } ->
                    throw IOException("Unexpected entry")
            }
        }
        incoming.walkBottomUp().filter { it.isDirectory }.forEach(::sync)
        val unreadable = label.unreadable + damaged
        // Fonts stay behind as a whole if one of them did, so none of them is counted.
        if (Part.FONTS in unreadable) list.remove(Part.FONTS.name)
        list.put("unreadable", JSONArray(unreadable.map { it.name })).put("allowed", JSONArray(label.allowed))
            .put("id", label.id).put("logins", JSONArray(label.logins)).put("parts", JSONArray(label.parts.map { it.name }))
        return Arrived(label.sum, label.id, list)
    }

    /** From here on the parcel replaces what this app has. */
    fun accept(arrived: Arrived) {
        replaceDurably(ready.toPath(), arrived.list.toString().toByteArray())
        sync(incoming)
    }

    fun discard() { check(!incoming.exists() || incoming.deleteRecursively()) }

    /**
     * Only at the start of a process, while nothing is open. Each step can be done again after being stopped anywhere.
     * Throws if one failed, and leaves the rest to the next start.
     */
    fun settle(trust: (Map<String, String>) -> Boolean, language: (String) -> Boolean) {
        if (!ready.isFile) {
            runCatching { discard() }
            return
        }
        val list = JSONObject(ready.readText())
        // Of a part that did not arrive as a whole, nothing is touched, so that old and new do not mix. Identities go with
        // the networks they are of: without them ours stay, and otherwise each network that has none logs in anew.
        val kept = list.getJSONArray("unreadable").strings().mapTo(mutableSetOf(), Part::valueOf)
            .also { if (Part.NETWORKS in it) it += Part.TAILNETS else it -= Part.TAILNETS }
            // The other app says nothing about a part it does not know of.
            .also { it += Part.entries - partsNamed(list.getJSONArray("parts").strings()) }
        val files = list.getJSONArray("files").strings().filter { partOf(it) !in kept }
        // First what needs space, while the rest is untouched.
        if (Part.TRUST !in kept) {
            val saved = list.optJSONObject(Part.TRUST.name) ?: JSONObject()
            if (!trust(saved.keys().asSequence().associateWith(saved::getString))) throw IOException("Fingerprints not saved")
        }
        if (Part.LANGUAGE !in kept && !language(list.optString(Part.LANGUAGE.name))) throw IOException("Language not saved")
        val coming = files.toSet()
        for (part in Part.entries - kept - Part.TRUST - Part.LANGUAGE) for (place in part.places) {
            val root = File(data, place)
            for (file in root.walkBottomUp().onFail { _, e -> throw e }) {
                // An empty folder of a network would still count as an identity.
                if (file.isDirectory && (file == root || !file.list().isNullOrEmpty())) continue
                if (!file.exists() || file.relativeTo(data).path in coming) continue
                Files.delete(file.toPath())
            }
        }
        // One of ours that was on its way out would take the identity along that comes in its place.
        for (network in files.filter { it.startsWith(IDENTITIES) }.mapTo(mutableSetOf()) { it.removePrefix(IDENTITIES).substringBefore('/') }) {
            Files.deleteIfExists(File(data, "$RETIRING/$network").toPath())
        }
        for (place in files) {
            val from = File(incoming, place)
            val to = File(data, place)
            // It is in its place already if an earlier process was stopped after this step.
            if (!from.exists()) {
                if (to.isFile) continue else throw IOException("Lost on the way")
            }
            Files.createDirectories(to.parentFile!!.toPath())
            move(from.toPath(), to.toPath())
        }
        // All folders something may have changed in, now or before an earlier process was stopped, and those they are in.
        ((Part.entries - kept).flatMap { it.places.toList() } + RETIRING).map { File(data, it) }
            .flatMapTo(mutableSetOf()) { place ->
                place.walkTopDown().filter { it.isDirectory } + generateSequence(place.parentFile) { it.parentFile }.takeWhile { it != data.parentFile }
            }.filter { it.isDirectory }.forEach(::sync)
        move(ready.toPath(), done.toPath())
        sync(done.parentFile!!)
        // What is left of it does no harm, and goes with the next start.
        runCatching { discard() }
    }

    private fun entries(document: String): Int =
        runCatching { JSONArray(document).length() }.getOrElse { throw IOException("Unexpected document") }

    private fun write(file: File, content: InputStream) = file.outputStream().use {
        content.copyTo(it)
        it.fd.sync()
    }

    /** A store writes its file as a whole and to the disk. */
    private fun preferences(file: File, change: (MutablePreferences) -> Unit) {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        runBlocking {
            try {
                PreferenceDataStoreFactory.create(scope = scope, produceFile = { file }).edit { change(it) }
            } finally {
                scope.coroutineContext.job.cancelAndJoin()
            }
        }
    }

    private fun JSONObject.moved() = Moved(
        optInt(Part.HOSTS.name), optInt(Part.KEYS.name), optInt(Part.NETWORKS.name), optInt(Part.FONTS.name),
        getJSONArray("unreadable").strings().mapTo(sortedSetOf()) { Part.valueOf(it) },
        getJSONArray("allowed").strings().toSet(),
        getString("id"), getJSONArray("logins").strings().toSet(),
        optBoolean("seen"), optBoolean("told"),
    )

    private companion object {
        val documents = mapOf(Part.HOSTS to Block.HOSTS, Part.NETWORKS to Block.NETWORKS, Part.KEYS to Block.KEYS, Part.SYNC to Block.SYNC)

        const val IDENTITIES = "no_backup/tailnet-state/"
        const val RETIRING = "no_backup/tailnet-retire"

        fun partOf(place: String) = Part.entries.single { part -> part.places.any { place == it || place.startsWith("$it/") } }

        // The sender is trusted, but a name must never lead out of its folder.
        fun isFont(name: String) = name.startsWith("files/fonts/") && name.endsWith(".ttf") &&
            isSafeFontId(name.removePrefix("files/fonts/").removeSuffix(".ttf"))

        fun isIdentity(name: String, folder: String, depth: Int) = name.startsWith("no_backup/$folder/") &&
            name.split('/').let { parts -> parts.size == depth && parts.drop(2).all(::safeName) }

        fun safeName(name: String) = name.length in 1..255 && name.any { it != '.' } && name.all { it.isLetterOrDigit() || it in "-_." }
    }
}

/** What was made, renamed or deleted in it is on the disk. */
internal fun sync(directory: File) = FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
