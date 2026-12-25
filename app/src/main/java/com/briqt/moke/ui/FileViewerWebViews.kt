package com.briqt.moke.ui

import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Color
import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import com.briqt.moke.R
import com.briqt.moke.terminal.FontCatalog
import com.briqt.moke.terminal.TerminalThemes
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt
import org.json.JSONObject

internal const val TRUSTED_VIEWER_ORIGIN = "https://viewer.moke.invalid"
private const val TRUSTED_VIEWER_URL = "$TRUSTED_VIEWER_ORIGIN/viewer.html"
internal const val TRUSTED_VIEWER_CSP =
    "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self'; connect-src 'self'"

internal const val UNTRUSTED_SANDBOX_ORIGIN = "https://sandbox.moke.invalid"
private const val UNTRUSTED_HTML_URL = "$UNTRUSTED_SANDBOX_ORIGIN/index.html"
private const val UNTRUSTED_SVG_URL = "$UNTRUSTED_SANDBOX_ORIGIN/preview.html"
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
    fun scrollToEdge(toEnd: Boolean) = eval("window.MokeViewer && window.MokeViewer.scrollToEdge($toEnd);")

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
    fun scrollToEdge(toEnd: Boolean) {
        val wv = webView ?: return
        if (toEnd) wv.pageDown(true) else wv.pageUp(true)
    }
}

