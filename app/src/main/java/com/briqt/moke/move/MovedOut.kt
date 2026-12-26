package com.briqt.moke.move

import com.briqt.moke.data.replaceDurably
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** How far the app with the other package name has taken over from this one. */
internal enum class Leaving {
    NOT,
    /** Being compared right now. Either it is handed over, or everything goes on as before. */
    DECIDING,
    /** The other app has it, but has not put it in place yet. */
    HANDED_OVER,
    /** The other app has it in place. */
    ARRIVED,
}

/** The tailnet identities, which only one of the two apps can use. */
internal interface Identities {
    /** False while one of them is in use, and then all of them stay ours. */
    suspend fun giveAway(): Boolean
    fun keep()
}

/**
 * Keeps [Leaving] over restarts, in a place that the system never copies to a new device. One step at a time: a question
 * that is asked twice must not undo what was just decided about the other.
 */
internal class MovedOut(
    private val marker: File,
    private val changes: Changes,
    /** Whether files are to be shared to this app. */
    private val shareable: (Boolean) -> Unit,
) {
    /**
     * The parcel with this [id] was handed over last, and it has [arrived] once the other app has it in place. It [once] did
     * so with an earlier one: then this app is not used again, even if that one is installed anew and takes everything
     * once more.
     */
    private data class Note(val id: String, val arrived: Boolean = false, val once: Boolean = false)

    private val one = Mutex()
    @Volatile private var noted = read()
    private val _state = MutableStateFlow(noted.leaving)
    val state: StateFlow<Leaving> = _state.asStateFlow()

    init { if (moved) changes.close() }

    /** Not merely about to. */
    val moved: Boolean get() = noted != null

    private val Note?.leaving get() = when {
        this == null -> Leaving.NOT
        arrived -> Leaving.ARRIVED
        else -> Leaving.HANDED_OVER
    }

    private fun read(): Note? {
        if (!marker.exists()) return null
        return runCatching { JSONObject(marker.readText()).run { Note(getString("id"), getBoolean("arrived"), getBoolean("once")) } }
            .getOrDefault(Note(""))
    }

    private fun note(next: Note?) {
        if (next == null) Files.deleteIfExists(marker.toPath()) else {
            val list = JSONObject().put("id", next.id).put("arrived", next.arrived).put("once", next.once)
            replaceDurably(marker.toPath(), list.toString().toByteArray())
        }
        sync(marker.parentFile!!)
        noted = next
        _state.value = next.leaving
        matchSharing()
    }

    /** It may have been missed, if the process ended in between. */
    fun matchSharing() { runCatching { shareable(!moved) } }

    /**
     * Answers the app that has the parcel [id] with this [sum]. Unless that is what there is [now], everything here goes on
     * as before. So it does if this takes too long, as the other app does not wait any more. [quiet] returns once nothing
     * is on its way any more that was begun before the changes were sealed, and false if that is not certain.
     */
    suspend fun leave(
        networks: Identities, id: String, sum: String, inTime: () -> Boolean, quiet: suspend () -> Boolean, now: suspend () -> String?,
    ): String = one.withLock {
        // Asked once more, as the answer got lost.
        if (noted?.id == id) return Exchange.DONE
        if (!inTime()) return Exchange.CHANGED
        // Whoever is connected through a node has to finish before. Afterwards no node writes its state any more.
        if (!moved && !networks.giveAway()) return Exchange.BUSY
        try {
            if (!moved) _state.value = Leaving.DECIDING
            if (!changes.seal(quiet) || now() != sum || !inTime()) return Exchange.CHANGED
            note(Note(id, once = noted?.run { arrived || once } == true))
            Exchange.DONE
        } finally {
            if (moved) changes.close() else {
                // Noted, but not known to be on the disk: then it does not count.
                runCatching { Files.deleteIfExists(marker.toPath()) }
                networks.keep()
                changes.reopen()
                _state.value = Leaving.NOT
            }
        }
    }

    /** The other app has the parcel [id] in place. False if that is not the one that was handed over last. */
    suspend fun arrived(id: String): Boolean = one.withLock {
        val last = noted?.takeIf { it.id == id } ?: return false
        if (!last.arrived) note(last.copy(arrived = true))
        true
    }

    /** This app is used again if the other one is [gone] and never had anything in place: then nobody else has it. */
    suspend fun recover(networks: Identities, gone: () -> Boolean) = one.withLock {
        if (noted?.run { arrived || once } != false || !gone()) return@withLock
        note(null)
        networks.keep()
        changes.reopen()
    }
}
