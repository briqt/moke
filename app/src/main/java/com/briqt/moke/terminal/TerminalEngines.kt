package com.briqt.moke.terminal

import com.termux.terminal.LegacyEngine
import com.termux.terminal.TerminalEngine

/** Shared by interactive sessions, headless sessions and the appearance preview. */
internal val terminalEngineFactory: TerminalEngine.Factory = LegacyEngine.FACTORY
