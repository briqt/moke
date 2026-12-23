package com.briqt.moke.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.core.graphics.createBitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes
import java.io.File
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val MAX_BITMAP_DIMENSION = 4096
private const val PDF_CACHE_MAX_BYTES = 24 * 1024 * 1024

internal fun computeSampleSize(width: Int, height: Int, maxDim: Int = MAX_BITMAP_DIMENSION): Int {
    var sample = 1
    while (width / sample > maxDim || height / sample > maxDim) {
        sample *= 2
    }
    return sample
}

private fun clampPanOffset(offset: Offset, scale: Float, container: IntSize): Offset {
    if (scale <= 1f || container.width <= 0 || container.height <= 0) return Offset.Zero
    val maxX = (container.width * (scale - 1f)) / 2f
    val maxY = (container.height * (scale - 1f)) / 2f
    return Offset(
        x = offset.x.coerceIn(-maxX, maxX),
        y = offset.y.coerceIn(-maxY, maxY),
    )
}

private sealed interface BitmapDecodeState {
    data object Loading : BitmapDecodeState
    data class Ready(val bitmap: ImageBitmap) : BitmapDecodeState
    data object Failed : BitmapDecodeState
}

@Composable
internal fun ZoomableBitmapViewer(
    file: File,
    description: String,
    onDownload: () -> Unit,
    onOpenExternal: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by produceState<BitmapDecodeState>(initialValue = BitmapDecodeState.Loading, key1 = file.absolutePath) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    return@runCatching BitmapDecodeState.Failed
                }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val decoded = BitmapFactory.decodeFile(file.absolutePath, opts)
                if (decoded != null) BitmapDecodeState.Ready(decoded.asImageBitmap()) else BitmapDecodeState.Failed
            }.getOrDefault(BitmapDecodeState.Failed)
        }
    }

    when (val s = state) {
        BitmapDecodeState.Loading -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        BitmapDecodeState.Failed -> MediaDecodeErrorCard(
            message = stringResource(R.string.viewer_image_decode_failed),
            onDownload = onDownload,
            onOpenExternal = onOpenExternal,
            modifier = modifier,
        )
        is BitmapDecodeState.Ready -> {
            var scale by remember(file.absolutePath) { mutableFloatStateOf(1f) }
            var offset by remember(file.absolutePath) { mutableStateOf(Offset.Zero) }
            var containerSize by remember { mutableStateOf(IntSize.Zero) }

            Box(
                modifier = modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .onSizeChanged {
                        containerSize = it
                        offset = clampPanOffset(offset, scale, it)
                    }
                    .pointerInput(file.absolutePath) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.05f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2.5f
                                    offset = Offset.Zero
                                }
                            },
                        )
                    }
                    .pointerInput(file.absolutePath) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val nextScale = (scale * zoom).coerceIn(1f, 5f)
                            val nextOffset = if (nextScale <= 1.01f) {
                                Offset.Zero
                            } else {
                                clampPanOffset(offset + pan, nextScale, containerSize)
                            }
                            scale = nextScale
                            offset = nextOffset
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = s.bitmap,
                    contentDescription = description,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                )
            }
        }
    }
}

