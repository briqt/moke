package com.briqt.moke.terminal.sftp

import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.MissingKind
import com.briqt.moke.data.Route
import com.briqt.moke.net.connectCheck
import com.briqt.moke.net.failure
import com.briqt.moke.terminal.FileRequests
import com.briqt.moke.terminal.HostAttempt
import com.briqt.moke.terminal.KernelOwner
import com.briqt.moke.terminal.sshFailure

internal class TransferOwner(val host: TransferHost) : KernelOwner()

/** Only attempt roots dial. Their request's release retires the exact host owner offered. */
internal class TransferHost(
    private val app: MokeApplication,
    private val documents: TransferDocuments,
    private val strings: TransferStrings,
    private val adapter: FileRequests?,
) {
    /** [live] tells whether the kernel still wants the request done. It waits for a deletion's answer either way. */
    suspend fun answer(call: TransferCall, live: () -> Boolean, hand: (AutoCloseable) -> Unit): HostAnswer = when (call) {
        is TransferCall.Localize -> HostAnswer.Localized(call.problems.map { it.message(strings) })
        is TransferCall.Measure -> documents.measure(call.uri)
        is TransferCall.Discard -> documents.discard(call.uri, call.length, call.modified, live)
        is TransferCall.Attempt -> offer(call, hand)
        else -> HostAnswer.Failed
    }

    private suspend fun offer(call: TransferCall.Attempt, hand: (AutoCloseable) -> Unit): HostAnswer {
        val saved = app.fileRoute(call.host)
        val binding = saved.binding ?: return HostAnswer.Failure(
            if (saved.route == Route.Missing(MissingKind.HOST)) strings.hostGone() else strings.routeRefusal(saved.route), null,
        )
        app.connectCheck(call.host, binding.route).failure(call.host)?.let {
            return HostAnswer.Failure(strings.describeFailure(it, null), null)
        }
        val host = app.kernelHost
        val owner = HostAttempt(app, app.connectionAccess, binding) {}
        return host.submitOwned(owner) { _, root ->
            val files = TransferFiles(app, call, root, documents, adapter)
            owner.transferFiles = files
            owner.transferHost = this
            hand(AutoCloseable {
                files.forget()
                host.forget(root)
            })
            HostAnswer.Attempt(root.serial, checkNotNull(saved.target), binding.networkEpoch.toULong(), saved.root)
        }
    }

    suspend fun answer(call: TransferCall, owner: HostAttempt): HostAnswer = when (call) {
        is TransferCall.Destination -> {
            val saved = app.fileRoute(call.host)
            if (saved.target == null || saved.binding == null) HostAnswer.Failed
            else HostAnswer.Destination(saved.target, saved.binding.networkEpoch.toULong(), saved.root)
        }
        is TransferCall.Explain -> {
            try {
                transferIssue(call.root)
                HostAnswer.Failed
            } catch (failure: FileException) {
                val recorded = (failure as? FileException.Connect)?.dial?.let(owner::dialRecord)
                val local = if (owner.transferFiles?.upload == true) strings.localUnreadable() else strings.localUnwritable()
                val error = fileFailure(failure, recorded, local) {
                    app.sshFailure(it, owner.binding.route.network)
                }
                HostAnswer.Explained(strings.describeFailure(error, call.notice))
            }
        }
        TransferCall.DrainPipes, TransferCall.Drain -> {
            checkNotNull(owner.transferFiles).drain(pipesOnly = call == TransferCall.DrainPipes)
            HostAnswer.Done
        }
        else -> HostAnswer.Failed
    }
}
