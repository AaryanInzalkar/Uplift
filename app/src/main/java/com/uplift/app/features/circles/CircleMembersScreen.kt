package com.uplift.app.features.circles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GroupOff
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftBottomSheet
import com.uplift.app.core.designsystem.components.UpliftConfirmDialog
import com.uplift.app.core.designsystem.components.UpliftDestructiveButton
import com.uplift.app.core.designsystem.components.UpliftEmptyState
import com.uplift.app.core.designsystem.components.UpliftIconButton
import com.uplift.app.core.designsystem.components.UpliftMemberRow
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.domain.model.CircleRole

/**
 * S-044 — Circle Members (`docs/APP_FLOW.md` §5.5).
 */
@Composable
fun CircleMembersScreen(
    onBack: () -> Unit,
    onOpenInvites: (String) -> Unit,
    onOpenMemberProfile: (circleId: String, userId: String) -> Unit,
    onLeftCircle: () -> Unit,
    onShowMessage: (String) -> Unit = {},
    viewModel: CircleMembersViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        viewModel.refresh()
        viewModel.startRealtime()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        viewModel.stopRealtime()
    }

    LaunchedEffect(state.leftCircle) {
        if (state.leftCircle) onLeftCircle()
    }
    LaunchedEffect(state.noticeMessage) {
        val msg = state.noticeMessage ?: return@LaunchedEffect
        viewModel.consumeNotice()
        onShowMessage(msg)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        UpliftTopBar(
            title = stringResource(R.string.circle_members_title),
            onNavigateBack = onBack,
        )

        if (state.isUnavailable) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard),
                contentAlignment = Alignment.Center,
            ) {
                UpliftEmptyState(
                    icon = Icons.Outlined.GroupOff,
                    title = stringResource(R.string.circle_unavailable_title),
                    message = stringResource(R.string.circle_unavailable_message),
                    actionLabel = stringResource(R.string.action_back_to_circles),
                    onActionClick = onBack,
                )
            }
            return@Column
        }

        val myRole = state.myRole
        LazyColumn(
            contentPadding = PaddingValues(
                horizontal = UpliftTheme.spacing.pageHorizontalStandard,
                vertical = UpliftTheme.spacing.space3,
            ),
            verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (myRole.canManageInvites) {
                item {
                    UpliftPrimaryButton(
                        text = stringResource(R.string.circle_invite_action),
                        onClick = { onOpenInvites(state.circleId) },
                        leadingIcon = Icons.Outlined.PersonAdd,
                    )
                }
            }

            items(state.members, key = { it.userId }) { member ->
                val isSelf = member.userId == state.currentUserId
                val canManageTarget = !isSelf && (
                    myRole.canChangeRoles || myRole.canTransferOwnership || myRole.canRemove(member.role)
                    )
                UpliftMemberRow(
                    name = if (isSelf) "${member.displayName} (You)" else member.displayName,
                    avatarName = member.displayName,
                    subtitle = "@${member.username}",
                    roleLabel = member.role.displayLabel(),
                    roleTone = member.role.statusTone(),
                    imageModel = member.avatarSignedUrl,
                    onClick = { onOpenMemberProfile(state.circleId, member.userId) },
                    trailingContent = if (canManageTarget) {
                        {
                            UpliftIconButton(
                                icon = Icons.Outlined.MoreVert,
                                contentDescription = stringResource(R.string.cd_more_options),
                                onClick = { viewModel.openMemberActions(member) },
                            )
                        }
                    } else {
                        null
                    },
                )
            }

            if (myRole != CircleRole.OWNER) {
                item {
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    UpliftDestructiveButton(
                        text = stringResource(R.string.circles_leave_action),
                        onClick = viewModel::requestLeave,
                        enabled = !state.isActing,
                    )
                }
            } else if (state.members.size > 1) {
                item {
                    Text(
                        text = stringResource(R.string.owner_leave_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = UpliftTheme.colors.textSecondary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = UpliftTheme.spacing.space2),
                    )
                }
            }
        }
    }

    val selected = state.selectedMember
    if (selected != null) {
        val myRole = state.myRole
        UpliftBottomSheet(
            title = selected.displayName,
            onDismissRequest = viewModel::dismissMemberActions,
        ) {
            if (myRole.canChangeRoles && selected.role == CircleRole.MEMBER) {
                UpliftSecondaryButton(
                    text = stringResource(R.string.member_promote_admin),
                    onClick = { viewModel.updateRole(selected, CircleRole.ADMIN) },
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
            }
            if (myRole.canChangeRoles && selected.role == CircleRole.ADMIN) {
                UpliftSecondaryButton(
                    text = stringResource(R.string.member_demote_member),
                    onClick = { viewModel.updateRole(selected, CircleRole.MEMBER) },
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
            }
            if (myRole.canTransferOwnership && selected.role != CircleRole.OWNER) {
                UpliftSecondaryButton(
                    text = stringResource(R.string.member_transfer_ownership),
                    onClick = { viewModel.requestTransferOwnership(selected) },
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
            }
            if (myRole.canRemove(selected.role)) {
                UpliftDestructiveButton(
                    text = stringResource(R.string.member_remove_action),
                    onClick = { viewModel.requestRemoveMember(selected) },
                )
            }
        }
    }

    state.removeConfirmMember?.let { target ->
        UpliftConfirmDialog(
            title = stringResource(R.string.member_remove_confirm_title, target.displayName),
            message = stringResource(R.string.member_remove_confirm_message),
            confirmLabel = stringResource(R.string.member_remove_action),
            isDestructive = true,
            onConfirm = viewModel::confirmRemoveMember,
            onDismiss = viewModel::dismissRemoveConfirm,
        )
    }

    state.transferConfirmMember?.let { target ->
        UpliftConfirmDialog(
            title = stringResource(R.string.member_transfer_confirm_title),
            message = stringResource(R.string.member_transfer_confirm_message, target.displayName),
            confirmLabel = stringResource(R.string.member_transfer_ownership),
            isDestructive = true,
            onConfirm = viewModel::confirmTransferOwnership,
            onDismiss = viewModel::dismissTransferConfirm,
        )
    }

    if (state.showLeaveConfirm) {
        UpliftConfirmDialog(
            title = stringResource(
                R.string.circles_leave_confirm_title,
                state.circle?.name.orEmpty(),
            ),
            message = stringResource(R.string.circles_leave_confirm_message),
            confirmLabel = stringResource(R.string.circles_leave_action),
            isDestructive = true,
            onConfirm = viewModel::confirmLeave,
            onDismiss = viewModel::dismissLeave,
        )
    }
}
