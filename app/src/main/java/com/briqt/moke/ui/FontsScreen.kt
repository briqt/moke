package com.briqt.moke.ui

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.briqt.moke.R
import com.briqt.moke.terminal.FontInstallState
import com.briqt.moke.terminal.FontSpec
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.extra

private fun fmtSize(bytes: Long): String = when {
    bytes <= 0 -> ""
    bytes >= 1_000_000 -> "${bytes / 1_000_000} MB"
    else -> "${bytes / 1000} KB"
}

/** 当前 UI 是否中文（决定字体展示用中文名/说明还是英文名）。 */
@Composable
private fun isZh(): Boolean = LocalConfiguration.current.locales[0].language == "zh"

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
            message = stringResource(R.string.font_delete_confirm, if (isZh()) spec.nameZh else spec.name),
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
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                expandedHeight = MokeDimens.topBarHeight,
                colors = mokeTopBarColors(),
            )
        },
    ) { padding ->
        androidx.compose.foundation.lazy.LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 12.dp),
        ) {
            item {
                CenteredItem {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        FilledTonalButton(
                            onClick = { importLauncher.launch(arrayOf("*/*")) },
                            enabled = !importing,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (importing) {
                                androidx.compose.material3.CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                                Text("  " + stringResource(R.string.font_importing))
                            } else {
                                Text(stringResource(R.string.font_upload))
                            }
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
                    FontCard(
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
private fun FontCard(
    spec: FontSpec,
    state: FontInstallState,
    isPrimary: Boolean,
    isFallback: Boolean,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
    onSetPrimary: () -> Unit,
    onSetFallback: () -> Unit,
) {
    val zh = isZh()
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = com.briqt.moke.ui.theme.MokeShapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // 能力标签（比「中/英」二分更有信息量）：含中文可作回退；连字/内置各表其义。
            // 走共享 fontCapabilityBadges + MokeBadge，与外观页下拉里的同批标签保持一致。
            val badges: @Composable () -> Unit = {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    fontCapabilityBadges(
                        spec,
                        stringResource(R.string.tag_bundled),
                        stringResource(R.string.tag_local),
                        stringResource(R.string.tag_cjk),
                        stringResource(R.string.tag_ligature),
                        MaterialTheme.colorScheme.onSurfaceVariant,
                        MaterialTheme.colorScheme.onSurfaceVariant,
                        MaterialTheme.colorScheme.onSurfaceVariant,
                    ).forEach { MokeBadge(it.text, it.color) }
                }
            }
            val badgesBelow = largeText()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    // 中文界面显示中文名，英文界面显示字体本名（英文）。
                    Text(if (zh) spec.nameZh else spec.name, fontWeight = FontWeight.SemiBold)
                    Text(
                        spec.name + "  ·  " + spec.license,
                        fontFamily = MokeMono,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!badgesBelow) badges()
            }
            if (badgesBelow) badges()

            // 字体说明走资源，两种语言都看得到（此前只有中文目录内联，英文界面整段消失——
            // Maple Mono 那句「整包大，建议 WiFi」尤其要紧，155MB 的下载不能没有提示）。
            if (spec.noteRes != 0) {
                Text(
                    stringResource(spec.noteRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // 状态 / 下载
            when (state) {
                is FontInstallState.Downloading -> {
                    Column {
                        LinearProgressIndicator(
                            progress = { state.progress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            stringResource(R.string.font_downloading, (state.progress * 100).toInt()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                is FontInstallState.Failed -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(state.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = onDownload) { Text(stringResource(R.string.action_retry)) }
                    }
                }
                FontInstallState.Installed -> {
                    // 角色选择 + 删除
                    FlowRow(itemVerticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = isPrimary,
                            onClick = onSetPrimary,
                            label = { Text(stringResource(R.string.role_primary)) },
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = isPrimary,
                                borderColor = MaterialTheme.colorScheme.outlineVariant,
                            ),
                        )
                        FilterChip(
                            selected = isFallback,
                            onClick = onSetFallback,
                            label = { Text(stringResource(R.string.role_fallback)) },
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = isFallback,
                                borderColor = MaterialTheme.colorScheme.outlineVariant,
                            ),
                        )
                        Box(Modifier.weight(1f))
                        if (!spec.bundled) {
                            TextButton(onClick = onDelete) {
                                Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
                FontInstallState.Absent -> {
                    AssistChip(
                        onClick = onDownload,
                        label = { Text(stringResource(R.string.font_download) + fmtSize(spec.approxBytes).let { if (it.isNotBlank()) " · $it" else "" }) },
                    )
                }
            }
        }
    }
}
