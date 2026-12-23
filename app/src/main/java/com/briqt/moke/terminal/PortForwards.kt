package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.parseForwardPorts
import com.briqt.moke.core.uniffi.forwardEndpoint
import kotlinx.coroutines.flow.StateFlow

/** Where one session's forwards are served. */
internal interface ForwardBackend {
    val entries: StateFlow<List<PortForwards.Entry>>
    suspend fun start(target: PortForwards.Target, localPort: Int?): Int?
    suspend fun stop(target: PortForwards.Target)
    suspend fun stopAll()
}

/**
 * 一个会话上的本地端口转发（-L）：手机 `127.0.0.1:localPort` → 远端 `remoteHost:remotePort`。
 *
 * 只监听回环地址，不暴露给局域网。连接断了（网络切换、mosh 控制连接被掐）转发随之失效，
 * 条目保留为 [State.FAILED]，由用户在面板里重试或停止。
 */
class PortForwards internal constructor(private val backend: ForwardBackend) {
    /** [OTHER_SERVER]：现在应答的不是会话所在的服务器，没有在上面做任何事。 */
    enum class State { ACTIVE, FAILED, OTHER_SERVER }

    /** [parsePorts] 的结果：合法端口（去重保序）与无法识别的原文片段。 */
    data class Parsed(val ports: List<Int>, val invalid: List<String>)

    data class Target(val port: Int, val host: String = DEFAULT_REMOTE_HOST) {
        val address: String get() = if (':' in host) "[$host]:$port" else "$host:$port"
    }

    /** [gen] tells apart successive forwards of one target. */
    data class Entry(val target: Target, val localPort: Int, val state: State, val gen: Long = 0) {
        /** 在手机上访问这条转发的地址。 */
        val localUrl: String get() = "http://127.0.0.1:$localPort/"
    }

    val entries: StateFlow<List<Entry>> get() = backend.entries

    /** Whether the latest attempt to forward [target] met another server than the session's. */
    fun elsewhere(target: Target): Boolean =
        entries.value.any { it.target == target && it.state == State.OTHER_SERVER }

    suspend fun start(remotePort: Int): Int? = start(Target(remotePort))

    /**
     * 转发远端 [target]。只复用远端地址与端口都相同的活动转发。
     * [localPort] 为空或被占用时由系统分配。返回实际的本地端口；失败返回 null。
     */
    suspend fun start(target: Target, localPort: Int? = null): Int? = backend.start(target, localPort)

    /** 停止并移除一条转发（含失败条目）。 */
    suspend fun stop(target: Target) = backend.stop(target)

    /** 会话关闭时收尾。 */
    suspend fun stopAll() = backend.stopAll()

    companion object {
        /**
         * 远端目标默认用 `localhost`，交给远端 sshd 解析：dev server 常只监听 `::1`（Node 17+ 上
         * `localhost` 先解析成 IPv6），写死 `127.0.0.1` 会连不上。
         */
        const val DEFAULT_REMOTE_HOST = "localhost"

        /**
         * 解析"连接后自动转发的端口"：逗号 / 空白分隔，去重保序。非法项（非数字、越界）放进 invalid，
         * 由编辑页提示，不静默丢弃。
         */
        fun parsePorts(text: String): Parsed = parseForwardPorts(text).let { Parsed(it.ports, it.invalid) }

        /** 解析远端回环链接，保留显式地址；通配监听地址仍按默认回环目标打开。 */
        fun targetOf(url: String): Target? =
            forwardEndpoint(url)?.let { Target(it.port.toInt(), it.host) }

        /**
         * 把远端的本机链接改写成手机上转发后的地址：只换主机与端口，保留协议、路径、查询与锚点。
         * 例：`http://localhost:5173/app?x=1` + 本地 41234 → `http://127.0.0.1:41234/app?x=1`。
         */
        fun rewriteToLocal(url: String, localPort: Int): String {
            val scheme = url.substringBefore("://")
            val rest = url.substringAfter("://")
            val cut = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            val tail = if (cut < 0) "" else rest.substring(cut)
            return "$scheme://127.0.0.1:$localPort$tail"
        }
    }
}
