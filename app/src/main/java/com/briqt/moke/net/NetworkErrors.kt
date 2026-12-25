package com.briqt.moke.net

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.data.MissingKind
import com.briqt.moke.data.Route
import com.briqt.moke.data.UnreadableKind
import com.briqt.moke.localized
import com.briqt.moke.terminal.sftp.SftpStatus
import com.briqt.moke.terminal.sftp.SftpStatusException

/** 把 netbridge 的错误码说成人话（网络名带进句子，便于分辨是哪个网络）。 */
fun NetworkException.describe(context: Context): String {
    val name = network.name.ifBlank { network.proxyHost }
    val id = when (code) {
        "NEEDS_LOGIN" -> R.string.net_err_needs_login
        "LOGIN_EXPIRED" -> R.string.net_err_login_expired
        "NEEDS_MACHINE_AUTH" -> R.string.net_err_needs_machine_auth
        "REGISTRATION_REFUSED" -> R.string.net_err_registration_refused
        "NOT_READY" -> R.string.net_err_not_ready
        "NOT_IN_TAILNET" -> R.string.net_err_not_in_tailnet
        "NAME_NOT_FOUND" -> R.string.net_err_name_not_found
        "PEER_CAP_MISMATCH" -> R.string.net_err_peer_cap_mismatch
        "TARGET_UNREACHABLE" -> return context.localized(R.string.net_err_target_unreachable)
        "TARGET_REFUSED" -> return context.localized(R.string.net_err_target_refused)
        "TIMEOUT" -> return context.localized(R.string.net_err_timeout)
        "PROXY_UNREACHABLE" -> R.string.net_err_proxy_unreachable
        "PROXY_AUTH" -> R.string.net_err_proxy_auth
        "PROXY_REFUSED" -> R.string.net_err_proxy_refused
        "PROXY_TLS" -> R.string.net_err_proxy_tls
        "PROXY_NO_UDP" -> R.string.net_err_proxy_no_udp
        "ROUTE_CHANGED" -> return context.localized(R.string.route_changed)
        "BUSY" -> R.string.net_err_busy
        "LIMIT" -> return context.localized(R.string.net_err_limit)
        "CONTROL_CHANGED" -> R.string.net_err_control_changed
        else -> return context.localized(R.string.net_err_internal, code)
    }
    return context.localized(id, name)
}

/** What to tell the user about a failure. The words of the system or a class name never stand in for a missing text. */
fun Throwable.connectFailureText(context: Context): String {
    routeUnavailable()?.let { return it.refusal?.refusalText(context) ?: context.localized(R.string.route_changed) }
    networkException()?.let { return it.describe(context) }
    if (outOfSpace()) return context.localized(R.string.store_failure_io)
    if (localFile()) return context.localized(R.string.error_local_file)
    if (this is SftpStatusException) return message ?: context.localized(SftpStatus.text(statusCode))
    return message?.takeIf { it.isNotBlank() } ?: context.localized(R.string.error_unexpected)
}

/** 不能连的路由为什么不能连。 */
fun Route.refusalText(context: Context): String? = when (this) {
    is Route.InvalidNetwork -> context.localized(R.string.control_url_invalid)
    is Route.Ok -> null
    Route.Loading -> context.localized(R.string.route_loading)
    is Route.Unreadable -> context.localized(when (what) {
        UnreadableKind.HOSTS -> R.string.hosts_unreadable_title
        UnreadableKind.NETWORKS -> R.string.route_unreadable_networks
        UnreadableKind.KEYS -> R.string.route_unreadable_keys
    })
    is Route.Missing -> context.localized(when (what) {
        MissingKind.HOST -> R.string.route_missing_host
        MissingKind.JUMP_HOST -> R.string.route_missing_jump
        MissingKind.NETWORK -> R.string.route_missing_network
        MissingKind.JUMP_CHAIN -> R.string.route_jump_chain
        MissingKind.KEY -> R.string.route_missing_key
        MissingKind.JUMP_KEY -> R.string.route_missing_jump_key
        MissingKind.KEY_UNSET -> R.string.route_unset_key
        MissingKind.JUMP_KEY_UNSET -> R.string.route_unset_jump_key
    })
}
