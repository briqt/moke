// SPDX-License-Identifier: GPL-3.0-or-later
import com.briqt.moke.terminal.*
import java.util.HexFormat

private fun hex(text: String) = HexFormat.of().formatHex(text.toByteArray()).ifEmpty { "_" }
private fun states(m: Modifiers) = listOf(m.ctrl, m.alt, m.shift).joinToString("") { it.ordinal.toString() }

fun main() {
    val keys = linkedMapOf<String, KeyId>()
    listOf(KeyId.Esc, KeyId.Tab, KeyId.Enter, KeyId.Backspace, KeyId.Delete, KeyId.Insert, KeyId.Home,
        KeyId.End, KeyId.PageUp, KeyId.PageDown, KeyId.Up, KeyId.Down, KeyId.Left, KeyId.Right)
        .forEach { keys[it.toString()] = it }
    for (n in 0..13) keys["F$n"] = KeyId.Fn(n)
    for (s in (32..126).map { it.toChar().toString() } + listOf("界","😀","ab",""))
        keys["chars:" + hex(s)] = KeyId.Chars(s)
    keys["macro:030d"] = KeyId.Macro("\u0003\r")
    keys["combo:Up"] = KeyId.Combo(listOf(KeyStep(KeyId.Up)))
    keys["combo:S-a"] = KeyId.Combo(listOf(KeyStep(KeyId.Chars("a"), shift = true)))
    keys["combo:C-b,Left"] = KeyId.Combo(listOf(KeyStep(KeyId.Chars("b"), ctrl = true), KeyStep(KeyId.Left)))
    val mods = buildList {
        for (c in ModState.entries) for (a in ModState.entries) for (s in ModState.entries) add(Modifiers(c,a,s))
    }
    println("#key\tcursorApp\t" + mods.joinToString("\t") { states(it) + ">" + states(it.consumeOnce()) })
    for ((name, key) in keys) for (cursor in 0..1) {
        println("$name\t$cursor\t" + mods.joinToString("\t") { hex(it.encode(key, cursor == 1)) })
    }
}
