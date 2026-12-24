package com.briqt.moke.ui

import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.R
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.TextField
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import com.briqt.moke.ui.theme.mokeTextFieldColors

/** Set inside of a [FieldGroup], which rounds the corners of the whole. */
private val LocalGrouped = staticCompositionLocalOf { false }

/** Fields that belong together, one under the other like the rows of a list. */
@Composable
internal fun FieldGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    CompositionLocalProvider(LocalGrouped provides true) {
        Column(modifier.clip(RoundedCornerShape(12.dp)), verticalArrangement = Arrangement.spacedBy(2.dp), content = content)
    }
}

@Composable
private fun fieldShape(hasNote: Boolean): Shape = when {
    !LocalGrouped.current -> RoundedCornerShape(10.dp)
    // The note under it ends the block that can be seen.
    hasNote -> RoundedCornerShape(3.dp, 3.dp, 12.dp, 12.dp)
    else -> RoundedCornerShape(3.dp)
}

/** The one text field of the app: filled, without a line, and a little lower than Material's. */
@Composable
internal fun MokeTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = LocalTextStyle.current,
    label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
) = TextField(
    value = value, onValueChange = onValueChange, modifier = modifier.heightIn(min = 50.dp), enabled = enabled, readOnly = readOnly,
    textStyle = textStyle, label = label, placeholder = placeholder, leadingIcon = leadingIcon, trailingIcon = trailingIcon,
    supportingText = supportingText, isError = isError, visualTransformation = visualTransformation, keyboardOptions = keyboardOptions,
    keyboardActions = keyboardActions, singleLine = singleLine, maxLines = maxLines, minLines = minLines,
    shape = fieldShape(supportingText != null), colors = mokeTextFieldColors(),
)

@Composable
internal fun MokeTextField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    textStyle: TextStyle = LocalTextStyle.current,
    label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
) = TextField(
    value = value, onValueChange = onValueChange, modifier = modifier.heightIn(min = 50.dp), enabled = enabled,
    textStyle = textStyle, label = label, placeholder = placeholder, leadingIcon = leadingIcon, trailingIcon = trailingIcon,
    supportingText = supportingText, isError = isError, visualTransformation = visualTransformation, keyboardOptions = keyboardOptions,
    keyboardActions = keyboardActions, singleLine = singleLine, maxLines = maxLines, minLines = minLines,
    shape = fieldShape(supportingText != null), colors = mokeTextFieldColors(),
)

/** Show validation after blur or submit, and clear it as soon as the value is corrected. */
@Composable
internal fun FormTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    error: String? = null,
    submitted: Boolean = false,
    hint: String? = null,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    textStyle: TextStyle = LocalTextStyle.current,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailingIcon: @Composable (() -> Unit)? = null,
) {
    if (showsSecret(value, keyboardOptions, visualTransformation)) KeepOutOfRecents()
    FormTextFieldFeedback(modifier, error, submitted, hint) { fieldModifier, isError, supportingText ->
        MokeTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label) },
            modifier = fieldModifier,
            enabled = enabled,
            singleLine = singleLine,
            minLines = minLines,
            maxLines = maxLines,
            textStyle = textStyle,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            visualTransformation = visualTransformation,
            trailingIcon = trailingIcon,
            isError = isError,
            supportingText = supportingText,
        )
    }
}

/** Retain caller-owned selection and IME composition without changing String field behavior. */
@Composable
internal fun FormTextField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    error: String? = null,
    submitted: Boolean = false,
    hint: String? = null,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailingIcon: @Composable (() -> Unit)? = null,
) {
    if (showsSecret(value.text, keyboardOptions, visualTransformation)) KeepOutOfRecents()
    FormTextFieldFeedback(modifier, error, submitted, hint) { fieldModifier, isError, supportingText ->
        MokeTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label) },
            modifier = fieldModifier,
            enabled = enabled,
            singleLine = singleLine,
            minLines = minLines,
            maxLines = maxLines,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            visualTransformation = visualTransformation,
            trailingIcon = trailingIcon,
            isError = isError,
            supportingText = supportingText,
        )
    }
}

private fun showsSecret(value: String, keyboard: KeyboardOptions, shown: VisualTransformation) =
    value.isNotEmpty() && keyboard.keyboardType == KeyboardType.Password && shown == VisualTransformation.None

@Composable
private fun FormTextFieldFeedback(
    modifier: Modifier,
    error: String?,
    submitted: Boolean,
    hint: String?,
    content: @Composable (Modifier, Boolean, @Composable (() -> Unit)?) -> Unit,
) {
    var focusedBefore by remember { mutableStateOf(false) }
    var blurred by remember { mutableStateOf(false) }
    val visibleError = error?.takeIf { submitted || blurred }
    content(
        modifier.fillMaxWidth().onFocusChanged {
            if (it.isFocused) focusedBefore = true else if (focusedBefore) blurred = true
        },
        visibleError != null,
        (visibleError ?: hint)?.let { message -> { Text(message) } },
    )
}

/** Two short fields share a line, evenly unless [secondWidth] is given; with large text each has its own. */
@Composable
internal fun FieldPair(first: @Composable (Modifier) -> Unit, secondWidth: Dp? = null, second: @Composable (Modifier) -> Unit) {
    if (largeText()) {
        first(Modifier)
        second(Modifier)
    } else Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        first(Modifier.weight(1f))
        second(if (secondWidth != null) Modifier.width(secondWidth) else Modifier.weight(1f))
    }
}

@Composable
internal fun RevealToggle(revealed: Boolean, enabled: Boolean = true, onToggle: () -> Unit) {
    IconButton(onClick = onToggle, enabled = enabled) {
        Icon(if (revealed) MokeIcons.VisibilityOff else MokeIcons.Visibility,
            contentDescription = stringResource(if (revealed) R.string.action_hide else R.string.action_reveal))
    }
}

/** What there is to say about the field above it, starting where its text does. */
@Composable
internal fun FormNote(text: String, error: Boolean = false) = InfoNote(text, Modifier.padding(horizontal = RowPad, vertical = 2.dp), error)

/** Removes what the form is about. Asked again before it happens. */
@Composable
internal fun RemoveRow(text: String, enabled: Boolean, onClick: () -> Unit) {
    val color = MaterialTheme.colorScheme.error.copy(alpha = if (enabled) 1f else 0.38f)
    Row(
        Modifier.padding(top = 12.dp).fillMaxWidth().clip(MokeShapes.card).clickable(enabled, role = Role.Button, onClick = onClick).heightIn(min = 48.dp).padding(horizontal = RowPad),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowGlyph(MokeIcons.Delete, color)
        Text(text, Modifier.padding(start = 14.dp), style = MaterialTheme.typography.bodyLarge, color = color)
    }
}
