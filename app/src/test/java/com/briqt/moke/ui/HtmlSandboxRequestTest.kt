package com.briqt.moke.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlSandboxRequestTest {
    @Test
    fun `only the document is served from the sandbox origin`() {
        assertEquals(SandboxRequestKind.DOCUMENT, classifyUntrustedHtmlRequest("https", "sandbox.moke.invalid", "/index.html"))
        assertEquals(SandboxRequestKind.FORBIDDEN, classifyUntrustedHtmlRequest("https", "sandbox.moke.invalid", "/style.css"))
        assertEquals(SandboxRequestKind.FORBIDDEN, classifyUntrustedHtmlRequest("http", "sandbox.moke.invalid", "/index.html"))
        assertEquals(SandboxRequestKind.FORBIDDEN, classifyUntrustedHtmlRequest("https", "viewer.moke.invalid", "/doc"))
    }

    @Test
    fun `external http and https resources load like a browser, other schemes do not`() {
        assertEquals(SandboxRequestKind.NETWORK, classifyUntrustedHtmlRequest("https", "cdn.jsdelivr.net", "/npm/x.js"))
        assertEquals(SandboxRequestKind.NETWORK, classifyUntrustedHtmlRequest("http", "10.20.30.40", "/"))
        assertEquals(SandboxRequestKind.FORBIDDEN, classifyUntrustedHtmlRequest("file", "", "/sdcard/a"))
        assertEquals(SandboxRequestKind.FORBIDDEN, classifyUntrustedHtmlRequest("content", "media", "/x"))
        assertEquals(SandboxRequestKind.FORBIDDEN, classifyUntrustedHtmlRequest(null, null, null))
    }

    @Test
    fun `loopback and unspecified targets are refused`() {
        for (host in listOf("localhost", "LOCALHOST.", "api.localhost", "127.0.0.1", "127.8.9.10", "0.0.0.0",
            "[::1]", "::1", "::", "::ffff:127.0.0.1", "[::ffff:7f00:1]")) {
            assertTrue(host, isLoopbackHost(host))
            assertEquals(host, SandboxRequestKind.FORBIDDEN, classifyUntrustedHtmlRequest("http", host, "/"))
        }
        for (host in listOf("example.com", "10.0.0.1", "172.16.5.4", "128.0.0.1", "[2001:db8::1]", "1270.0.0.1")) {
            assertFalse(host, isLoopbackHost(host))
        }
    }

    @Test
    fun `the untrusted preview never gets a bridge or local file access`() {
        val source = listOf(
            File("src/main/java/com/briqt/moke/ui/FileViewerWebViews.kt"),
            File("app/src/main/java/com/briqt/moke/ui/FileViewerWebViews.kt"),
        ).first { it.isFile }.readText()
        val untrusted = source.substringAfter("internal fun UntrustedHtmlPreviewWebView(")
            .substringBefore("private fun PageScriptDialog(")
        assertFalse(untrusted.contains("addJavascriptInterface"))
        assertFalse(untrusted.contains("registerViewerBridge"))
        assertTrue(untrusted.contains("allowFileAccess = false"))
        assertTrue(untrusted.contains("allowContentAccess = false"))
        assertTrue(untrusted.contains("override fun onRenderProcessGone"))
        assertTrue(untrusted.contains("clearSandboxWebState()"))
    }
}
