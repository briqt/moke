package com.briqt.moke.terminal

import android.util.Log
import com.termux.terminal.LegacyEngine
import com.termux.terminal.TerminalEngine
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSessionClient
import kotlinx.coroutines.flow.MutableStateFlow

// Remove with the legacy terminal engine. Null until the first local settings snapshot.
internal val legacyTerminalEngine = MutableStateFlow<Boolean?>(null)

// Each session captures its factory at construction, before it receives its initial size.
internal val terminalEngineFactory: TerminalEngine.Factory
    get() = if (legacyTerminalEngine.value == true) LegacyEngine.FACTORY else VtFactory

// Remove the delegation and initialization fallback with the legacy terminal engine.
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
