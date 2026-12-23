package com.uplift.app.features.auth

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftPasswordField
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * Password-recovery destination opened after `uplift://auth-callback?flow=recovery&code=...`.
 */
@Composable
fun ResetPasswordScreen(
    onPasswordUpdated: () -> Unit,
    viewModel: ResetPasswordViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(state.completed) {
        if (state.completed) {
            onPasswordUpdated()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(UpliftTheme.colors.background)
            .safeDrawingPadding()
            .imePadding(),
    ) {
        UpliftTopBar(title = stringResource(R.string.auth_reset_password_title))

        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 520.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard)
                    .padding(top = UpliftTheme.spacing.space4, bottom = UpliftTheme.spacing.space6),
            ) {
                Text(
                    text = stringResource(R.string.auth_reset_password_subtitle),
                    style = MaterialTheme.typography.bodyLarge,
                    color = UpliftTheme.colors.textSecondary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space6))

                UpliftPasswordField(
                    value = state.newPassword,
                    onValueChange = viewModel::onNewPasswordChanged,
                    label = stringResource(R.string.auth_new_password_label),
                    helperText = stringResource(R.string.auth_password_policy),
                    errorText = state.passwordError,
                    enabled = !state.isLoading,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Next,
                    ),
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))

                UpliftPasswordField(
                    value = state.confirmPassword,
                    onValueChange = viewModel::onConfirmPasswordChanged,
                    label = stringResource(R.string.auth_confirm_password_label),
                    errorText = state.confirmError,
                    enabled = !state.isLoading,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { viewModel.submit() }),
                )

                if (state.generalError != null) {
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                    UpliftCard(containerColor = UpliftTheme.colors.errorContainer) {
                        Text(
                            text = state.generalError.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = UpliftTheme.colors.error,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space5))
                UpliftPrimaryButton(
                    text = stringResource(R.string.auth_save_new_password),
                    onClick = viewModel::submit,
                    loading = state.isLoading,
                )
            }
        }
    }
}
