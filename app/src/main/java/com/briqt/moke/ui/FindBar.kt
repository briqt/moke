package com.briqt.moke.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.extra

/** What a search found: which of how many is shown, and the way to its neighbours. */
internal class Found(val current: Int, val total: Int, val onPrev: () -> Unit, val onNext: () -> Unit)

/** One line to search in what is shown. It is a field as a whole, on whatever ground it lies. */
@Composable
internal fun FindBar(
    query: String,
    hint: String,
    onQuery: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    closeLabel: String = stringResource(R.string.action_close),
    found: Found? = null,
    /** Another value asks for the keyboard again. */
    focus: Any = Unit,
    onFocus: () -> Unit = {},
) {
    val requester = remember { FocusRequester() }
    LaunchedEffect(focus) { runCatching { requester.requestFocus(); onFocus() } }
    val colors = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 14.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(MokeIcons.Search, contentDescription = null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
        BasicTextField(
            value = query,
            onValueChange = onQuery,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
            cursorBrush = SolidColor(MaterialTheme.extra.seal),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { found?.onNext?.invoke() }),
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp).focusRequester(requester).semantics { contentDescription = hint },
        ) { field ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) Text(hint, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                field()
            }
        }
        if (found != null) {
            if (query.isNotEmpty()) Text(dataText("${found.current}/${found.total}"), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            BarButton(MokeIcons.KeyboardArrowUp, stringResource(R.string.viewer_search_prev), found.total > 0, found.onPrev)
            BarButton(MokeIcons.KeyboardArrowDown, stringResource(R.string.viewer_search_next), found.total > 0, found.onNext)
        }
        BarButton(MokeIcons.Close, closeLabel, true, onClose)
    }
}

@Composable
private fun BarButton(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.width(40.dp).heightIn(min = 48.dp)) {
        Icon(icon, contentDescription = label, Modifier.size(20.dp))
    }
}
