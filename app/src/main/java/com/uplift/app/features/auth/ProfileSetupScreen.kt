package com.uplift.app.features.auth

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftAvatar
import com.uplift.app.core.designsystem.components.UpliftAvatarSize
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.components.UpliftTextButton
import com.uplift.app.core.designsystem.components.UpliftTextField
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-007 — Profile Setup screen, Step 2 of two-step registration (`docs/APP_FLOW.md` §2.7).
 * Uses Android Photo Picker (zero broad storage permissions).
 */
@Composable
fun ProfileSetupScreen(
    onComplete: (photoWarning: String?) -> Unit,
    viewModel: ProfileSetupViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val completed by viewModel.completed.collectAsStateWithLifecycle()

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            viewModel.onAvatarSelected(uri)
        }
    }

    LaunchedEffect(completed) {
        if (completed) {
            viewModel.consumeCompleted()
            onComplete(state.photoWarning)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(UpliftTheme.colors.background)
            .safeDrawingPadding()
            .imePadding(),
    ) {
        UpliftTopBar(title = stringResource(R.string.profile_setup_title))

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
                    .padding(top = UpliftTheme.spacing.space2, bottom = UpliftTheme.spacing.space6),
            ) {
                Text(
                    text = stringResource(R.string.profile_setup_subtitle),
                    style = MaterialTheme.typography.bodyLarge,
                    color = UpliftTheme.colors.textSecondary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space5))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
                ) {
                    UpliftAvatar(
                        name = state.displayName.ifBlank { "?" },
                        size = UpliftAvatarSize.Large,
                        imageModel = state.selectedAvatarUri,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space1)) {
                        UpliftSecondaryButton(
                            text = if (state.selectedAvatarUri == null) {
                                stringResource(R.string.profile_choose_photo)
                            } else {
                                stringResource(R.string.profile_change_photo)
                            },
                            onClick = {
                                photoPickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                )
                            },
                            fullWidth = false,
                            enabled = !state.isSaving,
                        )
                        if (state.selectedAvatarUri != null) {
                            UpliftTextButton(
                                text = stringResource(R.string.profile_remove_photo),
                                onClick = { viewModel.onAvatarSelected(null) },
                                enabled = !state.isSaving,
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space5))

                UpliftTextField(
                    value = state.displayName,
                    onValueChange = viewModel::onDisplayNameChanged,
                    label = stringResource(R.string.profile_display_name_label),
                    placeholder = stringResource(R.string.profile_display_name_placeholder),
                    errorText = state.displayNameError,
                    required = true,
                    enabled = !state.isSaving,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))

                val usernameHelper = when (state.usernameStatus) {
                    UsernameCheckStatus.Checking -> stringResource(R.string.profile_username_checking)
                    UsernameCheckStatus.Available -> stringResource(R.string.profile_username_available)
                    else -> stringResource(R.string.profile_username_helper)
                }
                UpliftTextField(
                    value = state.username,
                    onValueChange = viewModel::onUsernameChanged,
                    label = stringResource(R.string.profile_username_label),
                    placeholder = stringResource(R.string.profile_username_placeholder),
                    helperText = usernameHelper,
                    errorText = state.usernameError,
                    required = true,
                    enabled = !state.isSaving,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))

                UpliftTextField(
                    value = state.bio,
                    onValueChange = viewModel::onBioChanged,
                    label = stringResource(R.string.profile_bio_label),
                    placeholder = stringResource(R.string.profile_bio_placeholder),
                    errorText = state.bioError,
                    optional = true,
                    singleLine = false,
                    maxLines = 3,
                    enabled = !state.isSaving,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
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

                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space6))

                UpliftPrimaryButton(
                    text = stringResource(R.string.profile_continue),
                    onClick = viewModel::submit,
                    loading = state.isSaving,
                )
            }
        }
    }
}
