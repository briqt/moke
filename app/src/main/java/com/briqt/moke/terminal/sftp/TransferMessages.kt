package com.briqt.moke.terminal.sftp

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.TransferEffect
import com.briqt.moke.core.uniffi.TransferResult
import com.briqt.moke.data.Route
import com.briqt.moke.localized
import com.briqt.moke.net.connectFailureText
import com.briqt.moke.net.refusalText

internal interface TransferStrings {
    fun interrupted(): String
    fun hostGone(): String
    fun routeRefusal(route: Route): String
    fun destinationUnverified(): String
    fun downloadDestinationChanged(): String
    fun downloadDestinationUnverified(): String
    fun destinationChanged(): String
    fun otherServer(): String
    fun otherFolder(): String
    fun remoteChanged(): String
    fun remoteMissing(): String
    fun localUnwritable(): String
    fun overwriteRequired(): String
    fun localUnreadable(): String
    fun localSeekFailed(): String
    fun createFailed(): String
    fun transferFailure(result: TransferResult): String = overwriteRequired()
    fun describeFailure(t: Throwable, notice: String?): String
}

internal class TransferMessages(private val context: Context) : TransferStrings {
    override fun interrupted(): String = context.localized(R.string.transfer_interrupted)
    override fun hostGone(): String = context.localized(R.string.transfer_host_gone)
    override fun routeRefusal(route: Route): String = route.refusalText(context).orEmpty()
    override fun destinationUnverified(): String = context.localized(R.string.transfer_destination_unverified)
    override fun downloadDestinationChanged(): String = context.localized(R.string.transfer_download_destination_changed)
    override fun downloadDestinationUnverified(): String = context.localized(R.string.transfer_download_destination_unverified)
    override fun destinationChanged(): String = context.localized(R.string.transfer_destination_changed)
    override fun otherServer(): String = context.localized(R.string.transfer_other_server)
    override fun otherFolder(): String = context.localized(R.string.transfer_other_folder)
    override fun remoteChanged(): String = context.localized(R.string.transfer_source_changed)
    override fun remoteMissing(): String = context.localized(R.string.transfer_remote_missing)
    override fun localUnwritable(): String = context.localized(R.string.transfer_local_unwritable)
    override fun overwriteRequired(): String = context.localized(R.string.transfer_overwrite_required)
    override fun localUnreadable(): String = context.localized(R.string.transfer_local_unreadable)
    override fun localSeekFailed(): String = context.localized(R.string.transfer_local_seek_failed)
    override fun createFailed(): String = context.localized(R.string.transfer_create_failed)
    override fun transferFailure(result: TransferResult): String = when (result) {
        is TransferResult.LengthMismatch -> context.localized(
            if (result.actual > result.expected) R.string.transfer_length_grew else R.string.transfer_length_mismatch,
            result.expected, result.actual,
        )
        TransferResult.NeedsConfirmation -> context.localized(R.string.transfer_check_failed)
        TransferResult.Changed -> remoteChanged()
        is TransferResult.Failed -> context.localized(when (result.effect) {
            TransferEffect.UNKNOWN -> R.string.transfer_unknown
            TransferEffect.POSSIBLY_PARTIAL -> R.string.transfer_partial
            TransferEffect.UNTOUCHED -> R.string.transfer_unverified
        })
        else -> context.localized(R.string.transfer_unverified)
    }
    override fun describeFailure(t: Throwable, notice: String?): String {
        val base = t.connectFailureText(context).takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        return if (notice.isNullOrBlank()) base else "$notice\n$base"
    }
}
