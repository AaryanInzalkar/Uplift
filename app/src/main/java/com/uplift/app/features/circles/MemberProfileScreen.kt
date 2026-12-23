package com.uplift.app.features.circles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PersonOff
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
import com.uplift.app.core.designsystem.components.UpliftEmptyState
import com.uplift.app.core.designsystem.components.UpliftFeaturedCard
import com.uplift.app.core.designsystem.components.UpliftOverflowAction
import com.uplift.app.core.designsystem.components.UpliftSectionHeader
import com.uplift.app.core.designsystem.components.UpliftStatusChip
import com.uplift.app.core.designsystem.components.UpliftStatusTone
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-046 — Member Profile (Circle Context) (`docs/APP_FLOW.md` §5.7).
 * Exposes ONLY safe Circle-context identity fields & shared Circle activity.
 * Zero private tasks, email, settings, or unimplemented Stage 6/8 controls.
 */
@Composable
fun MemberProfileScreen(
    onBack: () -> Unit,
    onShowMessage: (String) -> Unit = {},
    viewModel: MemberProfileViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(state.removed) {
        if (state.removed) onBack()
    }
    LaunchedEffect(state.noticeMessage) {
        val msg = state.noticeMessage ?: return@LaunchedEffect
        viewModel.consumeNotice()
        onShowMessage(msg)
    }

    val member = state.member
    val overflowActions = if (member != null && !state.isSelf) {
        buildList {
            add(
                UpliftOverflowAction(
                    label = if (state.relationship.isMuted) {
                        stringResource(R.string.member_unmute_action)
                    } else {
                        stringResource(R.string.member_mute_action)
                    },
                    onClick = viewModel::requestToggleMute,
                ),
            )
            add(
                UpliftOverflowAction(
                    label = if (state.relationship.isBlocked) {
                        stringResource(R.string.member_unblock_action)
                    } else {
                        stringResource(R.string.member_block_action)
                    },
                    onClick = viewModel::requestToggleBlock,
                ),
            )
        }
    } else {
        emptyList()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        UpliftTopBar(
            title = member?.displayName ?: stringResource(R.string.member_profile_title),
            onNavigateBack = onBack,
            overflowActions = overflowActions,
        )

        when {
            state.isLoading && member == null -> {
                Column(modifier = Modifier.padding(UpliftTheme.spacing.pageHorizontalStandard)) {
                    CircleListSkeleton(count = 3)
                }
            }
            member == null -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard),
                    contentAlignment = Alignment.Center,
                ) {
                    UpliftEmptyState(
                        icon = Icons.Outlined.PersonOff,
                        title = stringResource(R.string.member_unavailable_title),
                        message = stringResource(R.string.member_unavailable_message),
                        actionLabel = stringResource(R.string.action_back),
                        onActionClick = onBack,
                    )
                }
            }
            else -> {
                val membersMap = mapOf(member.userId to member)
                LazyColumn(
                    contentPadding = PaddingValues(
                        horizontal = UpliftTheme.spacing.pageHorizontalStandard,
                        vertical = UpliftTheme.spacing.space3,
                    ),
                    verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item {
                        UpliftFeaturedCard {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                UpliftAvatar(
                                    name = member.displayName,
                                    size = UpliftAvatarSize.Large,
                                    imageModel = member.avatarSignedUrl,
                                )
                                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                                Text(
                                    text = member.displayName,
                                    style = MaterialTheme.typography.headlineSmall,
                                    color = UpliftTheme.colors.textPrimary,
                                )
                                Text(
                                    text = "@${member.username}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = UpliftTheme.colors.textSecondary,
                                )
                                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                                UpliftStatusChip(
                                    label = member.role.displayLabel(),
                                    tone = member.role.statusTone(),
                                )
                                if (state.relationship.isBlocked) {
                                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                                    UpliftStatusChip(
                                        label = stringResource(R.string.member_blocked_badge),
                                        tone = UpliftStatusTone.Error,
                                    )
                                } else if (state.relationship.isMuted) {
                                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                                    UpliftStatusChip(
                                        label = stringResource(R.string.member_muted_badge),
                                        tone = UpliftStatusTone.Warning,
                                    )
                                }
                                if (!member.bio.isNullOrBlank()) {
                                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                                    Text(
                                        text = member.bio,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = UpliftTheme.colors.textSecondary,
                                    )
                                }
                            }
                        }
                    }

                    item {
                        UpliftSectionHeader(title = stringResource(R.string.member_shared_activity_title))
                    }

                    if (state.sharedActivities.isEmpty()) {
                        item {
                            UpliftCard {
                                Text(
                                    text = stringResource(R.string.member_shared_activity_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = UpliftTheme.colors.textSecondary,
                                )
                            }
                        }
                    } else {
                        items(state.sharedActivities, key = { it.id }) { activity ->
                            UpliftCard {
                                Text(
                                    text = formatActivityMessage(activity, membersMap),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = UpliftTheme.colors.textPrimary,
                                )
                                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                                Text(
                                    text = formatShortTimestamp(activity.createdAt),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = UpliftTheme.colors.textTertiary,
                                )
                            }
                        }
                    }

                    if (!state.isSelf && state.myRole.canRemove(member.role)) {
                        item {
                            UpliftDestructiveButton(
                                text = stringResource(R.string.member_remove_action),
                                onClick = viewModel::requestRemoveMember,
                                enabled = !state.isActing,
                            )
                        }
                    }
                }
            }
        }
    }

    if (state.showMuteConfirm && member != null) {
        val muting = !state.relationship.isMuted
        UpliftConfirmDialog(
            title = if (muting) {
                stringResource(R.string.member_mute_confirm_title, member.displayName)
            } else {
                stringResource(R.string.member_unmute_confirm_title, member.displayName)
            },
            message = if (muting) {
                stringResource(R.string.member_mute_confirm_message)
            } else {
                stringResource(R.string.member_unmute_confirm_message)
            },
            confirmLabel = if (muting) {
                stringResource(R.string.member_mute_action)
            } else {
                stringResource(R.string.member_unmute_action)
            },
            onConfirm = viewModel::confirmToggleMute,
            onDismiss = viewModel::dismissMuteConfirm,
        )
    }

    if (state.showBlockConfirm && member != null) {
        val blocking = !state.relationship.isBlocked
        UpliftConfirmDialog(
            title = if (blocking) {
                stringResource(R.string.member_block_confirm_title, member.displayName)
            } else {
                stringResource(R.string.member_unblock_confirm_title, member.displayName)
            },
            message = if (blocking) {
                stringResource(R.string.member_block_confirm_message)
            } else {
                stringResource(R.string.member_unblock_confirm_message)
            },
            confirmLabel = if (blocking) {
                stringResource(R.string.member_block_action)
            } else {
                stringResource(R.string.member_unblock_action)
            },
            isDestructive = blocking,
            onConfirm = viewModel::confirmToggleBlock,
            onDismiss = viewModel::dismissBlockConfirm,
        )
    }

    if (state.showRemoveConfirm && member != null) {
        UpliftConfirmDialog(
            title = stringResource(R.string.member_remove_confirm_title, member.displayName),
            message = stringResource(R.string.member_remove_confirm_message),
            confirmLabel = stringResource(R.string.member_remove_action),
            isDestructive = true,
            onConfirm = viewModel::confirmRemoveMember,
            onDismiss = viewModel::dismissRemoveConfirm,
        )
    }
}
