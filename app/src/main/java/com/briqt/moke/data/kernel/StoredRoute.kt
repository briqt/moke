package com.briqt.moke.data.kernel

import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.core.uniffi.ReadState
import com.briqt.moke.core.uniffi.StoreView
import com.briqt.moke.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Only summaries leave the snapshot. The epoch and lineage describe that same read. */
internal class StoredRoute(val route: Route, val epoch: Long, val lineage: ULong)

internal fun <T> StoreView.catalog(name: Block, decode: (JSONObject) -> T): ListState<T> {
    val block = blocks.single { it.name == name }
    return when (block.state) {
        ReadState.MISSING -> ListState.Ready(emptyList())
        ReadState.VALUES -> block.records(decode)?.let { ListState.Ready(it) } ?: ListState.Unreadable
        ReadState.UNREADABLE, ReadState.FAILED -> ListState.Unreadable
        ReadState.PENDING -> ListState.Loading
    }
}

internal suspend fun KernelStores.routeOf(hostId: String, wait: Boolean): StoredRoute =
    withContext(Dispatchers.Default) {
        val snapshot = view(Block.HOSTS, Block.NETWORKS, Block.KEYS, wait = wait)
        if (snapshot == null || snapshot.blocks.any { it.state == ReadState.PENDING }) {
            return@withContext StoredRoute(Route.Loading, 0, 0u)
        }
        snapshot.routeOf(hostId)
    }

internal fun StoreView.routeOf(hostId: String): StoredRoute {
    val route = resolveRouteSummaries(
        hostId,
        catalog(Block.HOSTS) { Host.fromJson(it).summary() },
        catalog(Block.NETWORKS) { NetworkEntry.fromJson(it).summary() },
        catalog(Block.KEYS) { KeyEntry.fromJson(it).summary() },
    )
    return StoredRoute(route, epochs[(route as? Route.Ok)?.network?.id]?.toLong() ?: 0L, lineage)
}
