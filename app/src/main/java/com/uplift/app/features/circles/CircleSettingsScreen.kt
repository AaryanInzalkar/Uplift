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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftAvatar
import com.uplift.app.core.designsystem.components.UpliftAvatarSize
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftConfirmDialog
import com.uplift.app.core.designsystem.components.UpliftDestructiveButton
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.components.UpliftTextButton
import com.uplift.app.core.designsystem.components.UpliftTextField
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.domain.model.CircleRole

/**
 * S-047 — Circle Settings (`docs/APP_FLOW.md` §5.8).
 * Delete Circle requires typing the exact Circle name for owner confirmation.
 */
@Composable
fun CircleSettingsScreen(
    onBack: () -> Unit,
    onOpenMembers: (String) -> Unit,
    onOpenInvites: (String) -> Unit,
    onLeftOrDeleted: () -> Unit,
    onShowMessage: (String) -> Unit = {},
    viewModel: CircleSettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) viewModel.uploadImage(uri)
    }

    LaunchedEffect(state.leftOrDeleted) {
        if (state.leftOrDeleted) onLeftOrDeleted()
    }
    LaunchedEffect(state.isUnavailable) {
        if (state.isUnavailable) onLeftOrDeleted()
    }
    LaunchedEffect(state.noticeMessage) {
        val msg = state.noticeMessage ?: return@LaunchedEffect
        viewModel.consumeNotice()
        onShowMessage(msg)
    }

    BackHandler(enabled = state.isDirty && !state.isSaving) {
        viewModel.requestDiscard()
    }

    CircleSettingsContent(
        state = state,
        onBack = {
            if (state.isDirty && !state.isSaving) viewModel.requestDiscard() else onBack()
        },
        onNameChanged = viewModel::onNameChanged,
        onDescriptionChanged = viewModel::onDescriptionChanged,
        onChooseImage = {
            photoPicker.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
            )
        },
        onRemoveImage = viewModel::removeImage,
        onSave = viewModel::saveChanges,
        onReload = { viewModel.reloadLatest(resetForm = true) },
        onOpenMembers = { onOpenMembers(state.circleId) },
        onOpenInvites = { onOpenInvites(state.circleId) },
        onRequestLeave = viewModel::requestLeave,
        onDismissLeave = viewModel::dismissLeave,
        onConfirmLeave = viewModel::confirmLeave,
        onRequestDelete = viewModel::requestDelete,
        onDismissDelete = viewModel::dismissDelete,
        onDeleteConfirmNameChanged = viewModel::onDeleteConfirmNameChanged,
        onConfirmDelete = viewModel::confirmDelete,
        onDismissDiscard = viewModel::dismissDiscard,
        onConfirmDiscard = {
            viewModel.dismissDiscard()
            onBack()
        },
    )
}

