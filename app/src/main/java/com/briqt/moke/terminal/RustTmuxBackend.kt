package com.briqt.moke.terminal

import android.content.Context
import android.util.Log
import com.briqt.moke.core.uniffi.TmuxAction
import com.briqt.moke.core.uniffi.TmuxEffect
import com.briqt.moke.core.uniffi.TmuxInput
import com.briqt.moke.core.uniffi.TmuxMutation
import com.briqt.moke.core.uniffi.TmuxOutcome
import com.briqt.moke.core.uniffi.TmuxRoute
import com.briqt.moke.core.uniffi.TmuxScope as CoreScope
import com.briqt.moke.core.uniffi.TmuxStep
import com.briqt.moke.core.uniffi.tmuxReadCommand
import com.briqt.moke.core.uniffi.tmuxWriteCommand
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.Route
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.data.TmuxTargetStamp
import com.briqt.moke.data.resolveRouteSummaries
import com.briqt.moke.data.summaries
import com.briqt.moke.net.refusalText
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal interface TerminalObserver {
    suspend fun observe(step: TmuxStep, plan: com.briqt.moke.core.uniffi.TmuxReadPlan): String?
}

internal class RustTmuxBackend(
    sessions: SessionManager,
    context: Context,
    hosts: HostStore,
    networks: NetworkStore,
    keys: KeyStore,
    settings: SettingsStore,
    storeMutex: Mutex,
) : TmuxBackend(sessions, context, hosts, networks, keys, settings, storeMutex) {
    override val serial = TmuxSerial(scope, ::publish, ::execute)

    private fun publish(effect: TmuxEffect) {
        when (effect) {
            is TmuxEffect.PanePublished -> links[effect.scope]?.session?.notePaneSample(effect.sample?.sample())
            is TmuxEffect.Published -> links[effect.state.scope]?.publish(effect.state)
            else -> error("Unexpected publication")
        }
    }

    private suspend fun execute(effect: TmuxEffect, source: CoreScope?) {
        try {
            when (effect) {
                is TmuxEffect.Observe -> bridge(effect.step, false, false, effect.plan) { tmuxReadCommand(effect.plan) }
                is TmuxEffect.Operate -> bridge(effect.step, true, effect.plan.mutation is TmuxMutation.Create) {
                    tmuxWriteCommand(effect.plan)
                }
                is TmuxEffect.Reuse -> storeMutex.withLock { claimRoute(effect.step, effect.source) }
                is TmuxEffect.OpenTemp -> open(effect, effect.step)
                is TmuxEffect.OpenSession -> open(effect, effect.step)
                is TmuxEffect.DisposeTemp -> dispose(effect.scope)
                is TmuxEffect.CloseSession -> dispose(effect.scope)
                is TmuxEffect.RememberPrepare -> {
                    val failure = memory.remember(effect.evidence, links[effect.evidence.step.scope]?.session?.host, serial::commitRemember)
                    serial.send(TmuxInput.Remembered(effect.evidence.step, failure))
                }
                else -> error("Unexpected terminal work")
            }
        } catch (failure: Exception) {
            // A plan that could not be rendered still needs to release its slot.
            val step = effect.stepOrNull()
            if (step != null && source != null) serial.send(TmuxInput.Cancelled(source, step.opId, false))
            Log.w("Tmux", "Terminal work failed: " + failure.javaClass.simpleName)
        }
    }

    /** Every Reuse and Open must receive a Claim, even with a missing route.
     * A rejected claim releases the pending step under the same store mutex. */
    private suspend fun claimRoute(step: TmuxStep, source: CoreScope): Route.Ok? {
        val link = links[source]?.takeUnless { it.session.isClosedByUser }
        val route = try {
            link?.let { sessions.storedRouteOf(it.session.host.id) }
        } catch (_: Exception) {
            null
        }
        val current = (route as? Route.Ok)?.checkedRoute()
        if (link != null && (current?.stamp != source.targetStamp || current.epoch != source.networkEpoch)) {
            link.refusal = route?.refusalText(context)
            serial.send(TmuxInput.RouteChanged(source, current?.stamp, current?.epoch ?: 0L))
        }
        val accepted = serial.send(TmuxInput.Claim(step, current)).accepted
        return (route as? Route.Ok).takeIf { accepted }
    }

    private suspend fun bridge(step: TmuxStep, write: Boolean, create: Boolean, plan: com.briqt.moke.core.uniffi.TmuxReadPlan? = null, render: () -> String?) =
        withContext(Dispatchers.IO) {
            val ts = links[step.scope]?.session ?: return@withContext
            val observer = ts.transport as? TerminalObserver
            val command = if (plan != null && observer != null) null else requireNotNull(tmuxNative(render))
            val accepted = if (create) storeMutex.withLock { claimRoute(step, step.scope) != null }
                else serial.send(TmuxInput.Claim(step, null)).accepted
            if (!accepted) return@withContext
            var output: String? = null
            try {
                output = when {
                    command == null -> checkNotNull(observer).observe(step, checkNotNull(plan))
                    write -> (ts.transport as? TmuxConnection)?.execTmuxOperation(command)
                    else -> ts.transport.exec(command)
                }
            } catch (_: Exception) {
                // A partial reply or a lost connection cannot prove success.
            } finally {
                withContext(NonCancellable) {
                    serial.prepare(step, output)?.let { serial.apply(it) }
                }
            }
        }

    private suspend fun dispose(key: CoreScope) = withContext(Dispatchers.Main.immediate) {
        val link = links.remove(key) ?: return@withContext
        link.tracker?.cancel()
        sessions.dispose(link.session)
    }

    private suspend fun open(effect: TmuxEffect, step: TmuxStep) = withContext(Dispatchers.Main.immediate) {
        storeMutex.withLock {
            val route = claimRoute(step, step.scope) ?: return@withLock
            if (effect is TmuxEffect.OpenTemp) {
                openTemporary(effect, route)
            } else if (effect is TmuxEffect.OpenSession) {
                var destination: TermSession? = null
                try {
                    destination = sessions.open(
                        host = route.host, jumpHost = route.jump, network = route.network,
                        tmuxIntent = TmuxIntent.Open(effect.target.ref(), effect.takeOver),
                        rememberEpoch = effect.ticket.toLong(), sshInsteadOfMosh = effect.sshFallback,
                    )
                } finally {
                    // A late rejected Opened leaves the new session available in the background.
                    serial.send(TmuxInput.Opened(step, destination?.id))
                }
            }
        }
    }

    private suspend fun openTemporary(effect: TmuxEffect.OpenTemp, route: Route.Ok) {
        var temporary: TermSession? = null
        var transferred = false
        try {
            temporary = sessions.open(
                host = route.host.copy(persistence = SessionPersistence.NONE, forwardPorts = ""),
                jumpHost = route.jump, network = route.network, observeTmux = true,
                sshInsteadOfMosh = effect.sshFallback, ephemeral = true, suppressLogin = true,
                startupCommand = "sh -c 'while IFS= read -r moke_unused; do :; done'",
                temporaryObserver = true,
            )
        } finally {
            val link = temporary?.tmux
            if (link != null) links[link.key] = link
            try {
                transferred = serial.send(TmuxInput.TempOpened(effect.step, link?.registration())).accepted
            } finally {
                if (!transferred && link != null) dispose(link.key)
            }
        }
        if (transferred && !temporary.isClosedByUser) temporary.session.updateSize(effect.columns.toInt(), effect.rows.toInt(), 0, 0)
    }
}
