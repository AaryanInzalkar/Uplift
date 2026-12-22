package com.uplift.app.core.designsystem.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import com.uplift.app.R
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * Standard Calm Energy text input with label above the field, rounded corners,
 * optional/required indicator, and inline validation feedback (`docs/UI_UX_BRIEF.md` §7.2).
 */
@Composable
fun UpliftTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    helperText: String? = null,
    errorText: String? = null,
    required: Boolean = false,
    optional: Boolean = false,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    singleLine: Boolean = true,
    maxLines: Int = if (singleLine) 1 else 4,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    val isError = !errorText.isNullOrBlank()
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = UpliftTheme.colors.textPrimary,
            )
            when {
                required -> Text(
                    text = stringResource(R.string.label_required),
                    style = MaterialTheme.typography.bodySmall,
                    color = UpliftTheme.colors.textSecondary,
                )
                optional -> Text(
                    text = stringResource(R.string.label_optional),
                    style = MaterialTheme.typography.bodySmall,
                    color = UpliftTheme.colors.textSecondary,
                )
            }
        }
        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = UpliftTheme.spacing.inputMinHeight)
                .semantics(mergeDescendants = false) {},
            enabled = enabled,
            readOnly = readOnly,
            singleLine = singleLine,
            maxLines = maxLines,
            isError = isError,
            placeholder = placeholder?.let {
                {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodyLarge,
                        color = UpliftTheme.colors.textTertiary,
                    )
                }
            },
            leadingIcon = leadingIcon,
            trailingIcon = trailingIcon,
            visualTransformation = visualTransformation,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            textStyle = MaterialTheme.typography.bodyLarge,
            shape = RoundedCornerShape(UpliftTheme.radius.input),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = UpliftTheme.colors.surface,
                unfocusedContainerColor = UpliftTheme.colors.surface,
                disabledContainerColor = UpliftTheme.colors.surfaceSubtle,
                errorContainerColor = UpliftTheme.colors.surface,
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = UpliftTheme.colors.borderStrong,
                errorBorderColor = UpliftTheme.colors.error,
                focusedTextColor = UpliftTheme.colors.textPrimary,
                unfocusedTextColor = UpliftTheme.colors.textPrimary,
                disabledTextColor = UpliftTheme.colors.disabled,
                cursorColor = MaterialTheme.colorScheme.primary,
            ),
            supportingText = if (isError || !helperText.isNullOrBlank()) {
                {
                    Text(
                        text = if (isError) errorText.orEmpty() else helperText.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isError) {
                            UpliftTheme.colors.error
                        } else {
                            UpliftTheme.colors.textSecondary
                        },
                    )
                }
            } else {
                null
            },
        )
    }
}

/**
 * Password input built on [UpliftTextField] with an accessible show/hide toggle.
 */
@Composable
fun UpliftPasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    helperText: String? = null,
    errorText: String? = null,
    required: Boolean = true,
    enabled: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    var passwordVisible by rememberSaveable { mutableStateOf(false) }

    UpliftTextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        modifier = modifier,
        placeholder = placeholder,
        helperText = helperText,
        errorText = errorText,
        required = required,
        enabled = enabled,
        singleLine = true,
        visualTransformation = if (passwordVisible) {
            VisualTransformation.None
        } else {
            PasswordVisualTransformation()
        },
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        trailingIcon = {
            UpliftIconButton(
                icon = if (passwordVisible) {
                    Icons.Outlined.VisibilityOff
                } else {
                    Icons.Outlined.Visibility
                },
                contentDescription = if (passwordVisible) {
                    stringResource(R.string.cd_hide_password)
                } else {
                    stringResource(R.string.cd_show_password)
                },
                onClick = { passwordVisible = !passwordVisible },
            )
        },
    )
}
