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
import com.uplift.app.core.designsystem.components.UpliftTextButton
import com.uplift.app.core.designsystem.components.UpliftTextField
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-003 — Login screen (`docs/APP_FLOW.md` §2.3).
 */
@Composable
fun LoginScreen(
    onBack: () -> Unit,
    onForgotPasswordClick: () -> Unit,
    onCreateAccountClick: () -> Unit,
    onAuthenticated: (LoginDestination) -> Unit,
    viewModel: LoginViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val destination by viewModel.destination.collectAsStateWithLifecycle()

    LaunchedEffect(destination) {
        destination?.let {
            viewModel.consumeDestination()
            onAuthenticated(it)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(UpliftTheme.colors.background)
            .safeDrawingPadding()
            .imePadding(),
    ) {
        UpliftTopBar(
            title = "",
            onNavigateBack = onBack,
        )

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
                    text = stringResource(R.string.auth_log_in_title),
                    style = MaterialTheme.typography.headlineLarge,
                    color = UpliftTheme.colors.textPrimary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                Text(
                    text = stringResource(R.string.auth_log_in_subtitle),
                    style = MaterialTheme.typography.bodyLarge,
                    color = UpliftTheme.colors.textSecondary,
                )

                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space6))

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
                        imeAction = ImeAction.Next,
                    ),
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))

                UpliftPasswordField(
                    value = state.password,
                    onValueChange = viewModel::onPasswordChanged,
                    label = stringResource(R.string.auth_password_label),
                    errorText = state.passwordError,
                    enabled = !state.isLoading,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { viewModel.submit() }),
                )

                Box(modifier = Modifier.fillMaxWidth()) {
                    UpliftTextButton(
                        text = stringResource(R.string.auth_forgot_password),
                        onClick = onForgotPasswordClick,
                        enabled = !state.isLoading,
                        modifier = Modifier.align(Alignment.CenterEnd),
                    )
                }

                if (state.generalError != null) {
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    UpliftCard(containerColor = UpliftTheme.colors.errorContainer) {
                        Text(
                            text = state.generalError.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = UpliftTheme.colors.error,
                        )
                        if (state.showResendVerification) {
                            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                            UpliftTextButton(
                                text = stringResource(R.string.auth_resend_verification),
                                onClick = viewModel::resendVerification,
                                enabled = !state.isResendingVerification,
                            )
                        }
                    }
                }

                if (state.verificationResentMessage != null) {
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    Text(
                        text = state.verificationResentMessage.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = UpliftTheme.colors.success,
                    )
                }

                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space5))

                UpliftPrimaryButton(
                    text = stringResource(R.string.welcome_log_in),
                    onClick = viewModel::submit,
                    loading = state.isLoading,
                )

                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))

                Box(modifier = Modifier.fillMaxWidth()) {
                    UpliftTextButton(
                        text = stringResource(R.string.auth_need_account),
                        onClick = onCreateAccountClick,
                        enabled = !state.isLoading,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
            }
        }
    }
}
