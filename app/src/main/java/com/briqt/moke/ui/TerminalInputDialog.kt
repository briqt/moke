package com.briqt.moke.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.data.KeyboardMode
import com.briqt.moke.data.ScrollMode
import com.briqt.moke.data.TelnetBackspace
import com.briqt.moke.data.TelnetCharset
import com.briqt.moke.ui.theme.MokeShapes

/** How the keyboard and a swipe act in this session, chosen in place. */
@Composable
internal fun TerminalInputDialog(
    keyboardMode: KeyboardMode,
    swipeMode: ScrollMode,
    isTelnet: Boolean = false,
    telnetCharset: TelnetCharset = TelnetCharset.UTF_8,
    telnetBackspace: TelnetBackspace = TelnetBackspace.DEL,
    onKeyboard: () -> Unit,
    onKeyboardMode: (KeyboardMode) -> Unit,
    onSwipeMode: (ScrollMode) -> Unit,
    onTelnetCharset: (TelnetCharset) -> Unit = {},
    onTelnetBackspace: (TelnetBackspace) -> Unit = {},
    onDismiss: () -> Unit,
) {
    MokeDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.terminal_input)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                InputChoice(R.string.keyboard_mode, KeyboardMode.entries, keyboardMode, ::keyboardModeLabel, stringResource(keyboardModeDesc(keyboardMode)), onKeyboardMode)
                InputChoice(R.string.scroll_mode, ScrollMode.entries, swipeMode, ::scrollModeLabel, stringResource(when (swipeMode) {
                    ScrollMode.SMART -> R.string.scroll_temporary
                    ScrollMode.WHEEL -> R.string.scroll_wheel_description
                    ScrollMode.ARROWS -> R.string.scroll_arrows_description
                }), onSwipeMode)
                if (isTelnet) {
                    InputChoice(R.string.field_telnet_charset, TelnetCharset.entries, telnetCharset, ::telnetCharsetLabel, null, onTelnetCharset)
                    InputChoice(R.string.field_telnet_backspace, TelnetBackspace.entries, telnetBackspace, ::telnetBackspaceLabel, stringResource(telnetBackspaceDesc(telnetBackspace)), onTelnetBackspace)
                }
            }
        },
        dismissButton = { TextButton(onClick = onKeyboard) { Text(stringResource(R.string.show_keyboard)) } },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}

@Composable
private fun <T> InputChoice(title: Int, options: List<T>, chosen: T, label: (T) -> Int, note: String?, onPick: (T) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(title), style = MaterialTheme.typography.bodySmall)
        MokeSegmentedChoices(options.map { stringResource(label(it)) }, options.indexOf(chosen), { onPick(options[it]) })
        if (note != null) Text(note, style = MaterialTheme.typography.bodySmall)
    }
}

internal fun telnetCharsetLabel(c: TelnetCharset): Int = when (c) {
    TelnetCharset.UTF_8 -> R.string.telnet_charset_utf8
    TelnetCharset.GB18030 -> R.string.telnet_charset_gb18030
}

internal fun telnetBackspaceLabel(b: TelnetBackspace): Int = when (b) {
    TelnetBackspace.DEL -> R.string.telnet_backspace_del
    TelnetBackspace.CTRL_H -> R.string.telnet_backspace_ctrl_h
}

private fun telnetBackspaceDesc(b: TelnetBackspace): Int = when (b) {
    TelnetBackspace.DEL -> R.string.telnet_backspace_del_desc
    TelnetBackspace.CTRL_H -> R.string.telnet_backspace_ctrl_h_desc
}


@Composable
internal fun TemporarySwipeHint(mode: ScrollMode, onAutomatic: () -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier = modifier, shape = MokeShapes.control, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(if (mode == ScrollMode.WHEEL) R.string.scroll_temporary_wheel else R.string.scroll_temporary_arrows),
                style = MaterialTheme.typography.labelMedium,
            )
            TextButton(onClick = onAutomatic) { Text(stringResource(R.string.scroll_reset_automatic)) }
        }
    }
}
