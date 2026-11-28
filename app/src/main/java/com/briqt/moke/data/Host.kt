package com.briqt.moke.data

import org.json.JSONObject
import java.util.UUID

enum class AuthType { PASSWORD, KEY, TAILSCALE_SSH }

enum class HostProtocol { SSH, TELNET }

enum class TelnetCharset(val charsetName: String) {
    UTF_8("UTF-8"),
    GB18030("GB18030"),
}

enum class TelnetBackspace { DEL, CTRL_H }

/**
 * 会话持久化：连接这台主机时是否自动接入多路复用器。
 * [NONE] 使用普通登录壳；[TMUX] 选择或恢复已存在的会话，新建必须由用户明确发起。
 */
enum class SessionPersistence { NONE, TMUX }

/** 连接主机配置，由 HostStore 加密后持久化到 DataStore。 */
data class Host(
    val id: String = UUID.randomUUID().toString(),
    val label: String = "",
    val hostProtocol: HostProtocol = HostProtocol.SSH,
    val host: String = "",
    val port: Int = 22,
    val username: String = "",
    val authType: AuthType = AuthType.PASSWORD,
    val password: String = "",
    /** 独立密钥库条目 [KeyEntry.id]（空=未选，或旧记录尚未迁移）。 */
    val keyId: String = "",
    val privateKeyPem: String = "",
    val passphrase: String = "",
    /** 是否偏好 mosh。 */
    val useMosh: Boolean = false,
    /** 跳板机：引用另一台已存主机的 id（空=直连）。经其 direct-tcpip 转发到本机。 */
    val jumpHostId: String = "",
    /** 网络：引用一个 [NetworkEntry] 的 id（空=直连）。选了跳板机时不生效（第一跳用跳板机自己的网络）。 */
    val networkId: String = "",
    /**
     * 协议级启动命令（空=远端默认 login shell）。与 [loginCommand] 语义不同：
     * 这条由 SSH `exec` / `mosh-server -- …` 直接启动（Windows 主机指定 cmd/powershell/wsl 靠它），
     * 而 [loginCommand] 是 shell 起来之后往 PTY 里敲的一行。
     */
    val startupCommand: String = "",
    /** 连接成功后自动执行的命令（空=无）。 */
    val loginCommand: String = "",
    /** 分组（可选，空=未分组）。用于连接页可选分组展示。 */
    val group: String = "",
    /** 最近连接时间（epoch ms，0=从未），用于"最近使用"排序。 */
    val lastConnectedAt: Long = 0L,
    /** 会话持久化方式（默认 NONE=保持历史行为）。 */
    val persistence: SessionPersistence = SessionPersistence.NONE,
    /**
     * 上次在这台主机选择的 tmux 会话名（空=还没选过）。
     * [SessionPersistence.TMUX] 下仅在目标校验匹配时按名附加；旧记录或目标变化需重新选择。
     */
    val tmuxSessionName: String = "",
    /** 连接后自动转发的远端端口（用户原文，如 "5173, 8080"；解析见 `PortForwards.parsePorts`）。 */
    val forwardPorts: String = "",
    /** Route identity paired with [tmuxSessionName]; empty legacy stamps are never trusted implicitly. */
    val tmuxTargetStamp: String = "",
    /** Telnet 字符编码（默认 UTF-8，老交换机可选 GB18030）。 */
    val telnetCharset: TelnetCharset = TelnetCharset.UTF_8,
    /** Telnet 退格键发送字节（默认 DEL 0x7F，老交换机可选 Ctrl+H 0x08）。 */
    val telnetBackspace: TelnetBackspace = TelnetBackspace.DEL,
) {
    val isTelnet: Boolean get() = hostProtocol == HostProtocol.TELNET

    /**
     * 展示名：连接名优先，否则 `user@host`（Telnet 无保存用户名时直接取 `host`）。
     *
     * 三者全空只可能来自损坏/手工构造的数据，此时返回空串，
     * 由 UI 用本地化的「未命名」兜底——数据层不该硬编码某种语言的文案。
     */
    val displayName: String get() = label.ifBlank {
        when {
            isTelnet -> host
            host.isNotBlank() && username.isNotBlank() -> "$username@$host"
            host.isNotBlank() -> host
            else -> username
        }
    }

    /**
     * 本次连接实际要用的协议级启动命令（空=默认 login shell）。
     * 会话持久化=tmux 时这个位置由运行态附加意图占用，
     * 用户设的启动命令让位——否则要么覆盖掉 tmux、要么两条命令抢同一个 exec 通道。
     */
    val effectiveStartupCommand: String
        get() = if (isTelnet || persistence == SessionPersistence.TMUX) "" else startupCommand.trim()

    /**
     * 这台主机指纹的命名空间：直接经某个网络到达时是该网络（见 `KnownHosts.idOf`）；
     * 直连或经跳板机（目标由跳板机解析）时为 null，沿用 `host:port`。
     */
    val fingerprintNamespace: String?
        get() = if (isTelnet) null else networkId.takeIf { it.isNotBlank() && jumpHostId.isBlank() }

    /** 协议短名（连接列表徽标用）。 */
    val protocol: String get() = when {
        isTelnet -> "Telnet"
        useMosh -> "mosh"
        else -> "SSH"
    }

    /** 可复制到剪贴板的连接命令。 */
    val connectCommand: String get() = when {
        isTelnet -> "telnet $host" + (if (port != 23) " $port" else "")
        useMosh -> "mosh ${username}@${host}" + (if (port != 22) " --ssh=\"ssh -p $port\"" else "")
        else -> "ssh " + (if (port != 22) "-p $port " else "") + "${username}@${host}"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("label", label)
        put("hostProtocol", hostProtocol.name)
        put("host", host)
        put("port", port)
        put("username", username)
        put("authType", authType.name)
        put("password", password)
        put("keyId", keyId)
        put("privateKeyPem", privateKeyPem)
        put("passphrase", passphrase)
        put("useMosh", useMosh)
        put("jumpHostId", jumpHostId)
        put("networkId", networkId)
        put("startupCommand", startupCommand)
        put("loginCommand", loginCommand)
        put("group", group)
        put("lastConnectedAt", lastConnectedAt)
        put("persistence", persistence.name)
        put("tmuxSessionName", tmuxSessionName)
        put("tmuxTargetStamp", tmuxTargetStamp)
        put("forwardPorts", forwardPorts)
        put("telnetCharset", telnetCharset.name)
        put("telnetBackspace", telnetBackspace.name)
    }

    companion object {
        fun fromJson(o: JSONObject): Host {
            val proto = runCatching { HostProtocol.valueOf(o.optString("hostProtocol", "SSH")) }
                .getOrDefault(HostProtocol.SSH)
            val isTelnetProto = proto == HostProtocol.TELNET
            val defaultPort = if (isTelnetProto) 23 else 22
            return Host(
                id = o.optString("id", UUID.randomUUID().toString()),
                label = o.optString("label", ""),
                hostProtocol = proto,
                host = o.optString("host", ""),
                port = o.optInt("port", defaultPort),
                username = if (isTelnetProto) "" else o.optString("username", ""),
                authType = if (isTelnetProto) {
                    AuthType.PASSWORD
                } else {
                    runCatching { AuthType.valueOf(o.optString("authType", "PASSWORD")) }
                        .getOrDefault(AuthType.PASSWORD)
                },
                password = if (isTelnetProto) "" else o.optString("password", ""),
                keyId = if (isTelnetProto) "" else o.optString("keyId", ""),
                privateKeyPem = if (isTelnetProto) "" else o.optString("privateKeyPem", ""),
                passphrase = if (isTelnetProto) "" else o.optString("passphrase", ""),
                useMosh = if (isTelnetProto) false else o.optBoolean("useMosh", false),
                jumpHostId = o.optString("jumpHostId", ""),
                networkId = o.optString("networkId", ""),
                startupCommand = if (isTelnetProto) "" else o.optString("startupCommand", ""),
                loginCommand = o.optString("loginCommand", ""),
                group = o.optString("group", ""),
                lastConnectedAt = o.optLong("lastConnectedAt", 0L),
                persistence = if (isTelnetProto) {
                    SessionPersistence.NONE
                } else {
                    runCatching { SessionPersistence.valueOf(o.optString("persistence", "NONE")) }
                        .getOrDefault(SessionPersistence.NONE)
                },
                tmuxSessionName = if (isTelnetProto) "" else o.optString("tmuxSessionName", ""),
                tmuxTargetStamp = if (isTelnetProto) "" else o.optString("tmuxTargetStamp", ""),
                forwardPorts = if (isTelnetProto) "" else o.optString("forwardPorts", ""),
                telnetCharset = runCatching { TelnetCharset.valueOf(o.optString("telnetCharset", "UTF_8")) }
                    .getOrDefault(TelnetCharset.UTF_8),
                telnetBackspace = runCatching { TelnetBackspace.valueOf(o.optString("telnetBackspace", "DEL")) }
                    .getOrDefault(TelnetBackspace.DEL),
            )
        }
    }
}