class ViewerBridge(
    token: String,
    initialDocument: String,
    private val onEditorStateChanged: (savedCount: Int, dirty: Boolean, canUndo: Boolean, canRedo: Boolean) -> Unit,
    private val onSavedShown: (savedCount: Int) -> Unit,
    private val onSearchStateChanged: (current: Int, total: Int) -> Unit,
    private val onSaveSubmitted: (content: String) -> Unit,
    private val onExternalLink: (url: String) -> Unit,
    private val onDocumentFailed: () -> Unit = {},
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
    fun onEditorState(callToken: String?, savedCount: Int, dirty: Boolean, canUndo: Boolean, canRedo: Boolean) {
        if (!valid(callToken)) return
        mainHandler.post { if (!disposed) onEditorStateChanged(savedCount, dirty, canUndo, canRedo) }
    }

    @JavascriptInterface
    fun onSavedShown(callToken: String?, savedCount: Int) {
        if (!valid(callToken)) return
        mainHandler.post { if (!disposed) onSavedShown(savedCount) }
    }

    @JavascriptInterface
    fun onSearchState(callToken: String?, current: Int, total: Int) {
        if (!valid(callToken)) return
        mainHandler.post { if (!disposed) onSearchStateChanged(current, total) }
    }

    @JavascriptInterface
    fun onDocumentLoadFailed(callToken: String?) {
        if (!valid(callToken)) return
        mainHandler.post { if (!disposed) onDocumentFailed() }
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

/** A 204 answer to a navigation aborts it, so the current document stays. */
private fun stayOnDocumentResponse(): WebResourceResponse = WebResourceResponse(
    "text/plain",
    "UTF-8",
    204,
    "No Content",
    mapOf("Cache-Control" to "no-store"),
    ByteArrayInputStream(ByteArray(0)),
)

private fun forbiddenResponse(): WebResourceResponse = WebResourceResponse(
    "text/plain",
    "UTF-8",
    403,
    "Forbidden",
    mapOf("Cache-Control" to "no-store"),
    ByteArrayInputStream(ByteArray(0)),
)

internal data class ViewerCodePalette(
    val schemeId: String,
    val isDark: Boolean,
    val bg: String,
    val preBg: String,
    val fg: String,
    val gutter: String,
    val comment: String,
    val activeLine: String,
    val lifted: String,
    val hairline: String,
    val outline: String,
    val matchBg: String,
    val keyword: String,
    val string: String,
    val number: String,
    val type: String,
    val func: String,
    val inserted: String,
    val deleted: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("schemeId", schemeId)
        .put("isDark", isDark)
        .put("bg", bg)
        .put("preBg", preBg)
        .put("fg", fg)
        .put("gutter", gutter)
        .put("comment", comment)
        .put("activeLine", activeLine)
        .put("lifted", lifted)
        .put("hairline", hairline)
        .put("outline", outline)
        .put("matchBg", matchBg)
        .put("keyword", keyword)
        .put("string", string)
        .put("number", number)
        .put("type", type)
        .put("func", func)
        .put("inserted", inserted)
        .put("deleted", deleted)
}

internal fun parseArgbHex(hex: String): Int {
    val clean = hex.trim().removePrefix("#")
    val rgb = clean.toLongOrNull(16)?.toInt() ?: 0
    return (0xFF shl 24) or (rgb and 0xFFFFFF)
}

private fun normalizeHex(hex: String): String {
    val argb = parseArgbHex(hex)
    return String.format(Locale.US, "#%06X", argb and 0xFFFFFF)
}

internal fun blendHex(bgHex: String, fgHex: String, fgRatio: Float): String {
    val rRatio = fgRatio.coerceIn(0f, 1f)
    val bg = parseArgbHex(bgHex)
    val fg = parseArgbHex(fgHex)
    val br = (bg ushr 16) and 0xFF
    val bgc = (bg ushr 8) and 0xFF
    val bb = bg and 0xFF
    val fr = (fg ushr 16) and 0xFF
    val fgc = (fg ushr 8) and 0xFF
    val fb = fg and 0xFF
    val r = (br + (fr - br) * rRatio).roundToInt().coerceIn(0, 255)
    val g = (bgc + (fgc - bgc) * rRatio).roundToInt().coerceIn(0, 255)
    val b = (bb + (fb - bb) * rRatio).roundToInt().coerceIn(0, 255)
    return String.format(Locale.US, "#%02X%02X%02X", r, g, b)
}

private fun rgbaCss(hex: String, alpha: Float): String {
    val argb = parseArgbHex(hex)
    val r = (argb ushr 16) and 0xFF
    val g = (argb ushr 8) and 0xFF
    val b = argb and 0xFF
    val a = String.format(Locale.US, "%.3f", alpha.coerceIn(0f, 1f))
    return "rgba($r, $g, $b, $a)"
}

/**
 * Maps curated terminal color schemes onto code viewer/editor tokens.
 * Returns `null` for both defaults, which lie on the page as it is (and raw xterm primaries are hard to read), and for
 * `"owl"` (monochrome); the viewer then uses colours of its own.
 */
internal fun resolveViewerCodePalette(schemeId: String?): ViewerCodePalette? {
    val scheme = TerminalThemes.all.firstOrNull { it.id == schemeId?.substringBefore(':') } ?: return null
    if (scheme.id == TerminalThemes.DEFAULT_ID || scheme.id == TerminalThemes.DEFAULT_LIGHT_ID || scheme.id == "owl") return null
    if (scheme.ansi.size < 7) return null
    val bg = normalizeHex(scheme.bg)
    val fg = normalizeHex(scheme.fg)
    val isDark = scheme.isDark
    return ViewerCodePalette(
        schemeId = scheme.id,
        isDark = isDark,
        bg = bg,
        preBg = bg,
        fg = fg,
        gutter = blendHex(bg, fg, if (isDark) 0.44f else 0.52f),
        comment = blendHex(bg, fg, if (isDark) 0.55f else 0.65f),
        activeLine = rgbaCss(fg, if (isDark) 0.05f else 0.045f),
        lifted = blendHex(bg, fg, 0.14f),
        hairline = blendHex(bg, fg, 0.12f),
        outline = blendHex(bg, fg, 0.36f),
        matchBg = rgbaCss(fg, if (isDark) 0.18f else 0.14f),
        keyword = normalizeHex(scheme.ansi[5]),
        string = normalizeHex(scheme.ansi[2]),
        number = normalizeHex(scheme.ansi[3]),
        type = normalizeHex(scheme.ansi[6]),
        func = normalizeHex(scheme.ansi[4]),
        inserted = normalizeHex(scheme.ansi[2]),
        deleted = normalizeHex(scheme.ansi[1]),
    )
}

/** The page a document lies on. */
internal data class ViewerGround(val dark: Boolean, private val colors: Map<String, String>) {
    val background: Int get() = colors["bg"]?.let(::parseArgbHex) ?: if (dark) 0xFF0D0D0D.toInt() else 0xFFF2F2F2.toInt()
    val backgroundHex: String get() = String.format(Locale.US, "#%06X", background and 0xFFFFFF)
    fun toJson(): JSONObject = JSONObject(colors)
}

@Composable
internal fun viewerGround(): ViewerGround {
    val c = MaterialTheme.colorScheme
    return remember(c) {
        fun hex(color: Color) = String.format(Locale.US, "#%06X", color.toArgb() and 0xFFFFFF)
        ViewerGround(c.background.luminance() < 0.5f, mapOf(
            "bg" to hex(c.background), "surface" to hex(c.surface), "surface-low" to hex(c.surface), "control" to hex(c.surfaceContainerHighest),
            "lifted" to hex(c.secondaryContainer), "hairline" to hex(c.outlineVariant), "outline" to hex(c.outline), "ink" to hex(c.onSurface), "muted" to hex(c.onSurfaceVariant),
        ))
    }
}

internal fun buildAppearanceJson(
    ground: ViewerGround,
    primaryFontId: String,
    fallbackFontId: String,
    schemeId: String,
): JSONObject {
    val palette = resolveViewerCodePalette(schemeId)
    return JSONObject()
        .put("theme", if (ground.dark) "dark" else "light")
        .put("ground", ground.toJson())
        .put("primaryFontId", primaryFontId.ifBlank { FontCatalog.DEFAULT_ID })
        .put("fallbackFontId", fallbackFontId)
        .put("palette", palette?.toJson() ?: JSONObject.NULL)
}

private fun buildInitOptionsJson(
    appearance: JSONObject,
    fileName: String,
    jsMode: String,
    wrapLines: Boolean,
    editableAllowed: Boolean,
    savedCount: Int,
    docUrl: String?,
    docEncoding: String,
): String = JSONObject()
    .put("theme", appearance.optString("theme", "dark"))
    .put("appearance", appearance)
    .put("filename", fileName)
    .put("mode", jsMode)
    .put("wrap", wrapLines)
    .put("editable", editableAllowed)
    .put("savedCount", savedCount)
    .apply {
        if (docUrl != null) {
            put("docUrl", docUrl)
            put("docEncoding", docEncoding)
        }
    }
    .toString()

private fun largeDocumentUrl(token: String, revision: Int): String =
    "$TRUSTED_VIEWER_ORIGIN/doc?t=${android.net.Uri.encode(token)}&rev=$revision"

private fun viewerCanvasBackgroundColor(ground: ViewerGround, jsMode: String, schemeId: String): Int {
    if (jsMode != "markdown") {
        val palette = resolveViewerCodePalette(schemeId)
        if (palette != null) return parseArgbHex(palette.bg)
    }
    return ground.background
}

/**
 * Trusted offline CodeMirror 6 & GFM Markdown WebView.
 *
 * Isolation guarantees:
 * - `allowFileAccess = false`, `allowContentAccess = false`, `domStorageEnabled = false`.
 * - Only serves bundled static assets and terminal font streams on `https://viewer.moke.invalid/`;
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
    ground: ViewerGround,
    primaryFontId: String = FontCatalog.DEFAULT_ID,
    fallbackFontId: String = "",
    schemeId: String = TerminalThemes.DEFAULT_ID,
    openFontStream: (String) -> InputStream? = { null },
    searchQuery: String,
    onEditorState: (savedCount: Int, dirty: Boolean, canUndo: Boolean, canRedo: Boolean) -> Unit,
    onSearchState: (current: Int, total: Int) -> Unit,
    onSubmitSave: (String) -> Unit,
    onRenderProcessGone: () -> Unit,
    modifier: Modifier = Modifier,
    /** Large read-only text: fetched by the page from `/doc` and decoded in the renderer process. */
    documentFile: File? = null,
    documentEncoding: String = "utf-8",
    /** The mode the page takes by itself once it shows exactly what save number [savedCount] wrote, and the news of it. */
    restingJsMode: String = "code",
    onSavedShown: (savedCount: Int) -> Unit = {},
    /** The page could not fetch or decode the large document. */
    onDocumentLoadFailed: () -> Unit = {},
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val latestDocumentFile by rememberUpdatedState(documentFile)
    val latestDocumentEncoding by rememberUpdatedState(documentEncoding)
    val currentDocFailedCb by rememberUpdatedState(onDocumentLoadFailed)
    val currentRenderGoneCb by rememberUpdatedState(onRenderProcessGone)
    val currentEditorStateCb by rememberUpdatedState(onEditorState)
    val currentSearchStateCb by rememberUpdatedState(onSearchState)
    val currentSubmitSaveCb by rememberUpdatedState(onSubmitSave)

    val latestDocText by rememberUpdatedState(documentText)
    val latestDocumentRevision by rememberUpdatedState(documentRevision)
    val latestSavedCount by rememberUpdatedState(savedCount)
    val latestFileName by rememberUpdatedState(fileName)
    val latestJsMode by rememberUpdatedState(jsMode)
    val latestEditable by rememberUpdatedState(editableAllowed)
    val latestWrap by rememberUpdatedState(wrapLines)
    val latestGround by rememberUpdatedState(ground)
    val latestPrimaryFontId by rememberUpdatedState(primaryFontId)
    val latestFallbackFontId by rememberUpdatedState(fallbackFontId)
    val latestSchemeId by rememberUpdatedState(schemeId)
    val latestOpenFontStream by rememberUpdatedState(openFontStream)
    val latestSearch by rememberUpdatedState(searchQuery)

    var appliedJsMode by remember { mutableStateOf("") }
    val currentSavedShownCb by rememberUpdatedState { count: Int ->
        appliedJsMode = restingJsMode
        onSavedShown(count)
    }
    val bridgeToken = remember { UUID.randomUUID().toString() + UUID.randomUUID().toString() }
    val bridge: ViewerBridge = remember {
        ViewerBridge(
            token = bridgeToken,
            initialDocument = documentText,
            onEditorStateChanged = { count, dirty, undo, redo -> currentEditorStateCb(count, dirty, undo, redo) },
            onSavedShown = { count -> currentSavedShownCb(count) },
            onSearchStateChanged = { cur, total -> currentSearchStateCb(cur, total) },
            onSaveSubmitted = { content -> currentSubmitSaveCb(content) },
            onExternalLink = { url -> openWebUrl(context, url) },
            onDocumentFailed = { currentDocFailedCb() },
        )
    }
    bridge.documentText = documentText

    var initializedRevision by remember { mutableIntStateOf(-1) }
    var initializedSavedCount by remember { mutableIntStateOf(savedCount) }
    var appliedWrap by remember { mutableStateOf<Boolean?>(null) }
    var appliedAppearanceKey by remember { mutableStateOf("") }
    var appliedSearch by remember { mutableStateOf("") }
    var pageLoadedTick by remember { mutableIntStateOf(0) }

    val webView = remember {
        WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(viewerCanvasBackgroundColor(ground, jsMode, schemeId))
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
                            "/fonts/primary.ttf" -> {
                                val stream = latestOpenFontStream(latestPrimaryFontId)
                                    ?: openBundledMonoFont(appContext)
                                WebResourceResponse(
                                    "font/sfnt",
                                    null,
                                    200,
                                    "OK",
                                    corsHeaders,
                                    stream,
                                )
                            }
                            "/doc" -> {
                                val file = latestDocumentFile
                                val supplied = url.getQueryParameter("t")
                                val authorized = supplied != null && MessageDigest.isEqual(
                                    bridgeToken.toByteArray(Charsets.UTF_8),
                                    supplied.toByteArray(Charsets.UTF_8),
                                )
                                if (file == null || !authorized || bridge.disposed) {
                                    forbiddenResponse()
                                } else {
                                    WebResourceResponse(
                                        "application/octet-stream",
                                        null,
                                        200,
                                        "OK",
                                        corsHeaders,
                                        FileInputStream(file),
                                    )
                                }
                            }
                            "/fonts/fallback.ttf" -> {
                                val fbId = latestFallbackFontId
                                val stream = if (fbId.isNotBlank()) latestOpenFontStream(fbId) else null
                                if (stream != null) {
                                    WebResourceResponse(
                                        "font/sfnt",
                                        null,
                                        200,
                                        "OK",
                                        corsHeaders,
                                        stream,
                                    )
                                } else {
                                    forbiddenResponse()
                                }
                            }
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

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    // Never let a renderer crash or OOM kill take the app and its live sessions down.
                    handle.pageReady = false
                    handle.webView = null
                    currentRenderGoneCb()
                    return true
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (url != TRUSTED_VIEWER_URL) return
                    bridge.documentText = latestDocText
                    val initDark = latestGround
                    val initPrimary = latestPrimaryFontId
                    val initFallback = latestFallbackFontId
                    val initScheme = latestSchemeId
                    val initMode = latestJsMode
                    val initWrap = latestWrap
                    val initSearch = latestSearch
                    val appearance = buildAppearanceJson(initDark, initPrimary, initFallback, initScheme)
                    val opts = buildInitOptionsJson(
                        appearance = appearance,
                        fileName = latestFileName,
                        jsMode = initMode,
                        wrapLines = initWrap,
                        editableAllowed = latestEditable,
                        savedCount = latestSavedCount,
                        docUrl = latestDocumentFile?.let { largeDocumentUrl(bridgeToken, latestDocumentRevision) },
                        docEncoding = latestDocumentEncoding,
                    )
                    handle.pageReady = true
                    initializedRevision = latestDocumentRevision
                    initializedSavedCount = latestSavedCount
                    appliedJsMode = initMode
                    appliedWrap = initWrap
                    appliedAppearanceKey = "$initDark|$initPrimary|$initFallback|$initScheme"
                    appliedSearch = initSearch
                    view.setBackgroundColor(viewerCanvasBackgroundColor(initDark, initMode, initScheme))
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

    val currentAppearanceKey = "${ground.hashCode()}|$primaryFontId|$fallbackFontId|$schemeId"

    LaunchedEffect(pageLoadedTick, documentRevision) {
        if (!handle.pageReady || initializedRevision == documentRevision) return@LaunchedEffect
        initializedRevision = documentRevision
        initializedSavedCount = savedCount
        appliedJsMode = jsMode
        appliedWrap = wrapLines
        appliedAppearanceKey = currentAppearanceKey
        bridge.documentText = documentText
        webView.setBackgroundColor(viewerCanvasBackgroundColor(ground, jsMode, schemeId))
        val appearance = buildAppearanceJson(ground, primaryFontId, fallbackFontId, schemeId)
        val opts = buildInitOptionsJson(
            appearance, fileName, jsMode, wrapLines, editableAllowed, savedCount,
            docUrl = documentFile?.let { largeDocumentUrl(bridgeToken, documentRevision) },
            docEncoding = documentEncoding,
        )
        handle.eval("window.MokeViewer && window.MokeViewer.reloadDocument($opts);")
    }

    LaunchedEffect(pageLoadedTick, savedCount) {
        if (!handle.pageReady || savedCount == initializedSavedCount) return@LaunchedEffect
        initializedSavedCount = savedCount
        handle.eval("window.MokeViewer && window.MokeViewer.markSaved(${JSONObject.quote(restingJsMode)}, $savedCount);")
    }

    // The page can have left editing by itself. If the state did not follow, the page returns to it.
    LaunchedEffect(pageLoadedTick, jsMode, appliedJsMode) {
        webView.setBackgroundColor(viewerCanvasBackgroundColor(ground, jsMode, schemeId))
        if (!handle.pageReady || appliedJsMode == jsMode) return@LaunchedEffect
        appliedJsMode = jsMode
        handle.eval("window.MokeViewer && window.MokeViewer.setMode(${JSONObject.quote(jsMode)});")
    }

    LaunchedEffect(pageLoadedTick, wrapLines) {
        if (!handle.pageReady || appliedWrap == wrapLines) return@LaunchedEffect
        appliedWrap = wrapLines
        handle.eval("window.MokeViewer && window.MokeViewer.setWrap($wrapLines);")
    }

    LaunchedEffect(pageLoadedTick, currentAppearanceKey) {
        webView.setBackgroundColor(viewerCanvasBackgroundColor(ground, jsMode, schemeId))
        if (!handle.pageReady || appliedAppearanceKey == currentAppearanceKey) return@LaunchedEffect
        appliedAppearanceKey = currentAppearanceKey
        val appearance = buildAppearanceJson(ground, primaryFontId, fallbackFontId, schemeId)
        handle.eval("window.MokeViewer && window.MokeViewer.setAppearance($appearance);")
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

internal enum class SandboxRequestKind { DOCUMENT, NETWORK, FORBIDDEN }

private const val SANDBOX_HOST = "sandbox.moke.invalid"

/**
 * Classifies a request made by the untrusted HTML preview. Only the document itself is served from
 * the sandbox origin; other http(s) requests go to the network like a desktop browser, except
 * loopback targets, which could reach this app's local proxy leases and port forwards.
 */
internal fun classifyUntrustedHtmlRequest(scheme: String?, host: String?, path: String?): SandboxRequestKind {
    val s = scheme?.lowercase() ?: return SandboxRequestKind.FORBIDDEN
    val h = host?.lowercase()?.trimEnd('.').orEmpty()
    if (h == SANDBOX_HOST || h.endsWith(".moke.invalid")) {
        return if (s == "https" && h == SANDBOX_HOST && path == "/index.html") {
            SandboxRequestKind.DOCUMENT
        } else SandboxRequestKind.FORBIDDEN
    }
    if (s != "http" && s != "https") return SandboxRequestKind.FORBIDDEN
    if (h.isEmpty() || isLoopbackHost(h)) return SandboxRequestKind.FORBIDDEN
    return SandboxRequestKind.NETWORK
}

/** Loopback or unspecified host names and literals (Chromium hands over canonical hosts). Never queries DNS. */
internal fun isLoopbackHost(rawHost: String): Boolean {
    val host = rawHost.trim().lowercase().removePrefix("[").removeSuffix("]").trimEnd('.')
    if (host.isEmpty()) return false
    if (host == "localhost" || host.endsWith(".localhost")) return true
    val octets = host.split('.')
    if (octets.size == 4 && octets.all { o -> o.isNotEmpty() && o.length <= 3 && o.all(Char::isDigit) && o.toInt() <= 255 }) {
        val first = octets[0].toInt()
        return first == 127 || first == 0
    }
    if (':' in host) {
        // A ':'-containing name is only ever parsed as an IPv6 literal, never resolved.
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        return addr.isLoopbackAddress || addr.isAnyLocalAddress
    }
    return false
}

/** Best effort against names that resolve to loopback (e.g. wildcard DNS services). */
private fun resolvesToLoopback(host: String): Boolean {
    val addrs = runCatching { InetAddress.getAllByName(host) }.getOrNull() ?: return false
    return addrs.any { it.isLoopbackAddress || it.isAnyLocalAddress }
}

private fun clearSandboxWebState() {
    runCatching { WebStorage.getInstance().deleteOrigin(UNTRUSTED_SANDBOX_ORIGIN) }
    runCatching {
        val cookies = CookieManager.getInstance()
        cookies.getCookie(UNTRUSTED_SANDBOX_ORIGIN)?.split(';')?.forEach { pair ->
            val name = pair.substringBefore('=').trim()
            if (name.isNotEmpty()) cookies.setCookie(UNTRUSTED_SANDBOX_ORIGIN, "$name=; Max-Age=0")
        }
        cookies.flush()
    }
}

/** A page-initiated `alert` / `confirm` / `prompt` waiting for the user. */
internal class JsDialogRequest(
    val message: String,
    val kind: Kind,
    val defaultValue: String,
    private val result: JsResult,
) {
    enum class Kind { ALERT, CONFIRM, PROMPT }

    private var settled = false

    fun confirm(value: String) {
        if (settled) return
        settled = true
        if (result is JsPromptResult) result.confirm(value) else result.confirm()
    }

    fun cancel() {
        if (settled) return
        settled = true
        result.cancel()
    }
}

/** Dialogs a single page load may open before further ones are silently dismissed. */
private const val MAX_JS_DIALOGS_PER_PAGE = 3

/**
 * Full-featured preview of untrusted HTML, like opening the file in a desktop browser.
 *
 * Security invariants:
 * - NO `addJavascriptInterface` bridge is ever attached; no file or content access.
 * - Isolated origin `https://sandbox.moke.invalid/`; storage and cookies of that origin are cleared on dispose.
 * - JavaScript and external http(s) sub-resources are allowed; loopback targets are refused.
 * - Top-level navigation never leaves the document: user-gesture http(s) links open externally,
 *   gesture-less redirects are dropped.
 * - A renderer crash or OOM kill is reported through [onRenderProcessGone] and never kills the app.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun UntrustedHtmlPreviewWebView(
    searchHandle: UntrustedSearchHandle,
    documentKey: Any,
    charsetName: String,
    openDocument: () -> InputStream,
    searchQuery: String,
    onSearchState: (current: Int, total: Int) -> Unit,
    onRenderProcessGone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val currentSearchCb by rememberUpdatedState(onSearchState)
    val currentRenderGoneCb by rememberUpdatedState(onRenderProcessGone)
    val latestOpenDocument by rememberUpdatedState(openDocument)
    val latestCharset by rememberUpdatedState(charsetName)

    var pageLoaded by remember { mutableStateOf(false) }
    var jsDialog by remember { mutableStateOf<JsDialogRequest?>(null) }
    val dialogsThisPage = remember { intArrayOf(0) }

    fun offerDialog(request: JsDialogRequest): Boolean {
        if (jsDialog != null || dialogsThisPage[0] >= MAX_JS_DIALOGS_PER_PAGE) {
            request.cancel()
        } else {
            dialogsThisPage[0]++
            jsDialog = request
        }
        return true
    }

    val webView = remember {
        // Also clear at creation: a killed process never ran the dispose-time cleanup.
        clearSandboxWebState()
        WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            // Standard HTML documents expect a light browser canvas by default unless they style html/body themselves.
            setBackgroundColor(0xFFFCFBF8.toInt())
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                cacheMode = WebSettings.LOAD_NO_CACHE
                // Like opening a local file in a desktop browser: http: scripts and styles load too.
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                setGeolocationEnabled(false)
                mediaPlaybackRequiresUserGesture = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
            }
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            setFindListener { activeMatchOrdinal, numberOfMatches, isDoneCounting ->
                if (isDoneCounting) {
                    currentSearchCb(if (numberOfMatches > 0) activeMatchOrdinal + 1 else 0, numberOfMatches)
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean =
                    offerDialog(JsDialogRequest(message.orEmpty(), JsDialogRequest.Kind.ALERT, "", result))

                override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean =
                    offerDialog(JsDialogRequest(message.orEmpty(), JsDialogRequest.Kind.CONFIRM, "", result))

                override fun onJsPrompt(
                    view: WebView,
                    url: String?,
                    message: String?,
                    defaultValue: String?,
                    result: JsPromptResult,
                ): Boolean = offerDialog(
                    JsDialogRequest(message.orEmpty(), JsDialogRequest.Kind.PROMPT, defaultValue.orEmpty(), result),
                )

                override fun onJsBeforeUnload(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                    result.confirm()
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? {
                    val url = request.url
                    val kind = classifyUntrustedHtmlRequest(url.scheme, url.host, url.path)
                    // Navigations shouldOverrideUrlLoading never sees (form POSTs) must not replace the document.
                    if (request.isForMainFrame && kind != SandboxRequestKind.DOCUMENT) return stayOnDocumentResponse()
                    return when (kind) {
                        SandboxRequestKind.DOCUMENT -> try {
                            WebResourceResponse(
                                "text/html",
                                latestCharset,
                                200,
                                "OK",
                                mapOf("Cache-Control" to "no-store"),
                                latestOpenDocument(),
                            )
                        } catch (_: Throwable) {
                            forbiddenResponse()
                        }
                        SandboxRequestKind.NETWORK ->
                            if (resolvesToLoopback(url.host.orEmpty())) forbiddenResponse() else null
                        SandboxRequestKind.FORBIDDEN -> forbiddenResponse()
                    }
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val uri = request.url
                    val scheme = uri?.scheme?.lowercase()
                    if (!request.isForMainFrame) {
                        // Embedded frames (players, widgets) load like in a browser; their requests are still filtered above.
                        return scheme !in setOf("http", "https", "about", "data", "blob")
                    }
                    val isSandboxSelf = scheme == "https" && uri.host.equals(SANDBOX_HOST, ignoreCase = true)
                    if (isSandboxSelf && uri.path == "/index.html") return false
                    if (!isSandboxSelf && request.hasGesture() && (scheme == "http" || scheme == "https")) {
                        openWebUrl(context, uri.toString())
                    }
                    return true
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                    // The dialog budget is per page load, including the page reloading itself.
                    if (url == UNTRUSTED_HTML_URL) dialogsThisPage[0] = 0
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (url == UNTRUSTED_HTML_URL) {
                        pageLoaded = true
                    }
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    searchHandle.webView = null
                    currentRenderGoneCb()
                    return true
                }
            }
            searchHandle.webView = this
        }
    }

    DisposableEffect(webView) {
        searchHandle.webView = webView
        onDispose {
            searchHandle.webView = null
            jsDialog?.cancel()
            runCatching {
                webView.setFindListener(null)
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.destroy()
            }
            clearSandboxWebState()
        }
    }

    LaunchedEffect(documentKey) {
        jsDialog?.cancel()
        jsDialog = null
        dialogsThisPage[0] = 0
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

    jsDialog?.let { request ->
        PageScriptDialog(request = request, onDone = { jsDialog = null })
    }
}

@Composable
private fun PageScriptDialog(request: JsDialogRequest, onDone: () -> Unit) {
    var value by remember(request) { mutableStateOf(request.defaultValue) }
    MokeDialog(
        onDismissRequest = { request.cancel(); onDone() },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    request.message,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                )
                if (request.kind == JsDialogRequest.Kind.PROMPT) {
                    MokeTextField(
                        value = value,
                        onValueChange = { value = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { request.confirm(value); onDone() }) {
                Text(stringResource(R.string.action_ok))
            }
        },
        dismissButton = if (request.kind == JsDialogRequest.Kind.ALERT) null else {
            { TextButton(onClick = { request.cancel(); onDone() }) { Text(stringResource(R.string.action_cancel)) } }
        },
    )
}

/**
 * Untrusted SVG image preview sandbox (`javaScriptEnabled = false`, NO bridge, rendered via `<img>`
 * with pinch-to-zoom). The SVG is read from its private cache file, never held in the Java heap.
 */
@Composable
internal fun UntrustedSvgPreviewWebView(
    svgFile: File,
    documentRevision: Int,
    ground: ViewerGround,
    onRenderProcessGone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val latestSvgFile by rememberUpdatedState(svgFile)
    val currentRenderGoneCb by rememberUpdatedState(onRenderProcessGone)
    val bgHex = ground.backgroundHex
    val wrapperHtml = remember(bgHex, documentRevision) {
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
          <img src="https://sandbox.moke.invalid/image.svg?rev=$documentRevision" alt="">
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
            setBackgroundColor(ground.background)
            settings.apply {
                javaScriptEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                domStorageEnabled = false
                cacheMode = WebSettings.LOAD_NO_CACHE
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
                    if (url.scheme != "https" || url.host != SANDBOX_HOST) {
                        return forbiddenResponse()
                    }
                    return try {
                        when (url.path) {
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
                                FileInputStream(latestSvgFile),
                            )
                            else -> forbiddenResponse()
                        }
                    } catch (_: Throwable) {
                        forbiddenResponse()
                    }
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    currentRenderGoneCb()
                    return true
                }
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

    LaunchedEffect(documentRevision, svgFile, ground) {
        wrapperHolder[0] = wrapperHtml
        webView.setBackgroundColor(ground.background)
        webView.loadUrl(UNTRUSTED_SVG_URL)
    }

    AndroidView(factory = { webView }, modifier = modifier)
}
