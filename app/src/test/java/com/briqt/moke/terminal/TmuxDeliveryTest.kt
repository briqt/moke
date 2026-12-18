package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.SessionTmuxPresence
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class TmuxDeliveryTest {
    @Test fun lateReadCannotPublishAcrossEof() = runBlocking {
        withTimeout(5_000) {
            TmuxUiFixture(TmuxScope("target", "connection")).use { terminal ->
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val read = async(Dispatchers.Default) {
                    terminal.refresh {
                        entered.complete(Unit)
                        release.await()
                        attachedFrame(it)
                    }
                }
                entered.await()
                terminal.end()
                release.complete(Unit)
                read.await()
                assertTrue(terminal.state.presence is SessionTmuxPresence.Ended)
                assertFalse(terminal.state.snapshot?.verified == true)
            }
        }
    }
}