private class PdfSessionHandle(
    private val pfd: ParcelFileDescriptor,
    private val renderer: PdfRenderer,
) {
    val mutex = Mutex()
    private var closed = false
    val pageCount: Int = renderer.pageCount

    suspend fun pageRatios(): List<Float> = mutex.withLock {
        if (closed) return emptyList()
        List(pageCount) { index ->
            renderer.openPage(index).use { page ->
                val w = page.width.coerceAtLeast(1).toFloat()
                val h = page.height.coerceAtLeast(1).toFloat()
                w / h
            }
        }
    }

    suspend fun renderPage(index: Int, targetWidthPx: Int): Bitmap? = mutex.withLock {
        if (closed || index !in 0 until pageCount) return null
        renderer.openPage(index).use { page ->
            val srcW = page.width.coerceAtLeast(1)
            val srcH = page.height.coerceAtLeast(1)
            val renderW = targetWidthPx.coerceIn(256, MAX_BITMAP_DIMENSION)
            val renderH = ((renderW.toLong() * srcH) / srcW).toInt().coerceIn(1, MAX_BITMAP_DIMENSION)
            val bmp = createBitmap(renderW, renderH)
            bmp.eraseColor(android.graphics.Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bmp
        }
    }

    suspend fun close() = mutex.withLock {
        if (closed) return@withLock
        closed = true
        runCatching { renderer.close() }
        runCatching { pfd.close() }
    }
}

private data class PdfMeta(val handle: PdfSessionHandle, val ratios: List<Float>)

private sealed interface PdfLoadState {
    data object Loading : PdfLoadState
    data class Ready(val meta: PdfMeta) : PdfLoadState
    data object Failed : PdfLoadState
}

private class PdfLifecycleGate {
    private val lock = Any()
    private var disposed = false
    private var handle: PdfSessionHandle? = null

    fun attachIfAlive(candidate: PdfSessionHandle): Boolean = synchronized(lock) {
        if (disposed) {
            false
        } else {
            handle = candidate
            true
        }
    }

    fun markDisposedAndTake(): PdfSessionHandle? = synchronized(lock) {
        disposed = true
        val h = handle
        handle = null
        h
    }
}

@Composable
internal fun PdfDocumentViewer(
    file: File,
    onDownload: () -> Unit,
    onOpenExternal: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val lifecycleGate = remember(file.absolutePath) { PdfLifecycleGate() }
    var loadState by remember(file.absolutePath) { mutableStateOf<PdfLoadState>(PdfLoadState.Loading) }

    val pageCache = remember(file.absolutePath) {
        object : LruCache<String, Bitmap>(PDF_CACHE_MAX_BYTES) {
            override fun sizeOf(key: String, value: Bitmap): Int = max(1, value.allocationByteCount)
        }
    }

    LaunchedEffect(file.absolutePath) {
        loadState = PdfLoadState.Loading
        val opened = withContext(Dispatchers.IO) {
            runCatching {
                val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                val renderer = try {
                    PdfRenderer(pfd)
                } catch (t: Throwable) {
                    runCatching { pfd.close() }
                    throw t
                }
                val handle = PdfSessionHandle(pfd, renderer)
                val ratios = try {
                    handle.pageRatios()
                } catch (t: Throwable) {
                    handle.close()
                    throw t
                }
                if (ratios.isEmpty() || !lifecycleGate.attachIfAlive(handle)) {
                    handle.close()
                    null
                } else {
                    PdfMeta(handle, ratios)
                }
            }.getOrNull()
        }
        loadState = if (opened != null) PdfLoadState.Ready(opened) else PdfLoadState.Failed
    }

    DisposableEffect(file.absolutePath) {
        onDispose {
            val h = lifecycleGate.markDisposedAndTake()
            pageCache.evictAll()
            if (h != null) {
                Thread({ kotlinx.coroutines.runBlocking { h.close() } }, "moke-pdf-close").start()
            }
        }
    }

    when (val s = loadState) {
        PdfLoadState.Loading -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        PdfLoadState.Failed -> MediaDecodeErrorCard(
            message = stringResource(R.string.viewer_pdf_open_failed),
            onDownload = onDownload,
            onOpenExternal = onOpenExternal,
            modifier = modifier,
        )
        is PdfLoadState.Ready -> {
            val meta = s.meta
            val listState = rememberLazyListState()
            val currentPage by remember {
                derivedStateOf { (listState.firstVisibleItemIndex + 1).coerceIn(1, meta.ratios.size) }
            }
            var scale by remember(file.absolutePath) { mutableFloatStateOf(1f) }
            var panX by remember(file.absolutePath) { mutableFloatStateOf(0f) }
            var containerSize by remember { mutableStateOf(IntSize.Zero) }
            val density = LocalDensity.current
            val baseRenderWidthPx = remember(containerSize.width, scale, density) {
                val rawWidth = if (containerSize.width > 0) containerSize.width else with(density) { 360.dp.roundToPx() }
                val hiResMultiplier = if (scale > 1.6f) 2 else 1
                (rawWidth * hiResMultiplier).coerceIn(512, MAX_BITMAP_DIMENSION)
            }

            Box(
                modifier = modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .onSizeChanged { containerSize = it }
                    .pointerInput(file.absolutePath) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.05f) {
                                    scale = 1f
                                    panX = 0f
                                } else {
                                    scale = 2.2f
                                    panX = 0f
                                }
                            },
                        )
                    }
                    .pointerInput(file.absolutePath) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            if (zoom != 1f || scale > 1.01f) {
                                val nextScale = (scale * zoom).coerceIn(1f, 4f)
                                val maxX = if (nextScale > 1f) (containerSize.width * (nextScale - 1f)) / 2f else 0f
                                scale = nextScale
                                panX = if (nextScale <= 1.01f) 0f else (panX + pan.x).coerceIn(-maxX, maxX)
                            }
                        }
                    },
            ) {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(vertical = 12.dp, horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = panX
                        },
                ) {
                    items(meta.ratios.size, key = { it }) { pageIndex ->
                        CenteredItem(maxWidth = MokeDimens.contentMaxWidth) {
                            PdfPageItem(
                                handle = meta.handle,
                                cache = pageCache,
                                pageIndex = pageIndex,
                                aspectRatio = meta.ratios[pageIndex],
                                renderWidthPx = baseRenderWidthPx,
                            )
                        }
                    }
                }

                Surface(
                    color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.88f),
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    shape = MokeShapes.floating,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 16.dp),
                ) {
                    Text(
                        text = "$currentPage / ${meta.ratios.size}",
                        fontFamily = MokeMono,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PdfPageItem(
    handle: PdfSessionHandle,
    cache: LruCache<String, Bitmap>,
    pageIndex: Int,
    aspectRatio: Float,
    renderWidthPx: Int,
) {
    val cacheKey = "$pageIndex@$renderWidthPx"
    val bitmap by produceState<Bitmap?>(initialValue = cache.get(cacheKey), key1 = cacheKey) {
        val cached = cache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            value = cached
            return@produceState
        }
        val rendered = withContext(Dispatchers.IO) {
            runCatching { handle.renderPage(pageIndex, renderWidthPx) }.getOrNull()
        }
        if (rendered != null) {
            cache.put(cacheKey, rendered)
            value = rendered
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(aspectRatio.coerceIn(0.2f, 5f))
            .background(Color.White),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = bitmap
        if (bmp != null && !bmp.isRecycled) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = stringResource(R.string.viewer_pdf_page, pageIndex + 1),
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            CircularProgressIndicator(modifier = Modifier.padding(16.dp))
        }
    }
}

@Composable
private fun MediaDecodeErrorCard(
    message: String,
    onDownload: () -> Unit,
    onOpenExternal: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier
                .widthIn(max = 420.dp)
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(onClick = onDownload) {
                    Text(stringResource(R.string.files_download))
                }
                TextButton(onClick = onOpenExternal) {
                    Text(stringResource(R.string.files_open_external))
                }
            }
        }
    }
}
