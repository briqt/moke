package com.briqt.moke.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.WrapText
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.VerticalAlignBottom
import androidx.compose.material.icons.filled.VerticalAlignTop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.FontCatalog
import com.briqt.moke.terminal.TerminalThemes
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.RemoteFileSnapshot
import com.briqt.moke.terminal.sftp.RemotePath
import com.briqt.moke.terminal.sftp.TextCharset
import com.briqt.moke.terminal.sftp.ViewerFormat
import com.briqt.moke.terminal.sftp.webLabel
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.ui.theme.mokeTextFieldColors
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileViewerScreen(
    state: FileViewerUiState,
    hostId: String,
    primaryFontId: String = FontCatalog.DEFAULT_ID,
    fallbackFontId: String = "",
    schemeId: String = TerminalThemes.DEFAULT_ID,
    openFontStream: (String) -> InputStream? = { null },
    onRetry: () -> Unit,
    onRefresh: () -> Unit = onRetry,
    onContinuePreview: () -> Unit = {},
    /** Returns false when no confirmation card exists to fall back to; the screen then closes. */
    onCancelLargePreview: () -> Boolean = { false },
    onLoadTail: () -> Unit,
    onSetDocMode: (DocViewMode) -> Unit,
    onToggleWrap: () -> Unit,
    onEditorState: (savedCount: Int, dirty: Boolean, canUndo: Boolean, canRedo: Boolean) -> Unit,
    /** The editor shows what save number `savedCount` wrote and has stopped taking input. */
    onSavedShown: (savedCount: Int) -> Unit,
    /** The renderer died while editing, and the draft with it. */
    onEditorLost: () -> Unit,
    onSave: (String) -> Unit,
    onConfirmConflictOverwrite: (Long) -> Unit,
    onDismissConflict: (Long) -> Unit,
    onClearSaveError: () -> Unit,
    onDownload: (RemoteFileSnapshot) -> Unit,
    onDownloadExternal: suspend (remotePath: String, fileName: String) -> File?,
    onRecover: (NetworkRecovery) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val darkTheme = MaterialTheme.colorScheme.background.luminance() < 0.5f

    val trustedHandle = remember { TrustedViewerHandle() }
    val untrustedSearchHandle = remember { UntrustedSearchHandle() }

    var menuOpen by remember { mutableStateOf(false) }
    var searchOpen by remember(state.path) { mutableStateOf(false) }
    var searchQuery by remember(state.path) { mutableStateOf("") }
    var searchCurrent by remember(state.path) { mutableIntStateOf(0) }
    var searchTotal by remember(state.path) { mutableIntStateOf(0) }

    var pendingDiscardTarget by remember { mutableStateOf<DiscardTarget?>(null) }

    val content = state.content
    // A crashed WebView renderer (or a large document that failed to load) is replaced by a fallback
    // card until the document is loaded again. A save publishes other content without loading anything.
    var rendererGone by remember(state.path, state.documentRevision) { mutableStateOf(false) }
    val isEditing = content is RemoteFileContent.Text && state.docMode == DocViewMode.EDIT
    val contentFormat = when (content) {
        is RemoteFileContent.Text -> content.format
        is RemoteFileContent.LargeText -> content.format
        else -> null
    }
    val isUntrustedHtmlPreview = contentFormat == ViewerFormat.HTML && state.docMode == DocViewMode.PREVIEW
    val hasPreviewToggle = (content is RemoteFileContent.Text &&
        (content.format == ViewerFormat.MARKDOWN || content.format == ViewerFormat.HTML)) ||
        (content is RemoteFileContent.LargeText && content.format == ViewerFormat.HTML)

    val isTextual = content is RemoteFileContent.Text || content is RemoteFileContent.TailText ||
        content is RemoteFileContent.LargeText
    val supportsSearch = isTextual && !rendererGone
    val supportsWrap = !rendererGone && (
        ((content is RemoteFileContent.Text || content is RemoteFileContent.LargeText) &&
            state.docMode != DocViewMode.PREVIEW) ||
            content is RemoteFileContent.TailText
        )
    val supportsJump = isTextual && !rendererGone

    fun jumpTo(toEnd: Boolean) {
        if (isUntrustedHtmlPreview) untrustedSearchHandle.scrollToEdge(toEnd) else trustedHandle.scrollToEdge(toEnd)
    }

    fun cancelLoading() {
        if (!onCancelLargePreview()) {
            keyboard?.hide()
            onBack()
        }
    }

    fun requestModeSwitch(target: DocViewMode) {
        if (state.saving || state.refreshing || state.loading || target == state.docMode) return
        if (isEditing && state.unsaved) {
            pendingDiscardTarget = DiscardTarget.SwitchMode(target)
        } else {
            keyboard?.hide()
            onSetDocMode(target)
        }
    }

    fun closeSearch() {
        searchOpen = false
        searchQuery = ""
        searchCurrent = 0
        searchTotal = 0
    }

    fun requestBack() {
        if (state.saving) return
        when {
            searchOpen -> closeSearch()
            isEditing && state.unsaved -> pendingDiscardTarget = DiscardTarget.SwitchMode(state.modeBeforeEdit)
            isEditing -> {
                keyboard?.hide()
                onSetDocMode(state.modeBeforeEdit)
            }
            else -> {
                keyboard?.hide()
                onBack()
            }
        }
    }

    fun triggerOpenExternal(remotePath: String, fileName: String) {
        if (state.sharingExternal || state.loading || state.refreshing || state.saving) return
        scope.launch {
            val cached = onDownloadExternal(remotePath, fileName) ?: return@launch
            openReadOnlyExternalFile(context, cached, fileName)
        }
    }

    BackHandler(onBack = ::requestBack)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            state.name.ifBlank { RemotePath.name(state.path) },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val subtitle = viewerSubtitle(content)
                        if (subtitle.isNotBlank()) {
                            Text(
                                subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = MokeMono,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = ::requestBack, enabled = !state.saving) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
                actions = {
                    if (isEditing) {
                        IconButton(
                            onClick = { trustedHandle.undo() },
                            enabled = state.canUndo,
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.Undo,
                                contentDescription = stringResource(R.string.viewer_action_undo),
                            )
                        }
                        IconButton(
                            onClick = { trustedHandle.redo() },
                            enabled = state.canRedo,
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.Redo,
                                contentDescription = stringResource(R.string.viewer_action_redo),
                            )
                        }
                        Box {
                            IconButton(onClick = { menuOpen = true }, enabled = !state.saving) {
                                Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.action_more))
                            }
                            MokeDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.viewer_action_find)) },
                                    leadingIcon = { Icon(Icons.Filled.Search, null, Modifier.size(20.dp)) },
                                    onClick = { menuOpen = false; searchOpen = true },
                                )
                                JumpMenuItems(onJump = { toEnd -> menuOpen = false; jumpTo(toEnd) })
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.viewer_wrap_lines)) },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.WrapText, null, Modifier.size(20.dp)) },
                                    trailingIcon = if (state.wrapLines) {
                                        { Icon(Icons.Filled.Check, null, Modifier.size(18.dp)) }
                                    } else null,
                                    onClick = { menuOpen = false; onToggleWrap() },
                                )
                            }
                        }
                        TextButton(
                            onClick = {
                                keyboard?.hide()
                                trustedHandle.requestSave()
                            },
                            enabled = state.canSave,
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Text(stringResource(if (state.saving) R.string.action_saving else R.string.action_save))
                        }
                    } else {
                        if (hasPreviewToggle && !rendererGone) {
                            val showingPreview = state.docMode == DocViewMode.PREVIEW
                            IconButton(
                                onClick = {
                                    requestModeSwitch(if (showingPreview) DocViewMode.SOURCE else DocViewMode.PREVIEW)
                                },
                                enabled = !state.loading && !state.refreshing,
                            ) {
                                Icon(
                                    if (showingPreview) Icons.Filled.Code else Icons.Filled.Visibility,
                                    contentDescription = stringResource(
                                        if (showingPreview) R.string.viewer_mode_source else R.string.viewer_mode_preview
                                    ),
                                )
                            }
                        }
                        if (supportsSearch) {
                            IconButton(onClick = { if (searchOpen) closeSearch() else searchOpen = true }) {
                                Icon(Icons.Filled.Search, contentDescription = stringResource(R.string.viewer_action_find))
                            }
                        }
                        if (content is RemoteFileContent.TailText) {
                            IconButton(onClick = onLoadTail, enabled = !state.loading && !state.refreshing) {
                                Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.action_refresh))
                            }
                        }
                        if (content is RemoteFileContent.Text && content.decoded.canEdit) {
                            IconButton(
                                onClick = { requestModeSwitch(DocViewMode.EDIT) },
                                enabled = !rendererGone && !state.loading && !state.refreshing && content.snapshot.evidence != null,
                            ) {
                                Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.viewer_mode_edit))
                            }
                        }
                        if (content != null) {
                            Box {
                                IconButton(onClick = { menuOpen = true }) {
                                    Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.action_more))
                                }
                                MokeDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                    if (content !is RemoteFileContent.TailText) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.action_refresh)) },
                                            leadingIcon = { Icon(Icons.Filled.Refresh, null, Modifier.size(20.dp)) },
                                            enabled = !state.loading && !state.refreshing && !state.saving,
                                            onClick = { menuOpen = false; onRefresh() },
                                        )
                                        HorizontalDivider()
                                    }
                                    if (supportsJump) {
                                        JumpMenuItems(onJump = { toEnd -> menuOpen = false; jumpTo(toEnd) })
                                        HorizontalDivider()
                                    }
                                    if (supportsWrap) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.viewer_wrap_lines)) },
                                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.WrapText, null, Modifier.size(20.dp)) },
                                            trailingIcon = if (state.wrapLines) {
                                                { Icon(Icons.Filled.Check, null, Modifier.size(18.dp)) }
                                            } else null,
                                            onClick = { menuOpen = false; onToggleWrap() },
                                        )
                                        HorizontalDivider()
                                    }
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.files_download)) },
                                        leadingIcon = { Icon(Icons.Filled.Download, null, Modifier.size(20.dp)) },
                                        onClick = { menuOpen = false; onDownload(content.snapshot) },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.files_open_external)) },
                                        leadingIcon = { Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(20.dp)) },
                                        enabled = !state.sharingExternal && !state.loading && !state.refreshing && !state.saving,
                                        onClick = {
                                            menuOpen = false
                                            triggerOpenExternal(content.snapshot.path, content.snapshot.name)
                                        },
                                    )
                                }
                            }
                        }
                    }
                },
                expandedHeight = MokeDimens.topBarHeight,
                colors = mokeTopBarColors(),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding(),
        ) {
            HorizontalDivider()

            val bannerError = state.saveError.ifBlank { if (content != null) state.error else "" }
            if (bannerError.isNotBlank()) {
                Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
                    CenteredItem {
                        Row(
                            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                bannerError,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(onClick = onClearSaveError) {
                                Icon(
                                    Icons.Filled.Close,
                                    contentDescription = stringResource(R.string.action_close),
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }

            if (content is RemoteFileContent.Text && !content.decoded.canEdit) {
                ViewerNoticeBanner(text = stringResource(R.string.viewer_lossy_readonly_notice))
            } else if (content is RemoteFileContent.LargeText) {
                ViewerNoticeBanner(
                    text = stringResource(
                        when {
                            content.charset == TextCharset.LOSSY_UTF8 -> R.string.viewer_lossy_readonly_notice
                            content.format == ViewerFormat.MARKDOWN -> R.string.viewer_large_markdown_notice
                            else -> R.string.viewer_large_readonly_notice
                        }
                    ),
                )
            } else if (content is RemoteFileContent.TailText) {
                ViewerNoticeBanner(
                    text = stringResource(R.string.viewer_tail_banner),
                    actionLabel = stringResource(R.string.files_download),
                    onAction = { onDownload(content.snapshot) },
                )
            }

            if (searchOpen && supportsSearch) {
                ViewerSearchBar(
                    query = searchQuery,
                    current = searchCurrent,
                    total = searchTotal,
                    onQueryChange = {
                        searchQuery = it
                        if (it.isEmpty()) {
                            searchCurrent = 0
                            searchTotal = 0
                        }
                    },
                    onPrev = {
                        if (isUntrustedHtmlPreview) untrustedSearchHandle.findPrev() else trustedHandle.findPrev()
                    },
                    onNext = {
                        if (isUntrustedHtmlPreview) untrustedSearchHandle.findNext() else trustedHandle.findNext()
                    },
                    onClose = {
                        searchOpen = false
                        searchQuery = ""
                        searchCurrent = 0
                        searchTotal = 0
                    },
                )
                HorizontalDivider()
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    state.loading && content == null -> ViewerLoadingState(
                        loadedBytes = state.loadedBytes,
                        totalBytes = state.totalBytes,
                        onCancel = ::cancelLoading,
                    )
                    state.error.isNotBlank() && content == null -> ViewerErrorState(
                        error = state.error,
                        hostId = hostId,
                        recovery = state.recovery,
                        onRetry = onRetry,
                        onRecover = onRecover,
                    )
                    rendererGone && content != null -> {
                        // A page that crashes its renderer would crash again on retry: offer its source instead.
                        val lost = state.unsaved && !state.saving
                        val canShowSource = hasPreviewToggle && state.docMode == DocViewMode.PREVIEW && !state.unsaved
                        val download = InfoAction(stringResource(R.string.files_download)) { onDownload(content.snapshot) }
                        FileMetadataInfoCard(
                            snapshot = content.snapshot,
                            message = stringResource(if (lost) R.string.viewer_editor_gone_message else R.string.viewer_render_gone_message),
                            primary = InfoAction(
                                stringResource(if (lost) R.string.viewer_read_again else R.string.action_retry),
                                enabled = !state.saving, onClick = onRetry,
                            ),
                            secondary = if (canShowSource) {
                                InfoAction(stringResource(R.string.viewer_mode_source)) {
                                    rendererGone = false
                                    onSetDocMode(DocViewMode.SOURCE)
                                }
                            } else download,
                            others = listOfNotNull(
                                if (canShowSource) download else null,
                                InfoAction(stringResource(R.string.files_open_external), enabled = !state.sharingExternal) {
                                    triggerOpenExternal(content.snapshot.path, content.snapshot.name)
                                },
                            ),
                        )
                    }
                    content is RemoteFileContent.Text -> {
                        if (isUntrustedHtmlPreview) {
                            val html = content.decoded.text
                            UntrustedHtmlPreviewWebView(
                                searchHandle = untrustedSearchHandle,
                                documentKey = Pair(state.documentRevision, html),
                                charsetName = "utf-8",
                                openDocument = { ByteArrayInputStream(html.toByteArray(Charsets.UTF_8)) },
                                searchQuery = if (searchOpen) searchQuery else "",
                                onSearchState = { cur, tot -> searchCurrent = cur; searchTotal = tot },
                                onRenderProcessGone = { rendererGone = true },
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            TrustedCodeViewerWebView(
                                handle = trustedHandle,
                                documentText = content.decoded.text,
                                documentRevision = state.documentRevision,
                                savedCount = state.savedCount,
                                fileName = content.snapshot.name,
                                jsMode = jsModeOf(content, state.docMode),
                                editableAllowed = content.decoded.canEdit,
                                wrapLines = state.wrapLines,
                                darkTheme = darkTheme,
                                primaryFontId = primaryFontId,
                                fallbackFontId = fallbackFontId,
                                schemeId = schemeId,
                                openFontStream = openFontStream,
                                searchQuery = if (searchOpen) searchQuery else "",
                                onEditorState = onEditorState,
                                onSearchState = { cur, tot -> searchCurrent = cur; searchTotal = tot },
                                onSubmitSave = onSave,
                                modifier = Modifier.fillMaxSize(),
                                onRenderProcessGone = { rendererGone = true; onEditorLost() },
                                restingJsMode = jsModeOf(content, state.modeBeforeEdit),
                                onSavedShown = onSavedShown,
                            )
                        }
                    }
                    content is RemoteFileContent.LargeText -> {
                        val file = content.localCacheFile
                        if (isUntrustedHtmlPreview) {
                            UntrustedHtmlPreviewWebView(
                                searchHandle = untrustedSearchHandle,
                                documentKey = Pair(state.documentRevision, file.path),
                                charsetName = content.charset.webLabel,
                                openDocument = { FileInputStream(file) },
                                searchQuery = if (searchOpen) searchQuery else "",
                                onSearchState = { cur, tot -> searchCurrent = cur; searchTotal = tot },
                                onRenderProcessGone = { rendererGone = true },
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            TrustedCodeViewerWebView(
                                handle = trustedHandle,
                                documentText = "",
                                documentRevision = state.documentRevision,
                                savedCount = 0,
                                fileName = content.snapshot.name,
                                jsMode = "code",
                                editableAllowed = false,
                                wrapLines = state.wrapLines,
                                darkTheme = darkTheme,
                                primaryFontId = primaryFontId,
                                fallbackFontId = fallbackFontId,
                                schemeId = schemeId,
                                openFontStream = openFontStream,
                                searchQuery = if (searchOpen) searchQuery else "",
                                onEditorState = { _, _, _, _ -> },
                                onSearchState = { cur, tot -> searchCurrent = cur; searchTotal = tot },
                                onSubmitSave = {},
                                modifier = Modifier.fillMaxSize(),
                                documentFile = file,
                                documentEncoding = content.charset.webLabel,
                                onRenderProcessGone = { rendererGone = true },
                                onDocumentLoadFailed = { rendererGone = true },
                            )
                        }
                    }
                    content is RemoteFileContent.TailText -> {
                        TrustedCodeViewerWebView(
                            handle = trustedHandle,
                            documentText = content.text,
                            documentRevision = state.documentRevision,
                            savedCount = 0,
                            fileName = content.snapshot.name,
                            jsMode = "code",
                            editableAllowed = false,
                            wrapLines = state.wrapLines,
                            darkTheme = darkTheme,
                            primaryFontId = primaryFontId,
                            fallbackFontId = fallbackFontId,
                            schemeId = schemeId,
                            openFontStream = openFontStream,
                            searchQuery = if (searchOpen) searchQuery else "",
                            onEditorState = { _, _, _, _ -> },
                            onSearchState = { cur, tot -> searchCurrent = cur; searchTotal = tot },
                            onSubmitSave = {},
                            modifier = Modifier.fillMaxSize(),
                            onRenderProcessGone = { rendererGone = true },
                        )
                    }
                    content is RemoteFileContent.BitmapImage -> {
                        ZoomableBitmapViewer(
                            file = content.localCacheFile,
                            onDownload = { onDownload(content.snapshot) },
                            onOpenExternal = { triggerOpenExternal(content.snapshot.path, content.snapshot.name) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    content is RemoteFileContent.SvgImage -> {
                        UntrustedSvgPreviewWebView(
                            svgFile = content.localCacheFile,
                            documentRevision = state.documentRevision,
                            darkTheme = darkTheme,
                            onRenderProcessGone = { rendererGone = true },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    content is RemoteFileContent.PdfDocument -> {
                        PdfDocumentViewer(
                            file = content.localCacheFile,
                            onDownload = { onDownload(content.snapshot) },
                            onOpenExternal = { triggerOpenExternal(content.snapshot.path, content.snapshot.name) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    content is RemoteFileContent.Binary -> FileMetadataInfoCard(
                        snapshot = content.snapshot,
                        message = stringResource(R.string.viewer_binary_message),
                        primary = InfoAction(stringResource(R.string.files_download)) { onDownload(content.snapshot) },
                        secondary = InfoAction(stringResource(R.string.files_open_external), enabled = !state.sharingExternal) {
                            triggerOpenExternal(content.snapshot.path, content.snapshot.name)
                        },
                    )
                    content is RemoteFileContent.ConfirmLargePreview -> FileMetadataInfoCard(
                        snapshot = content.snapshot,
                        message = stringResource(
                            R.string.viewer_confirm_large_message,
                            RemotePath.formatSize(content.snapshot.size),
                        ),
                        primary = InfoAction(stringResource(R.string.viewer_continue_preview), onClick = onContinuePreview),
                        secondary = if (content.isText) {
                            InfoAction(stringResource(R.string.viewer_view_tail_512k), onClick = onLoadTail)
                        } else {
                            InfoAction(stringResource(R.string.files_download)) { onDownload(content.snapshot) }
                        },
                        others = listOfNotNull(
                            if (content.isText) {
                                InfoAction(stringResource(R.string.files_download)) { onDownload(content.snapshot) }
                            } else null,
                            InfoAction(stringResource(R.string.files_open_external), enabled = !state.sharingExternal) {
                                triggerOpenExternal(content.snapshot.path, content.snapshot.name)
                            },
                        ),
                    )
                    content is RemoteFileContent.OversizedText -> FileMetadataInfoCard(
                        snapshot = content.snapshot,
                        message = stringResource(
                            R.string.viewer_oversized_text_message,
                            formatLimit(content.limitBytes),
                        ),
                        primary = InfoAction(stringResource(R.string.viewer_view_tail_512k), onClick = onLoadTail),
                        secondary = InfoAction(stringResource(R.string.files_download)) { onDownload(content.snapshot) },
                        others = listOf(
                            InfoAction(stringResource(R.string.files_open_external), enabled = !state.sharingExternal) {
                                triggerOpenExternal(content.snapshot.path, content.snapshot.name)
                            },
                        ),
                    )
                    content is RemoteFileContent.OversizedMedia -> FileMetadataInfoCard(
                        snapshot = content.snapshot,
                        message = stringResource(
                            R.string.viewer_oversized_media_message,
                            formatLimit(content.limitBytes),
                        ),
                        primary = InfoAction(stringResource(R.string.files_download)) { onDownload(content.snapshot) },
                        secondary = InfoAction(stringResource(R.string.files_open_external), enabled = !state.sharingExternal) {
                            triggerOpenExternal(content.snapshot.path, content.snapshot.name)
                        },
                    )
                }
            }
        }
    }

    pendingDiscardTarget?.let { target ->
        ConfirmDialog(
            title = stringResource(R.string.editor_discard_title),
            message = stringResource(R.string.editor_discard_message),
            confirmLabel = stringResource(R.string.action_discard_changes),
            dismissLabel = stringResource(R.string.action_keep_editing),
            destructive = true,
            onConfirm = {
                pendingDiscardTarget = null
                keyboard?.hide()
                when (target) {
                    is DiscardTarget.SwitchMode -> {
                        if (content is RemoteFileContent.Text) trustedHandle.discardEdits(jsModeOf(content, target.mode))
                        onSetDocMode(target.mode)
                    }
                }
            },
            onDismiss = { pendingDiscardTarget = null },
        )
    }

    state.pendingSave?.let { SaveQuestion(it, state.saveError, onConfirmConflictOverwrite, onDismissConflict) }
}

/** Asks before a save replaces, or creates anew, a file that is not what the document was read from. */
@Composable
internal fun SaveQuestion(pending: EditorSave, note: String, onConfirm: (Long) -> Unit, onDismiss: (Long) -> Unit) {
    val attrs = pending.expected.attributes
    val missing = attrs == null
    val checked = pending.checked
    val question = stringResource(when {
        missing -> R.string.sftp_save_missing_prompt
        pending.expected.rawLink != null -> R.string.sftp_save_link
        else -> when (checked?.file) {
            null -> R.string.viewer_conflict_message
            CheckedFile.DRAFT -> R.string.sftp_save_matches_draft
            CheckedFile.SENT -> R.string.sftp_save_matches_sent
            CheckedFile.OTHER -> R.string.sftp_save_matches_neither
            CheckedFile.UNREAD -> R.string.sftp_save_not_compared
        }
    })
    val before = checked?.let { stringResource(if (it.written) R.string.sftp_save_unread else R.string.sftp_save_unanswered) }
    // Neither this check nor the next save can stop a request the server has not handled yet.
    val late = checked?.takeIf { !it.written }?.let { stringResource(R.string.sftp_save_late) }
    val details = if (attrs?.size != null && attrs.mtime != null) {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", LocalLocale.current.platformLocale)
            .format(Date(attrs.mtime * 1000))
        "${RemotePath.formatSize(attrs.size)} · $time"
    } else null
    ConfirmDialog(
        title = stringResource(if (checked != null) R.string.sftp_save_check else R.string.viewer_conflict_title),
        message = listOfNotNull(details, before, question, late, note.takeIf { it.isNotBlank() }).joinToString("\n"),
        confirmLabel = stringResource(when {
            missing -> R.string.sftp_save_recreate
            checked?.file == CheckedFile.DRAFT && pending.expected.rawLink == null -> R.string.sftp_save_rewrite
            else -> R.string.files_overwrite_confirm
        }),
        dismissLabel = stringResource(R.string.action_cancel),
        destructive = true,
        onConfirm = { onConfirm(pending.id) },
        onDismiss = { onDismiss(pending.id) },
    )
}

private fun jsModeOf(content: RemoteFileContent.Text, mode: DocViewMode) = when {
    mode == DocViewMode.EDIT -> "edit"
    mode == DocViewMode.PREVIEW && content.format == ViewerFormat.MARKDOWN -> "markdown"
    else -> "code"
}

private sealed interface DiscardTarget {
    data class SwitchMode(val mode: DocViewMode) : DiscardTarget
}

private fun viewerSubtitle(content: RemoteFileContent?): String {
    return when (content) {
        is RemoteFileContent.Text -> {
            val parts = mutableListOf<String>()
            parts += RemotePath.formatSize(content.snapshot.size)
            val enc = when (content.decoded.charset) {
                TextCharset.UTF_8 -> if (content.decoded.hasBom) "UTF-8 BOM" else "UTF-8"
                else -> content.decoded.charset.displayName
            }
            parts += enc
            if (content.decoded.lineEnding == LineEnding.CRLF) {
                parts += "CRLF"
            }
            parts.joinToString(" · ")
        }
        is RemoteFileContent.LargeText -> {
            val parts = mutableListOf(RemotePath.formatSize(content.snapshot.size), content.charset.displayName)
            if (content.lineEnding == LineEnding.CRLF) parts += "CRLF"
            parts.joinToString(" · ")
        }
        is RemoteFileContent.TailText -> RemotePath.formatSize(content.snapshot.size)
        is RemoteFileContent.BitmapImage,
        is RemoteFileContent.SvgImage,
        is RemoteFileContent.PdfDocument -> RemotePath.formatSize(content.snapshot.size)
        else -> ""
    }
}

@Composable
private fun ViewerNoticeBanner(
    text: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        CenteredItem {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (actionLabel != null && onAction != null) {
                    TextButton(onClick = onAction, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                        Text(actionLabel, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
    HorizontalDivider()
}

@Composable
private fun ViewerSearchBar(
    query: String,
    current: Int,
    total: Int,
    onQueryChange: (String) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        CenteredItem {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    placeholder = { Text(stringResource(R.string.viewer_search_hint), style = MaterialTheme.typography.bodyMedium) },
                    singleLine = true,
                    colors = mokeTextFieldColors(),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onNext() }),
                    textStyle = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp)
                        .focusRequester(focusRequester),
                )
                if (query.isNotEmpty()) {
                    Text(
                        text = "$current/$total",
                        fontFamily = MokeMono,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                        modifier = Modifier.widthIn(min = 40.dp).padding(horizontal = 4.dp),
                    )
                }
                IconButton(onClick = onPrev, enabled = total > 0, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Filled.KeyboardArrowUp, contentDescription = stringResource(R.string.viewer_search_prev))
                }
                IconButton(onClick = onNext, enabled = total > 0, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Filled.KeyboardArrowDown, contentDescription = stringResource(R.string.viewer_search_next))
                }
                IconButton(onClick = onClose, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.action_close))
                }
            }
        }
    }
}

@Composable
internal fun ViewerErrorState(
    error: String,
    hostId: String,
    recovery: NetworkRecovery?,
    onRetry: () -> Unit,
    onRecover: (NetworkRecovery) -> Unit,
) {
    CenteredScrollColumn(maxWidth = 420.dp) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = MokeShapes.card,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    if (recovery != null && recovery.kind != RecoveryKind.RETRY) {
                        TextButton(onClick = { onRecover(recovery) }) {
                            Text(stringResource(recoveryActionLabel(recovery, hostId)))
                        }
                    }
                    FilledTonalButton(onClick = onRetry) {
                        Text(stringResource(R.string.action_retry))
                    }
                }
            }
        }
    }
}

internal class InfoAction(val label: String, val enabled: Boolean = true, val onClick: () -> Unit)

@Composable
private fun JumpMenuItems(onJump: (toEnd: Boolean) -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(R.string.viewer_jump_top)) },
        leadingIcon = { Icon(Icons.Filled.VerticalAlignTop, null, Modifier.size(20.dp)) },
        onClick = { onJump(false) },
    )
    DropdownMenuItem(
        text = { Text(stringResource(R.string.viewer_jump_bottom)) },
        leadingIcon = { Icon(Icons.Filled.VerticalAlignBottom, null, Modifier.size(20.dp)) },
        onClick = { onJump(true) },
    )
}

