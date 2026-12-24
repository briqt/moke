package com.briqt.moke.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeIcons
import kotlinx.coroutines.launch

/** Only draft pages use this shell; immediate settings and read-only panels do not. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EditorScaffold(
    title: String,
    dirty: Boolean,
    submitting: Boolean,
    onLeave: () -> Unit,
    onSave: (() -> Unit)? = null,
    submittingLabel: Int = R.string.action_saving,
    /**
     * Asks the submission under way to stop and tells whether nothing came of it, so that the page may be left.
     * Without it the page cannot be left until the submission has ended.
     */
    onStop: (suspend () -> Boolean)? = null,
    /** Set once a submission may have taken effect without an answer. Leaving discards nothing then, and this says so. */
    unconfirmed: String? = null,
    content: @Composable (PaddingValues) -> Unit,
) {
    var confirmLeave by remember { mutableStateOf(false) }
    var stopping by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val held = submitting && (onStop == null || stopping)
    /** Where to instead of back, when something beside the page was chosen. */
    var elsewhere by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun leave(to: (() -> Unit)?) {
        elsewhere = to
        fun ask() { if (dirty || unconfirmed != null) confirmLeave = true else (to ?: onLeave)() }
        if (!submitting) ask()
        else if (onStop != null && !stopping) {
            stopping = true
            scope.launch {
                try { if (onStop()) ask() } finally { stopping = false }
            }
        }
    }
    BackHandler { leave(null) }
    LeaveGuard { leave(it) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { TopBarTitle(title) },
                navigationIcon = {
                    IconButton(onClick = { leave(null) }, enabled = !held) {
                        Icon(MokeIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                actions = {
                    if (onSave != null) TextButton(onClick = onSave, enabled = !submitting, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
                        Text(stringResource(if (submitting) submittingLabel else R.string.action_save))
                    }
                },
                expandedHeight = MokeDimens.topBarHeight,
                colors = mokeTopBarColors(),
            )
        },
        content = content,
    )
    if (confirmLeave) {
        ConfirmDialog(
            title = stringResource(if (unconfirmed == null) R.string.editor_discard_title else R.string.editor_unconfirmed_title),
            message = unconfirmed ?: stringResource(R.string.editor_discard_message),
            confirmLabel = stringResource(if (unconfirmed == null) R.string.action_discard_changes else R.string.action_leave_page),
            dismissLabel = stringResource(R.string.action_keep_editing),
            destructive = true,
            onConfirm = { confirmLeave = false; (elsewhere ?: onLeave)() },
            onDismiss = { confirmLeave = false },
        )
    }
}

internal class EditorTarget {
    val focus = FocusRequester()
    val bring = BringIntoViewRequester()
    suspend fun reveal(focusInput: Boolean = true) {
        androidx.compose.runtime.withFrameNanos { }
        bring.bringIntoView()
        if (focusInput) focus.requestFocus()
    }
}

internal fun Modifier.editorTarget(target: EditorTarget): Modifier =
    bringIntoViewRequester(target.bring).focusRequester(target.focus)

fun storeFailureMessage(reason: StoreFailure): Int = com.briqt.moke.data.storeFailureMessage(reason)
