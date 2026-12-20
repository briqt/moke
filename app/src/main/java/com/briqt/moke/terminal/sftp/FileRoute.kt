package com.briqt.moke.terminal.sftp

import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.TransferStamp
import com.briqt.moke.data.ConnectionBinding
import com.briqt.moke.data.Route
import com.briqt.moke.data.routeSpec
import kotlinx.coroutines.sync.withLock

/** The storage root, effective network (including a jump) and epoch come from one read. */
internal class FileRoute(val root: OperationId, val route: Route, val binding: ConnectionBinding?) {
    val epoch = binding?.networkEpoch ?: 0L
    val stamp = binding?.let { b -> b.route.network?.let { TransferStamp(root, it.id, b.networkEpoch.toULong()) } }
    val target = binding?.route?.let { EffectiveTarget(it.host.routeSpec(), it.jump?.routeSpec(), it.network?.routeSpec()) }
}

internal suspend fun MokeApplication.fileRoute(id: String): FileRoute = storeMutex.withLock {
    val root = kernelHost.storeBinding().second
    val saved = sessions.storedRouteOf(id)
    check(kernelHost.storeBinding().second == root)
    FileRoute(root, saved.route, (saved.route as? Route.Ok)?.let { connectionAccess.bind(it, saved.epoch) })
}
