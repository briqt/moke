package com.briqt.moke.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.MokeShapes
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 随包的许可声明：app.txt 手工维护，其余由各构建脚本从锁定的依赖收集。 */
internal val NOTICE_FILES = listOf(
    R.string.licenses_app to "notices/app.txt",
    R.string.licenses_terminal to "build/NOTICES.txt",
    R.string.licenses_core to "notices/rust.txt",
    R.string.licenses_network to "notices/go.txt",
    R.string.licenses_viewer to "viewer/NOTICES.txt",
)

internal data class Notice(val names: String, val text: String)

private val NoticeHeading = Regex("^== (.*) ==$", RegexOption.MULTILINE)

internal fun parseNotices(file: String): List<Notice> {
    val headings = NoticeHeading.findAll(file).toList()
    return headings.mapIndexed { i, heading ->
        val end = headings.getOrNull(i + 1)?.range?.first ?: file.length
        Notice(heading.groupValues[1], file.substring(heading.range.last + 1, end).trim('\n'))
    }
}

private val BlankLines = Regex("\n\\s*\n")
private val ListItem = Regex("^([-*•=#]|\\d{1,2}[.)]\\s|\\(?[a-z0-9]{1,2}\\)\\s|Copyright\\b).*")

/** 原文按固定列宽折行，在手机上会再折一次。接回被折断的行，条目、版权行与短行保持分行。 */
internal fun noticeParagraphs(text: String): List<String> = text.split(BlankLines).map { block ->
    val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
    lines.withIndex().joinToString("") { (i, line) ->
        when {
            i == 0 -> line
            lines[i - 1].length >= WRAPPED_LINE && !ListItem.matches(line) -> " $line"
            else -> "\n$line"
        }
    }
}.filter { it.isNotEmpty() }

private const val WRAPPED_LINE = 45

/** 读不出或没有内容的一组留空，由页面提示，不影响其余各组。 */
internal fun readNotices(open: (String) -> InputStream): List<Pair<Int, List<Notice>>> = NOTICE_FILES.map { (title, path) ->
    title to try {
        parseNotices(open(path).bufferedReader().use { it.readText() })
    } catch (_: IOException) {
        emptyList()
    }
}

/** 开源与许可：按来源分组列出组件，点开看许可原文。原文较长，两级都用惰性列表。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LicensesScreen(onBack: () -> Unit) {
    val assets = LocalContext.current.assets
    val groups by produceState(emptyList<Pair<Int, List<Notice>>>()) {
        value = withContext(Dispatchers.IO) { readNotices(assets::open) }
    }
    var selected by remember { mutableStateOf<Notice?>(null) }
    BackHandler(enabled = selected != null) { selected = null }
    val listState = rememberLazyListState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { TopBarTitle(selected?.names ?: stringResource(R.string.licenses_header)) },
                navigationIcon = {
                    IconButton(onClick = { if (selected != null) selected = null else onBack() }) {
                        Icon(MokeIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                expandedHeight = MokeDimens.topBarHeight,
                colors = mokeTopBarColors(),
            )
        },
    ) { padding ->
        val modifier = Modifier.fillMaxSize().padding(padding)
        val notice = selected
        if (notice != null) {
            val paragraphs = remember(notice) { noticeParagraphs(notice.text) }
            LazyColumn(
                modifier,
                contentPadding = PaddingValues(start = RowSide + RowPad, end = RowSide + RowPad, top = 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item {
                    CenteredItem {
                        Text(notice.names, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
                items(paragraphs) { paragraph ->
                    CenteredItem {
                        Text(paragraph, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        } else {
            LazyColumn(
                modifier,
                state = listState,
                contentPadding = RowsPadding,
            ) {
                item {
                    CenteredItem {
                        RowsNote(stringResource(R.string.licenses_body))
                    }
                }
                groups.forEach { (title, notices) ->
                    item {
                        CenteredItem { SectionHeader(stringResource(title)) }
                    }
                    if (notices.isEmpty()) item {
                        CenteredItem { InfoNote(stringResource(R.string.licenses_unreadable), Modifier.padding(horizontal = RowPad), error = true) }
                    }
                    items(notices) { row ->
                        CenteredItem {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MokeShapes.card)
                                    .clickable { selected = row }
                                    .heightIn(min = RowOneLine)
                                    .padding(horizontal = RowPad, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    row.names,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
