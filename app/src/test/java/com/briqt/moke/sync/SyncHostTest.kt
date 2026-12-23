package com.briqt.moke.sync

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import javax.net.ssl.*
import kotlin.concurrent.thread
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class SyncHostTest {
    private val address = InetAddress.getLoopbackAddress()
    private val tls by lazy {
        val file = Files.createTempFile("loop", ".p12").toFile()
        val password = java.util.UUID.randomUUID().toString()
        try {
            check(file.delete())
            val tool = File(System.getProperty("java.home"), "bin/keytool")
            val process = ProcessBuilder(tool.path, "-genkeypair", "-alias", "loop", "-keyalg", "EC",
                "-storetype", "PKCS12", "-keystore", file.path, "-storepass", password,
                "-dname", "CN=loop", "-ext", "SAN=ip:${address.hostAddress}", "-validity", "1").start()
            try {
                check(process.waitFor(20, TimeUnit.SECONDS) && process.exitValue() == 0)
            } finally {
                process.destroyForcibly()
            }
            val store = KeyStore.getInstance("PKCS12")
            file.inputStream().use { store.load(it, password.toCharArray()) }
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            keys.init(store, password.toCharArray())
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            trust.init(store)
            val context = SSLContext.getInstance("TLS")
            context.init(keys.keyManagers, trust.trustManagers, null)
            context to (trust.trustManagers.single() as X509TrustManager)
        } finally {
            file.delete()
        }
    }

    private fun serve(status: Int, headers: MutableList<String> = mutableListOf(), answer: Pair<String, ByteArray>? = null, test: suspend (WebDavConfig, OkHttpClient, CountDownLatch) -> Unit): Int {
        val (context, trust) = tls
        val server = context.serverSocketFactory.createServerSocket(0, 4, address)
        val count = AtomicInteger()
        val sent = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: java.io.IOException) { break }
                socket.use {
                    it.soTimeout = 5000
                    val input = it.getInputStream().bufferedReader()
                    var size = 0
                    while (true) {
                        val line = input.readLine() ?: return@use
                        if (line.isEmpty()) break
                        synchronized(headers) { headers += line }
                        if (line.startsWith("Content-Length:", true)) size = line.substringAfter(':').trim().toInt()
                    }
                    repeat(size) { check(input.read() >= 0) }
                    val code = if (count.incrementAndGet() == 1) status else 412
                    if (code == 0) return@use
                    if (answer != null) {
                        it.getOutputStream().apply {
                            write("HTTP/1.1 $code Test\r\n${answer.first}\r\nContent-Length: ${answer.second.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(answer.second)
                            flush()
                        }
                        return@use
                    }
                    val len = if (code == 200) 64 else 0
                    it.getOutputStream().apply {
                        write(("HTTP/1.1 $code Test\r\nContent-Length: $len\r\nConnection: close\r\n" +
                            "Retry-After: 0\r\nLocation: /other\r\n\r\n").toByteArray())
                        if (len > 0) write(1)
                        flush()
                    }
                    sent.countDown()
                    if (len > 0) release.await(8, TimeUnit.SECONDS)
                }
            }
        }
        try {
            val http = OkHttpClient.Builder().sslSocketFactory(context.socketFactory, trust)
                .callTimeout(6, TimeUnit.SECONDS).build()
            val url = okhttp3.HttpUrl.Builder().scheme("https").host(address.hostAddress!!).port(server.localPort).build()
            runBlocking { withTimeout(12_000) { test(WebDavConfig(url.toString(), "", "", "a/b"), http, sent) } }
        } finally {
            release.countDown()
            server.close()
            worker.join(6000)
            assertFalse(worker.isAlive)
        }
        return count.get()
    }

    @Test fun writesAreSentOnceEvenWhenTheResponseInvitesARetry() {
        for (method in listOf("PUT", "MKCOL", "DELETE")) {
            for (status in if (method == "PUT") listOf(503, 0, 307, 412) else listOf(503)) {
                val count = serve(status) { config, http, _ ->
                    val client = WebDavClient(config, http)
                    if (status == 412) {
                        assertFalse(client.create("one", byteArrayOf(1)))
                    } else {
                        val error = runCatching {
                            when (method) {
                                "PUT" -> client.create("one", byteArrayOf(1))
                                "MKCOL" -> client.ensureDirectory()
                                else -> client.delete("one")
                            }
                        }.exceptionOrNull()
                        assertTrue("$method $status $error", error is WebDavException)
                        if (status == 0) assertEquals(WebDavFailure.NETWORK, (error as WebDavException).failure)
                    }
                }
                assertEquals(1, count)
            }
        }
    }

    @Test fun aDeletionNamesItsVersionOnlyWhereThereIsOne() {
        for ((tag, status, expected) in listOf(
            Triple("\"1\"", 204, null),
            Triple("\"1\"", 404, null),
            Triple("\"1\"", 412, WebDavFailure.CHANGED),
            Triple(null, 204, null),
            Triple(null, 412, WebDavFailure.PROTOCOL),
        )) {
            val headers = mutableListOf<String>()
            assertEquals(1, serve(status, headers) { config, http, _ ->
                val error = runCatching { WebDavClient(config, http).delete("one", tag) }.exceptionOrNull()
                assertEquals(expected, (error as WebDavException?)?.failure)
            })
            val condition = headers.filter { it.startsWith("If-Match:", true) }.map { it.substringAfter(':').trim() }
            assertEquals(listOfNotNull(tag), condition)
        }
    }

    @Test fun aDownloadIsPlainAndKeepsOnlyATagThatNamesOneVersion() {
        val whole = ByteArray(5000) { (it / 7).toByte() }
        val packed = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(whole) } }.toByteArray()
        for ((header, bytes, tag) in listOf(
            Triple("ETag: \"1\"", whole, "\"1\""),
            Triple("ETag: W/\"1\"", whole, null),
            Triple("ETag: 1", whole, null),
            Triple("X-None: 1", whole, null),
            // Compressed on the way, by which the tag became weak.
            Triple("ETag: W/\"1\"\r\nContent-Encoding: gzip", packed, null),
        )) {
            val headers = mutableListOf<String>()
            assertEquals(1, serve(200, headers, header to bytes) { config, http, _ ->
                val (read, given) = WebDavClient(config, http).download("one")
                assertArrayEquals(header, whole, read)
                assertEquals(header, tag, given)
            })
            // A condition some servers do not know must never be what keeps a backup from opening.
            assertFalse("$headers", headers.any { it.startsWith("If-", true) })
        }
    }

    @Test fun cancellationCoversRegistrationDirectoryStepsAndResponseBodies() {
        val before = DavExchange().also { it.cancel() }
        assertEquals(0, serve(412) { cfg, http, _ ->
            val client = WebDavClient(cfg, http, before)
            assertTrue(runCatching { client.download("one") }.exceptionOrNull() is WebDavException)
        })
        val between = DavExchange()
        assertEquals(1, serve(201) { cfg, http, _ ->
            val listener = object : okhttp3.EventListener() {
                override fun callEnd(call: okhttp3.Call) = between.cancel()
            }
            val client = WebDavClient(cfg, http.newBuilder().eventListener(listener).build(), between)
            assertTrue(runCatching { client.ensureDirectory() }.exceptionOrNull() is WebDavException)
        })
        val reading = DavExchange()
        val body = CountDownLatch(1)
        assertEquals(1, serve(200) { cfg, http, sent ->
            val listener = object : okhttp3.EventListener() {
                override fun responseBodyStart(call: okhttp3.Call) { body.countDown() }
            }
            val client = WebDavClient(cfg, http.newBuilder().eventListener(listener).build(), reading)
            coroutineScope {
                val read = async(Dispatchers.IO) { runCatching { client.download("one") }.exceptionOrNull() }
                try {
                    assertTrue(sent.await(4, TimeUnit.SECONDS))
                    assertTrue(body.await(4, TimeUnit.SECONDS))
                } finally {
                    reading.cancel()
                }
                assertTrue(withTimeout(2000) { read.await() } is WebDavException)
            }
        })
    }

    @Test fun aRequestEndsByItselfOnlyWhenItStopsMakingProgress() {
        with(WebDavClient.sharedClient) {
            val steps = listOf(connectTimeoutMillis, readTimeoutMillis, writeTimeoutMillis)
            assertTrue("$steps", steps.all { it in 1..60_000 })
            assertEquals("a slow transfer goes on", 0, callTimeoutMillis)
        }
        // One byte of the body arrives, and no more until the server gives up after eight seconds.
        assertEquals(1, serve(200) { cfg, http, _ ->
            val client = WebDavClient(cfg, http.newBuilder().callTimeout(0, TimeUnit.SECONDS).readTimeout(300, TimeUnit.MILLISECONDS).build())
            val start = System.nanoTime()
            val error = runCatching { client.download("one") }.exceptionOrNull()
            assertTrue("the client gave up first", System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5))
            assertEquals(WebDavFailure.NETWORK, (error as? WebDavException)?.failure)
        })
    }

    @Test fun languageTasksCompareInsideTheQueueAndRestoreMemoryOnFailure() = runBlocking {
        withTimeout(3000) {
            val tasks = ArrayDeque<Runnable>()
            var visible = ""
            var fail = false
            val queue = com.briqt.moke.LanguageQueue({ tasks.addLast(it) }, { visible }) {
                visible = it
                !fail
            }
            val user = queue.submit("en")
            val restore = queue.submit("zh", "")
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
            assertEquals(com.briqt.moke.LanguageWrite.CHANGED, user.await())
            assertEquals(com.briqt.moke.LanguageWrite.STALE, restore.await())
            assertEquals("en", visible)
            fail = true
            val failed = queue.submit("zh", "en")
            tasks.removeFirst().run()
            assertEquals(com.briqt.moke.LanguageWrite.FAILED, failed.await())
            assertEquals("en", visible)
        }
    }
}
