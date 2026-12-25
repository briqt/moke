package com.briqt.moke.ui

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.compose.ui.state.ToggleableState
import com.briqt.moke.core.uniffi.SshConfigAction
import com.briqt.moke.core.uniffi.SshConfigChoice
import com.briqt.moke.core.uniffi.SshConfigFile
import com.briqt.moke.core.uniffi.SshConfigGroup
import com.briqt.moke.core.uniffi.SshConfigPreview
import com.briqt.moke.core.uniffi.SshConfigRow
import com.briqt.moke.terminal.attach.Attachments
import java.io.ByteArrayOutputStream

/** What the user chose in the list the kernel made. What can be chosen, and what comes along with it, the list says itself. */
@Immutable
internal class ImportChoices private constructor(
    val preview: SshConfigPreview,
    private val wanted: Set<UInt>,
    private val actions: Map<UInt, SshConfigAction>,
) {
    constructor(preview: SshConfigPreview) : this(preview, preview.rows().filter { it.checked }.map { it.id }.toSet(), emptyMap())

    // A jump host can be among those that are not listed. It comes along all the same.
    private val rows = (preview.rows() + preview.codeHosts).associateBy { it.id }
    private val own = wanted.filter { id -> rows[id]?.let(::open) == true }.toSet()
    private val brought = own.mapNotNull { rows.getValue(it).brings }.toSet()

    /** The rows that will be imported. */
    val taken: Set<UInt> = own + brought

    fun row(id: UInt): SshConfigRow = rows.getValue(id)

    /** Whether it can be chosen. With a jump host that is still to be decided on, not yet. */
    fun open(row: SshConfigRow): Boolean = row.actions.isNotEmpty() && row.waitsFor.let { it == null || it in wanted }

    /** It comes along with a host that needs it, so it cannot be left out. */
    fun held(row: SshConfigRow): Boolean = row.id in brought

    fun action(row: SshConfigRow): SshConfigAction = actions[row.id] ?: row.actions.first()

    fun toggle(row: SshConfigRow) = with(if (row.id in wanted) wanted - row.id else wanted + row.id)

    /** Saying what to do with a host says that it is wanted. */
    fun pick(row: SshConfigRow, action: SshConfigAction) = ImportChoices(preview, wanted + row.id, actions + (row.id to action))

    /** Null if there is nothing to choose in it. */
    fun state(group: SshConfigGroup): ToggleableState? {
        val open = group.rows.filter(::open)
        return when {
            open.isEmpty() -> null
            open.all { it.id in taken } -> ToggleableState.On
            open.any { it.id in taken } -> ToggleableState.Indeterminate
            else -> ToggleableState.Off
        }
    }

    fun toggle(group: SshConfigGroup): ImportChoices {
        val ids = group.rows.filter { it.actions.isNotEmpty() }.map { it.id }.toSet()
        return with(if (state(group) == ToggleableState.On) wanted - ids else wanted + ids)
    }

    /** The same choices in a list that was made anew, for the hosts it says the same of. */
    fun on(next: SshConfigPreview): ImportChoices {
        val fresh = ImportChoices(next)
        val before = rows.values.associateBy { it.name to it.status }
        val same = next.rows().mapNotNull { row -> before[row.name to row.status]?.let { row.id to it.id } }
        return ImportChoices(
            next,
            fresh.wanted - same.map { it.first }.toSet() + same.filter { it.second in wanted }.map { it.first },
            same.mapNotNull { (id, old) -> actions[old]?.let { id to it } }.toMap(),
        )
    }

    fun choices(): List<SshConfigChoice> = taken.sorted().map { SshConfigChoice(it, action(row(it))) }

    private fun with(next: Set<UInt>) = ImportChoices(preview, next, actions)
}

private fun SshConfigPreview.rows(): List<SshConfigRow> = groups.flatMap { it.rows }

/** As much as is ever read of one file. The kernel turns down what is larger than that. */
private const val MAX_CONFIG_BYTES = 1024 * 1024

/** Null if the file cannot be read or is no text. Blocking, call off the main thread. */
internal fun readConfigFile(context: Context, uri: Uri): ByteArray? = runCatching {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    context.contentResolver.openInputStream(uri)?.use { input ->
        while (out.size() <= MAX_CONFIG_BYTES) {
            val n = input.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
        }
    } ?: return null
    out.toByteArray().takeIf { bytes -> bytes.none { it == 0.toByte() } }
}.getOrNull()

internal fun configFileName(context: Context, uri: Uri): String =
    runCatching { Attachments.describe(context, uri).displayName }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "config"

/** The files to read from now on. One that is there already is not read twice. */
internal fun List<SshConfigFile>.adding(more: List<SshConfigFile>): List<SshConfigFile> =
    more.fold(this) { all, file -> if (all.any { it.name == file.name && it.content.contentEquals(file.content) }) all else all + file }