/** Indeterminate spinner for quick loads; byte progress with an explicit cancel for large ones. */
@Composable
private fun ViewerLoadingState(loadedBytes: Long, totalBytes: Long, onCancel: () -> Unit) {
    val showProgress = totalBytes >= LARGE_LOAD_PROGRESS_BYTES && loadedBytes >= 0
    if (!showProgress) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    val fraction = (loadedBytes.toDouble() / totalBytes).coerceIn(0.0, 1.0).toFloat()
    CenteredScrollColumn(maxWidth = 360.dp) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
            Text(
                stringResource(
                    R.string.viewer_loading_progress,
                    RemotePath.formatSize(loadedBytes),
                    RemotePath.formatSize(totalBytes),
                    (fraction * 100).toInt(),
                ),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = MokeMono,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
        }
    }
}

private const val LARGE_LOAD_PROGRESS_BYTES = 1000L * 1000

/** Limits are whole decimal MB: show "50 MB", not "50.0 MB". */
private fun formatLimit(bytes: Long): String = RemotePath.formatSize(bytes).replace(".0 ", " ")

@Composable
private fun FileMetadataInfoCard(
    snapshot: RemoteFileSnapshot,
    message: String,
    primary: InfoAction,
    secondary: InfoAction? = null,
    others: List<InfoAction> = emptyList(),
) {
    val timeText = if (snapshot.mtime >= 0) {
        SimpleDateFormat("yyyy-MM-dd HH:mm", LocalLocale.current.platformLocale)
            .format(Date(snapshot.mtime * 1000))
    } else ""

    CenteredScrollColumn(maxWidth = 420.dp) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = MokeShapes.card,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.InsertDriveFile,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(36.dp),
                )
                Text(
                    snapshot.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                val metaLine = listOf(
                    RemotePath.formatSize(snapshot.size),
                    timeText,
                    snapshot.permissions,
                ).filter { it.isNotBlank() }.joinToString(" · ")
                if (metaLine.isNotBlank()) {
                    Text(
                        metaLine,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = MokeMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
                )
                Button(
                    onClick = primary.onClick,
                    enabled = primary.enabled,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                ) {
                    Text(primary.label)
                }
                if (secondary != null) {
                    FilledTonalButton(
                        onClick = secondary.onClick,
                        enabled = secondary.enabled,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                    ) {
                        Text(secondary.label)
                    }
                }
                others.forEach { action ->
                    TextButton(
                        onClick = action.onClick,
                        enabled = action.enabled,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(action.label)
                    }
                }
            }
        }
    }
}
