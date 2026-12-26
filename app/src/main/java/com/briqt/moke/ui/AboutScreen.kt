package com.briqt.moke.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.update.UpdateChecker
import com.briqt.moke.update.UpdateInfo
import com.briqt.moke.update.UpdateRelease
import com.briqt.moke.update.UpdateStatus
import kotlinx.coroutines.launch
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.ui.draw.clip

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    updateInfo: UpdateInfo? = null,
    includePrerelease: Boolean = false,
    onUpdate: (UpdateRelease) -> Unit = {},
    /** How far the update of the given tag has come, where it has; null offers it. */
    updateStep: (String) -> String? = { null },
    /** A check found this release on offer. */
    onOffered: (String) -> Unit = {},
    onIncludePrerelease: (Boolean) -> Unit = {},
    crashReportCount: Int = 0,
    onOpenDiagnostics: () -> Unit = {},
    onOpenLicenses: () -> Unit = {},
    onBack: (() -> Unit)?,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val version = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "-" }
            .getOrDefault("-")
    }
    // 启动时的静默检查若已发现新版，进来就直接呈现"有新版本"，不用再点一次检查。
    // 跳转目标用静默检查当时记下的该发布页地址（rc 就跳 rc 页）；
    // 旧版本只存了 tag 没存地址，为空时退回 releases/latest 兜底。
    var update by remember {
        mutableStateOf<UpdateStatus>(
            updateInfo?.let { UpdateStatus.Available(it.tag, it.url.ifBlank { "${UpdateChecker.REPO_URL}/releases/latest" }) }
                ?: UpdateStatus.Idle
        )
    }
    LaunchedEffect(updateInfo) {
        if (update is UpdateStatus.Idle && updateInfo != null) {
            update = UpdateStatus.Available(
                updateInfo.tag,
                updateInfo.url.ifBlank { "${UpdateChecker.REPO_URL}/releases/latest" },
            )
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { TopBarTitle(stringResource(R.string.about_title)) },
                navigationIcon = { BackButton(onBack) },
                expandedHeight = MokeDimens.topBarHeight,
                colors = mokeTopBarColors(),
            )
        },
    ) { padding ->
        CenteredScrollColumn(
            contentPadding = padding,
        ) {
            Column(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 16.dp), Arrangement.spacedBy(2.dp), Alignment.CenterHorizontally) {
                AppMark(56.dp)
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 8.dp))
                Text(stringResource(R.string.app_tagline), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            }
            fun check() {
                update = UpdateStatus.Checking
                scope.launch {
                    update = UpdateChecker.check(version, context, includePrerelease)
                    (update as? UpdateStatus.Available)?.let { onOffered(it.latest) }
                }
            }
            SettingsGroup {
                ListRow(
                    mark = { RowGlyph(MokeIcons.Info) },
                    title = stringResource(R.string.label_version),
                    subtitle = "v$version",
                    onClick = { if (update != UpdateStatus.Checking) check() },
                    trailing = {
                        when (val u = update) {
                            UpdateStatus.Idle -> TextButton(onClick = ::check) { Text(stringResource(R.string.check_update)) }
                            UpdateStatus.Checking -> CircularProgressIndicator(modifier = Modifier.padding(end = 12.dp).size(20.dp), strokeWidth = 2.dp)
                            is UpdateStatus.UpToDate -> Text(stringResource(R.string.up_to_date), color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(end = 12.dp))
                            is UpdateStatus.Available -> MokeButton(onClick = { onUpdate(UpdateRelease(u.latest, u.url)) }) {
                                Text(updateStep(u.latest) ?: stringResource(R.string.new_version, u.latest))
                            }
                            is UpdateStatus.Failed -> TextButton(onClick = ::check) { Text(stringResource(R.string.action_retry)) }
                        }
                    },
                )
                SwitchRow(
                    icon = MokeIcons.Science,
                    title = stringResource(R.string.include_prerelease),
                    checked = includePrerelease,
                    onCheckedChange = {
                        onIncludePrerelease(it)
                        // 口径变了，界面上已有的结论就不再成立——回到未检查态，别让旧结果留着骗人。
                        update = UpdateStatus.Idle
                    },
                )

                NavRow(
                    MokeIcons.History,
                    stringResource(R.string.about_changelog),
                    "",
                    onClick = { openWebUrl(context, "${UpdateChecker.REPO_URL}/releases") },
                )
                NavRow(
                    MokeIcons.BugReport,
                    stringResource(R.string.diag_title),
                    if (crashReportCount > 0) {
                        stringResource(R.string.diag_subtitle_count, crashReportCount)
                    } else {
                        stringResource(R.string.diag_subtitle_empty)
                    },
                    onClick = onOpenDiagnostics,
                )

                ListRow(
                    mark = { RowGlyph(MokeIcons.Code) },
                    title = stringResource(R.string.github_repo),
                    subtitle = REPO_LABEL,
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateChecker.REPO_URL)))
                        }
                    },
                )

                NavRow(
                    MokeIcons.Description,
                    stringResource(R.string.licenses_header),
                    "GPL-3.0-or-later",
                    onClick = onOpenLicenses,
                )
            }
            (update as? UpdateStatus.Failed)?.let { InfoNote(it.message, Modifier.padding(horizontal = RowPad, vertical = 6.dp), error = true) }

            val shareText = stringResource(R.string.about_share_text, UpdateChecker.REPO_URL)
            val shareChooser = stringResource(R.string.about_share_chooser)
            Pitch(
                onFeedback = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(FEEDBACK_URL)))
                    }
                },
                onShare = {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, shareText)
                    }
                    runCatching {
                        context.startActivity(Intent.createChooser(send, shareChooser))
                    }
                },
            )
        }
    }
}

/** 反馈落到 GitHub 的新建 issue 页，由仓库已有的 issue 模板引导填写。 */
private val FEEDBACK_URL = "${UpdateChecker.REPO_URL}/issues/new/choose"

/** What the project is for, with a way to say something and to pass it on. */
@Composable
private fun Pitch(onFeedback: () -> Unit, onShare: () -> Unit) {
    SectionHeader(stringResource(R.string.about_pitch_title), topPadding = 20.dp)
    Column(Modifier.padding(horizontal = RowPad), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.about_pitch_body), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            val share = if (largeText()) Modifier.fillMaxWidth() else Modifier.weight(1f)
            MokeButton(tonal = true, onClick = onFeedback, modifier = share) {
                ButtonLabel(MokeIcons.RateReview, stringResource(R.string.about_feedback))
            }
            MokeButton(tonal = true, onClick = onShare, modifier = share) {
                ButtonLabel(MokeIcons.Share, stringResource(R.string.about_share))
            }
        }
    }
}

@Composable
private fun ButtonLabel(icon: ImageVector, text: String) {
    Icon(icon, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
    Text(text)
}

/** 仓库地址的展示形态（去掉协议前缀，副标题里更干净）。 */
private val REPO_LABEL = UpdateChecker.REPO_URL.removePrefix("https://")

/** 应用图标落款：宣纸方块里是启动图标的笔形与印（与桌面图标同一份矢量）。 */
@Composable
private fun AppMark(size: androidx.compose.ui.unit.Dp) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(MokeShapes.card)
            .background(androidx.compose.ui.graphics.Color(0xFFEEECE6)),
        contentAlignment = Alignment.Center,
    ) {
        // 前景层 108 单位里可见区是中心 72：放大 1.5 倍，让笔形填满方块的安全区。
        Image(
            painterResource(R.drawable.ic_launcher_foreground),
            contentDescription = null,
            modifier = Modifier.requiredSize(size * 1.5f),
        )
    }
}
