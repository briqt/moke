package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.TmuxInput
import com.briqt.moke.core.uniffi.TmuxRemember
import com.briqt.moke.core.uniffi.TmuxRememberCheck
import com.briqt.moke.core.uniffi.TmuxRememberFailure
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.ListState
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.Route
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.data.TmuxTargetStamp
import com.briqt.moke.data.resolveRouteSummaries
import com.briqt.moke.data.summaries
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Use the host and jump records from the edit itself, including for a rename. */
internal class TmuxMemory(
    private val serial: TmuxSerial,
    private val hosts: HostStore,
    private val networks: NetworkStore,
    private val keys: KeyStore,
    private val storeMutex: Mutex,
    private val networkEpoch: (String?) -> Long,
) {
    suspend fun remember(evidence: TmuxRemember, host: HostSummary?) {
        var failure: TmuxRememberFailure? = null
        try {
            if (host == null || host.id != evidence.hostId) return
            val result = storeMutex.withLock {
                val networkState = networks.summaries.first()
                val keyState = keys.summaries.first()
                hosts.rememberTmux(host, evidence.target.name, evidence.step.scope.targetStamp) { current, records ->
                    val route = resolveRouteSummaries(current.id, ListState.Ready(records), networkState, keyState)
                        as? Route.Ok ?: return@rememberTmux false
                    serial.commitRemember(TmuxRememberCheck(
                        evidence.step, current.id, TmuxTargetStamp.of(current, route.jump, route.network),
                        networkEpoch(route.network?.id), current.persistence == SessionPersistence.TMUX,
                        current.tmuxTargetStamp, current.tmuxSessionName,
                    ))
                }
            }
            failure = when ((result as? StoreResult.Failed)?.reason) {
                null, StoreFailure.CONFLICT, StoreFailure.MISSING -> null
                StoreFailure.UNREADABLE -> TmuxRememberFailure.UNREADABLE
                StoreFailure.ENCRYPTION -> TmuxRememberFailure.ENCRYPTION
                StoreFailure.INVALID -> TmuxRememberFailure.INVALID
                else -> TmuxRememberFailure.IO
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failure = TmuxRememberFailure.IO
        } finally {
            withContext(NonCancellable) {
                serial.send(TmuxInput.Remembered(evidence.step, failure))
            }
        }
    }
}
