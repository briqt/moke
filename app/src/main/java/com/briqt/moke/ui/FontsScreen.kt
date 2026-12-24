package com.briqt.moke.ui

import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.briqt.moke.R
import com.briqt.moke.terminal.FontInstallState
import com.briqt.moke.terminal.FontSpec
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.ui.theme.extra

private fun fmtSize(bytes: Long): String = when {
    bytes <= 0 -> ""
    bytes >= 1_000_000 -> "${bytes / 1_000_000} MB"
    else -> "${bytes / 1000} KB"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FontsScreen(
    primaryId: String,
    fallbackId: String,
    fonts: List<FontSpec>,
    states: Map<String, FontInstallState>,
    onDownload: (String) -> Unit,
    onDelete: (String) -> Unit,
    onSetPrimary: (String) -> Unit,
    onSetFallback: (String) -> Unit,
    onImport: (android.net.Uri) -> Unit,
    importError: String?,
    onClearImportError: () -> Unit,
    importing: Boolean,
    importSuccess: String?,
    onClearImportSuccess: () -> Unit,
    onBack: () -> Unit,
) {
    // 系统文件选择器：选本地 TTF/OTF 导入。用 */* 最大兼容（部分文件管理器不识别字体 MIME），导入时再校验。
    val importLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) onImport(uri) }
    // 导入错误 / 成功提示 4 秒后自动清除。
    androidx.compose.runtime.LaunchedEffect(importError) {
        if (importError != null) { kotlinx.coroutines.delay(4000); onClearImportError() }
    }
    androidx.compose.runtime.LaunchedEffect(importSuccess) {
        if (importSuccess != null) { kotlinx.coroutines.delay(4000); onClearImportSuccess() }
    }
    // 删除字体要重新下载 / 导入才能恢复：二次确认。
    var pendingDelete by remember { mutableStateOf<FontSpec?>(null) }
    pendingDelete?.let { spec ->
        ConfirmDialog(
            title = stringResource(R.string.font_delete_title),
            message = stringResource(R.string.font_delete_confirm, spec.name),
            confirmLabel = stringResource(R.string.action_delete),
            destructive = true,
            onConfirm = { pendingDelete = null; onDelete(spec.id) },
            onDismiss = { pendingDelete = null },
        )
    }
    // 已下载 / 已上传的排在前面，其次内置，未安装的可下载项垫底（同级保持目录顺序）。
    val sortedFonts = remember(fonts, states) {
        fonts.sortedBy { spec ->
            when {
                spec.userUploaded -> 0
                !spec.bundled && states[spec.id] is FontInstallState.Installed -> 1
                spec.bundled -> 2
                else -> 3
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { TopBarTitle(stringResource(R.string.fonts_title)) },
                navigationIcon = { BackButton(onBack) },
                expandedHeight = MokeDimens.topBarHeight,
                colors = mokeTopBarColors(),
            )
        },
    ) { padding ->
        androidx.compose.foundation.lazy.LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = RowSide),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(top = 4.dp, bottom = 24.dp),
        ) {
            item {
                CenteredItem {
                    Column(Modifier.padding(horizontal = RowPad, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        MokeButton(tonal = true, onClick = { importLauncher.launch(arrayOf("*/*")) }, enabled = !importing) {
                            if (importing) androidx.compose.material3.CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            else Icon(MokeIcons.Upload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(stringResource(if (importing) R.string.font_importing else R.string.font_upload), Modifier.padding(start = 8.dp))
                        }
                        if (importError != null) {
                            Text(importError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                        if (importSuccess != null) {
                            Text(stringResource(R.string.font_imported, importSuccess), color = MaterialTheme.extra.ok, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            items(sortedFonts, key = { it.id }) { spec ->
                CenteredItem {
                    FontRow(
                        spec = spec,
                        state = states[spec.id] ?: FontInstallState.Absent,
                        isPrimary = spec.id == primaryId,
                        isFallback = spec.id == fallbackId,
                        onDownload = { onDownload(spec.id) },
                        onDelete = { pendingDelete = spec },
                        onSetPrimary = { onSetPrimary(spec.id) },
                        onSetFallback = { onSetFallback(if (fallbackId == spec.id) "" else spec.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun FontRow(
    spec: FontSpec,
    state: FontInstallState,
    isPrimary: Boolean,
    isFallback: Boolean,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
    onSetPrimary: () -> Unit,
    onSetFallback: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val installed = state == FontInstallState.Installed
    // An imported font has nothing written about it but what it is.
    val note = if (spec.noteRes != 0) stringResource(spec.noteRes) else fontCapabilityBadges(
        spec, stringResource(R.string.tag_bundled), stringResource(R.string.tag_local), stringResource(R.string.tag_cjk), stringResource(R.string.tag_ligature),
        Color.Unspecified, Color.Unspecified, Color.Unspecified,
    ).joinToString(" · ") { it.text }
    val size = fmtSize(spec.approxBytes)
    val moreOf = stringResource(R.string.action_more_of, spec.name)
    Column {
        ListRow(
            mark = { RowGlyph(MokeIcons.MatchCase) },
            title = spec.name,
            // How large a download is belongs to the choice, some are over 100 MB.
            subtitle = androidx.compose.ui.text.buildAnnotatedString {
                when (state) {
                    is FontInstallState.Downloading -> append(stringResource(R.string.font_downloading, (state.progress * 100).toInt()))
                    is FontInstallState.Failed -> {
                        pushStyle(androidx.compose.ui.text.SpanStyle(color = MaterialTheme.colorScheme.error))
                        append(state.message)
                        pop()
                    }
                    else -> append(listOf(note, if (installed) spec.license else size).filter { it.isNotEmpty() }.joinToString(" · "))
                }
            },
            maxLines = 2,
            onClick = { if (installed) menu = true else if (state !is FontInstallState.Downloading) onDownload() },
        ) {
            if (isPrimary || isFallback) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (isPrimary) MokeBadge(stringResource(R.string.role_primary), MaterialTheme.colorScheme.onSurfaceVariant)
                    if (isFallback) MokeBadge(stringResource(R.string.role_fallback), MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            when (state) {
                is FontInstallState.Downloading -> CircularProgressIndicator(progress = { state.progress }, Modifier.padding(horizontal = 14.dp).size(20.dp), strokeWidth = 2.dp)
                FontInstallState.Installed -> Box {
                    IconButton(onClick = { menu = true }) { Icon(MokeIcons.MoreVert, contentDescription = moreOf, tint = MaterialTheme.colorScheme.outline) }
                    MokeDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        RoleItem(R.string.role_primary, isPrimary) { menu = false; onSetPrimary() }
                        RoleItem(R.string.role_fallback, isFallback) { menu = false; onSetFallback() }
                        if (!spec.bundled) {
                            MenuGap()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error) },
                                leadingIcon = { Icon(MokeIcons.Delete, null, Modifier.size(20.dp), MaterialTheme.colorScheme.error) },
                                onClick = { menu = false; onDelete() },
                            )
                        }
                    }
                }
                else -> {
                    val downloadAction = stringResource(if (state is FontInstallState.Failed) R.string.action_retry else R.string.font_download)
                    IconButton(onClick = onDownload) {
                        Icon(
                            if (state is FontInstallState.Failed) MokeIcons.Refresh else MokeIcons.Download,
                            contentDescription = stringResource(R.string.action_of, spec.name, downloadAction),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RoleItem(label: Int, chosen: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(label)) },
        leadingIcon = { if (chosen) Icon(MokeIcons.Check, null, Modifier.size(20.dp)) else Box(Modifier.size(20.dp)) },
        onClick = onClick,
        modifier = Modifier
            .padding(horizontal = 4.dp)
            .clip(MokeShapes.control)
            .background(if (chosen) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .semantics { selected = chosen },
    )
}
