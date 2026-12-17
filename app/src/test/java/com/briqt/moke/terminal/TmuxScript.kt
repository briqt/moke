package com.briqt.moke.terminal

/** Load the same embedded shell fragments for isolated interpreter tests. */
internal fun tmuxScript(name: String): String =
    requireNotNull(TmuxRemote::class.java.getResourceAsStream("/$name")).bufferedReader().use { it.readText() }
