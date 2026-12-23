package com.uplift.app.features.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import com.uplift.app.core.designsystem.components.UpliftAvatar
import com.uplift.app.core.designsystem.components.UpliftAvatarSize
import com.uplift.app.core.designsystem.components.UpliftBottomSheet
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftConfirmDialog
import com.uplift.app.core.designsystem.components.UpliftDestructiveButton
import com.uplift.app.core.designsystem.components.UpliftErrorState
import com.uplift.app.core.designsystem.components.UpliftPasswordField
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-080 — Live Profile tab (`docs/APP_FLOW.md` §9.1).
 * Shows real profile fields, truthful empty progress state (no fake XP/streaks),
 * Edit Profile, Change Password, and Sign Out through the fail-closed barrier.
 */
@Composable
fun ProfileScreen(
    onEditProfile: () -> Unit = {},
    onSignedOut: () -> Unit = {},
    onShowMessage: (String) -> Unit = {},
    viewModel: ProfileViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val signedOut by viewModel.signedOut.collectAsStateWithLifecycle()

    LaunchedEffect(signedOut) {
        if (signedOut) {
            viewModel.consumeSignedOut()
            onSignedOut()
        }
    }

    LaunchedEffect(state.passwordUpdatedMessage) {
        state.passwordUpdatedMessage?.let {
            viewModel.consumePasswordUpdatedMessage()
            onShowMessage(it)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.loadProfile()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard)
            .padding(vertical = UpliftTheme.spacing.space4),
        verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
    ) {
        when {
            state.isLoading && state.profile == null -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = UpliftTheme.spacing.space8),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.primary,
                        strokeWidth = 3.dp,
                    )
                }
            }
            state.errorMessage != null && state.profile == null -> {
                UpliftErrorState(
                    title = stringResource(R.string.nav_profile),
                    message = state.errorMessage.orEmpty(),
                    onRetry = viewModel::loadProfile,
                )
            }
            else -> {
                val profile = state.profile
                UpliftCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
                    ) {
                        UpliftAvatar(
                            name = profile?.displayName ?: "?",
                            size = UpliftAvatarSize.Large,
                            imageModel = profile?.avatarSignedUrl,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = profile?.displayName.orEmpty(),
                                style = MaterialTheme.typography.headlineSmall,
                                color = UpliftTheme.colors.textPrimary,
                            )
                            Text(
                                text = "@${profile?.username.orEmpty()}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = UpliftTheme.colors.textSecondary,
                            )
                            if (!state.email.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                                Text(
                                    text = state.email.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = UpliftTheme.colors.textTertiary,
                                )
                            }
                        }
                    }
                    if (!profile?.bio.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                        Text(
                            text = profile?.bio.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = UpliftTheme.colors.textPrimary,
                        )
                    }
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
                    UpliftSecondaryButton(
                        text = stringResource(R.string.profile_edit_action),
                        leadingIcon = Icons.Outlined.Edit,
                        onClick = onEditProfile,
                    )
                }

                // Truthful zero-state progress summary (zero fabricated metrics).
                UpliftCard {
                    Text(
                        text = stringResource(R.string.profile_progress_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = UpliftTheme.colors.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    Text(
                        text = stringResource(R.string.profile_progress_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = UpliftTheme.colors.textSecondary,
                    )
                }

                // Settings & security section
                UpliftCard {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = null,
                            tint = UpliftTheme.colors.iconSecondary,
                        )
                        Text(
                            text = stringResource(R.string.profile_settings_soon),
                            style = MaterialTheme.typography.bodyMedium,
                            color = UpliftTheme.colors.textSecondary,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
                    UpliftSecondaryButton(
                        text = stringResource(R.string.profile_change_password_action),
                        leadingIcon = Icons.Outlined.Lock,
                        onClick = viewModel::onOpenChangePassword,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                    UpliftDestructiveButton(
                        text = stringResource(R.string.profile_sign_out_action),
                        leadingIcon = Icons.AutoMirrored.Outlined.Logout,
                        onClick = viewModel::onSignOutRequested,
                        loading = state.isSigningOut,
                    )
                }

                if (state.signOutError != null) {
                    UpliftCard(containerColor = UpliftTheme.colors.errorContainer) {
                        Text(
                            text = state.signOutError.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = UpliftTheme.colors.error,
                        )
                        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                        UpliftSecondaryButton(
                            text = stringResource(R.string.action_retry),
                            onClick = viewModel::confirmSignOut,
                        )
                    }
                }
            }
        }
    }

    if (state.showSignOutDialog) {
        UpliftConfirmDialog(
            title = stringResource(R.string.profile_sign_out_title),
            message = stringResource(R.string.profile_sign_out_message),
            confirmLabel = stringResource(R.string.profile_sign_out_confirm),
            isDestructive = true,
            onConfirm = viewModel::confirmSignOut,
            onDismiss = viewModel::onSignOutDismissed,
        )
    }

    if (state.showChangePasswordSheet) {
        UpliftBottomSheet(
            title = stringResource(R.string.profile_change_password_action),
            onDismissRequest = viewModel::onDismissChangePassword,
        ) {
            UpliftPasswordField(
                value = state.newPassword,
                onValueChange = viewModel::onNewPasswordChanged,
                label = stringResource(R.string.auth_new_password_label),
                helperText = stringResource(R.string.auth_password_policy),
                errorText = state.passwordError,
                enabled = !state.isUpdatingPassword,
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
                enabled = !state.isUpdatingPassword,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { viewModel.submitChangePassword() }),
            )
            if (state.passwordGeneralError != null) {
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                Text(
                    text = state.passwordGeneralError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = UpliftTheme.colors.error,
                )
            }
            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space5))
            UpliftPrimaryButton(
                text = stringResource(R.string.auth_save_new_password),
                onClick = viewModel::submitChangePassword,
                loading = state.isUpdatingPassword,
            )
        }
    }
}
