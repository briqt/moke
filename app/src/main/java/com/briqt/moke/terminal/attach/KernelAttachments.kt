package com.briqt.moke.terminal.attach

import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.AttachResult
import com.briqt.moke.core.uniffi.AttachSource
import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.FileException
import com.briqt.moke.core.uniffi.LocalRefusal
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.TerminalContext
import com.briqt.moke.core.uniffi.openAttachment
import com.briqt.moke.data.Route
import com.briqt.moke.data.routeSpec
import com.briqt.moke.localized
import com.briqt.moke.terminal.HostAttempt
import com.briqt.moke.terminal.sshFailure
import com.briqt.moke.terminal.sftp.fileFailure
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class AttachmentProblem(val text: Int, val directory: String? = null) : Exception()

internal class AttachmentBarrier(val gate: Deferred<Boolean>, val current: () -> Boolean)

/**
 * A fresh owner and a separate connection for each batch. The application owns cleanup. The files go to the server the
 * terminal [session] is with, once it is ready, and to no other one that is at the address by now.
 */
internal suspend fun uploadAttachments(
    app: MokeApplication,
    route: Route.Ok,
    epoch: Long,
    session: OperationId,
    sources: List<AttachSource>,
    insert: TerminalContext? = null,
    barrier: ((withdraw: () -> Unit) -> AttachmentBarrier?)? = null,
    storageRoot: OperationId? = null,
    progress: (Long) -> Unit,
): AttachResult.Uploaded {
    val host = app.kernelHost
    val access = app.connectionAccess
    val binding = access.bind(route, epoch)
    val owner = HostAttempt(app, access, binding) {}
    val target = EffectiveTarget(route.host.routeSpec(), route.jump?.routeSpec(), route.network?.routeSpec())
    var root: OperationId? = null
    try {
        currentCoroutineContext().ensureActive()
        val batch = withContext(NonCancellable) {
            host.submitOwned(owner) { kernel, id ->
                if (barrier != null) owner.attachmentBarrier = {
                    barrier { host.scope.launch { kernel.filesCancel(id) } }
                }
                val storage = if (route.network == null) host.storeRoot else checkNotNull(storageRoot)
                openAttachment(id, session, insert, target, epoch.toULong(), storage).also { root = id }
            }
        }
        return batch.use {
            currentCoroutineContext().ensureActive()
            app.attachmentSources.register(checkNotNull(root).serial, sources.mapTo(mutableSetOf()) { it.uri })
            coroutineScope {
                val reporting = launch {
                    var count = 0uL
                    while (true) {
                        count = batch.progressAfter(count) ?: break
                        progress(count.toLong())
                    }
                }
                try {
                    when (val result = batch.upload(sources)) {
                        is AttachResult.Uploaded -> result
                        is AttachResult.Unsafe -> throw AttachmentProblem(R.string.attach_unsafe_dir, result.directory)
                        AttachResult.MissingUser -> throw AttachmentProblem(R.string.attach_missing_user)
                        AttachResult.NoName -> throw AttachmentProblem(R.string.attach_no_name)
                    }
                } finally {
                    reporting.cancel()
                }
            }
        }
    } catch (failure: FileException) {
        when (failure) {
            is FileException.Busy -> throw AttachmentProblem(R.string.attach_busy)
            is FileException.OtherServer -> throw AttachmentProblem(R.string.attach_other_server)
            is FileException.Gone -> throw AttachmentProblem(R.string.attach_session_gone)
            is FileException.Local -> when (failure.kind) {
                LocalRefusal.BUSY -> throw AttachmentProblem(R.string.attach_busy)
                LocalRefusal.DENIED, LocalRefusal.UNREADABLE, LocalRefusal.MISSING ->
                    throw AttachmentProblem(R.string.attach_unreadable)
                else -> Unit
            }
            else -> Unit
        }
        val recorded = (failure as? FileException.Connect)?.dial?.let(owner::dialRecord)
        throw fileFailure(failure, recorded, app.localized(R.string.attach_unreadable)) {
            app.sshFailure(it, binding.route.network)
        }
    } finally {
        owner.cancel()
        root?.let { id ->
            app.attachmentSources.forget(id.serial)
            // Cleanup cannot turn a committed insertion into a retryable upload failure.
            withContext(NonCancellable) {
                try {
                    host.closeOwned(id, owner)
                } catch (_: Exception) {
                    android.util.Log.w("moke-terminal", "Attachment cleanup did not finish")
                }
            }
        }
    }
}
