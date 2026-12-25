package com.briqt.moke.ui

import androidx.compose.ui.state.ToggleableState
import com.briqt.moke.core.uniffi.SshConfigAction
import com.briqt.moke.core.uniffi.SshConfigAction.ADD
import com.briqt.moke.core.uniffi.SshConfigAction.UPDATE
import com.briqt.moke.core.uniffi.SshConfigChoice
import com.briqt.moke.core.uniffi.SshConfigGroup
import com.briqt.moke.core.uniffi.SshConfigPreview
import com.briqt.moke.core.uniffi.SshConfigRow
import com.briqt.moke.core.uniffi.SshConfigStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportChoicesTest {
    private fun row(
        id: Int, name: String, status: SshConfigStatus = SshConfigStatus.NEW, actions: List<SshConfigAction> = listOf(ADD),
        checked: Boolean = actions.size == 1, brings: Int? = null, waitsFor: Int? = null,
    ) = SshConfigRow(id.toUInt(), name, emptyList(), name, 22, "me", emptyList(), status, checked, actions, brings?.toUInt(), waitsFor?.toUInt(), name, emptyList(), null)
    private fun preview(vararg groups: List<SshConfigRow>) = SshConfigPreview(
        "", groups.mapIndexed { i, rows -> SshConfigGroup("$i", rows) }, emptyList(), emptyList(), emptyList(), emptyList(), 0u, emptyList())
    private fun ImportChoices.names() = taken.map { row(it).name }.toSet()
    private fun ImportChoices.named(name: String) = preview.groups.flatMap { it.rows }.first { it.name == name }

    private val gate = row(0, "gate")
    private val build = row(1, "build", brings = 0)
    private val nas = row(2, "nas", SshConfigStatus.SAME_NAME, listOf(ADD, UPDATE))
    private val inner = row(3, "inner", checked = false, waitsFor = 2)
    private val old = row(4, "old", SshConfigStatus.IMPORTED, emptyList(), checked = false)
    private val first = ImportChoices(preview(listOf(gate, build, nas, inner, old)))

    @Test fun aJumpHostCannotBeLeftOutWhileAHostNeedsIt() {
        assertEquals(setOf("gate", "build"), first.names())
        val without = first.toggle(gate)
        assertTrue(without.held(gate))
        assertEquals(setOf("gate", "build"), without.names())
        assertEquals("nobody needs it any more", emptySet<String>(), without.toggle(build).names())
        assertFalse(first.toggle(build).held(gate))
        assertEquals(setOf("gate"), first.toggle(build).names())
    }

    @Test fun aJumpHostThatIsNotListedComesAlong() {
        val hidden = preview(listOf(row(1, "web", brings = 0))).copy(codeHosts = listOf(row(0, "forge", checked = false)))
        assertEquals(listOf(SshConfigChoice(0u, ADD), SshConfigChoice(1u, ADD)), ImportChoices(hidden).choices())
    }

    @Test fun aHostWaitsUntilItsJumpHostIsDecidedOn() {
        assertFalse(first.open(inner))
        assertFalse("inner" in first.toggle(inner).names())
        val decided = first.pick(nas, UPDATE)
        assertEquals("saying what to do with it is choosing it", setOf("gate", "build", "nas"), decided.names())
        val both = decided.toggle(inner)
        assertEquals(listOf(SshConfigChoice(0u, ADD), SshConfigChoice(1u, ADD), SshConfigChoice(2u, UPDATE), SshConfigChoice(3u, ADD)), both.choices())
        assertEquals("not without it", setOf("gate", "build"), both.toggle(nas).names())
    }

    @Test fun aGroupIsChosenAtOnce() {
        val group = first.preview.groups.single()
        assertEquals(ToggleableState.Indeterminate, first.state(group))
        val all = first.toggle(group)
        assertEquals(ToggleableState.On to setOf("gate", "build", "nas", "inner"), all.state(group) to all.names())
        assertEquals(ToggleableState.Off, all.toggle(group).state(group))
        val nothing = ImportChoices(preview(listOf(old), listOf(inner), listOf(nas)))
        assertNull(nothing.state(nothing.preview.groups[0]))
        assertNull(nothing.state(nothing.preview.groups[1]))
        assertEquals(ToggleableState.Off, nothing.state(nothing.preview.groups[2]))
    }

    @Test fun choicesOutlastAListThatIsMadeAnew() {
        val mine = first.toggle(build).pick(nas, UPDATE)
        // Another file came first, and one host has another meaning by now.
        val gone = row(1, "gate", SshConfigStatus.IMPORTED, emptyList(), checked = false)
        val next = mine.on(preview(listOf(row(0, "new"), gone, row(2, "build"), nas.copy(id = 3u))))
        assertEquals(setOf("new", "nas"), next.names())
        assertEquals(UPDATE, next.action(next.named("nas")))
    }
}
