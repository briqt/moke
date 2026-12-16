package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.VtExtraKey
import com.briqt.moke.core.uniffi.VtInput
import com.briqt.moke.core.uniffi.VtKeyStep
import com.briqt.moke.core.uniffi.vtConsumeModifiers
import com.termux.terminal.TerminalEngine

internal class ExtraInput(private val key: KeyId, private val mods: Modifiers) : TerminalEngine.ExtraKey {
    override fun encode(applicationCursor: Boolean) = mods.encode(key, applicationCursor)

    private fun mask(shift: Boolean, ctrl: Boolean, alt: Boolean) =
        (if (shift) 2 else 0) or (if (ctrl) 4 else 0) or (if (alt) 8 else 0)

    private fun modifiers() = (mask(mods.shiftOn, mods.ctrlOn, mods.altOn) or
        (mask(mods.shift == ModState.Locked, mods.ctrl == ModState.Locked, mods.alt == ModState.Locked) shl 4)).toUByte()

    fun consumed(): Modifiers {
        val next = vtConsumeModifiers(modifiers()).toInt()
        fun state(bit: Int) = if (next and bit != 0) ModState.Locked else ModState.Off
        return Modifiers(ctrl = state(4), alt = state(8), shift = state(2))
    }

    fun input(): VtInput = when (key) {
        is KeyId.Combo -> VtInput.Combo(key.steps.map {
            VtKeyStep(it.key.nativeKey(), mask(it.shift, it.ctrl, it.alt).toUByte())
        }, modifiers())
        else -> VtInput.Extra(key.nativeKey(), modifiers())
    }

    private fun KeyId.nativeKey(): VtExtraKey = when (this) {
        is KeyId.Chars -> VtExtraKey.Chars(text)
        is KeyId.Macro -> VtExtraKey.Macro(bytes.encodeToByteArray())
        is KeyId.Fn -> VtExtraKey.Named("F$n")
        is KeyId.Combo -> error("Nested key sequence")
        else -> VtExtraKey.Named(when (this) {
            KeyId.Esc -> "Esc"
            KeyId.Tab -> "Tab"
            KeyId.Enter -> "Enter"
            KeyId.Backspace -> "Backspace"
            KeyId.Delete -> "Delete"
            KeyId.Insert -> "Insert"
            KeyId.Home -> "Home"
            KeyId.End -> "End"
            KeyId.PageUp -> "PageUp"
            KeyId.PageDown -> "PageDown"
            KeyId.Up -> "Up"
            KeyId.Down -> "Down"
            KeyId.Left -> "Left"
            KeyId.Right -> "Right"
            else -> error("Unknown terminal key")
        })
    }
}
