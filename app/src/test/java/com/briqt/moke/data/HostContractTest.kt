package com.briqt.moke.data

import com.briqt.moke.sync.BundleMeta
import com.briqt.moke.sync.SyncBundle
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.sftp.TransferTask
import com.briqt.moke.terminal.sftp.UploadDestination
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class HostContractTest {
    private val key = KeyEntry(id = "key", name = "Key", privateKeyPem = "sample", passphrase = " value ", createdAt = 42)
    private val target = Host(
        id = "target", host = " FE80::AB%Lan ", username = "u😀", label = "Label", group = "Group",
        port = 2222, authType = AuthType.KEY, keyId = key.id, password = "saved", useMosh = true,
        lastConnectedAt = 5, tmuxSessionName = "work", tmuxTargetStamp = "stamp",
        startupCommand = "sh", loginCommand = "pwd", forwardPorts = "8080", persistence = SessionPersistence.TMUX,
    )
    private val jump = Host(id = "jump", host = "JUMP.example", username = "j", networkId = "net")
    private val network = NetworkEntry(id = "net", name = "Network", kind = NetworkKind.TAILSCALE,
        controlUrl = "HTTPS://Control.example:443/", revision = 9)
    private val routed = target.copy(jumpHostId = jump.id, networkId = "unused")

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResource("/host-contract/$name")).readText().removeSuffix("\n")

    private fun checkFixture(name: String, actual: String) = assertEquals(fixture(name), actual)

    @Test fun storageAndBackup() {
        checkFixture("host.json", target.toJson().toString())
        checkFixture("key.json", key.toJson().toString())
        assertEquals(target, Host.fromJson(JSONObject(fixture("host.json"))))
        assertEquals(key, KeyEntry.fromJson(JSONObject(fixture("key.json"))))
        val backup = SyncBundle(BundleMeta("1", "android", "test", "2026-01-01T00:00:00Z"),
            listOf(target), listOf("Group"), emptyList(), emptyList(), emptyMap(), emptyMap(), null, listOf(key))
        checkFixture("backup-v1.json", backup.encode().decodeToString())
        val restored = SyncBundle.decode(fixture("backup-v1.json").toByteArray())
        assertEquals(listOf(target.copy(lastConnectedAt = 0, tmuxSessionName = "", tmuxTargetStamp = "")), restored.hosts)
        assertEquals(listOf(key), restored.keys)
    }

    @Test fun targetIdentities() {
        val routes = listOf(
            Route.Ok(target.summary(), null, null), Route.Ok(routed.summary(), jump.summary(), network.summary()),
            Route.Ok(routed.summary(), null, null), Route.Ok(routed.summary(), jump.summary(), null),
            Route.Ok(target.copy(hostProtocol = HostProtocol.TELNET).summary(), null, null),
            Route.Ok(routed.summary(), jump.summary(), network.copy(kind = NetworkKind.PROXY, proxyHost = "Proxy.example").summary()),
            resolveRouteSummaries(routed.id, ListState.Ready(listOf(routed.summary(), jump.summary())),
                ListState.Ready(listOf(network.copy(controlUrl = "HTTP://Control.example:80/a%2Fb?q=x#part").summary()))),
            Route.Ok(routed.summary(), jump.summary(), network.copy(controlUrl = " not an absolute URI ").summary()),
        )
        checkFixture("trust-keys.txt", listOf(
            KnownHosts.idOf(target.host, target.port, target.fingerprintNamespace),
            KnownHosts.idOf(routed.host, routed.port, routed.fingerprintNamespace),
            KnownHosts.idOf(jump.host, jump.port, jump.fingerprintNamespace),
        ).joinToString("\n"))
        val stamps = fixture("tmux-stamps.txt").lines()
        val destinations = fixture("destinations.jsonl").lines()
        routes.forEachIndexed { index, route ->
            val json = destinations[index]
            val stored = requireNotNull(UploadDestination.fromJson(JSONObject(json)))
            assertEquals(json, stored.toJson().toString())
            if (index == 6) {
                // The old record remains readable; this control URL can no longer authorize a connection.
                assertEquals(network.id, (route as Route.InvalidNetwork).network.id)
                val task = TransferTask.fromJson(JSONObject().put("destination", JSONObject(json)))
                assertEquals(null, task.destination)
                assertEquals(false, task.toJson().has("destination"))
            } else {
                route as Route.Ok
                assertEquals(stamps[index], TmuxTargetStamp.of(route.host, route.jump, route.network))
                assertEquals(stored, UploadDestination.from(route.host, route.jump, route.network))
            }
        }
    }
}
