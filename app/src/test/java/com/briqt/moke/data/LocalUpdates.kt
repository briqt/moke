package com.briqt.moke.data

import com.briqt.moke.data.kernel.HostRestore
import com.briqt.moke.data.kernel.RecordUpdates
import kotlinx.coroutines.flow.first

/** Isolated files owned by a single test, without the application reader. */
internal class LocalUpdates(
    private val hosts: HostStore,
    private val keys: KeyStore,
    private val networks: NetworkStore? = null,
    private val settings: SettingsStore? = null,
) : RecordUpdates {
    override suspend fun setLayout(order: List<String>?, collapsed: List<String>?, cleared: Boolean): Boolean {
        val files = checkNotNull(settings)
        if (order != null) files.setHostGroupOrder(order)
        if (collapsed != null) files.setHostCollapsedGroups(collapsed.toSet())
        if (cleared) files.setDanglingJumpsCleared()
        return true
    }
    override suspend fun mergeLayout(incoming: List<String>): Boolean {
        checkNotNull(settings).mergeHostGroupOrder(incoming)
        return true
    }
    override suspend fun restoreHosts(transform: HostRestore): Boolean {
        val routes = (checkNotNull(networks).state.first() as? ListState.Ready)?.items ?: return false
        val credentials = (keys.state.first() as? ListState.Ready)?.items ?: return false
        return hosts.updateAll { transform(it, routes, credentials) }
    }
    override suspend fun updateHosts(transform: (List<Host>) -> List<Host>?) = hosts.updateAll(transform)
    override suspend fun updateKeys(transform: (List<KeyEntry>) -> List<KeyEntry>?) = keys.update(transform)
    override suspend fun updateNetworks(transform: (List<NetworkEntry>) -> List<NetworkEntry>?) =
        checkNotNull(networks).update(transform)
}