@Composable
fun CircleSettingsContent(
    state: CircleSettingsUiState,
    onBack: () -> Unit,
    onNameChanged: (String) -> Unit,
    onDescriptionChanged: (String) -> Unit,
    onChooseImage: () -> Unit,
    onRemoveImage: () -> Unit,
    onSave: () -> Unit,
    onReload: () -> Unit,
    onOpenMembers: () -> Unit,
    onOpenInvites: () -> Unit,
    onRequestLeave: () -> Unit,
    onDismissLeave: () -> Unit,
    onConfirmLeave: () -> Unit,
    onRequestDelete: () -> Unit,
    onDismissDelete: () -> Unit,
    onDeleteConfirmNameChanged: (String) -> Unit,
    onConfirmDelete: () -> Unit,
    onDismissDiscard: () -> Unit,
    onConfirmDiscard: () -> Unit,
) {
    val circle = state.circle

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        UpliftTopBar(
            title = stringResource(R.string.circle_settings_title),
            onNavigateBack = onBack,
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard)
                .padding(top = UpliftTheme.spacing.space3, bottom = UpliftTheme.spacing.space6),
            verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
        ) {
            if (state.conflictDetected) {
                UpliftCard(containerColor = UpliftTheme.colors.warningContainer) {
                    Text(
                        text = stringResource(R.string.circle_conflict_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = UpliftTheme.colors.warning,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    UpliftSecondaryButton(
                        text = stringResource(R.string.circle_reload_action),
                        onClick = onReload,
                    )
                }
            }

            if (state.myRole.canEditCircle && circle != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
                ) {
                    UpliftAvatar(
                        name = circle.name,
                        size = UpliftAvatarSize.Large,
                        imageModel = circle.imageSignedUrl,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2)) {
                        UpliftSecondaryButton(
                            text = stringResource(R.string.circle_choose_image),
                            onClick = onChooseImage,
                            loading = state.isUpdatingImage,
                            fullWidth = false,
                        )
                        if (circle.imagePath != null) {
                            UpliftTextButton(
                                text = stringResource(R.string.circle_remove_image),
                                onClick = onRemoveImage,
                                enabled = !state.isUpdatingImage,
                            )
                        }
                    }
                }

                UpliftTextField(
                    value = state.name,
                    onValueChange = onNameChanged,
                    label = stringResource(R.string.circle_name_label),
                    errorText = state.nameError,
                    enabled = !state.isSaving,
                )

                UpliftTextField(
                    value = state.description,
                    onValueChange = onDescriptionChanged,
                    label = stringResource(R.string.circle_description_label),
                    errorText = state.descriptionError,
                    enabled = !state.isSaving,
                    singleLine = false,
                )

                UpliftPrimaryButton(
                    text = stringResource(R.string.edit_profile_save),
                    onClick = onSave,
                    loading = state.isSaving,
                    enabled = state.isDirty,
                )
            }

            UpliftCard {
                UpliftSecondaryButton(
                    text = stringResource(R.string.circle_members_title),
                    onClick = onOpenMembers,
                )
                if (state.myRole.canManageInvites) {
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                    UpliftSecondaryButton(
                        text = stringResource(R.string.circle_manage_invites),
                        onClick = onOpenInvites,
                    )
                }
            }

            if (state.generalError != null && !state.conflictDetected) {
                UpliftCard(containerColor = UpliftTheme.colors.errorContainer) {
                    Text(
                        text = state.generalError,
                        style = MaterialTheme.typography.bodyMedium,
                        color = UpliftTheme.colors.error,
                    )
                }
            }

            if (state.myRole != CircleRole.OWNER) {
                UpliftDestructiveButton(
                    text = stringResource(R.string.circles_leave_action),
                    onClick = onRequestLeave,
                    loading = state.isLeaving,
                )
            } else {
                if ((circle?.memberCount ?: 1) > 1) {
                    Text(
                        text = stringResource(R.string.owner_leave_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = UpliftTheme.colors.textSecondary,
                    )
                }
                UpliftDestructiveButton(
                    text = stringResource(R.string.circle_delete_action),
                    onClick = onRequestDelete,
                    loading = state.isDeleting,
                )
            }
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

    if (state.showLeaveDialog && circle != null) {
        UpliftConfirmDialog(
            title = stringResource(R.string.circles_leave_confirm_title, circle.name),
            message = stringResource(R.string.circles_leave_confirm_message),
            confirmLabel = stringResource(R.string.circles_leave_action),
            isDestructive = true,
            onConfirm = onConfirmLeave,
            onDismiss = onDismissLeave,
        )
    }

    if (state.showDeleteDialog && circle != null) {
        AlertDialog(
            onDismissRequest = onDismissDelete,
            containerColor = UpliftTheme.colors.surface,
            shape = RoundedCornerShape(UpliftTheme.radius.lg),
            title = {
                Text(
                    text = stringResource(R.string.circle_delete_confirm_title, circle.name),
                    style = MaterialTheme.typography.headlineSmall,
                    color = UpliftTheme.colors.textPrimary,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3)) {
                    Text(
                        text = stringResource(R.string.circle_delete_confirm_message, circle.name),
                        style = MaterialTheme.typography.bodyMedium,
                        color = UpliftTheme.colors.textSecondary,
                    )
                    UpliftTextField(
                        value = state.deleteConfirmName,
                        onValueChange = onDeleteConfirmNameChanged,
                        label = stringResource(R.string.circle_delete_confirm_input_label),
                        placeholder = circle.name,
                    )
                }
            },
            confirmButton = {
                UpliftDestructiveButton(
                    text = stringResource(R.string.circle_delete_action),
                    onClick = onConfirmDelete,
                    enabled = state.canConfirmDelete,
                    fullWidth = false,
                )
            },
            dismissButton = {
                UpliftTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = onDismissDelete,
                )
            },
        )
    }
}
