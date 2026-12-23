package com.briqt.moke.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.RateReview
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.update.UpdateChecker
import com.briqt.moke.update.UpdateInfo
import com.briqt.moke.update.UpdateStatus
import kotlinx.coroutines.launch
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.draw.clip

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    updateInfo: UpdateInfo? = null,
    includePrerelease: Boolean = false,
    onIncludePrerelease: (Boolean) -> Unit = {},
    crashReportCount: Int = 0,
    onOpenDiagnostics: () -> Unit = {},
    onOpenLicenses: () -> Unit = {},
    onBack: () -> Unit,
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
        CenteredScrollColumn(
            contentPadding = padding,
            innerPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 头部：图标落款 + 名称 + 定位
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                AppMark(56.dp)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.app_title), style = MaterialTheme.typography.titleLarge)
                    Text(
                        stringResource(R.string.app_tagline),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 版本 + 检查更新：固定最小行高（=按钮触控高度），避免"检查更新→进度→结果"三态控件高度不同导致整行重排、文字跳动。
            // 大字号下按钮放不进同一行时换到下一行。
            FlowRow(
                horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    InfoLabel(stringResource(R.string.label_version))
                    Text("v$version", fontFamily = MokeMono)
                }
                when (val u = update) {
                    UpdateStatus.Idle -> TextButton(onClick = {
                        update = UpdateStatus.Checking
                        scope.launch { update = UpdateChecker.check(version, context, includePrerelease) }
                    }) { Text(stringResource(R.string.check_update)) }
                    UpdateStatus.Checking -> CircularProgressIndicator(modifier = Modifier.padding(end = 8.dp), strokeWidth = 2.dp)
                    is UpdateStatus.UpToDate -> Text(stringResource(R.string.up_to_date), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    is UpdateStatus.Available -> Button(onClick = {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u.url))) }
                    }) { Text(stringResource(R.string.new_version, u.latest)) }
                    is UpdateStatus.Failed -> TextButton(onClick = {
                        update = UpdateStatus.Checking
                        scope.launch { update = UpdateChecker.check(version, context, includePrerelease) }
                    }) { Text(stringResource(R.string.action_retry)) }
                }
            }
            (update as? UpdateStatus.Failed)?.let { InfoNote(it.message, error = true) }

            SettingsGroup {
                SwitchRow(
                    icon = Icons.Filled.Science,
                    title = stringResource(R.string.include_prerelease),
                    checked = includePrerelease,
                    onCheckedChange = {
                        onIncludePrerelease(it)
                        // 口径变了，界面上已有的结论就不再成立——回到未检查态，别让旧结果留着骗人。
                        update = UpdateStatus.Idle
                    },
                )

                NavRow(
                    Icons.Filled.BugReport,
                    stringResource(R.string.diag_title),
                    if (crashReportCount > 0) {
                        stringResource(R.string.diag_subtitle_count, crashReportCount)
                    } else {
                        stringResource(R.string.diag_subtitle_empty)
                    },
                    onClick = onOpenDiagnostics,
                )

                NavRow(
                    Icons.Filled.Code,
                    stringResource(R.string.github_repo),
                    REPO_LABEL,
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateChecker.REPO_URL)))
                        }
                    },
                )

                NavRow(
                    Icons.Filled.Description,
                    stringResource(R.string.licenses_header),
                    "GPL-3.0-or-later",
                    onClick = onOpenLicenses,
                )
            }

            val shareText = stringResource(R.string.about_share_text, UpdateChecker.REPO_URL)
            val shareChooser = stringResource(R.string.about_share_chooser)
            PitchCard(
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
                modifier = Modifier.padding(top = 10.dp),
            )
        }
    }
}

/** 反馈落到 GitHub 的新建 issue 页，由仓库已有的 issue 模板引导填写。 */
private val FEEDBACK_URL = "${UpdateChecker.REPO_URL}/issues/new/choose"

/**
 * 寄语卡片：项目目标 + 欢迎反馈 + 欢迎分享。沿用与设置/入口行相同的卡片底色（只取主题的颜色角色，
 * 不另调色），深浅色与壁纸取色下自动跟随；两个动作就近放在文字下方，各一步可达。
 */
@Composable
private fun PitchCard(onFeedback: () -> Unit, onShare: () -> Unit, modifier: Modifier = Modifier) {
    Card(
        shape = MokeShapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(R.string.about_pitch_title),
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                stringResource(R.string.about_pitch_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            ) {
                val share = if (largeText()) Modifier.fillMaxWidth() else Modifier.weight(1f)
                FilledTonalButton(onClick = onFeedback, modifier = share) {
                    ButtonLabel(Icons.Filled.RateReview, stringResource(R.string.about_feedback))
                }
                FilledTonalButton(onClick = onShare, modifier = share) {
                    ButtonLabel(Icons.Filled.Share, stringResource(R.string.about_share))
                }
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

@Composable
private fun InfoLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.widthIn(min = 72.dp).padding(end = 8.dp),
    )
}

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
