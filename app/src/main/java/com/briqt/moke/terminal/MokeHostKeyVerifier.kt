package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.SshHostKeyInfo
import com.briqt.moke.core.uniffi.SshHostKeyVerdict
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
) {
    fun verifyFingerprint(
        hostname: String,
        port: Int,
        key: SshHostKeyInfo,
        owner: TailscaleSshAuth.Owner? = null,
    ): SshHostKeyVerdict {
        val id = KnownHosts.idOf(hostname, port, namespace)
        val fp = key.sha256
        return when (val saved = known.stored(id)) {
            null -> {
                val address = KnownHosts.idOf(hostname, port)
                if (!HostKeyPrompt.autoTrust && !HostKeyPrompt.ask(id, fp, key.keyType, owner)) {
                    onMessage(context.localized(R.string.hostkey_rejected, address).replace("\n", "\r\n"))
                    return SshHostKeyVerdict.REJECT
                }
                known.store(id, fp)
                onMessage(context.localized(R.string.hostkey_first_seen, address, fp))
                SshHostKeyVerdict.TRUST
            }
            fp -> SshHostKeyVerdict.TRUST
            // Migrate only the legacy digest of the same server key.
            key.legacySpkiSha256 -> {
                known.store(id, fp)
                SshHostKeyVerdict.TRUST
            }
            else -> {
                onMessage(context.localized(R.string.hostkey_changed, saved, fp).replace("\n", "\r\n"))
                HostKeyChangePrompt.offer(id, saved, fp)
                SshHostKeyVerdict.CHANGED
            }
        }
    }
}
