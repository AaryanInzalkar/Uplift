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
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.components.UpliftTextField
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-005 — Forgot Password screen (`docs/APP_FLOW.md` §2.5).
 * Always uses non-enumerating confirmation copy.
 */
@Composable
fun ForgotPasswordScreen(
    onBack: () -> Unit,
    viewModel: ForgotPasswordViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(UpliftTheme.colors.background)
            .safeDrawingPadding()
            .imePadding(),
    ) {
        UpliftTopBar(title = "", onNavigateBack = onBack)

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
                    .padding(bottom = UpliftTheme.spacing.space6),
            ) {
                Text(
                    text = stringResource(R.string.auth_forgot_title),
                    style = MaterialTheme.typography.headlineLarge,
                    color = UpliftTheme.colors.textPrimary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                Text(
                    text = stringResource(R.string.auth_forgot_subtitle),
                    style = MaterialTheme.typography.bodyLarge,
                    color = UpliftTheme.colors.textSecondary,
                )

                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space6))

                if (state.sent) {
                    UpliftCard(containerColor = UpliftTheme.colors.successContainer) {
                        Text(
                            text = stringResource(R.string.auth_reset_sent_message),
                            style = MaterialTheme.typography.bodyMedium,
                            color = UpliftTheme.colors.success,
                        )
                    }
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space5))
                    UpliftSecondaryButton(
                        text = stringResource(R.string.auth_back_to_login),
                        onClick = onBack,
                    )
                } else {
                    UpliftTextField(
                        value = state.email,
                        onValueChange = viewModel::onEmailChanged,
                        label = stringResource(R.string.auth_email_label),
                        placeholder = stringResource(R.string.auth_email_placeholder),
                        errorText = state.emailError,
                        required = true,
                        enabled = !state.isLoading,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Email,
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
                        text = stringResource(R.string.auth_send_reset_link),
                        onClick = viewModel::submit,
                        loading = state.isLoading,
                    )
                }
            }
        }
    }
}
