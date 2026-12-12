package com.briqt.moke.data

import com.briqt.moke.core.uniffi.RouteDecision
import com.briqt.moke.core.uniffi.RouteKey
import com.briqt.moke.core.uniffi.countKeyUsers
import com.briqt.moke.core.uniffi.countNetworkUsers
import com.briqt.moke.core.uniffi.danglingJumpRows
import com.briqt.moke.core.uniffi.resolveHostRoute
import com.briqt.moke.core.uniffi.routeUsesKeyStore

/**
 * 一台主机「怎么连过去」的唯一解析结果。终端连接、重连、复制会话、tmux 附加、文件页、传输、
 * 端口转发都必须走 [resolveRoute]，不再各自解析跳板机——此前被引用的跳板机删除后，有一处会
 * 静默改成直连。失效引用一律拒连（不悄悄直连或回退）。
 */
sealed interface Route {
    data class Ok(val host: HostSummary, val jump: HostSummary?, val network: NetworkSummary?) : Route
    data class InvalidNetwork(val network: NetworkSummary) : Route

    /** 引用的东西不存在了（被删除或未选择），不能连。[targetHostId] 非空时（如跳板机密钥缺失）直接指向需编辑的目标主机。 */
    data class Missing(val what: MissingKind, val targetHostId: String? = null) : Route

    /** 主机、密钥或网络列表解不开（Keystore 失效），不能当成「已删除」。 */
    data class Unreadable(val what: UnreadableKind) : Route

    /** 冷启动列表还没读完：等待，不能判失效。 */
    data object Loading : Route
}

enum class MissingKind { HOST, JUMP_HOST, NETWORK, JUMP_CHAIN, KEY, JUMP_KEY }
enum class UnreadableKind { HOSTS, NETWORKS, KEYS }

internal fun HostSummary.usesKeyStore(): Boolean = routeUsesKeyStore(routeAuth(), isTelnet)

fun resolveRouteSummaries(
    hostId: String,
    hosts: ListState<HostSummary>,
    networks: ListState<NetworkSummary>,
    keys: ListState<KeySummary> = ListState.Ready(emptyList()),
): Route {
    val profiles = hosts.readyItems()
    val connections = networks.readyItems()
    val credentials = keys.readyItems()
    val decision = resolveHostRoute(
        hostId, hosts.catalogState(), profiles.map(HostSummary::routeSpec),
        networks.catalogState(), connections.map(NetworkSummary::routeSpec),
        keys.catalogState(), credentials.map { RouteKey(it.id, it.available) },
    )
    return when (decision) {
        is RouteDecision.InvalidNetwork -> Route.InvalidNetwork(connections.first { it.id == decision.id })
        RouteDecision.Loading -> Route.Loading
        is RouteDecision.Unreadable -> Route.Unreadable(UnreadableKind.valueOf(decision.catalog.name))
        is RouteDecision.Missing -> Route.Missing(MissingKind.valueOf(decision.kind.name), decision.targetHostId)
        is RouteDecision.Ready -> {
            val target = decision.target
            val host = profiles.first { it.id == target.host.id }
            val jump = target.jump?.let { hop -> profiles.first { it.id == hop.id } }
            val network = target.network?.let { net -> connections.first { it.id == net.id } }
            Route.Ok(host, jump, network)
        }
    }
}

fun hostsUsingNetwork(networkId: String, hosts: ListState<HostSummary>, networks: ListState<NetworkSummary>): Int =
    countNetworkUsers(networkId, hosts.readyItems().map(HostSummary::routeSpec), networks.readyItems().map(NetworkSummary::routeSpec))

fun hostsUsingKey(keyId: String, hosts: ListState<HostSummary>): Int =
    countKeyUsers(keyId, hosts.readyItems().map(HostSummary::routeSpec))

fun clearDanglingJumps(hosts: List<Host>): List<Host>? {
    val rows = danglingJumpRows(hosts.map { it.summary().routeSpec() })
    if (rows.isEmpty()) return null
    return hosts.toMutableList().apply {
        for (row in rows) {
            val index = row.toInt()
            this[index] = this[index].copy(jumpHostId = "")
        }
    }
}
