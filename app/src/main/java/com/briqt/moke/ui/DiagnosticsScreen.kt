package com.briqt.moke.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.briqt.moke.R
import com.briqt.moke.diag.CrashKind
import com.briqt.moke.diag.CrashReport
import com.briqt.moke.diag.CrashUploader
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.ui.theme.extra
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(
    reports: List<CrashReport>,
    initialReportId: String? = null,
    onRefresh: () -> Unit,
    onUpload: suspend (String) -> CrashUploader.UploadResult,
    onClearAll: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedId by remember(initialReportId) { mutableStateOf(initialReportId) }
    var directEntry by remember(initialReportId) { mutableStateOf(initialReportId != null) }
    var confirmClear by remember { mutableStateOf(false) }
    var uploadingReportId by remember { mutableStateOf<String?>(null) }
    var uploadResult by remember(selectedId) { mutableStateOf<CrashUploader.UploadResult?>(null) }

    LaunchedEffect(Unit) { onRefresh() }

    val selected = reports.firstOrNull { it.reportId == selectedId }
    LaunchedEffect(selected?.reportId) {
        if (selected == null && directEntry) {
            directEntry = false
        }
    }
    BackHandler(enabled = selected != null && !directEntry) {
        selectedId = null
    }
    val handleBack = {
        if (selected != null && !directEntry) {
            selectedId = null
        } else {
            onBack()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { TopBarTitle(stringResource(if (selected == null) R.string.diag_title else R.string.diag_detail_title)) },
                navigationIcon = {
                    IconButton(onClick = handleBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
                actions = {
                    if (selected == null && reports.isNotEmpty()) {
                        IconButton(onClick = { confirmClear = true }) {
                            Icon(
                                Icons.Filled.DeleteOutline,
                                contentDescription = stringResource(R.string.diag_clear_all),
                            )
                        }
                    }
                },
                expandedHeight = MokeDimens.topBarHeight,
                colors = mokeTopBarColors(),
            )
        },
    ) { padding ->
        CenteredScrollColumn(
            contentPadding = padding,
            innerPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val uploaderConfigured = remember { CrashUploader.isConfigured() }
            if (selected != null) {
                val prettyJson = remember(selected.reportId, selected.timestampMs) {
                    selected.toWireJson(pretty = true)
                }
                val effectiveUploadedId = (uploadResult as? CrashUploader.UploadResult.Success)?.eventId
                    ?: selected.uploadedId
                Text(
                    stringResource(if (uploaderConfigured) R.string.diag_privacy_note else R.string.diag_privacy_note_offline),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                FlowRow(
                    itemVerticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MokeBadge(
                        text = crashKindLabel(selected.kind),
                        color = if (selected.kind == CrashKind.LMK) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
                    )
                    if (selected.uploaded) {
                        MokeBadge(
                            text = stringResource(R.string.diag_sent),
                            color = MaterialTheme.extra.ok,
                        )
                    }
                    Text(
                        selected.createdAt,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = MokeMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                val feedbackText = when (val res = uploadResult) {
                    CrashUploader.UploadResult.RateLimited -> stringResource(R.string.diag_send_rate_limited)
                    is CrashUploader.UploadResult.ServerError -> stringResource(R.string.diag_send_failed, stringResource(R.string.sync_err_server, res.code))
                    is CrashUploader.UploadResult.NetworkError -> stringResource(R.string.diag_send_failed, stringResource(res.reason))
                    is CrashUploader.UploadResult.Success, CrashUploader.UploadResult.NotConfigured, null -> null
                }
                if (uploaderConfigured) {
                    val isUploadingThis = uploadingReportId == selected.reportId
                    Button(
                        onClick = {
                            if (uploadingReportId != null) return@Button
                            val targetId = selected.reportId
                            uploadingReportId = targetId
                            uploadResult = null
                            scope.launch {
                                val result = try {
                                    onUpload(targetId)
                                } finally {
                                    if (uploadingReportId == targetId) uploadingReportId = null
                                }
                                if (selectedId == targetId) {
                                    uploadResult = result
                                }
                            }
                        },
                        enabled = uploadingReportId == null && !selected.uploaded,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (isUploadingThis) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.diag_sending))
                        } else {
                            Icon(
                                if (selected.uploaded) Icons.Filled.CheckCircle else Icons.AutoMirrored.Filled.Send,
                                contentDescription = null,
                                modifier = Modifier.size(ButtonDefaults.IconSize),
                            )
                            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                            Text(stringResource(when {
                                selected.uploaded -> R.string.diag_sent
                                feedbackText != null -> R.string.diag_send_retry
                                else -> R.string.diag_send_report
                            }))
                        }
                    }
                }

                if (!effectiveUploadedId.isNullOrBlank()) {
                    Surface(
                        shape = MokeShapes.card,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                try {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("moke-crash-id", effectiveUploadedId))
                                    Toast.makeText(context, R.string.diag_id_copied, Toast.LENGTH_SHORT).show()
                                } catch (_: Throwable) {
                                }
                            },
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Icon(
                                Icons.Filled.ContentCopy,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(15.dp),
                            )
                            Text(
                                stringResource(R.string.diag_report_id_card, effectiveUploadedId),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = MokeMono,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }

                feedbackText?.let { msg ->
                    Text(
                        msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    val share = if (largeText()) Modifier.fillMaxWidth() else Modifier.weight(1f)
                    FilledTonalButton(
                        onClick = {
                            try {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("moke-crash-report", prettyJson))
                                Toast.makeText(context, R.string.diag_copied, Toast.LENGTH_SHORT).show()
                            } catch (_: Throwable) {
                            }
                        },
                        modifier = share,
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(stringResource(R.string.diag_copy), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    FilledTonalButton(
                        onClick = {
                            try {
                                val url = selected.toGitHubIssueUrl(overrideUploadedId = effectiveUploadedId)
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            } catch (_: Throwable) {
                            }
                        },
                        modifier = share,
                    ) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(stringResource(R.string.diag_github_issue), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                Surface(
                    shape = MokeShapes.card,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    SelectionContainer {
                        Text(
                            text = prettyJson,
                            fontFamily = MokeMono,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .horizontalScroll(rememberScrollState())
                                .padding(12.dp),
                        )
                    }
                }
            } else if (reports.isEmpty()) {
                Surface(
                    shape = MokeShapes.card,
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(16.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                Icons.Filled.BugReport,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                stringResource(R.string.diag_empty_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        Text(
                            stringResource(R.string.diag_empty_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                Text(
                    stringResource(if (uploaderConfigured) R.string.diag_privacy_note else R.string.diag_privacy_note_offline),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SettingsGroup {
                    reports.forEach { report ->
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { selectedId = report.reportId },
                        ) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 60.dp)
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                            ) {
                                FlowRow(
                                    itemVerticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    MokeBadge(
                                        text = crashKindLabel(report.kind),
                                        color = if (report.kind == CrashKind.LMK) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
                                    )
                                    if (report.uploaded) {
                                        MokeBadge(
                                            text = stringResource(R.string.diag_sent),
                                            color = MaterialTheme.extra.ok,
                                        )
                                    }
                                    Spacer(Modifier.weight(1f))
                                    Text(
                                        report.createdAt,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = MokeMono,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    report.summary.ifBlank { crashKindLabel(report.kind) },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "v${report.appVersion} · ${report.uploadedId ?: report.fingerprint}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = MokeMono,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.diag_clear_confirm_title)) },
            text = { Text(stringResource(R.string.diag_clear_confirm_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        selectedId = null
                        onClearAll()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text(stringResource(R.string.diag_clear_all))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun crashKindLabel(kind: CrashKind): String = when (kind) {
    CrashKind.UNCAUGHT -> stringResource(R.string.diag_kind_uncaught)
    CrashKind.OOM -> stringResource(R.string.diag_kind_oom)
    CrashKind.NATIVE_CRASH -> stringResource(R.string.diag_kind_native)
    CrashKind.ANR -> stringResource(R.string.diag_kind_anr)
    CrashKind.LMK -> stringResource(R.string.diag_kind_lmk)
}
