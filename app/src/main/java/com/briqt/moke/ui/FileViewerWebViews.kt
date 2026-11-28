package com.briqt.moke.ui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import com.briqt.moke.R
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject

internal const val TRUSTED_VIEWER_ORIGIN = "https://viewer.moke.invalid"
private const val TRUSTED_VIEWER_URL = "$TRUSTED_VIEWER_ORIGIN/viewer.html"
internal const val TRUSTED_VIEWER_CSP =
    "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self'"

internal const val UNTRUSTED_SANDBOX_ORIGIN = "https://sandbox.moke.invalid"
private const val UNTRUSTED_HTML_URL = "$UNTRUSTED_SANDBOX_ORIGIN/index.html"
private const val UNTRUSTED_SVG_URL = "$UNTRUSTED_SANDBOX_ORIGIN/preview.html"
internal const val UNTRUSTED_HTML_CSP =
    "default-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:"
internal const val UNTRUSTED_SVG_CSP =
    "default-src 'none'; style-src 'unsafe-inline'; img-src 'self' data:"

internal class TrustedViewerHandle {
    internal var webView: WebView? = null
    internal var pageReady: Boolean = false

    fun requestSave() = eval("window.MokeViewer && window.MokeViewer.requestSave();")
    fun undo() = eval("window.MokeViewer && window.MokeViewer.undo();")
    fun redo() = eval("window.MokeViewer && window.MokeViewer.redo();")
    fun findNext() = eval("window.MokeViewer && window.MokeViewer.findNext();")
    fun findPrev() = eval("window.MokeViewer && window.MokeViewer.findPrev();")

    fun discardEdits(targetJsMode: String) {
        eval("window.MokeViewer && window.MokeViewer.discardEdits(${JSONObject.quote(targetJsMode)});")
    }

    internal fun eval(script: String) {
        val wv = webView ?: return
        if (!pageReady) return
        wv.evaluateJavascript(script, null)
    }
}

internal class UntrustedSearchHandle {
    internal var webView: WebView? = null
    fun findNext() { webView?.findNext(true) }
    fun findPrev() { webView?.findNext(false) }
}

internal class ViewerBridge(
    token: String,
    initialDocument: String,
    private val onEditorStateChanged: (dirty: Boolean, canUndo: Boolean, canRedo: Boolean) -> Unit,
    private val onSearchStateChanged: (current: Int, total: Int) -> Unit,
    private val onSaveSubmitted: (content: String) -> Unit,
    private val onExternalLink: (url: String) -> Unit,
) {
    private val expectedTokenBytes = token.toByteArray(Charsets.UTF_8)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var documentText: String = initialDocument

    @Volatile
    var disposed: Boolean = false

    private fun valid(candidate: String?): Boolean {
        if (disposed || candidate == null) return false
        return MessageDigest.isEqual(expectedTokenBytes, candidate.toByteArray(Charsets.UTF_8))
    }

    @JavascriptInterface
    fun readDocument(callToken: String?): String {
        if (!valid(callToken)) return ""
        return documentText
    }

    @JavascriptInterface
    fun submitSave(callToken: String?, content: String?) {
        if (!valid(callToken) || content == null) return
        mainHandler.post { if (!disposed) onSaveSubmitted(content) }
    }

    @JavascriptInterface
    fun onEditorState(callToken: String?, dirty: Boolean, canUndo: Boolean, canRedo: Boolean) {
        if (!valid(callToken)) return
        mainHandler.post { if (!disposed) onEditorStateChanged(dirty, canUndo, canRedo) }
    }

    @JavascriptInterface
    fun onSearchState(callToken: String?, current: Int, total: Int) {
        if (!valid(callToken)) return
        mainHandler.post { if (!disposed) onSearchStateChanged(current, total) }
    }

    @JavascriptInterface
    fun onLinkClicked(callToken: String?, url: String?) {
        if (!valid(callToken) || url.isNullOrBlank()) return
        val scheme = runCatching { url.toUri().scheme?.lowercase() }.getOrNull()
        if (scheme != "http" && scheme != "https") return
        mainHandler.post { if (!disposed) onExternalLink(url) }
    }
}

