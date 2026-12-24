package com.briqt.moke.ui

import com.briqt.moke.ui.theme.extra
import com.briqt.moke.ui.theme.MokeShapes
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.RowScope
import android.content.ClipData
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.data.FilesSort
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.core.uniffi.TransferLeftover
import com.briqt.moke.terminal.sftp.FileOrigin
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.RemotePath
import com.briqt.moke.terminal.sftp.TransferStorage
import com.briqt.moke.terminal.sftp.TransferDirection
import com.briqt.moke.terminal.sftp.TransferState
import com.briqt.moke.terminal.sftp.TransferTask
import com.briqt.moke.terminal.sftp.isValidEntryName
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.MokeMono
import java.text.SimpleDateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.material3.FloatingActionButtonDefaults

/** Where the files are shown. */
enum class FilesForm {
    /** By themselves on a phone. */
    PAGE,
    /** By themselves where there is room for more: size and time have a column each. */
    WIDE,
    /** Beside the document that was opened from them. */
    LIST,
    /** Beside the terminal, under a tab that names them already. */
    PANEL,
}

/**
 * 远端文件页：面包屑 + 按需本地筛选 + 列表 + 传输回执条。
 *
 * 从属于某台主机（由终端顶栏、会话菜单或主机菜单进入），不是全局分区。
 * [onSendToTerminal] 非空表示关联了当前可写入的存活会话，展示"把路径发到终端"。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilesScreen(
    state: FilesUiState,
    tasks: List<TransferTask>,
    sort: FilesSort,
    showHidden: Boolean,
    form: FilesForm = FilesForm.PAGE,
    /** The document shown beside them. */
    openPath: String? = null,
    /** Each path and name goes with where it was shown, since another place may be listed when it arrives. */
    onNavigate: (String, FileOrigin?) -> Unit,
    onRefresh: () -> Unit,
    onGoto: suspend (String, FileOrigin?) -> Boolean,
    onCreateFile: suspend (String, FileOrigin?) -> Boolean = { _, _ -> false },
    onBeforeNewFile: (then: () -> Unit) -> Unit = { it() },
    onMkdir: suspend (String, FileOrigin?) -> Boolean,
    onRename: suspend (RemoteEntry, String) -> Boolean = { _, _ -> false },
    onDelete: suspend (RemoteEntry) -> Boolean = { false },
    onOpenFile: (RemoteEntry) -> Unit = {},
    onOpenExternal: suspend (RemoteEntry) -> java.io.File? = { null },
    listState: LazyListState = rememberLazyListState(),
    onSort: (FilesSort) -> Unit,
    onShowHidden: (Boolean) -> Unit,
    onUpload: (List<Uri>) -> Unit,
    overwrite: UploadConflict?,
    onOverwriteConfirm: (UploadConflict) -> Unit,
    onOverwriteCancel: (UploadConflict) -> Unit,
    onDownload: (RemoteEntry) -> Unit,
    onPickDownloadDir: () -> Unit,
    onSendToTerminal: ((String) -> Unit)?,
    onClearError: () -> Unit,
    onLoginNetwork: (com.briqt.moke.data.NetworkSummary) -> Unit = {},
    onTaskResume: (String, Long?) -> Unit,
    storage: TransferStorage,
    onRetryStorage: () -> Unit,
    onTaskCancel: (String) -> Unit,
    onTaskRemove: (String) -> Unit,
    onTaskDiscard: (String) -> Unit,
    /** The name a task's local file is stored under, or null when it cannot be read. */
    taskFileName: suspend (TransferTask) -> String?,
    onClearFinished: () -> Unit,
    onBack: () -> Unit,
    onRecover: (NetworkRecovery) -> Unit = { recovery ->
        recovery.network?.takeIf { recovery.kind == RecoveryKind.LOGIN_NETWORK }?.let(onLoginNetwork)
    },
    onBeforePickUpload: (String, FileOrigin?) -> Boolean = { _, _ -> true },
    transferBarVisit: TransferBarVisitState = rememberTransferBarVisitState(state.host?.id ?: Unit, tasks),
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    var menuOpen by remember { mutableStateOf(false) }
    // What was asked about one place ends with its listing.
    val origin = state.origin
    var newFileOpen by remember(origin) { mutableStateOf(false) }
    var mkdirOpen by remember(origin) { mutableStateOf(false) }
    var gotoOpen by remember(origin) { mutableStateOf(false) }
    val recoveryNotice = (storage as? TransferStorage.Ready)?.recovery
    var showRecovery by remember(recoveryNotice) { mutableStateOf(false) }
    LaunchedEffect(recoveryNotice) {
        if (recoveryNotice?.claim() == true) {
            showRecovery = true
            kotlinx.coroutines.delay(5_000)
            showRecovery = false
        }
    }
    var restart by remember { mutableStateOf<TransferTask?>(null) }
    var removal by remember { mutableStateOf<TransferTask?>(null) }
    var selected by remember(origin) { mutableStateOf<RemoteEntry?>(null) }
    var renameTarget by remember(origin) { mutableStateOf<RemoteEntry?>(null) }
    var deleteTarget by remember(origin) { mutableStateOf<RemoteEntry?>(null) }
    var sharingExternal by remember { mutableStateOf(false) }
    var showQueue by remember { mutableStateOf(false) }
    var filterOpen by remember(state.path) { mutableStateOf(false) }
    var filterQuery by remember(state.path) { mutableStateOf("") }
    var uploadFabTop by remember { mutableStateOf<Float?>(null) }
    var entriesBottom by remember { mutableStateOf(0f) }
    val density = LocalDensity.current
    // Measure overlap after Scaffold insets and the transfer bar have been consumed.
    val tailPadding = if (state.canUpload && form == FilesForm.PAGE) uploadFabTop?.let { top ->
        with(density) { (entriesBottom - top).coerceAtLeast(0f).toDp() } + 12.dp
    } ?: 0.dp else 0.dp

    BackHandler(enabled = filterOpen) {
        keyboard?.hide()
        filterOpen = false
        filterQuery = ""
    }

    LaunchedEffect(tasks.isEmpty()) {
        if (tasks.isEmpty()) showQueue = false
    }

    val uploadLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> onUpload(uris) }

    val trimmedFilter = filterQuery.trim()
    val visible = remember(state.entries, sort, showHidden, trimmedFilter) {
        filterAndSortEntries(state.entries, sort, showHidden, trimmedFilter)
    }
    val activeTasks = tasks.filter { it.active }
    val recentDoneVisibleIds = remember(tasks, transferBarVisit.initialDoneIds, transferBarVisit.expiredDoneIds) {
        tasks.asSequence()
            .filter {
                it.state == TransferState.DONE &&
                    it.id !in transferBarVisit.initialDoneIds &&
                    it.id !in transferBarVisit.expiredDoneIds
            }
            .map { it.id }
            .toSet()
    }
    val barTask = selectTransferBarTask(
        tasks = tasks,
        currentHostId = state.host?.id,
        initialDoneIds = transferBarVisit.initialDoneIds,
        recentDoneVisibleIds = recentDoneVisibleIds,
        dismissedBarIds = transferBarVisit.dismissedBarIds,
    )

    fun clearPromptErrorOnDismiss() {
        if (state.path.isNotBlank() && state.recovery == null && state.loginNetwork == null && state.error.isNotBlank()) {
            onClearError()
        }
    }

    val pickUpload = { if (onBeforePickUpload(state.path, origin)) uploadLauncher.launch(arrayOf("*/*")) }
    val ground = if (form == FilesForm.LIST || form == FilesForm.PANEL) MaterialTheme.extra.ground else MaterialTheme.colorScheme.background
    val floating = form == FilesForm.PAGE && state.canUpload
    val actions: @Composable RowScope.() -> Unit = {
                IconButton(
                    onClick = {
                        if (filterOpen) {
                            keyboard?.hide()
                            filterOpen = false
                            filterQuery = ""
                        } else {
                            filterOpen = true
                        }
                    },
                    enabled = state.browsingActive && state.path.isNotBlank(),
                ) {
                    Icon(MokeIcons.Search, contentDescription = stringResource(R.string.files_filter_action))
                }
                IconButton(onClick = onRefresh) {
                    Icon(MokeIcons.Refresh, contentDescription = stringResource(R.string.files_refresh))
                }
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(MokeIcons.MoreVert, contentDescription = stringResource(R.string.action_more))
                    }
                    MokeDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.files_new_file)) },
                            leadingIcon = { Icon(MokeIcons.NoteAdd, null, Modifier.size(20.dp)) },
                            enabled = state.canUpload,
                            onClick = { menuOpen = false; onBeforeNewFile { newFileOpen = true } },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.files_new_folder)) },
                            leadingIcon = { Icon(MokeIcons.CreateNewFolder, null, Modifier.size(20.dp)) },
                            enabled = state.canUpload,
                            onClick = { menuOpen = false; mkdirOpen = true },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.files_goto)) },
                            leadingIcon = { Icon(MokeIcons.FolderOpen, null, Modifier.size(20.dp)) },
                            enabled = state.browsingActive && !state.loading,
                            onClick = { menuOpen = false; gotoOpen = true },
                        )
                        if (state.terminalPath.isNotBlank()) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.files_from_terminal)) },
                                leadingIcon = { Icon(MokeIcons.Terminal, null, Modifier.size(20.dp)) },
                                enabled = state.browsingActive && !state.loading,
                                onClick = { menuOpen = false; onNavigate(state.terminalPath, origin) },
                            )
                        }
                        MenuGap()
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.files_show_hidden)) },
                            leadingIcon = { Icon(MokeIcons.Visibility, null, Modifier.size(20.dp)) },
                            trailingIcon = if (showHidden) {
                                { Icon(MokeIcons.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                            } else null,
                            onClick = { menuOpen = false; onShowHidden(!showHidden) },
                        )
                        MenuGap()
                        listOf(
                            Triple(FilesSort.NAME, R.string.files_sort_name, MokeIcons.SortByAlpha),
                            Triple(FilesSort.TIME, R.string.files_sort_time, MokeIcons.Schedule),
                            Triple(FilesSort.SIZE, R.string.files_sort_size, MokeIcons.Sort),
                        ).forEach { (s, label, icon) ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        stringResource(label),
                                        fontWeight = if (s == sort) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                },
                                leadingIcon = { Icon(icon, null, Modifier.size(20.dp)) },
                                trailingIcon = if (s == sort) {
                                    { Icon(MokeIcons.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                                } else null,
                                onClick = { menuOpen = false; onSort(s) },
                            )
                        }
                        MenuGap()
                        if (tasks.isNotEmpty()) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.files_transfers)) },
                                leadingIcon = { Icon(MokeIcons.SwapVert, null, Modifier.size(20.dp)) },
                                onClick = { menuOpen = false; showQueue = true },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.files_change_download_dir)) },
                            leadingIcon = { Icon(MokeIcons.Download, null, Modifier.size(20.dp)) },
                            onClick = { menuOpen = false; onPickDownloadDir() },
                        )
                    }
                }
    }

    Scaffold(
        containerColor = ground,
        topBar = {
            if (form == FilesForm.PANEL) PanelLine(
                listOf(state.host?.displayName.orEmpty(), if (state.path == RemotePath.ROOT) "/" else state.path.substringAfterLast('/')).filter { it.isNotBlank() }.joinToString("  ·  "),
                Modifier.semantics { if (state.path.isNotBlank()) contentDescription = state.path },
                actions,
            ) else TopAppBar(
                title = {
                    Column {
                        Text(
                            state.host?.displayName?.ifBlank { stringResource(R.string.unnamed) }
                                ?: stringResource(R.string.files_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics { heading() },
                        )
                        if (state.loading && state.path.isBlank()) {
                            Text(
                                stringResource(R.string.files_connecting),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { keyboard?.hide(); onBack() }) {
                        Icon(MokeIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                actions = {
                    actions()
                    if (form == FilesForm.WIDE && state.canUpload) MokeButton(onClick = pickUpload, tonal = true, modifier = Modifier.padding(start = 8.dp, end = 8.dp)) {
                        Icon(MokeIcons.Upload, contentDescription = null, Modifier.size(18.dp))
                        Text(stringResource(R.string.files_upload_here), Modifier.padding(start = 6.dp))
                    }
                },
                expandedHeight = MokeDimens.topBarHeight,
                colors = mokeTopBarColors(ground),
            )
        },
        // 队列条走 bottomBar：放在内容 Column 末尾会被上传 FAB 压住右半边（真机实测「已完成」被挡）。
        bottomBar = {
            // An empty bar would still count as one and take the place of the inset under the button.
            if (barTask != null || form == FilesForm.LIST || form == FilesForm.PANEL) Column {
                if (barTask != null) TransferBar(
                    task = barTask,
                    activeCount = activeTasks.size,
                    onExpand = { showQueue = true },
                    onDismiss = if (activeTasks.isEmpty()) {
                        { transferBarVisit.dismiss(tasks.filter { !it.active }.map { it.id }) }
                    } else null,
                    atFoot = form == FilesForm.PAGE || form == FilesForm.WIDE,
                )
                if (form == FilesForm.LIST || form == FilesForm.PANEL) PanelFoot {
                    PanelAction(MokeIcons.Upload, stringResource(R.string.files_upload_here), enabled = state.canUpload, onClick = pickUpload)
                }
            }
        },
        floatingActionButton = {
            if (floating) {
                ExtendedFloatingActionButton(
                    text = { Text(stringResource(R.string.files_upload_here)) },
                    icon = { Icon(MokeIcons.Upload, contentDescription = null) },
                    onClick = pickUpload,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                    modifier = Modifier.onGloballyPositioned { uploadFabTop = it.boundsInRoot().top },
                    // 与首页添加主机同款：一屏唯一的实心按钮，墨色反白，不用阴影。
                    containerColor = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    elevation = FloatingActionButtonDefaults.elevation(0.dp, 0.dp, 0.dp, 0.dp),
                )
            }
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (form != FilesForm.PANEL) {
                Crumbs(path = state.path, onNavigate = { onNavigate(it, origin) })
                HorizontalDivider()
            }
            if (filterOpen) {
                FilesFilterBar(
                    query = filterQuery,
                    onQueryChange = { filterQuery = it },
                    onClearOrClose = {
                        if (filterQuery.isNotEmpty()) {
                            filterQuery = ""
                        } else {
                            keyboard?.hide()
                            filterOpen = false
                        }
                    },
                )
                HorizontalDivider()
            }

            if (showRecovery || storage is TransferStorage.ReadFailed || storage is TransferStorage.WritePending) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when (storage) {
                            TransferStorage.ReadFailed -> stringResource(R.string.transfer_store_read)
                            is TransferStorage.WritePending -> stringResource(R.string.transfer_store_write)
                            else -> recoveryNotice?.discarded?.let { stringResource(R.string.transfer_store_skipped, it) }
                                ?: stringResource(R.string.transfer_store_reset)
                        },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    if (!showRecovery) TextButton(onClick = onRetryStorage) { Text(stringResource(R.string.action_retry)) }
                }
            }
            if (state.error.isNotBlank()) {
                val recovery = state.recovery ?: state.loginNetwork?.let { NetworkRecovery(RecoveryKind.LOGIN_NETWORK, it) }
                ErrorBanner(state.error, onClearError, recovery, state.host?.id, onRecover)
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth().onGloballyPositioned { entriesBottom = it.boundsInRoot().bottom }) {
                when {
                    state.loading -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                    visible.isEmpty() && state.path.isNotBlank() && state.error.isBlank() -> {
                        val emptyRes = when {
                            trimmedFilter.isNotEmpty() -> R.string.files_filter_empty
                            state.entries.isEmpty() -> R.string.files_empty
                            else -> R.string.files_only_hidden
                        }
                        Text(
                            stringResource(emptyRes),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }
                    else -> LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = tailPadding),
                    ) {
                        if (trimmedFilter.isEmpty() && state.path != RemotePath.ROOT && state.path.isNotBlank()) {
                            item {
                                EntryItem(form) {
                                    EntryRow(
                                        icon = MokeIcons.ArrowUpward,
                                        title = "..",
                                        subtitle = if (form == FilesForm.WIDE) "" else stringResource(R.string.files_parent),
                                        data = false,
                                        onClick = { onNavigate(RemotePath.parent(state.path), origin) },
                                        onLongClick = null,
                                    )
                                }
                            }
                        }
                        items(visible, key = { it.path }) { e ->
                            EntryItem(form) {
                                EntryRow(
                                    icon = if (e.isDir) MokeIcons.Folder else MokeIcons.InsertDriveFile,
                                    title = e.name,
                                    subtitle = if (form == FilesForm.WIDE) "" else subtitleOf(e),
                                    columns = if (form == FilesForm.WIDE) sizeOf(e) to timeOf(e) else null,
                                    current = e.path == openPath,
                                    titleDescription = stringResource(
                                        if (e.isDir) R.string.files_folder_description else R.string.files_file_description,
                                        e.name,
                                    ),
                                    onClick = { if (e.isDir) onNavigate(e.path, e.origin) else onOpenFile(e) },
                                    onLongClick = { selected = e },
                                )
                            }
                        }
                    }
                }
            }

        }
    }

    selected?.let { e ->
        EntryActions(
            entry = e,
            canSendToTerminal = onSendToTerminal != null,
            sharingExternal = sharingExternal,
            onDismiss = { selected = null },
            onOpen = { selected = null; onOpenFile(e) },
            onDownload = { selected = null; onDownload(e) },
            onOpenExternal = {
                selected = null
                if (!sharingExternal) {
                    sharingExternal = true
                    scope.launch {
                        try {
                            val cached = onOpenExternal(e) ?: return@launch
                            openReadOnlyExternalFile(context, cached, e.name)
                        } finally {
                            sharingExternal = false
                        }
                    }
                }
            },
            onRename = { selected = null; renameTarget = e },
            onCopyPath = {
                selected = null
                scope.launch {
                    clipboard.setClipEntry(ClipData.newPlainText("Moke Terminal", e.path).toClipEntry())
                    Toast.makeText(context, R.string.files_path_copied, Toast.LENGTH_SHORT).show()
                }
            },
            onSendToTerminal = {
                selected = null
                onSendToTerminal?.invoke(RemotePath.shellQuote(e.path))
            },
            onDelete = { selected = null; deleteTarget = e },
        )
    }

    renameTarget?.let { target ->
        TextPrompt(
            title = stringResource(R.string.files_rename_title),
            label = stringResource(R.string.files_entry_name),
            initial = target.name,
            action = stringResource(R.string.action_rename),
            invalidMessage = stringResource(R.string.files_entry_name_invalid),
            validate = { raw -> validDirectoryName(raw) && com.briqt.moke.terminal.sftp.validUploadName(raw.trim()) },
            selectAllOnOpen = true,
            allowUnchangedNoOp = true,
            remoteError = state.error,
            onConfirm = { newName -> onRename(target, newName) },
            onDismiss = { renameTarget = null; clearPromptErrorOnDismiss() },
        )
    }

    deleteTarget?.let { target ->
        val titleRes = when {
            target.isLink -> R.string.files_delete_symlink_title
            target.isDir -> R.string.files_delete_folder_title
            else -> R.string.files_delete_file_title
        }
        val msgRes = when {
            target.isLink -> R.string.files_delete_symlink_confirm
            target.isDir -> R.string.files_delete_folder_confirm
            else -> R.string.files_delete_file_confirm
        }
        ConfirmDialog(
            title = stringResource(titleRes),
            message = stringResource(msgRes, target.name),
            confirmLabel = stringResource(R.string.action_delete),
            destructive = true,
            onConfirm = {
                deleteTarget = null
                scope.launch { onDelete(target) }
            },
            onDismiss = { deleteTarget = null },
        )
    }

    if (newFileOpen) {
        TextPrompt(
            title = stringResource(R.string.files_new_file),
            label = stringResource(R.string.files_file_name),
            initial = "",
            action = stringResource(R.string.action_create),
            invalidMessage = stringResource(R.string.files_file_name_invalid),
            validate = ::isValidEntryName,
            remoteError = state.error,
            onConfirm = { onCreateFile(it, origin) },
            onDismiss = { newFileOpen = false; clearPromptErrorOnDismiss() },
        )
    }

    if (mkdirOpen) {
        TextPrompt(
            title = stringResource(R.string.files_new_folder),
            label = stringResource(R.string.files_folder_name),
            initial = "",
            action = stringResource(R.string.action_create),
            invalidMessage = stringResource(R.string.files_folder_name_invalid),
            validate = ::validDirectoryName,
            remoteError = state.error,
            onConfirm = { onMkdir(it, origin) },
            onDismiss = { mkdirOpen = false; clearPromptErrorOnDismiss() },
        )
    }

    if (gotoOpen) {
        TextPrompt(
            title = stringResource(R.string.files_goto),
            label = stringResource(R.string.files_goto_hint),
            initial = state.path,
            action = stringResource(R.string.action_go),
            invalidMessage = stringResource(R.string.files_path_invalid),
            validate = ::validRemotePath,
            imeAction = ImeAction.Go,
            remoteError = state.error,
            onConfirm = { onGoto(it, origin) },
            onDismiss = { gotoOpen = false; clearPromptErrorOnDismiss() },
        )
    }

    // 覆盖远端文件必须问一次：被覆盖的是服务器上的东西，误操作代价比本地大。
    overwrite?.let { conflict ->
        MokeDialog(
            onDismissRequest = { onOverwriteCancel(conflict) },
            title = { Text(pluralStringResource(R.plurals.files_overwrite_title, conflict.names.size)) },
            text = {
                Text(
                    pluralStringResource(R.plurals.files_overwrite_message, conflict.names.size, conflict.names.joinToString("\n")),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = { onOverwriteConfirm(conflict) }) {
                    Text(stringResource(R.string.files_overwrite_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { onOverwriteCancel(conflict) }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }

    if (showQueue && tasks.isNotEmpty()) {
        restart?.takeIf { it in tasks }?.let { task ->
            val upload = task.direction == TransferDirection.UPLOAD
            ConfirmDialog(
                title = stringResource(R.string.transfer_restart),
                message = task.name + "\n" + stringResource(
                    if (upload) R.string.transfer_restart_upload else R.string.transfer_restart_download,
                ),
                confirmLabel = stringResource(R.string.transfer_restart),
                destructive = upload,
                onConfirm = {
                    restart = null
                    transferBarVisit.clearDismissedAndExpired(task.id)
                    onTaskResume(task.id, task.restartId)
                },
                onDismiss = { restart = null },
            )
        }
        removal?.takeIf { it in tasks }?.let { task ->
            RemoveTransferDialog(task, taskFileName, onDismiss = { removal = null }) { delete ->
                removal = null
                if (delete) onTaskDiscard(task.id) else onTaskRemove(task.id)
            }
        }
        TransferQueueSheet(
            tasks = tasks,
            onResume = { task ->
                if (task.restartId != null) restart = task
                else {
                    transferBarVisit.clearDismissedAndExpired(task.id)
                    onTaskResume(task.id, null)
                }
            },
            onCancel = onTaskCancel,
            onRemove = { task -> if (task.leftover != null) removal = task else onTaskRemove(task.id) },
            onClearFinished = {
                onClearFinished()
                if (tasks.none { it.active || it.state == TransferState.FAILED }) showQueue = false
            },
            onDismiss = { restart = null; removal = null; showQueue = false },
        )
    }
}

/**
 * The remote name may be that of another, complete file, so a deletion names the file it is about. If that has no name to
 * show, only the transfer goes. The question comes with the answer, so that it does not change under a finger.
 */
@Composable
internal fun RemoveTransferDialog(
    task: TransferTask, fileName: suspend (TransferTask) -> String?, onDismiss: () -> Unit, onConfirm: (delete: Boolean) -> Unit,
) {
    val owned = task.leftover == TransferLeftover.OWNED
    var name by remember(task) { mutableStateOf<String?>(null) }
    var asks by remember(task) { mutableStateOf(!owned) }
    LaunchedEffect(task) { if (owned) { name = fileName(task); asks = true } }
    if (!asks) return
    val delete = name != null
    ConfirmDialog(
        title = stringResource(R.string.transfer_remove),
        message = (name ?: task.name) + "\n" + stringResource(if (delete) R.string.transfer_remove_delete else R.string.transfer_remove_keep),
        confirmLabel = stringResource(R.string.files_transfer_remove),
        destructive = delete,
        onConfirm = { onConfirm(delete) },
        onDismiss = onDismiss,
    )
}

@androidx.compose.runtime.Stable
class TransferBarVisitState(
    val initialDoneIds: Set<String>,
) {
    var expiredDoneIds by mutableStateOf<Set<String>>(emptySet())
        private set
    var dismissedBarIds by mutableStateOf<Set<String>>(emptySet())
        private set

    fun dismiss(ids: Collection<String>) {
        if (ids.isNotEmpty()) dismissedBarIds = dismissedBarIds + ids
    }

    fun expireDone(id: String) {
        expiredDoneIds = expiredDoneIds + id
    }

    fun clearDismissedAndExpired(ids: Collection<String>) {
        if (ids.isNotEmpty()) {
            val target = ids.toSet()
            dismissedBarIds = dismissedBarIds - target
            expiredDoneIds = expiredDoneIds - target
        }
    }

    fun clearDismissedAndExpired(id: String) {
        dismissedBarIds = dismissedBarIds - id
        expiredDoneIds = expiredDoneIds - id
    }
}

@Composable
fun rememberTransferBarVisitState(
    visitKey: Any?,
    tasks: List<TransferTask>,
): TransferBarVisitState {
    val state = remember(visitKey) {
        TransferBarVisitState(
            initialDoneIds = if (visitKey == null) emptySet()
            else tasks.filter { it.state == TransferState.DONE }.map { it.id }.toSet(),
        )
    }
    if (visitKey != null) {
        val activeTaskIds = remember(tasks) { tasks.filter { it.active }.map { it.id }.toSet() }
        LaunchedEffect(visitKey, activeTaskIds) {
            if (activeTaskIds.isNotEmpty()) {
                state.clearDismissedAndExpired(activeTaskIds)
            }
        }
        val recentDoneIds = remember(tasks, state.initialDoneIds, state.expiredDoneIds) {
            tasks.asSequence()
                .filter {
                    it.state == TransferState.DONE &&
                        it.id !in state.initialDoneIds &&
                        it.id !in state.expiredDoneIds
                }
                .map { it.id }
                .toSet()
        }
        recentDoneIds.forEach { doneId ->
            key(visitKey, doneId) {
                LaunchedEffect(visitKey, doneId) {
                    delay(3_000)
                    state.expireDone(doneId)
                }
            }
        }
    }
    return state
}

/** 目录优先，同类内按所选维度；可选纯本地文件名不区分大小写筛选。 */
internal fun filterAndSortEntries(
    entries: List<RemoteEntry>,
    sort: FilesSort,
    showHidden: Boolean,
    filterQuery: String = "",
): List<RemoteEntry> {
    val visible = if (showHidden) entries else entries.filterNot { it.name.startsWith(".") }
    val trimmed = filterQuery.trim()
    val filtered = if (trimmed.isEmpty()) visible else visible.filter { it.name.contains(trimmed, ignoreCase = true) }
    val cmp = when (sort) {
        FilesSort.NAME -> compareBy<RemoteEntry> { it.name.lowercase() }
        FilesSort.TIME -> compareByDescending { it.mtime }
        FilesSort.SIZE -> compareByDescending { it.size }
    }
    return filtered.sortedWith(compareByDescending<RemoteEntry> { it.isDir }.then(cmp))
}

/**
 * Picks the representative task to show on [TransferBar], or `null` when the bar should be hidden:
 * - Active (`RUNNING` -> `QUEUED`) tasks always show;
 * - Undismissed `FAILED` tasks belonging to [currentHostId] show (never leaking foreign-host failures);
 * - Fresh `DONE` tasks finished during this visit ([recentDoneVisibleIds] minus [initialDoneIds] and [dismissedBarIds])
 *   show for their 3-second receipt window; stale `DONE` and `CANCELLED` tasks never show.
 */
internal fun selectTransferBarTask(
    tasks: List<TransferTask>,
    currentHostId: String?,
    initialDoneIds: Set<String>,
    recentDoneVisibleIds: Set<String>,
    dismissedBarIds: Set<String>,
): TransferTask? {
    val running = tasks.firstOrNull { it.state == TransferState.RUNNING }
    if (running != null) return running
    val active = tasks.firstOrNull { it.active }
    if (active != null) return active
    val hostFailed = if (!currentHostId.isNullOrBlank()) {
        tasks.asReversed().filter {
            it.state == TransferState.FAILED &&
                it.hostId == currentHostId &&
                it.id !in dismissedBarIds
        }.maxByOrNull { it.createdAt }
    } else null
    val freshDone = tasks.asReversed().filter {
        it.state == TransferState.DONE &&
            it.id !in initialDoneIds &&
            it.id in recentDoneVisibleIds &&
            it.id !in dismissedBarIds
    }.maxByOrNull { it.createdAt }
    return when {
        freshDone != null && hostFailed != null -> {
            if (freshDone.createdAt >= hostFailed.createdAt) freshDone else hostFailed
        }
        freshDone != null -> freshDone
        else -> hostFailed
    }
}

@Composable
private fun FilesFilterBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onClearOrClose: () -> Unit,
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
                MokeTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    placeholder = {
                        Text(
                            stringResource(R.string.files_filter_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    textStyle = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp)
                        .focusRequester(focusRequester),
                )
                IconButton(onClick = onClearOrClose, modifier = Modifier.size(36.dp)) {
                    Icon(
                        MokeIcons.Close,
                        contentDescription = stringResource(
                            if (query.isNotEmpty()) R.string.composer_clear else R.string.action_close
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun timeOf(e: RemoteEntry): String =
    if (e.mtime > 0) SimpleDateFormat("MM-dd HH:mm", LocalLocale.current.platformLocale).format(Date(e.mtime * 1000)) else ""

private fun sizeOf(e: RemoteEntry): String = if (e.isDir) "" else RemotePath.formatSize(e.size)

@Composable
private fun subtitleOf(e: RemoteEntry): String {
    val link = if (e.isLink) stringResource(R.string.files_link) else ""
    return listOf(sizeOf(e), timeOf(e), link).filter { it.isNotBlank() }.joinToString(" · ")
}

@Composable
private fun EntryItem(form: FilesForm, content: @Composable () -> Unit) {
    if (form == FilesForm.PAGE) CenteredItem { content() } else content()
}

@Composable
private fun Crumbs(path: String, onNavigate: (String) -> Unit) {
    if (path.isBlank()) return
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Row(
            modifier = Modifier
                .widthIn(max = MokeDimens.contentMaxWidth)
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(start = 18.dp, end = 12.dp, top = 4.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RemotePath.crumbs(path).forEachIndexed { i, (label, target) ->
                if (i > 1) {
                    Text(
                        "/",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                }
                Text(
                    label,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = MokeMono,
                    // 当前目录用正文墨色加粗，可点的上级目录用说明字色。
                    color = if (target == path) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = if (target == path) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier
                        .clickable(enabled = target != path) { onNavigate(target) }
                        .padding(vertical = 4.dp, horizontal = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun EntryRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    titleDescription: String = title,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    /** Whether [subtitle] is what the machine said of it. */
    data: Boolean = true,
    /** Size and time in columns of their own, instead of under the name. */
    columns: Pair<String, String>? = null,
    current: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = RowSide)
            .clip(MokeShapes.card)
            .current(current)
            .combinedClickableCompat(onClick = onClick, onLongClick = onLongClick)
            .heightIn(min = if (columns != null) 44.dp else 52.dp)
            .padding(horizontal = RowPad, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowGlyph(icon)
        Column(modifier = Modifier.weight(1f).padding(start = 14.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
                // Replace only the spoken title; the row still merges its metadata and click actions.
                modifier = Modifier.clearAndSetSemantics { text = AnnotatedString(titleDescription) },
            )
            if (subtitle.isNotBlank()) {
                Text(
                    if (data) dataText(subtitle) else AnnotatedString(subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    lineHeight = 17.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        columns?.toList()?.forEach { text ->
            Text(
                dataText(text), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.End, maxLines = 1, modifier = Modifier.width(110.dp),
            )
        }
    }
}

/** 点=进入/预览，长按=操作菜单。`combinedClickable` 是 Modifier 的扩展，必须这样包一层。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableCompat(onClick: () -> Unit, onLongClick: (() -> Unit)?) =
    this.then(
        Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
    )

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EntryActions(
    entry: RemoteEntry,
    canSendToTerminal: Boolean,
    sharingExternal: Boolean,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onDownload: () -> Unit,
    onOpenExternal: () -> Unit,
    onRename: () -> Unit,
    onCopyPath: () -> Unit,
    onSendToTerminal: () -> Unit,
    onDelete: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    MokeSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Text(
                entry.name,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp).semantics { heading() },
            )
            Text(
                entry.path,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = MokeMono,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            if (entry.permissions.isNotBlank()) {
                Text(
                    entry.permissions,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = MokeMono,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
                )
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            if (!entry.isDir) {
                SheetAction(MokeIcons.InsertDriveFile, stringResource(R.string.files_action_open), onOpen)
                SheetAction(MokeIcons.Download, stringResource(R.string.files_download), onDownload)
                SheetAction(
                    icon = MokeIcons.OpenInNew,
                    label = stringResource(R.string.files_open_external),
                    onClick = { if (!sharingExternal) onOpenExternal() },
                )
            }
            SheetAction(MokeIcons.Edit, stringResource(R.string.action_rename), onRename)
            SheetAction(MokeIcons.ContentCopy, stringResource(R.string.files_copy_path), onCopyPath)
            if (canSendToTerminal) {
                SheetAction(MokeIcons.Terminal, stringResource(R.string.files_send_to_terminal), onSendToTerminal)
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            SheetAction(
                icon = MokeIcons.Delete,
                label = stringResource(R.string.action_delete),
                onClick = onDelete,
                tint = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun SheetAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    tint: Color = MaterialTheme.colorScheme.onSurface,
) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, color = tint, modifier = Modifier.padding(start = 16.dp))
    }
}

@Composable
private fun TransferBar(
    task: TransferTask,
    activeCount: Int,
    onExpand: () -> Unit,
    onDismiss: (() -> Unit)? = null,
    /** Lowest on the page, so that it keeps clear of the gesture bar itself. */
    atFoot: Boolean = true,
) {
    Surface(
        onClick = onExpand,
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        CenteredItem(modifier = if (atFoot) Modifier.navigationBarsPadding() else Modifier) {
            Column(
                modifier = Modifier
                    .sizeIn(minHeight = 48.dp)
                    .padding(start = 16.dp, end = if (onDismiss != null) 4.dp else 16.dp, top = 4.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (task.direction == com.briqt.moke.terminal.sftp.TransferDirection.UPLOAD) MokeIcons.Upload
                        else MokeIcons.Download,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        task.name,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                    )
                    Text(
                        if (activeCount > 1) "$activeCount" else stateLabel(task),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (task.state == TransferState.FAILED) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (onDismiss != null) {
                        IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                            Icon(
                                MokeIcons.Close,
                                contentDescription = stringResource(R.string.action_close),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
                val fraction = task.fraction
                if (task.active) {
                    if (fraction != null) {
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TransferQueueSheet(
    tasks: List<TransferTask>,
    onResume: (TransferTask) -> Unit,
    onCancel: (String) -> Unit,
    onRemove: (TransferTask) -> Unit,
    onClearFinished: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    MokeSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.files_transfers),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                TextButton(onClick = onClearFinished) { Text(stringResource(R.string.files_transfer_clear)) }
            }
            HorizontalDivider()
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f, fill = false)) {
                items(tasks, key = { it.id }) { t ->
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)) {
                        val actions: @Composable () -> Unit = {
                            when {
                                t.active -> TextButton(onClick = { onCancel(t.id) }) {
                                    Text(stringResource(R.string.files_transfer_cancel))
                                }
                                t.state == TransferState.DONE -> TextButton(onClick = { onRemove(t) }) {
                                    Text(stringResource(R.string.files_transfer_remove))
                                }
                                else -> {
                                    val idle = t.leftover != TransferLeftover.DELETING
                                    TextButton(onClick = { onResume(t) }, enabled = idle) {
                                        Text(stringResource(if (t.restartId == null) R.string.files_transfer_resume else R.string.transfer_restart))
                                    }
                                    TextButton(onClick = { onRemove(t) }, enabled = idle) {
                                        Text(stringResource(R.string.files_transfer_remove))
                                    }
                                }
                            }
                        }
                        // Beside large buttons nothing would be left of the name.
                        val below = largeText()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                t.name,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = if (below) 2 else 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (!below) actions()
                        }
                        Text(
                            buildString {
                                append(t.hostLabel)
                                append(" · ")
                                append(RemotePath.formatSize(t.done))
                                if (t.total >= 0) {
                                    append(" / ")
                                    append(RemotePath.formatSize(t.total))
                                }
                                append(" · ")
                                append(stateLabel(t))
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (t.error.isNotBlank()) {
                            Text(
                                t.error,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (below) FlowRow(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) { actions() }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun stateLabel(t: TransferTask): String = when (t.state) {
    TransferState.QUEUED -> stringResource(R.string.files_transfer_queued)
    TransferState.RUNNING -> t.fraction?.let { "${(it * 100).toInt()}%" } ?: ""
    TransferState.DONE -> stringResource(R.string.files_transfer_done)
    TransferState.CANCELLED -> stringResource(R.string.files_transfer_cancelled)
    TransferState.FAILED -> stringResource(R.string.files_transfer_failed)
}

@Composable
private fun TextPrompt(
    title: String,
    label: String,
    initial: String,
    action: String,
    invalidMessage: String,
    validate: (String) -> Boolean,
    imeAction: ImeAction = ImeAction.Done,
    selectAllOnOpen: Boolean = false,
    allowUnchangedNoOp: Boolean = false,
    remoteError: String? = null,
    onConfirm: suspend (String) -> Boolean,
    onDismiss: () -> Unit,
) {
    var fieldValue by remember {
        mutableStateOf(
            TextFieldValue(
                text = initial,
                selection = if (selectAllOnOpen) TextRange(0, initial.length) else TextRange(initial.length),
            )
        )
    }
    val text = fieldValue.text
    var submitted by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val error = when {
        submitted && !validate(text) -> invalidMessage
        failed -> remoteError?.takeIf { it.isNotBlank() } ?: stringResource(R.string.form_action_failed)
        else -> null
    }
    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }
    fun submit() {
        if (busy) return
        if (allowUnchangedNoOp && text.trim() == initial) {
            onDismiss()
            return
        }
        submitted = true
        if (!validate(text)) return
        busy = true
        failed = false
        scope.launch {
            try {
                if (onConfirm(text)) onDismiss() else failed = true
            } catch (t: CancellationException) { throw t }
            catch (_: Throwable) { failed = true }
            finally { busy = false }
        }
    }
    MokeDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(title) },
        text = {
            MokeTextField(
                value = fieldValue,
                onValueChange = { fieldValue = it; failed = false },
                enabled = !busy,
                label = { Text(label) },
                isError = error != null,
                supportingText = error?.let { message -> { Text(message) } },
                keyboardOptions = KeyboardOptions(imeAction = imeAction),
                keyboardActions = KeyboardActions(onAny = { submit() }),
                singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
            )
        },
        confirmButton = {
            TextButton(onClick = { submit() }, enabled = !busy) {
                Text(if (busy) stringResource(R.string.action_working) else action)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.action_cancel)) } },
    )
}
