package com.briqt.moke.net

import com.briqt.moke.core.uniffi.NetworkLogin
import com.briqt.moke.core.uniffi.NetworkStatus
import com.briqt.moke.terminal.KernelHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The networks as the kernel shows them, for as long as the process lives. Pages and view models only read it, so
 * nothing is lost when they are rebuilt; a login belongs to the kernel and goes on without them.
 */
internal class NetworkStates(
    private val host: KernelHost,
    scope: CoroutineScope,
    foreground: StateFlow<Boolean>,
) {
    private val _networks = MutableStateFlow<Map<String, NetworkStatus>?>(null)

    /** By network ID. Null while the kernel is not bound, which says nothing about any network. */
    val networks: StateFlow<Map<String, NetworkStatus>?> = _networks.asStateFlow()

    private val pages = MutableStateFlow(0)

    /** A network page is open and the application is on screen. */
    val watching: StateFlow<Boolean> = combine(pages, foreground) { open, visible -> open > 0 && visible }
        .stateIn(scope, SharingStarted.Eagerly, false)

    init {
        scope.launch {
            host.networkBindings.collectLatest { binding ->
                _networks.value = null
                try {
                    if (binding != null) follow(binding)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    // The kernel may close under a call; the next binding is followed afresh.
                    if (host.networkBindings.value == binding) throw failure
                }
            }
        }
    }

    private suspend fun follow(binding: KernelHost.NetworkBinding): Unit = coroutineScope {
        val kernel = binding.kernel
        launch { watching.collect { kernel.networkWatch(it) } }
        var seen = 0uL
        while (true) {
            val next = kernel.networkChanges(seen)
            // A closing kernel answers with no networks.
            if (host.networkBindings.value != binding) break
            seen = next.version
            _networks.value = next.networks.associateBy { it.network }
        }
    }

    /** One call with true for each network page that opens, and one with false when it leaves. */
    fun watch(on: Boolean) = pages.update { (it + if (on) 1 else -1).coerceAtLeast(0) }

    private fun login(id: String): NetworkLogin? = networks.value?.get(id)?.login

    /**
     * The login page of [attempt], by default the current one. With [auto] the kernel gives each page out once, to
     * whoever asks first. The address goes to the browser and nowhere else.
     */
    suspend fun loginUrl(id: String, attempt: ULong? = login(id)?.attempt, auto: Boolean): String? {
        val kernel = host.networkBindings.value?.kernel ?: return null
        return kernel.networkLoginUrl(id, attempt ?: return null, auto)
    }

    /** Ends the login shown for [id], or dismisses its failure. */
    fun cancelLogin(id: String) {
        val attempt = login(id)?.attempt ?: return
        host.networkBindings.value?.kernel?.networkLoginCancel(id, attempt)
    }
}