private fun registerViewerBridge(webView: WebView, bridge: ViewerBridge) {
    webView.addJavascriptInterface(bridge, "MokeBridge")
}

@SuppressLint("ResourceType")
private fun openBundledMonoFont(context: Context): java.io.InputStream =
    context.resources.openRawResource(R.font.jetbrains_mono)

private fun forbiddenResponse(): WebResourceResponse = WebResourceResponse(
    "text/plain",
    "UTF-8",
    403,
    "Forbidden",
    mapOf("Cache-Control" to "no-store"),
    ByteArrayInputStream(ByteArray(0)),
)

private fun buildInitOptionsJson(
    darkTheme: Boolean,
    fileName: String,
    jsMode: String,
    wrapLines: Boolean,
    editableAllowed: Boolean,
): String = JSONObject()
    .put("theme", if (darkTheme) "dark" else "light")
    .put("filename", fileName)
    .put("mode", jsMode)
    .put("wrap", wrapLines)
    .put("editable", editableAllowed)
    .toString()

/**
 * Trusted offline CodeMirror 6 & GFM Markdown WebView.
 *
 * Isolation guarantees:
 * - `allowFileAccess = false`, `allowContentAccess = false`, `domStorageEnabled = false`.
 * - Only serves bundled static assets and `R.font.jetbrains_mono` on `https://viewer.moke.invalid/`;
 *   every other URL returns an immediate 403 empty stream without touching the network.
 * - Authenticated `@JavascriptInterface` pull/push bridge transfers multi-hundred-KB files directly
 *   without JSON escaping through `evaluateJavascript`.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun TrustedCodeViewerWebView(
    handle: TrustedViewerHandle,
    documentText: String,
    documentRevision: Int,
    savedCount: Int,
    fileName: String,
    jsMode: String,
    editableAllowed: Boolean,
    wrapLines: Boolean,
    darkTheme: Boolean,
    searchQuery: String,
    onEditorState: (dirty: Boolean, canUndo: Boolean, canRedo: Boolean) -> Unit,
    onSearchState: (current: Int, total: Int) -> Unit,
    onSubmitSave: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val currentEditorStateCb by rememberUpdatedState(onEditorState)
    val currentSearchStateCb by rememberUpdatedState(onSearchState)
    val currentSubmitSaveCb by rememberUpdatedState(onSubmitSave)

    val latestDocText by rememberUpdatedState(documentText)
    val latestFileName by rememberUpdatedState(fileName)
    val latestJsMode by rememberUpdatedState(jsMode)
    val latestEditable by rememberUpdatedState(editableAllowed)
    val latestWrap by rememberUpdatedState(wrapLines)
    val latestDark by rememberUpdatedState(darkTheme)
    val latestSearch by rememberUpdatedState(searchQuery)

    val bridgeToken = remember { UUID.randomUUID().toString() + UUID.randomUUID().toString() }
    val bridge: ViewerBridge = remember {
        ViewerBridge(
            token = bridgeToken,
            initialDocument = documentText,
            onEditorStateChanged = { dirty, undo, redo -> currentEditorStateCb(dirty, undo, redo) },
            onSearchStateChanged = { cur, total -> currentSearchStateCb(cur, total) },
            onSaveSubmitted = { content -> currentSubmitSaveCb(content) },
            onExternalLink = { url -> openWebUrl(context, url) },
        )
    }
    bridge.documentText = documentText

    var initializedRevision by remember { mutableIntStateOf(-1) }
    var initializedSavedCount by remember { mutableIntStateOf(savedCount) }
    var appliedJsMode by remember { mutableStateOf("") }
    var appliedWrap by remember { mutableStateOf<Boolean?>(null) }
    var appliedDark by remember { mutableStateOf<Boolean?>(null) }
    var appliedSearch by remember { mutableStateOf("") }
    var pageLoadedTick by remember { mutableIntStateOf(0) }

    val webView = remember {
        WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(if (darkTheme) 0xFF0C0D0E.toInt() else 0xFFF2F1EC.toInt())
            isFocusable = true
            isFocusableInTouchMode = true
            settings.apply {
                javaScriptEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                domStorageEnabled = false
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                mediaPlaybackRequiresUserGesture = true
            }
            registerViewerBridge(this, bridge)
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse {
                    val url = request.url
                    if (url.scheme != "https" || url.host != "viewer.moke.invalid") {
                        return forbiddenResponse()
                    }
                    val corsHeaders = mapOf(
                        "Cache-Control" to "no-store",
                        "Access-Control-Allow-Origin" to TRUSTED_VIEWER_ORIGIN,
                        "X-DNS-Prefetch-Control" to "off",
                    )
                    return try {
                        when (url.path) {
                            "/viewer.html" -> WebResourceResponse(
                                "text/html",
                                "UTF-8",
                                200,
                                "OK",
                                corsHeaders + ("Content-Security-Policy" to TRUSTED_VIEWER_CSP),
                                appContext.assets.open("viewer/viewer.html"),
                            )
                            "/viewer.css" -> WebResourceResponse(
                                "text/css",
                                "UTF-8",
                                200,
                                "OK",
                                corsHeaders,
                                appContext.assets.open("viewer/viewer.css"),
                            )
                            "/viewer.js" -> WebResourceResponse(
                                "application/javascript",
                                "UTF-8",
                                200,
                                "OK",
                                corsHeaders,
                                appContext.assets.open("viewer/viewer.js"),
                            )
                            "/fonts/mono.ttf" -> WebResourceResponse(
                                "font/ttf",
                                null,
                                200,
                                "OK",
                                corsHeaders,
                                openBundledMonoFont(appContext),
                            )
                            else -> forbiddenResponse()
                        }
                    } catch (_: Throwable) {
                        forbiddenResponse()
                    }
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val uri = request.url
                    val scheme = uri?.scheme?.lowercase()
                    val isTrustedSelf = scheme == "https" && uri.host.equals("viewer.moke.invalid", ignoreCase = true)
                    if (!isTrustedSelf && request.isForMainFrame && request.hasGesture() &&
                        (scheme == "http" || scheme == "https")
                    ) {
                        openWebUrl(context, uri.toString())
                    }
                    return true
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (url != TRUSTED_VIEWER_URL) return
                    bridge.documentText = latestDocText
                    val initDark = latestDark
                    val initMode = latestJsMode
                    val initWrap = latestWrap
                    val initSearch = latestSearch
                    val opts = buildInitOptionsJson(
                        darkTheme = initDark,
                        fileName = latestFileName,
                        jsMode = initMode,
                        wrapLines = initWrap,
                        editableAllowed = latestEditable,
                    )
                    handle.pageReady = true
                    initializedRevision = documentRevision
                    appliedJsMode = initMode
                    appliedWrap = initWrap
                    appliedDark = initDark
                    appliedSearch = initSearch
                    view.evaluateJavascript(
                        "window.MokeViewer && window.MokeViewer.init(${JSONObject.quote(bridgeToken)}, $opts);",
                        null,
                    )
                    if (initSearch.isNotEmpty()) {
                        view.evaluateJavascript(
                            "window.MokeViewer && window.MokeViewer.setSearch(${JSONObject.quote(initSearch)});",
                            null,
                        )
                    }
                    pageLoadedTick++
                }
            }
            handle.webView = this
            loadUrl(TRUSTED_VIEWER_URL)
        }
    }

    DisposableEffect(webView) {
        bridge.disposed = false
        handle.webView = webView
        onDispose {
            bridge.disposed = true
            handle.pageReady = false
            handle.webView = null
            runCatching {
                webView.removeJavascriptInterface("MokeBridge")
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.destroy()
            }
        }
    }

    LaunchedEffect(pageLoadedTick, documentRevision) {
        if (!handle.pageReady || initializedRevision == documentRevision) return@LaunchedEffect
        initializedRevision = documentRevision
        appliedJsMode = jsMode
        appliedWrap = wrapLines
        appliedDark = darkTheme
        bridge.documentText = documentText
        val opts = buildInitOptionsJson(darkTheme, fileName, jsMode, wrapLines, editableAllowed)
        handle.eval("window.MokeViewer && window.MokeViewer.reloadDocument($opts);")
    }

    LaunchedEffect(pageLoadedTick, savedCount) {
        if (!handle.pageReady || savedCount == initializedSavedCount) return@LaunchedEffect
        initializedSavedCount = savedCount
        appliedJsMode = jsMode
        handle.eval("window.MokeViewer && window.MokeViewer.markSaved(${JSONObject.quote(jsMode)});")
    }

    LaunchedEffect(pageLoadedTick, jsMode) {
        if (!handle.pageReady || appliedJsMode == jsMode) return@LaunchedEffect
        appliedJsMode = jsMode
        handle.eval("window.MokeViewer && window.MokeViewer.setMode(${JSONObject.quote(jsMode)});")
    }

    LaunchedEffect(pageLoadedTick, wrapLines) {
        if (!handle.pageReady || appliedWrap == wrapLines) return@LaunchedEffect
        appliedWrap = wrapLines
        handle.eval("window.MokeViewer && window.MokeViewer.setWrap($wrapLines);")
    }

    LaunchedEffect(pageLoadedTick, darkTheme) {
        webView.setBackgroundColor(if (darkTheme) 0xFF0C0D0E.toInt() else 0xFFF2F1EC.toInt())
        if (!handle.pageReady || appliedDark == darkTheme) return@LaunchedEffect
        appliedDark = darkTheme
        val themeStr = if (darkTheme) "dark" else "light"
        handle.eval("window.MokeViewer && window.MokeViewer.setTheme(${JSONObject.quote(themeStr)});")
    }

    LaunchedEffect(pageLoadedTick, searchQuery) {
        if (!handle.pageReady || appliedSearch == searchQuery) return@LaunchedEffect
        appliedSearch = searchQuery
        handle.eval("window.MokeViewer && window.MokeViewer.setSearch(${JSONObject.quote(searchQuery)});")
    }

    AndroidView(
        factory = { webView },
        modifier = modifier,
    )
}

/**
 * Untrusted static HTML preview sandbox.
 *
 * Security invariants:
 * - NO `addJavascriptInterface` bridge is ever attached.
 * - `javaScriptEnabled = false`, `allowFileAccess = false`, `allowContentAccess = false`.
 * - Isolated origin `https://sandbox.moke.invalid/`, blocking all external network/subresource loads.
 */
