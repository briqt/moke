package com.briqt.moke.data

import com.briqt.moke.data.kernel.RecordUpdates

/** Isolated files owned by a single test, without the application reader. */
internal class LocalUpdates(
    private val hosts: HostStore,
    private val keys: KeyStore,
    private val networks: NetworkStore? = null,
) : RecordUpdates {
    override suspend fun updateHosts(transform: (List<Host>) -> List<Host>?) = hosts.updateAll(transform)
    override suspend fun updateKeys(transform: (List<KeyEntry>) -> List<KeyEntry>?) = keys.update(transform)
    override suspend fun updateNetworks(transform: (List<NetworkEntry>) -> List<NetworkEntry>?) =
        checkNotNull(networks).update(transform)
}
