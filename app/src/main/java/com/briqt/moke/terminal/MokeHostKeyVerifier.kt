package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.HostKeyDecision
import com.briqt.moke.core.uniffi.SshHostKeyInfo
import com.briqt.moke.core.uniffi.SshHostKeyVerdict
import com.briqt.moke.core.uniffi.hostKeyDecision
import com.briqt.moke.localized

/**
 * TOFU（Trust On First Use）主机密钥校验：
 *  - 首次连接：把指纹摆给用户确认（见 [HostKeyPrompt]），点信任才记录并放行；
 *    设置里打开「首连自动信任」则静默记录（旧行为）。
 *  - 之后连接：指纹一致放行；不一致拒绝并提示可能的中间人攻击。
 *
 * TOFU 的全部安全性都押在"第一次连的是真主机"上：那一刻若被中间人截住，假指纹一入库，
 * 后面每次校验都只会稳稳确认那把假密钥——所以默认要问一次。
 */
internal class MokeHostKeyVerifier(
    private val known: KnownHosts,
    private val context: Context,
    private val onMessage: (String) -> Unit,
    /** 经网络到达时的指纹命名空间（网络 id）；null = 直连，沿用旧键。 */
    private val namespace: String? = null,
    private val read: () -> Map<String, String>?,
    private val commit: (String, String?) -> KnownHosts.Commit,
) {
    fun verifyFingerprint(
        hostname: String,
        port: Int,
        key: SshHostKeyInfo,
        owner: TailscaleSshAuth.Owner? = null,
        mayCommit: () -> Boolean = { true },
    ): SshHostKeyVerdict {
        val id = KnownHosts.idOf(hostname, port, namespace)
        val address = KnownHosts.idOf(hostname, port)
        val fp = key.sha256
        // A timed-out or cancelled handshake can still be waiting for the locks here; never write for it.
        val live = { owner?.isCancelled != true && mayCommit() }
        // A conflicting commit or a superseded prompt means another connection got there first: decide once more.
        for (attempt in 0..1) {
            val records = read() ?: return SshHostKeyVerdict.REJECT
            if (!live()) return SshHostKeyVerdict.REJECT
            val stored = records[id]
            when (val decision = hostKeyDecision(stored, fp, key.legacySpkiSha256)) {
                HostKeyDecision.Trust -> return SshHostKeyVerdict.TRUST
                HostKeyDecision.MigrateLegacy -> {
                    when (commit(id, stored)) {
                        KnownHosts.Commit.Cancelled, KnownHosts.Commit.Unavailable -> return SshHostKeyVerdict.REJECT
                        is KnownHosts.Commit.Conflict -> Unit
                        KnownHosts.Commit.Written, KnownHosts.Commit.AlreadyDone,
                        KnownHosts.Commit.NotSaved -> return SshHostKeyVerdict.TRUST
                    }
                }
                is HostKeyDecision.Changed -> return changed(id, decision.saved, fp)
                HostKeyDecision.FirstUse -> {
                    val approval = if (HostKeyPrompt.autoTrust) null else {
                        when (val answer = HostKeyPrompt.ask(id, fp, key.keyType, owner) { known.stored(id) == null }) {
                            HostKeyPrompt.Answer.Rejected -> {
                                onMessage(context.localized(R.string.hostkey_rejected, address).replace("\n", "\r\n"))
                                return SshHostKeyVerdict.REJECT
                            }
                            HostKeyPrompt.Answer.Superseded -> continue
                            is HostKeyPrompt.Answer.Approved -> answer
                        }
                    }
                    try {
                        when (val commit = if (live()) commit(id, null) else KnownHosts.Commit.Cancelled) {
                            KnownHosts.Commit.Cancelled, KnownHosts.Commit.Unavailable -> return SshHostKeyVerdict.REJECT
                            KnownHosts.Commit.AlreadyDone -> return SshHostKeyVerdict.TRUST
                            KnownHosts.Commit.Written -> {
                                onMessage(context.localized(R.string.hostkey_first_seen, address, fp))
                                return SshHostKeyVerdict.TRUST
                            }
                            // Still trusts this handshake: the user approved it; the next connection asks again.
                            KnownHosts.Commit.NotSaved -> {
                                onMessage(context.localized(R.string.hostkey_first_seen_unsaved, address, fp))
                                return SshHostKeyVerdict.TRUST
                            }
                            is KnownHosts.Commit.Conflict -> {
                                val current = commit.current ?: continue
                                return changed(id, current, fp)
                            }
                        }
                    } finally {
                        approval?.close()
                    }
                }
            }
        }
        val latest = read() ?: return SshHostKeyVerdict.REJECT
        if (!live()) return SshHostKeyVerdict.REJECT
        return when (val saved = latest[id]) {
            fp -> SshHostKeyVerdict.TRUST
            null -> SshHostKeyVerdict.REJECT
            else -> changed(id, saved, fp)
        }
    }

    private fun changed(id: String, saved: String, fp: String): SshHostKeyVerdict {
        onMessage(context.localized(R.string.hostkey_changed, saved, fp).replace("\n", "\r\n"))
        HostKeyChangePrompt.offer(id, saved, fp)
        return SshHostKeyVerdict.CHANGED
    }
}