@Composable
internal fun UntrustedHtmlPreviewWebView(
    searchHandle: UntrustedSearchHandle,
    htmlContent: String,
    documentRevision: Int,
    darkTheme: Boolean,
    searchQuery: String,
    onSearchState: (current: Int, total: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val currentSearchCb by rememberUpdatedState(onSearchState)
    val htmlBytesHolder = remember { arrayOf(htmlContent.toByteArray(Charsets.UTF_8)) }
    htmlBytesHolder[0] = htmlContent.toByteArray(Charsets.UTF_8)

    var pageLoaded by remember { mutableStateOf(false) }

    val webView = remember {
        WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            // Standard HTML documents expect a light browser canvas by default unless they style html/body themselves.
            setBackgroundColor(0xFFFCFBF8.toInt())
            settings.apply {
                javaScriptEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                domStorageEnabled = false
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
            }
            setFindListener { activeMatchOrdinal, numberOfMatches, isDoneCounting ->
                if (isDoneCounting) {
                    currentSearchCb(if (numberOfMatches > 0) activeMatchOrdinal + 1 else 0, numberOfMatches)
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse {
                    val url = request.url
                    if (url.scheme == "https" && url.host == "sandbox.moke.invalid" && url.path == "/index.html") {
                        return WebResourceResponse(
                            "text/html",
                            "UTF-8",
                            200,
                            "OK",
                            mapOf(
                                "Cache-Control" to "no-store",
                                "Content-Security-Policy" to UNTRUSTED_HTML_CSP,
                                "X-DNS-Prefetch-Control" to "off",
                            ),
                            ByteArrayInputStream(htmlBytesHolder[0]),
                        )
                    }
                    return forbiddenResponse()
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val uri = request.url
                    val scheme = uri?.scheme?.lowercase()
                    val isSandboxSelf = scheme == "https" && uri.host.equals("sandbox.moke.invalid", ignoreCase = true)
                    if (!isSandboxSelf && request.isForMainFrame && request.hasGesture() &&
                        (scheme == "http" || scheme == "https")
                    ) {
                        openWebUrl(context, uri.toString())
                    }
                    return true
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (url == UNTRUSTED_HTML_URL) {
                        pageLoaded = true
                    }
                }
            }
            searchHandle.webView = this
        }
    }

    DisposableEffect(webView) {
        searchHandle.webView = webView
        onDispose {
            searchHandle.webView = null
            runCatching {
                webView.setFindListener(null)
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.destroy()
            }
        }
    }

    LaunchedEffect(documentRevision, htmlContent) {
        htmlBytesHolder[0] = htmlContent.toByteArray(Charsets.UTF_8)
        pageLoaded = false
        webView.loadUrl(UNTRUSTED_HTML_URL)
    }

    LaunchedEffect(pageLoaded, searchQuery) {
        if (!pageLoaded) return@LaunchedEffect
        if (searchQuery.isEmpty()) {
            webView.clearMatches()
            currentSearchCb(0, 0)
        } else {
            webView.findAllAsync(searchQuery)
        }
    }

    AndroidView(factory = { webView }, modifier = modifier)
}

/**
 * Untrusted SVG image preview sandbox (`javaScriptEnabled = false`, NO bridge, rendered via `<img>`
 * with pinch-to-zoom).
 */
@Composable
internal fun UntrustedSvgPreviewWebView(
    svgBytes: ByteArray,
    darkTheme: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val svgHolder = remember { arrayOf(svgBytes) }
    svgHolder[0] = svgBytes
    val bgHex = if (darkTheme) "#0C0D0E" else "#F2F1EC"
    val wrapperHtml = remember(bgHex) {
        """
        <!DOCTYPE html>
        <html>
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width, initial-scale=1.0, minimum-scale=0.25, maximum-scale=8.0, user-scalable=yes">
          <style>
            html, body {
              margin: 0; padding: 0; width: 100%; height: 100%;
              background: $bgHex;
              display: flex; align-items: center; justify-content: center;
            }
            img { max-width: 96vw; max-height: 92vh; object-fit: contain; }
          </style>
        </head>
        <body>
          <img src="https://sandbox.moke.invalid/image.svg" alt="">
        </body>
        </html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
    }
    val wrapperHolder = remember { arrayOf(wrapperHtml) }
    wrapperHolder[0] = wrapperHtml

    val webView = remember {
        WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(if (darkTheme) 0xFF0C0D0E.toInt() else 0xFFF2F1EC.toInt())
            settings.apply {
                javaScriptEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                domStorageEnabled = false
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse {
                    val url = request.url
                    if (url.scheme != "https" || url.host != "sandbox.moke.invalid") {
                        return forbiddenResponse()
                    }
                    return when (url.path) {
                        "/preview.html" -> WebResourceResponse(
                            "text/html",
                            "UTF-8",
                            200,
                            "OK",
                            mapOf(
                                "Cache-Control" to "no-store",
                                "Content-Security-Policy" to UNTRUSTED_SVG_CSP,
                                "X-DNS-Prefetch-Control" to "off",
                            ),
                            ByteArrayInputStream(wrapperHolder[0]),
                        )
                        "/image.svg" -> WebResourceResponse(
                            "image/svg+xml",
                            null,
                            200,
                            "OK",
                            mapOf(
                                "Cache-Control" to "no-store",
                                "Content-Security-Policy" to "default-src 'none'; style-src 'unsafe-inline'; img-src data:",
                                "X-DNS-Prefetch-Control" to "off",
                            ),
                            ByteArrayInputStream(svgHolder[0]),
                        )
                        else -> forbiddenResponse()
                    }
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
            }
        }
    }

    DisposableEffect(webView) {
        onDispose {
            runCatching {
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.destroy()
            }
        }
    }

    LaunchedEffect(svgBytes, darkTheme) {
        svgHolder[0] = svgBytes
        wrapperHolder[0] = wrapperHtml
        webView.setBackgroundColor(if (darkTheme) 0xFF0C0D0E.toInt() else 0xFFF2F1EC.toInt())
        webView.loadUrl(UNTRUSTED_SVG_URL)
    }

    AndroidView(factory = { webView }, modifier = modifier)
}
