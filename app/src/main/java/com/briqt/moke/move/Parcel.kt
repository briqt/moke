package com.briqt.moke.move

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * What goes along to the app with the other package name, by its places below the app's data folder. Both apps work from
 * this list, and a place that is neither here nor in [LEFT_BEHIND] fails a test.
 */
internal enum class Part(vararg val places: String) {
    HOSTS("files/datastore/moke_hosts.preferences_pb"),
    NETWORKS("files/datastore/moke_networks.preferences_pb"),
    KEYS("files/datastore/moke_keys.preferences_pb"),
    SYNC("files/datastore/moke_sync.preferences_pb"),
    SETTINGS("files/datastore/moke_settings.preferences_pb"),
    TRUST("shared_prefs/moke_known_hosts.xml"),
    LANGUAGE("shared_prefs/moke_locale.xml"),
    FONTS("files/fonts"),
    /** The last one holds nothing but the files a running node works with, which belong to its identity. */
    TAILNETS("no_backup/tailnet-state", "no_backup/tailnet-login", "no_backup/tailnet"),
}

/** Places whose content means nothing to the other app: it may not open those files, or cannot decrypt them. */
internal val LEFT_BEHIND = setOf(
    "files/datastore/moke_transfers.preferences_pb",
    "files/datastore/transfer-recovery",
    "files/crashes",
    "files/moke-oom.hprof",
    "shared_prefs/moke_perm_state.xml",
    "no_backup/tailnet-retire",
    "no_backup/ts-logs",
    "no_backup/damaged-settings",
    "no_backup/move-in",
    "no_backup/moved-in",
    "no_backup/moved-out",
    "no_backup/move-remind",
    "no_backup/update",
    "no_backup/update-resume.json",
    "no_backup/update-earlier",
    "no_backup/update-earlier-resume.json",
)

/**
 * The version of the protocol, sent first. Versions that are out keep handing over in the way they were built, so it is
 * raised only if a reader that passes over what it does not know would lose something by that.
 */
private const val FORMAT = 1
private const val FORMAT_ENTRY = "FORMAT"
private const val END_ENTRY = "END"

/** What is known of a parcel once all of it went through. */
internal data class Label(
    /** Formed by each side from what it wrote or read, so that two equal ones mean the same content. */
    val sum: String,
    /** Parts the sender has, but cannot read itself. */
    val unreadable: Set<Part>,
    /** What the system allows the sender, which the receiver has to be allowed anew. */
    val allowed: Set<String>,
    /** Made by the sender for each parcel. Both sides know by it which one they talk about. */
    val id: String,
    /** The networks whose identity is not among the content, as the sender cannot read it. */
    val logins: Set<String>,
    /** The parts the sender knows of. It says nothing about any other, so the receiver keeps its own. */
    val parts: Set<Part> = Part.entries.toSet(),
    /** What went on in the sender and ends with it. */
    val sessions: Int = 0,
    val transfers: Int = 0,
)

internal class NewerParcel : IOException("The parcel comes from a later version")

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

/** One sum over the names and contents of all entries. */
private class Sum {
    private val all = MessageDigest.getInstance("SHA-256")
    val entry: MessageDigest = MessageDigest.getInstance("SHA-256")

    fun close(name: String) {
        all.update(name.toByteArray())
        all.update(0)
        all.update(entry.digest())
    }

    /** By name, so that a reader that does not know one of them comes to the same sum. */
    fun end(unreadable: Collection<String>): String {
        for (name in unreadable.sorted()) close(name)
        return all.digest().hex()
    }
}

internal class Packing(out: OutputStream) {
    private val zip = ZipOutputStream(out).apply { setLevel(Deflater.NO_COMPRESSION) }
    private val sum = Sum()

    init { put(FORMAT_ENTRY, FORMAT.toString().toByteArray()) }

    fun put(name: String, content: ByteArray) = put(name, content.inputStream())

    fun put(name: String, content: InputStream) {
        zip.putNextEntry(ZipEntry(name))
        val block = ByteArray(64 * 1024)
        while (true) {
            val n = content.read(block)
            if (n < 0) break
            zip.write(block, 0, n)
            sum.entry.update(block, 0, n)
        }
        zip.closeEntry()
        sum.close(name)
    }

    fun end(unreadable: Set<Part>, allowed: Set<String>, logins: Set<String> = emptySet(), sessions: Int = 0, transfers: Int = 0): Label {
        val names = unreadable.map { it.name }
        val label = Label(sum.end(names), unreadable, allowed, UUID.randomUUID().toString(), logins, sessions = sessions, transfers = transfers)
        zip.putNextEntry(ZipEntry(END_ENTRY))
        zip.write(JSONObject().put("unreadable", JSONArray(names)).put("allowed", JSONArray(allowed))
            .put("id", label.id).put("logins", JSONArray(logins)).put("parts", JSONArray(label.parts.map { it.name }))
            .put("sessions", sessions).put("transfers", transfers).toString().toByteArray())
        zip.closeEntry()
        zip.finish()
        zip.flush()
        return label
    }
}

/** Gives each entry to [take]. Fails unless the parcel is complete. The archive checks each entry. */
internal fun unpack(input: InputStream, take: (name: String, content: InputStream) -> Unit): Label {
    val zip = ZipInputStream(input)
    val sum = Sum()
    var first = true
    while (true) {
        val name = zip.nextEntry?.name ?: throw IOException("The parcel is incomplete")
        if (name == END_ENTRY) {
            val label = JSONObject(zip.readBytes().decodeToString())
            val unreadable = label.getJSONArray("unreadable").strings()
            return Label(
                sum.end(unreadable), partsNamed(unreadable), label.optJSONArray("allowed")?.strings().orEmpty().toSet(),
                label.getString("id"), label.optJSONArray("logins")?.strings().orEmpty().toSet(),
                partsNamed(label.getJSONArray("parts").strings()), label.optInt("sessions"), label.optInt("transfers"),
            )
        }
        val content = object : FilterInputStream(zip) {
            override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, len).also { if (it > 0) sum.entry.update(b, off, it) }
            // The archive stays open for the next entry.
            override fun close() = Unit
        }
        if (first) {
            first = false
            val format = if (name == FORMAT_ENTRY) content.readBytes().decodeToString().toIntOrNull() else null
            if (format == null) throw IOException("Not a parcel")
            if (format > FORMAT) throw NewerParcel()
        } else {
            take(name, content)
            content.copyTo(Nowhere)
        }
        sum.close(name)
    }
}

/** Those of [names] that this version knows. */
internal fun partsNamed(names: List<String>): Set<Part> = Part.entries.filterTo(sortedSetOf()) { it.name in names }

/** For going through something only to know its sum. */
internal object Nowhere : OutputStream() {
    override fun write(b: Int) = Unit
    override fun write(b: ByteArray, off: Int, len: Int) = Unit
}

internal fun JSONArray.strings(): List<String> = List(length()) { getString(it) }
