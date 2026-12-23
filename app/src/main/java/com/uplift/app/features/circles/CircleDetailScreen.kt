package com.uplift.app.features.circles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GroupOff
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftAvatar
import com.uplift.app.core.designsystem.components.UpliftAvatarGroup
import com.uplift.app.core.designsystem.components.UpliftAvatarSize
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftEmptyState
import com.uplift.app.core.designsystem.components.UpliftErrorState
import com.uplift.app.core.designsystem.components.UpliftFeaturedCard
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.components.UpliftSectionHeader
import com.uplift.app.core.designsystem.components.UpliftStatusChip
import com.uplift.app.core.designsystem.components.UpliftTextButton
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-043 — Circle Detail (`docs/APP_FLOW.md` §5.4).
 * Shows ONLY live Stage 4 actions (Invite for owner/admin, Members, Settings) — zero dead future buttons.
 */
@Composable
fun CircleDetailScreen(
    onBack: () -> Unit,
    onOpenMembers: (String) -> Unit,
    onOpenInvites: (String) -> Unit,
    onOpenSettings: (String) -> Unit,
    viewModel: CircleDetailViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        viewModel.onForegroundResume()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        viewModel.stopRealtime()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        UpliftTopBar(
            title = state.circle?.name ?: stringResource(R.string.circle_detail_fallback_title),
            onNavigateBack = onBack,
        )

        when {
            state.isUnavailable -> {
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
            }
            state.isLoading && state.circle == null -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(UpliftTheme.spacing.pageHorizontalStandard),
                ) {
                    CircleListSkeleton(count = 4)
                }
            }
            state.circle == null && state.errorMessage != null -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard),
                    contentAlignment = Alignment.Center,
                ) {
                    UpliftErrorState(
                        title = stringResource(R.string.circles_load_error_title),
                        message = state.errorMessage.orEmpty(),
                        onRetry = viewModel::refresh,
                    )
                }
            }
            else -> {
                val circle = state.circle ?: return@Column
                val membersById = state.membersById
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
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3),
                            ) {
                                UpliftAvatar(
                                    name = circle.name,
                                    size = UpliftAvatarSize.Large,
                                    imageModel = circle.imageSignedUrl,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = circle.name,
                                        style = MaterialTheme.typography.headlineSmall,
                                        color = UpliftTheme.colors.textPrimary,
                                    )
                                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                                    UpliftStatusChip(
                                        label = circle.myRole.displayLabel(),
                                        tone = circle.myRole.statusTone(),
                                    )
                                }
                            }
                            if (!circle.description.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                                Text(
                                    text = circle.description,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = UpliftTheme.colors.textSecondary,
                                )
                            }
                            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2),
                                ) {
                                    UpliftAvatarGroup(
                                        names = state.members.map { it.displayName },
                                        imageModels = state.members.map { it.avatarSignedUrl },
                                    )
                                    Text(
                                        text = formatMemberCount(circle.memberCount),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = UpliftTheme.colors.textSecondary,
                                    )
                                }
                                UpliftTextButton(
                                    text = stringResource(R.string.circle_view_members),
                                    onClick = { onOpenMembers(circle.id) },
                                )
                            }
                        }
                    }

                    // Live Stage 4 quick actions only
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3),
                        ) {
                            if (circle.myRole.canManageInvites) {
                                UpliftPrimaryButton(
                                    text = stringResource(R.string.circle_invite_action),
                                    onClick = { onOpenInvites(circle.id) },
                                    leadingIcon = Icons.Outlined.PersonAdd,
                                    fullWidth = false,
                                    modifier = Modifier.weight(1f),
                                )
                            } else {
                                UpliftPrimaryButton(
                                    text = stringResource(R.string.circle_members_title),
                                    onClick = { onOpenMembers(circle.id) },
                                    leadingIcon = Icons.Outlined.Groups,
                                    fullWidth = false,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            UpliftSecondaryButton(
                                text = stringResource(R.string.circle_settings_action),
                                onClick = { onOpenSettings(circle.id) },
                                leadingIcon = Icons.Outlined.Settings,
                                fullWidth = false,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }

                    if (state.errorMessage != null) {
                        item {
                            UpliftCard(containerColor = UpliftTheme.colors.errorContainer) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = state.errorMessage.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = UpliftTheme.colors.error,
                                        modifier = Modifier.weight(1f),
                                    )
                                    UpliftTextButton(
                                        text = stringResource(R.string.action_retry),
                                        onClick = viewModel::refresh,
                                    )
                                }
                            }
                        }
                    }

                    item {
                        UpliftSectionHeader(title = stringResource(R.string.circle_activity_title))
                    }

                    if (state.activities.isEmpty()) {
                        item {
                            UpliftCard {
                                Text(
                                    text = stringResource(R.string.circle_activity_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = UpliftTheme.colors.textSecondary,
                                )
                            }
                        }
                    } else {
                        items(state.activities, key = { it.id }) { activity ->
                            UpliftCard {
                                Text(
                                    text = formatActivityMessage(activity, membersById),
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
                        if (state.hasMoreActivities) {
                            item {
                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    UpliftTextButton(
                                        text = if (state.isLoadingMoreActivities) {
                                            stringResource(R.string.loading_label)
                                        } else {
                                            stringResource(R.string.circle_activity_load_more)
                                        },
                                        onClick = viewModel::loadMoreActivities,
                                        enabled = !state.isLoadingMoreActivities,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
