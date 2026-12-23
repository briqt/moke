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
import androidx.compose.material3.AlertDialog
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

@Composable
internal fun TerminalInputDialog(
    keyboardMode: KeyboardMode,
    swipeMode: ScrollMode,
    isTelnet: Boolean = false,
    telnetCharset: TelnetCharset = TelnetCharset.UTF_8,
    telnetBackspace: TelnetBackspace = TelnetBackspace.DEL,
    onKeyboard: () -> Unit,
    onKeyboardMode: () -> Unit,
    onSwipeMode: () -> Unit,
    onTelnetCharset: () -> Unit = {},
    onTelnetBackspace: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.terminal_input), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                InputOptionRow(title = stringResource(R.string.show_keyboard), onClick = onKeyboard)
                InputOptionRow(
                    title = stringResource(R.string.keyboard_mode),
                    subtitle = stringResource(keyboardModeLabel(keyboardMode)),
                    onClick = onKeyboardMode,
                )
                InputOptionRow(
                    title = stringResource(R.string.scroll_mode),
                    subtitle = stringResource(scrollModeLabel(swipeMode)),
                    onClick = onSwipeMode,
                )
                if (isTelnet) {
                    InputOptionRow(
                        title = stringResource(R.string.field_telnet_charset),
                        subtitle = stringResource(telnetCharsetLabel(telnetCharset)),
                        onClick = onTelnetCharset,
                    )
                    InputOptionRow(
                        title = stringResource(R.string.field_telnet_backspace),
                        subtitle = stringResource(telnetBackspaceLabel(telnetBackspace)),
                        onClick = onTelnetBackspace,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}

@Composable
private fun InputOptionRow(title: String, subtitle: String? = null, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(MokeShapes.control)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        if (subtitle != null) {
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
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
internal fun TelnetCharsetDialog(
    current: TelnetCharset,
    onPick: (TelnetCharset) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.field_telnet_charset), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TelnetCharset.entries.forEach { c ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(MokeShapes.control)
                            .clickable { onPick(c) }
                            .padding(vertical = 6.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = current == c, onClick = { onPick(c) })
                        Text(
                            stringResource(telnetCharsetLabel(c)),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f).padding(start = 8.dp),
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}

@Composable
internal fun TelnetBackspaceDialog(
    current: TelnetBackspace,
    onPick: (TelnetBackspace) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.field_telnet_backspace), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TelnetBackspace.entries.forEach { b ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MokeShapes.control)
                            .clickable { onPick(b) }
                            .padding(vertical = 6.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        RadioButton(selected = current == b, onClick = { onPick(b) })
                        Column(Modifier.weight(1f).padding(start = 8.dp, top = 12.dp)) {
                            Text(stringResource(telnetBackspaceLabel(b)), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                stringResource(telnetBackspaceDesc(b)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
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
