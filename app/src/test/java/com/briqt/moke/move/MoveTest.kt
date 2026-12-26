package com.briqt.moke.move

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.data.kernel.LegacyBlobs
import com.briqt.moke.data.kernel.documentKeys
import com.briqt.moke.terminal.KnownHosts
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MoveTest {
    @get:Rule val tmp = TemporaryFolder()

    /** One of the two apps, with its own data folder and its own key. */
    private inner class Side(private val name: String) {
        val data: File = tmp.newFolder(name)
        val trust = sortedMapOf<String, String>()
        var language = ""
        var allowed = emptySet<String>()
        val seal: (String) -> String = { "$name:" + Base64.getEncoder().encodeToString(it.reversed().toByteArray()) }
        val open: (String) -> String = {
            require(it.startsWith("$name:")) { "another key" }
            Base64.getDecoder().decode(it.removePrefix("$name:")).decodeToString().reversed()
        }

        fun file(place: String) = File(data, place).also { it.parentFile!!.mkdirs() }

        /** One run of the process. */
        fun <T> stores(use: suspend (Map<Block, DataStore<Preferences>>) -> T): T = runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val parts = mapOf(Block.HOSTS to Part.HOSTS, Block.NETWORKS to Part.NETWORKS, Block.KEYS to Part.KEYS,
                Block.SYNC to Part.SYNC, Block.LAYOUT to Part.SETTINGS)
            try {
                use(parts.mapValues { (_, part) ->
                    PreferenceDataStoreFactory.create(scope = scope, produceFile = { file(part.places.single()) })
                })
            } finally {
                scope.coroutineContext.job.cancelAndJoin()
            }
        }

        fun put(block: Block, document: String) = stores { all -> all.getValue(block).edit { it[documentKeys.getValue(block)] = seal(document) } }
        fun document(block: Block): String? = stores { all -> all.getValue(block).data.first()[documentKeys.getValue(block)] }?.let(open)
        fun settings(): Map<String, Any> = stores { all -> all.getValue(Block.LAYOUT).data.first().asMap().mapKeys { it.key.name } }

        fun pack(): ByteArray {
            val out = ByteArrayOutputStream()
            stores { all ->
                val blobs = LegacyBlobs(all, KnownHosts(ApplicationProvider.getApplicationContext()), seal, open)
                Handover(data, blobs, open, { trust }, { language }, { allowed }).write(out)
            }
            return out.toByteArray()
        }

        fun settle(delivery: Delivery = Delivery(data)) =
            delivery.settle({ trust.clear(); trust.putAll(it); true }, { language = it; true })

        fun take(parcel: ByteArray) = Delivery(data, seal).run { accept(receive(parcel.inputStream())) }

        fun files(): Map<String, String> = data.walkTopDown().filter { it.isFile }
            .associate { it.relativeTo(data).path to it.readBytes().toString(Charsets.ISO_8859_1) }
    }

    private val old by lazy { Side("old") }
    private val next by lazy { Side("next") }

    private val documents = mapOf(
        // Neither a record this version does not understand nor its unknown fields may be lost.
        Block.HOSTS to """[{"id":"h1","password":"pw-secret","later":[1,2]},{"id":7,"odd":null}]""",
        Block.KEYS to """[{"id":"k1","privateKeyPem":"pem-secret","passphrase":"pass-secret"}]""",
        Block.NETWORKS to """[{"id":"n1","kind":"TAILSCALE"},{"id":"n2","kind":"TAILSCALE"}]""",
        Block.SYNC to """{"url":"https://example.invalid","syncPassword":"backup-secret"}""",
    )
    private val secrets = listOf("pw-secret", "pem-secret", "pass-secret", "backup-secret", "node-secret")

    private fun fill() {
        documents.forEach(old::put)
        old.stores { all ->
            all.getValue(Block.LAYOUT).edit {
                it[stringPreferencesKey("primary_font_id")] = "user_1"
                it[booleanPreferencesKey("a_later_setting")] = true
                it[stringPreferencesKey("download_tree_uri")] = "content://folder"
                it[stringPreferencesKey("latest_seen_tag")] = "v9"
                it[stringPreferencesKey("latest_seen_url")] = "https://example.invalid/v9"
                it[longPreferencesKey("last_update_check_at")] = 5L
                it[booleanPreferencesKey("recovered_corruption")] = true
            }
        }
        old.trust["h:22"] = "SHA256:a"
        old.language = "zh-Hant"
        old.allowed = setOf("notifications")
        old.file("files/fonts/user_1.ttf").writeBytes(ByteArray(200_000) { it.toByte() })
        old.file("files/fonts/font123.tmp").writeText("half a download")
        for (network in listOf("n1", "n2")) {
            old.file("no_backup/tailnet-state/$network/5f6b").writeText(old.seal("node-secret $network"))
            old.file("no_backup/tailnet-login/$network").writeText("1")
            old.file("no_backup/tailnet/$network/tailscaled.log.conf").writeText("{}")
        }
        old.file("no_backup/tailnet-state/n1/5f6c.tmp").writeText("half written")
        // This one is on its way out.
        old.file("no_backup/tailnet-retire/n2").writeText("1")
        old.file("files/datastore/moke_transfers.preferences_pb").writeText("unfinished")
    }

    private fun assertMoved() {
        for ((block, document) in documents) assertEquals(document, next.document(block))
        assertEquals(mapOf("primary_font_id" to "user_1", "a_later_setting" to true), next.settings())
        assertEquals(mapOf("h:22" to "SHA256:a"), next.trust.toMap())
        assertEquals("zh-Hant", next.language)
        assertArrayEquals(old.file("files/fonts/user_1.ttf").readBytes(), next.file("files/fonts/user_1.ttf").readBytes())
        assertEquals("node-secret n1", next.open(next.file("no_backup/tailnet-state/n1/5f6b").readText()))
        assertEquals("1", next.file("no_backup/tailnet-login/n1").readText())
        val datastore = "files/datastore/moke_"
        assertEquals(
            setOf("hosts", "keys", "networks", "sync", "settings").map { "$datastore$it.preferences_pb" }.toSet() + setOf(
                "files/fonts/user_1.ttf", "no_backup/tailnet-state/n1/5f6b", "no_backup/tailnet-login/n1", "no_backup/moved-in"),
            next.files().keys,
        )
        assertEquals(Moved(hosts = 2, keys = 1, networks = 2, fonts = 1, emptySet(), setOf("notifications"), id = ""), Delivery(next.data).moved!!.copy(id = ""))
    }

    @Test fun everythingGoesAlongAndTheSenderStaysAsItIs() {
        fill()
        val before = old.files()
        val parcel = old.pack()
        next.take(parcel)
        assertEquals(before, old.files())
        // Beside what is there, until the next start.
        assertNull(next.document(Block.HOSTS))
        val waiting = next.files().values.joinToString()
        for (secret in secrets) assertFalse(secret, secret in waiting)
        next.settle()
        assertMoved()
        next.settle()
        assertMoved()
        val moved = Delivery(next.data).moved!!
        assertFalse(moved.run { seen || told })
        assertEquals("known by the same id on both sides", unpack(parcel.inputStream()) { _, _ -> }.id, moved.id)
        assertNotEquals("which each parcel has for itself", unpack(old.pack().inputStream()) { _, _ -> }.id, moved.id)
    }

    @Test(timeout = 30_000) fun whoWasToldIsNotedForBothAtOnce() {
        fill()
        next.take(old.pack())
        next.settle()
        val list = next.file("no_backup/moved-in").readText()
        val both = Executors.newFixedThreadPool(2)
        try {
            repeat(200) {
                next.file("no_backup/moved-in").writeText(list)
                val delivery = Delivery(next.data)
                val start = CyclicBarrier(2)
                listOf(delivery::seen, delivery::told).map { note -> both.submit { start.await(); note() } }.forEach { it.get() }
                assertTrue(delivery.moved!!.run { seen && told })
            }
        } finally {
            both.shutdownNow()
        }
    }

    /** A parcel as a later or an earlier version may write it. */
    private fun parcel(end: JSONObject, vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun add(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
            add("FORMAT", "1")
            entries.forEach { (name, content) -> add(name, content) }
            add("END", end.toString())
        }
        return out.toByteArray()
    }

    private fun end(vararg parts: String) =
        JSONObject().put("id", "one").put("unreadable", JSONArray()).put("parts", JSONArray(parts.asList()))

    @Test fun whatALaterVersionAddsIsPassedOver() {
        val later = end(*Part.entries.map { it.name }.toTypedArray(), "A_LATER_PART").put("a_later_field", 1)
            .put("unreadable", JSONArray(listOf("A_LATER_PART"))).put("sessions", 2).put("transfers", 1)
        next.take(parcel(later, "HOSTS" to """[{"id":"h1"}]""", "A_LATER_PART" to "x", "files/later/thing" to "y"))
        next.settle()
        assertEquals("""[{"id":"h1"}]""", next.document(Block.HOSTS))
        assertFalse(next.file("files/later/thing").exists())
        assertEquals(emptySet<Part>(), Delivery(next.data).moved!!.unreadable)
    }

    @Test fun aPartTheSenderDoesNotKnowOfIsLeftAsItIs() {
        next.file("files/fonts/mine.ttf").writeText("font")
        next.put(Block.KEYS, """[{"id":"mine"}]""")
        next.take(parcel(end("HOSTS", "KEYS"), "HOSTS" to "[]"))
        next.settle()
        assertEquals("font", next.file("files/fonts/mine.ttf").readText())
        assertNull("it knows of keys and has none", next.document(Block.KEYS))
    }

    @Test fun theSumDoesNotDependOnTheOrderTheSenderKnowsItsPartsIn() {
        val out = ByteArrayOutputStream()
        val sent = Packing(out).end(setOf(Part.KEYS, Part.HOSTS), emptySet(), sessions = 3)
        val read = unpack(out.toByteArray().inputStream()) { _, _ -> }
        assertEquals(sent.sum, read.sum)
        assertEquals(3, read.sessions)
    }

    @Test fun aFontThatCannotBeReadLeavesTheFontsBehindAndNothingElse() {
        fill()
        old.file("files/fonts/user_2.ttf").writeText("font")
        assertTrue(old.file("files/fonts/user_2.ttf").setReadable(false))
        next.take(old.pack())
        next.settle()
        val moved = Delivery(next.data).moved!!
        assertEquals(setOf(Part.FONTS), moved.unreadable)
        assertEquals(0, moved.fonts)
        for ((block, document) in documents) assertEquals(document, next.document(block))
    }

    @Test fun damagedSettingsStayBehindAndNothingElse() {
        fill()
        old.file(Part.SETTINGS.places.single()).writeBytes(byteArrayOf(-1, -1, -1, -1))
        next.take(old.pack())
        next.settle()
        assertEquals(setOf(Part.SETTINGS), Delivery(next.data).moved!!.unreadable)
        for ((block, document) in documents) assertEquals(document, next.document(block))
    }

    /** As the app leaves them after it found them damaged: nothing but the note of that. */
    @Test fun settingsPutAsideAsDamagedAreNotTakenForTheUsersOwn() {
        old.stores { all -> all.getValue(Block.LAYOUT).edit { it[booleanPreferencesKey("recovered_corruption")] = true } }
        next.stores { all -> all.getValue(Block.LAYOUT).edit { it[stringPreferencesKey("primary_font_id")] = "mine" } }
        next.take(old.pack())
        next.settle()
        assertEquals(setOf(Part.SETTINGS), Delivery(next.data).moved!!.unreadable)
        assertEquals(mapOf("primary_font_id" to "mine"), next.settings())
    }

    /** As a version that does not look at them sends them. */
    @Test fun settingsThatArriveDamagedStayBehindAndNothingElse() {
        next.stores { all -> all.getValue(Block.LAYOUT).edit { it[stringPreferencesKey("primary_font_id")] = "mine" } }
        next.take(parcel(end("HOSTS", "SETTINGS"), "HOSTS" to "[]", Part.SETTINGS.places.single() to "\u007f\u007f\u007f\u007f"))
        next.settle()
        assertEquals(setOf(Part.SETTINGS), Delivery(next.data).moved!!.unreadable)
        assertEquals("[]", next.document(Block.HOSTS))
        assertEquals(mapOf("primary_font_id" to "mine"), next.settings())
    }

    @Test fun aParcelCutShortOrAlteredChangesNothing() {
        fill()
        next.put(Block.HOSTS, """[{"id":"mine"}]""")
        val before = next.files()
        val parcel = old.pack()
        val cuts = (0 until parcel.size step 9_973) + (parcel.size - 400 until parcel.size step 7)
        for (cut in cuts) {
            // The last bytes only repeat what was in the parcel already.
            val whole = runCatching { Delivery(next.data, next.seal).receive(parcel.copyOf(cut).inputStream()) }.isSuccess
            if (whole) assertTrue("$cut of ${parcel.size}", cut > parcel.size - 1_500)
            next.settle()
            assertEquals("cut at $cut", before, next.files())
        }
        val altered = parcel.clone().also { it[parcel.size / 2] = (it[parcel.size / 2] + 1).toByte() }
        assertThrows(IOException::class.java) { Delivery(next.data, next.seal).receive(altered.inputStream()) }
    }

    @Test fun beingStoppedAnywhereIsMadeUpForByTheNextStart() {
        fill()
        val parcel = old.pack()
        var stop = 0
        while (true) {
            next.data.listFiles()!!.forEach { it.deleteRecursively() }
            next.trust.clear()
            // Something of the same kind is there, and has to go.
            next.file("files/fonts/mine.ttf").writeText("mine")
            next.file("no_backup/tailnet/gone/tailscaled.log.conf").writeText("{}")
            next.take(parcel)
            assertTrue("what waits is not taken twice", runCatching { next.take(parcel) }.isFailure)
            var left = stop
            val stopping = Delivery(next.data, move = { from, to ->
                if (left-- == 0) throw IOException("stopped")
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
            })
            val stopped = runCatching { next.settle(stopping) }.isFailure
            assertEquals(stopped, Delivery(next.data).waiting)
            next.settle()
            assertMoved()
            assertFalse(File(next.data, "no_backup/tailnet/gone").exists())
            if (!stopped) break
            stop++
        }
        assertEquals("one for each file, and one for the list of them", 9, stop)
    }

    @Test fun fingerprintsThatCannotBeSavedLeaveEverythingForTheNextStart() {
        fill()
        next.take(old.pack())
        assertThrows(IOException::class.java) { Delivery(next.data).settle({ false }, { true }) }
        assertThrows(IOException::class.java) { Delivery(next.data).settle({ true }, { false }) }
        assertNull(next.document(Block.HOSTS))
        next.settle()
        assertMoved()
    }

    @Test fun whatTheSenderCannotReadIsNamedAndLeavesOursAlone() {
        fill()
        old.stores { all ->
            all.getValue(Block.NETWORKS).edit { it[documentKeys.getValue(Block.NETWORKS)] = "sealed with a key that is gone" }
            // Started over after damage: this is not the same as never set up.
            all.getValue(Block.SYNC).edit { it.clear(); it[booleanPreferencesKey("recovered_corruption")] = true }
        }
        next.put(Block.NETWORKS, """[{"id":"mine"}]""")
        next.file("no_backup/tailnet-state/mine/5f6b").writeText(next.seal("my node"))
        next.put(Block.KEYS, """[{"id":"replaced"}]""")
        next.take(old.pack())
        next.settle()
        assertEquals(setOf(Part.NETWORKS, Part.SYNC, Part.TAILNETS), Delivery(next.data).moved!!.unreadable)
        assertEquals("""[{"id":"mine"}]""", next.document(Block.NETWORKS))
        assertEquals("my node", next.open(next.file("no_backup/tailnet-state/mine/5f6b").readText()))
        assertFalse(next.file("no_backup/tailnet-state/n1/5f6b").exists())
        assertEquals(documents[Block.KEYS], next.document(Block.KEYS))
    }

    @Test fun aParcelWithoutFilesArrivesToo() {
        old.language = "ja"
        next.take(old.pack())
        next.settle()
        assertEquals("ja", next.language)
        old.language = ""
        old.trust["h:22"] = "SHA256:a"
        next.take(old.pack())
        next.settle()
        assertEquals(mapOf("h:22" to "SHA256:a"), next.trust.toMap())
        old.trust.clear()
        old.put(Block.KEYS, "")
        next.put(Block.KEYS, """[{"id":"mine"}]""")
        next.take(old.pack())
        next.settle()
        assertEquals(setOf(Part.KEYS), Delivery(next.data).moved!!.unreadable)
        assertEquals("""[{"id":"mine"}]""", next.document(Block.KEYS))
    }

    @Test fun aNetworkWhoseIdentityCannotBeReadLogsInAnew() {
        fill()
        old.file("no_backup/tailnet-retire/n2").delete()
        // One of two files is not enough.
        old.file("no_backup/tailnet-state/n2/5f6b").writeText("sealed with a key that is gone")
        old.file("no_backup/tailnet-state/n2/5f6c").writeText(old.seal("more of it"))
        // The user has agreed that these are replaced.
        for (place in listOf("no_backup/tailnet-state/n2/5f6b", "no_backup/tailnet-state/mine/5f6b", "no_backup/tailnet-login/mine")) {
            next.file(place).writeText("ours")
        }
        next.take(old.pack())
        next.settle()
        assertEquals(setOf(Part.TAILNETS), Delivery(next.data).moved!!.unreadable)
        assertEquals(setOf("n2"), Delivery(next.data).moved!!.logins)
        assertEquals("node-secret n1", next.open(next.file("no_backup/tailnet-state/n1/5f6b").readText()))
        assertEquals(setOf("n1"), File(next.data, "no_backup/tailnet-state").list()!!.toSet())
        assertFalse(next.file("no_backup/tailnet-login/mine").exists())
        assertEquals(documents[Block.NETWORKS], next.document(Block.NETWORKS))
    }

    @Test fun oursThatWasOnItsWayOutDoesNotTakeTheNewIdentityAlong() {
        fill()
        for (network in listOf("n1", "gone")) next.file("no_backup/tailnet-retire/$network").writeText("1")
        next.take(old.pack())
        next.settle()
        assertEquals(setOf("gone"), File(next.data, "no_backup/tailnet-retire").list()!!.toSet())
        assertEquals("node-secret n1", next.open(next.file("no_backup/tailnet-state/n1/5f6b").readText()))
    }

    @Test fun aFolderThatCannotBeReadIsNotAnEmptyOne() {
        fill()
        old.file("files/fonts").deleteRecursively()
        old.file("files/fonts").writeText("not a folder")
        next.file("files/fonts/mine.ttf").writeText("mine")
        next.take(old.pack())
        next.settle()
        assertEquals(setOf(Part.FONTS), Delivery(next.data).moved!!.unreadable)
        assertEquals("mine", next.file("files/fonts/mine.ttf").readText())
        assertEquals(documents[Block.HOSTS], next.document(Block.HOSTS))
    }

    @Test fun whatCannotBeSeenThroughWaitsForTheNextStart() {
        fill()
        val fonts = next.file("files/fonts/mine.ttf").apply { writeText("mine") }.parentFile!!
        next.take(old.pack())
        fun assertWaits() {
            assertThrows(IOException::class.java) { next.settle() }
            assertTrue(Delivery(next.data).waiting)
        }
        try {
            assertTrue(fonts.setReadable(false))
            assertWaits()
            assertTrue(fonts.setReadable(true) && fonts.setWritable(false))
            assertWaits()
        } finally {
            fonts.setReadable(true)
            fonts.setWritable(true)
        }
        val font = File(next.data, "no_backup/move-in/files/fonts/user_1.ttf")
        val content = font.readBytes()
        assertTrue(font.delete())
        assertWaits()
        font.writeBytes(content)
        next.settle()
        assertMoved()
    }

    @Test fun whatTheSenderDoesNotHaveIsGoneAfterwards() {
        next.put(Block.HOSTS, """[{"id":"mine"}]""")
        next.trust["mine:22"] = "SHA256:b"
        next.file("files/fonts/mine.ttf").writeText("mine")
        old.put(Block.KEYS, documents.getValue(Block.KEYS))
        next.take(old.pack())
        next.settle()
        assertNull(next.document(Block.HOSTS))
        assertEquals(emptyMap<String, String>(), next.trust.toMap())
        assertFalse(File(next.data, "files/fonts/mine.ttf").exists())
        assertEquals(documents[Block.KEYS], next.document(Block.KEYS))
    }

    @Test fun theSumChangesWithWhatIsSent() {
        fill()
        fun sum() = unpack(old.pack().inputStream()) { _, _ -> }.sum
        val first = sum()
        assertEquals(first, sum())
        old.allowed = emptySet()
        assertEquals("not part of what is moved", first, sum())
        old.put(Block.HOSTS, "[]")
        assertNotEquals(first, sum())
    }

    @Test fun onlyKnownNamesAndFormatsAreTaken() {
        fun parcel(format: String, vararg names: String) = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                for ((name, content) in listOf("FORMAT" to format) + names.map { it to "x" }) {
                    zip.putNextEntry(ZipEntry(name)); zip.write(content.toByteArray()); zip.closeEntry()
                }
            }
        }.toByteArray().inputStream()
        val delivery = Delivery(next.data, next.seal)
        assertThrows(NewerParcel::class.java) { delivery.receive(parcel("2")) }
        for (name in listOf("files/fonts/../../x.ttf", "files/fonts/a/b.ttf", "no_backup/tailnet-state/../5f", "no_backup/tailnet-state/n1",
            "no_backup/tailnet-login/n1/x", "SETTINGS")) {
            assertEquals(name, "Unexpected entry", assertThrows(IOException::class.java) { delivery.receive(parcel("1", name)) }.message)
        }
    }
}
