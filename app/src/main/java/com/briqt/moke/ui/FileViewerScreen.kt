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
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import com.briqt.moke.terminal.FontCatalog
import com.briqt.moke.terminal.TerminalThemes
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.RemoteFileSnapshot
import com.briqt.moke.terminal.sftp.RemotePath
import com.briqt.moke.terminal.sftp.TextCharset
import com.briqt.moke.terminal.sftp.ViewerFormat
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.ui.theme.mokeTextFieldColors
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileViewerScreen(
    state: FileViewerUiState,
    primaryFontId: String = FontCatalog.DEFAULT_ID,
    fallbackFontId: String = "",
    schemeId: String = TerminalThemes.DEFAULT_ID,
    openFontStream: (String) -> InputStream? = { null },
    onRetry: () -> Unit,
    onRefresh: () -> Unit = onRetry,
    onLoadTail: () -> Unit,
    onSetDocMode: (DocViewMode) -> Unit,
    onToggleWrap: () -> Unit,
    onEditorState: (dirty: Boolean, canUndo: Boolean, canRedo: Boolean) -> Unit,
    onSave: (String) -> Unit,
    onConfirmConflictOverwrite: () -> Unit,
    onDismissConflict: () -> Unit,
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
    val isEditing = content is RemoteFileContent.Text && state.docMode == DocViewMode.EDIT
    val isUntrustedHtmlPreview = content is RemoteFileContent.Text &&
        content.format == ViewerFormat.HTML &&
        state.docMode == DocViewMode.PREVIEW

    val supportsSearch = content is RemoteFileContent.Text || content is RemoteFileContent.TailText
    val supportsWrap = (content is RemoteFileContent.Text && state.docMode != DocViewMode.PREVIEW) ||
        content is RemoteFileContent.TailText

    fun requestModeSwitch(target: DocViewMode) {
        if (state.saving || state.refreshing || state.loading || target == state.docMode) return
        if (isEditing && state.dirty) {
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
            isEditing && state.dirty -> pendingDiscardTarget = DiscardTarget.SwitchMode(state.modeBeforeEdit)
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
                            enabled = state.canUndo && !state.saving,
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.Undo,
                                contentDescription = stringResource(R.string.viewer_action_undo),
                            )
                        }
                        IconButton(
                            onClick = { trustedHandle.redo() },
                            enabled = state.canRedo && !state.saving,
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
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.viewer_action_find)) },
                                    leadingIcon = { Icon(Icons.Filled.Search, null, Modifier.size(20.dp)) },
                                    onClick = { menuOpen = false; searchOpen = true },
                                )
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
                            enabled = !state.saving && state.dirty,
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Text(stringResource(if (state.saving) R.string.action_saving else R.string.action_save))
                        }
                    } else {
                        if (content is RemoteFileContent.Text &&
                            (content.format == ViewerFormat.MARKDOWN || content.format == ViewerFormat.HTML)
                        ) {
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
                                enabled = !state.loading && !state.refreshing,
                            ) {
                                Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.viewer_mode_edit))
                            }
                        }
                        if (content != null) {
                            Box {
                                IconButton(onClick = { menuOpen = true }) {
                                    Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.action_more))
                                }
                                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                    if (content !is RemoteFileContent.TailText) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.action_refresh)) },
                                            leadingIcon = { Icon(Icons.Filled.Refresh, null, Modifier.size(20.dp)) },
                                            enabled = !state.loading && !state.refreshing && !state.saving,
                                            onClick = { menuOpen = false; onRefresh() },
                                        )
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
                    state.loading && content == null -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                    state.error.isNotBlank() && content == null -> ViewerErrorState(
                        error = state.error,
                        recovery = state.recovery,
                        onRetry = onRetry,
                        onRecover = onRecover,
                    )
                    content is RemoteFileContent.Text -> {
                        if (isUntrustedHtmlPreview) {
                            UntrustedHtmlPreviewWebView(
                                searchHandle = untrustedSearchHandle,
                                htmlContent = content.decoded.text,
                                documentRevision = state.documentRevision,
                                darkTheme = darkTheme,
                                searchQuery = if (searchOpen) searchQuery else "",
                                onSearchState = { cur, tot -> searchCurrent = cur; searchTotal = tot },
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            val jsMode = when {
                                state.docMode == DocViewMode.EDIT -> "edit"
                                content.format == ViewerFormat.MARKDOWN && state.docMode == DocViewMode.PREVIEW -> "markdown"
                                else -> "code"
                            }
                            TrustedCodeViewerWebView(
                                handle = trustedHandle,
                                documentText = content.decoded.text,
                                documentRevision = state.documentRevision,
                                savedCount = state.savedCount,
                                fileName = content.snapshot.name,
                                jsMode = jsMode,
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
                            onEditorState = { _, _, _ -> },
                            onSearchState = { cur, tot -> searchCurrent = cur; searchTotal = tot },
                            onSubmitSave = {},
                            modifier = Modifier.fillMaxSize(),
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
                            svgBytes = content.svgBytes,
                            documentRevision = state.documentRevision,
                            darkTheme = darkTheme,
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
                    content is RemoteFileContent.Binary -> {
                        FileMetadataInfoCard(
                            snapshot = content.snapshot,
                            message = stringResource(R.string.viewer_binary_message),
                            primaryLabel = stringResource(R.string.files_download),
                            onPrimary = { onDownload(content.snapshot) },
                            secondaryLabel = stringResource(R.string.files_open_external),
                            onSecondary = { triggerOpenExternal(content.snapshot.path, content.snapshot.name) },
                            sharingExternal = state.sharingExternal,
                        )
                    }
                    content is RemoteFileContent.OversizedText -> {
                        FileMetadataInfoCard(
                            snapshot = content.snapshot,
                            message = stringResource(R.string.viewer_oversized_text_message),
                            primaryLabel = stringResource(R.string.viewer_view_tail_512k),
                            onPrimary = onLoadTail,
                            secondaryLabel = stringResource(R.string.files_download),
                            onSecondary = { onDownload(content.snapshot) },
                            tertiaryLabel = stringResource(R.string.files_open_external),
                            onTertiary = { triggerOpenExternal(content.snapshot.path, content.snapshot.name) },
                            sharingExternal = state.sharingExternal,
                        )
                    }
                    content is RemoteFileContent.OversizedMedia -> {
                        FileMetadataInfoCard(
                            snapshot = content.snapshot,
                            message = stringResource(
                                R.string.viewer_oversized_media_message,
                                RemotePath.formatSize(content.limitBytes),
                            ),
                            primaryLabel = stringResource(R.string.files_download),
                            onPrimary = { onDownload(content.snapshot) },
                            secondaryLabel = stringResource(R.string.files_open_external),
                            onSecondary = { triggerOpenExternal(content.snapshot.path, content.snapshot.name) },
                            sharingExternal = state.sharingExternal,
                        )
                    }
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
                        val jsTarget = if (content is RemoteFileContent.Text &&
                            content.format == ViewerFormat.MARKDOWN &&
                            target.mode == DocViewMode.PREVIEW
                        ) "markdown" else "code"
                        trustedHandle.discardEdits(jsTarget)
                        onEditorState(false, false, false)
                        onSetDocMode(target.mode)
                    }
                }
            },
            onDismiss = { pendingDiscardTarget = null },
        )
    }

    if (state.conflictPendingContent != null) {
        ConfirmDialog(
            title = stringResource(R.string.viewer_conflict_title),
            message = stringResource(R.string.viewer_conflict_message),
            confirmLabel = stringResource(R.string.files_overwrite_confirm),
            dismissLabel = stringResource(R.string.action_cancel),
            destructive = true,
            onConfirm = onConfirmConflictOverwrite,
            onDismiss = onDismissConflict,
        )
    }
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
private fun ViewerErrorState(
    error: String,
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
                    if (recovery != null) {
                        TextButton(onClick = { onRecover(recovery) }) {
                            Text(stringResource(recoveryActionLabel(recovery)))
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

@Composable
private fun FileMetadataInfoCard(
    snapshot: RemoteFileSnapshot,
    message: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
    tertiaryLabel: String? = null,
    onTertiary: (() -> Unit)? = null,
    sharingExternal: Boolean = false,
) {
    val timeText = if (snapshot.mtime > 0) {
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
                    onClick = onPrimary,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                ) {
                    Text(primaryLabel)
                }
                if (secondaryLabel != null && onSecondary != null) {
                    FilledTonalButton(
                        onClick = onSecondary,
                        enabled = !sharingExternal,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                    ) {
                        Text(secondaryLabel)
                    }
                }
                if (tertiaryLabel != null && onTertiary != null) {
                    TextButton(
                        onClick = onTertiary,
                        enabled = !sharingExternal,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(tertiaryLabel)
                    }
                }
            }
        }
    }
}
