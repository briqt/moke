package com.briqt.moke.terminal

import android.util.Log
import com.briqt.moke.BuildConfig
import com.termux.terminal.LegacyEngine
import com.termux.terminal.TerminalEngine
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSessionClient

/** Read once on startup in debug and validation builds. Each new session keeps its chosen engine. */
internal var validationVt = false
internal val terminalEngineFactory: TerminalEngine.Factory
    get() = if (BuildConfig.ENGINE_SELECTABLE && validationVt) VtFactory else LegacyEngine.FACTORY

internal object VtFactory : TerminalEngine.Factory by LegacyEngine.FACTORY {
    override fun create(events: TerminalOutput, columns: Int, rows: Int, cellWidth: Int, cellHeight: Int,
                        transcriptRows: Int?, client: TerminalSessionClient?): TerminalEngine {
        // This is the only fallback boundary. No transport has started or fed any bytes.
        return try {
            VtEngine.open(events, columns, rows, cellWidth, cellHeight, transcriptRows, client)
        } catch (_: Exception) {
            Log.w("TerminalEngine", "Initialization failed, using Java")
            LegacyEngine(events, columns, rows, cellWidth, cellHeight, transcriptRows, client)
        } catch (_: LinkageError) {
            Log.w("TerminalEngine", "Native library unavailable, using Java")
            LegacyEngine(events, columns, rows, cellWidth, cellHeight, transcriptRows, client)
        }
    }
}
