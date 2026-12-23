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
import com.uplift.app.core.designsystem.components.UpliftCheckboxRow
import com.uplift.app.core.designsystem.components.UpliftPasswordField
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftTextButton
import com.uplift.app.core.designsystem.components.UpliftTextField
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-004 — Sign Up screen, Step 1 of two-step registration (`docs/APP_FLOW.md` §2.4).
 */
@Composable
fun SignUpScreen(
    onBack: () -> Unit,
    onLogInClick: () -> Unit,
    onSignedUp: (SignUpDestination) -> Unit,
    viewModel: SignUpViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val destination by viewModel.destination.collectAsStateWithLifecycle()

    LaunchedEffect(destination) {
        destination?.let {
            viewModel.consumeDestination()
            onSignedUp(it)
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
                    text = stringResource(R.string.auth_sign_up_title),
                    style = MaterialTheme.typography.headlineLarge,
                    color = UpliftTheme.colors.textPrimary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                Text(
                    text = stringResource(R.string.auth_sign_up_subtitle),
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
                    errorText = state.confirmPasswordError,
                    enabled = !state.isLoading,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { viewModel.submit() }),
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))

                UpliftCheckboxRow(
                    label = stringResource(R.string.auth_terms_checkbox),
                    checked = state.acceptedTerms,
                    onCheckedChange = viewModel::onTermsChanged,
                    errorText = state.termsError,
                    enabled = !state.isLoading,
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
                    text = stringResource(R.string.welcome_create_account),
                    onClick = viewModel::submit,
                    loading = state.isLoading,
                )

                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))

                Box(modifier = Modifier.fillMaxWidth()) {
                    UpliftTextButton(
                        text = stringResource(R.string.auth_have_account),
                        onClick = onLogInClick,
                        enabled = !state.isLoading,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
            }
        }
    }
}
