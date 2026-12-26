package com.briqt.moke.move

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.core.uniffi.StoreReply
import com.briqt.moke.data.kernel.LegacyBlobs
import com.briqt.moke.data.startedOver
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import org.json.JSONObject

/** Packs everything the other app takes over. Reads only: nothing here changes what this app has. */
internal class Handover(
    /** The app's data folder. */
    private val data: File,
    private val blobs: LegacyBlobs,
    private val decrypt: (String) -> String,
    private val trust: () -> Map<String, String>,
    private val language: () -> String,
    private val allowed: () -> Set<String>,
    /** Sessions that are connected and transfers under way. */
    private val work: () -> Pair<Int, Int> = { 0 to 0 },
) {
    private val unreadable = sortedSetOf<Part>()
    private val logins = sortedSetOf<String>()

    suspend fun write(out: OutputStream): Label = with(Packing(out)) {
        unreadable.clear()
        logins.clear()
        document(Part.HOSTS, Block.HOSTS)
        document(Part.NETWORKS, Block.NETWORKS)
        document(Part.KEYS, Block.KEYS)
        document(Part.SYNC, Block.SYNC)
        // The store replaces its file as a whole, so this is one state of it.
        if (!settingsReadable()) unreadable += Part.SETTINGS
        else for (place in Part.SETTINGS.places) File(data, place).takeIf { it.isFile }?.let { copy(place, it) }
        trust().takeIf { it.isNotEmpty() }?.let { put(Part.TRUST.name, JSONObject(it.toSortedMap()).toString().toByteArray()) }
        language().takeIf { it.isNotEmpty() }?.let { put(Part.LANGUAGE.name, it.toByteArray()) }
        for (place in Part.FONTS.places) {
            for (font in listed(Part.FONTS, place).filter { it.isFile && it.extension == "ttf" }) {
                // Read through once first: an entry that was begun cannot be taken back.
                try {
                    font.inputStream().use { it.copyTo(Nowhere) }
                } catch (_: IOException) {
                    unreadable += Part.FONTS
                    continue
                }
                copy("$place/${font.name}", font)
            }
        }
        // Without its network, an identity is of no use over there.
        if (Part.NETWORKS in unreadable) unreadable += Part.TAILNETS else tailnets()
        val (sessions, transfers) = work()
        end(unreadable, allowed(), logins, sessions, transfers)
    }

    private suspend fun Packing.document(part: Part, block: Block) {
        val reply = try {
            val prefs: Preferences = store(block).data.first()
            // A damaged file was put aside, and may hold a password that is written down nowhere else.
            if (block == Block.SYNC && prefs.startedOver) StoreReply.Unreadable else blobs.read(block, prefs)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            StoreReply.Unreadable
        }
        when (reply) {
            is StoreReply.Missing -> Unit
            is StoreReply.Present -> if (reply.bytes.isEmpty()) unreadable += part else put(part.name, reply.bytes)
            else -> unreadable += part
        }
    }

    /** A damaged file was put aside for an empty one, which is not what the user had set. */
    private suspend fun settingsReadable(): Boolean = try {
        store(Block.LAYOUT).data.first().let { !(it.startedOver && it.asMap().size == 1) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    private fun store(block: Block): DataStore<Preferences> = blobs.stores.getValue(block)

    /** Each network by itself, but with all of its identity. One that cannot be read has to log in anew over there. */
    private fun Packing.tailnets() {
        val leaving = listed(Part.TAILNETS, "no_backup/tailnet-retire").mapTo(mutableSetOf()) { it.name }
        val loggedIn = listed(Part.TAILNETS, "no_backup/tailnet-login").mapTo(mutableSetOf()) { it.name }
        for (network in listed(Part.TAILNETS, "no_backup/tailnet-state").filter { it.isDirectory && it.name !in leaving }) {
            val place = "no_backup/tailnet-state/${network.name}"
            val identity = try {
                list(place).filter { !it.name.endsWith(".tmp") }.map { "$place/${it.name}" to decrypt(it.readText()).toByteArray() } +
                    listOfNotNull("no_backup/tailnet-login/${network.name}".takeIf { network.name in loggedIn }?.let { it to File(data, it).readBytes() })
            } catch (_: Exception) {
                unreadable += Part.TAILNETS
                logins += network.name
                continue
            }
            for ((name, content) in identity) put(name, content)
        }
    }

    private fun listed(part: Part, place: String): List<File> = try {
        list(place)
    } catch (_: IOException) {
        unreadable += part
        emptyList()
    }

    /** Only a place that is not there has nothing. */
    private fun list(place: String): List<File> = try {
        Files.newDirectoryStream(File(data, place).toPath()).use { entries -> entries.map { it.toFile() }.sortedBy { it.name } }
    } catch (e: DirectoryIteratorException) {
        throw checkNotNull(e.cause)
    } catch (_: NoSuchFileException) {
        emptyList()
    }

    private fun Packing.copy(name: String, file: File) = file.inputStream().use { put(name, it) }
}
