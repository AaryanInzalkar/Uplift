package com.uplift.app.features.circles

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftAvatar
import com.uplift.app.core.designsystem.components.UpliftAvatarSize
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftConfirmDialog
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.components.UpliftTextButton
import com.uplift.app.core.designsystem.components.UpliftTextField
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-041 — Create Circle (`docs/APP_FLOW.md` §5.2).
 */
@Composable
fun CreateCircleScreen(
    onBack: () -> Unit,
    onCircleCreated: (circleId: String, warning: String?) -> Unit,
    viewModel: CreateCircleViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) viewModel.onImageSelected(uri)
    }

    LaunchedEffect(state.createdCircleId) {
        val createdId = state.createdCircleId ?: return@LaunchedEffect
        onCircleCreated(createdId, state.warningMessage)
    }

    BackHandler(enabled = state.isDirty && !state.isSubmitting) {
        viewModel.requestDiscard()
    }

    CreateCircleContent(
        state = state,
        onBack = {
            if (state.isDirty && !state.isSubmitting) viewModel.requestDiscard() else onBack()
        },
        onNameChanged = viewModel::onNameChanged,
        onDescriptionChanged = viewModel::onDescriptionChanged,
        onChooseImage = {
            photoPicker.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
            )
        },
        onRemoveImage = viewModel::onRemoveImage,
        onSubmit = viewModel::submit,
        onDismissDiscard = viewModel::dismissDiscardDialog,
        onConfirmDiscard = {
            viewModel.dismissDiscardDialog()
            onBack()
        },
    )
}

@Composable
fun CreateCircleContent(
    state: CreateCircleUiState,
    onBack: () -> Unit,
    onNameChanged: (String) -> Unit,
    onDescriptionChanged: (String) -> Unit,
    onChooseImage: () -> Unit,
    onRemoveImage: () -> Unit,
    onSubmit: () -> Unit,
    onDismissDiscard: () -> Unit,
    onConfirmDiscard: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        UpliftTopBar(
            title = stringResource(R.string.create_circle_title),
            onNavigateBack = onBack,
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard)
                .padding(top = UpliftTheme.spacing.space3, bottom = UpliftTheme.spacing.space6),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
            ) {
                UpliftAvatar(
                    name = state.name.ifBlank { "C" },
                    size = UpliftAvatarSize.Large,
                    imageModel = state.selectedImageUri,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2)) {
                    UpliftSecondaryButton(
                        text = stringResource(R.string.circle_choose_image),
                        onClick = onChooseImage,
                        enabled = !state.isSubmitting,
                        fullWidth = false,
                    )
                    if (state.selectedImageUri != null) {
                        UpliftTextButton(
                            text = stringResource(R.string.circle_remove_image),
                            onClick = onRemoveImage,
                            enabled = !state.isSubmitting,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space5))

            UpliftTextField(
                value = state.name,
                onValueChange = onNameChanged,
                label = stringResource(R.string.circle_name_label),
                placeholder = stringResource(R.string.circle_name_placeholder),
                required = true,
                helperText = stringResource(R.string.circle_name_helper),
                errorText = state.nameError,
                enabled = !state.isSubmitting,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Words,
                    imeAction = ImeAction.Next,
                ),
            )

            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))

            UpliftTextField(
                value = state.description,
                onValueChange = onDescriptionChanged,
                label = stringResource(R.string.circle_description_label),
                placeholder = stringResource(R.string.circle_description_placeholder),
                optional = true,
                helperText = stringResource(R.string.circle_description_helper),
                errorText = state.descriptionError,
                enabled = !state.isSubmitting,
                singleLine = false,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    imeAction = ImeAction.Done,
                ),
            )

            if (state.generalError != null) {
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                UpliftCard(containerColor = UpliftTheme.colors.errorContainer) {
                    Text(
                        text = state.generalError,
                        style = MaterialTheme.typography.bodyMedium,
                        color = UpliftTheme.colors.error,
                    )
                }
            }

            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space6))

            UpliftPrimaryButton(
                text = stringResource(R.string.circles_create_action),
                onClick = onSubmit,
                loading = state.isSubmitting,
            )
            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
            UpliftTextButton(
                text = stringResource(R.string.action_cancel),
                onClick = onBack,
                enabled = !state.isSubmitting,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
        }
    }

    if (state.showDiscardDialog) {
        UpliftConfirmDialog(
            title = stringResource(R.string.dialog_discard_title),
            message = stringResource(R.string.dialog_discard_message),
            confirmLabel = stringResource(R.string.action_discard),
            dismissLabel = stringResource(R.string.action_keep_editing),
            isDestructive = true,
            onConfirm = onConfirmDiscard,
            onDismiss = onDismissDiscard,
        )
    }
}
