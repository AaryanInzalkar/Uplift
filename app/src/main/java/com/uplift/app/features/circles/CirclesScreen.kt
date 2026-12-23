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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftCircleCard
import com.uplift.app.core.designsystem.components.UpliftConfirmDialog
import com.uplift.app.core.designsystem.components.UpliftEmptyState
import com.uplift.app.core.designsystem.components.UpliftErrorState
import com.uplift.app.core.designsystem.components.UpliftIconButton
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.components.UpliftTextField
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.domain.model.Circle
import com.uplift.app.domain.model.CircleRole

/**
 * S-040 — Circles tab root (`docs/APP_FLOW.md` §5.1).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CirclesScreen(
    onCreateCircle: () -> Unit,
    onJoinCircle: () -> Unit,
    onOpenCircle: (String) -> Unit,
    onShowMessage: (String) -> Unit = {},
    viewModel: CirclesViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        viewModel.onForegroundResume()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        viewModel.stopRealtime()
    }

    LaunchedEffect(state.noticeMessage) {
        val msg = state.noticeMessage ?: return@LaunchedEffect
        viewModel.consumeNotice()
        onShowMessage(msg)
    }

    CirclesContent(
        state = state,
        onSearchQueryChanged = viewModel::onSearchQueryChanged,
        onRefresh = { viewModel.refresh(isUserTriggered = true) },
        onCreateCircle = onCreateCircle,
        onJoinCircle = onJoinCircle,
        onOpenCircle = onOpenCircle,
        onRequestLeave = viewModel::requestLeaveCircle,
        onDismissLeave = viewModel::dismissLeaveDialog,
        onConfirmLeave = viewModel::confirmLeaveCircle,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CirclesContent(
    state: CirclesUiState,
    onSearchQueryChanged: (String) -> Unit,
    onRefresh: () -> Unit,
    onCreateCircle: () -> Unit,
    onJoinCircle: () -> Unit,
    onOpenCircle: (String) -> Unit,
    onRequestLeave: (Circle) -> Unit,
    onDismissLeave: () -> Unit,
    onConfirmLeave: () -> Unit,
) {
    PullToRefreshBox(
        isRefreshing = state.isRefreshing,
        onRefresh = onRefresh,
        modifier = Modifier.fillMaxSize(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard),
        ) {
            if (state.isOffline) {
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                UpliftCard(containerColor = UpliftTheme.colors.surfaceSubtle) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Outlined.CloudOff,
                            contentDescription = null,
                            tint = UpliftTheme.colors.iconSecondary,
                        )
                        Spacer(modifier = Modifier.width(UpliftTheme.spacing.space2))
                        Text(
                            text = stringResource(R.string.circles_offline_banner),
                            style = MaterialTheme.typography.bodySmall,
                            color = UpliftTheme.colors.textSecondary,
                        )
                    }
                }
            }

            if (state.circles.isNotEmpty()) {
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3),
                ) {
                    UpliftPrimaryButton(
                        text = stringResource(R.string.circles_create_action),
                        onClick = onCreateCircle,
                        leadingIcon = Icons.Outlined.Add,
                        fullWidth = false,
                        modifier = Modifier.weight(1f),
                    )
                    UpliftSecondaryButton(
                        text = stringResource(R.string.circles_join_action),
                        onClick = onJoinCircle,
                        fullWidth = false,
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                UpliftTextField(
                    value = state.searchQuery,
                    onValueChange = onSearchQueryChanged,
                    label = stringResource(R.string.circles_search_label),
                    placeholder = stringResource(R.string.circles_search_placeholder),
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                    singleLine = true,
                )
            }

            when {
                state.isLoading && state.circles.isEmpty() -> {
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
                    CircleListSkeleton(count = 3)
                }
                state.errorMessage != null && state.circles.isEmpty() -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        UpliftErrorState(
                            title = stringResource(R.string.circles_load_error_title),
                            message = state.errorMessage,
                            onRetry = onRefresh,
                        )
                    }
                }
                state.circles.isEmpty() -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        UpliftEmptyState(
                            icon = Icons.Outlined.Groups,
                            title = stringResource(R.string.circles_empty_title),
                            message = stringResource(R.string.circles_empty_message),
                            actionLabel = stringResource(R.string.circles_create_action),
                            onActionClick = onCreateCircle,
                        )
                        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                        UpliftSecondaryButton(
                            text = stringResource(R.string.circles_join_action),
                            onClick = onJoinCircle,
                        )
                    }
                }
                state.filteredCircles.isEmpty() -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        UpliftEmptyState(
                            icon = Icons.Outlined.Search,
                            title = stringResource(R.string.circles_search_empty_title),
                            message = stringResource(R.string.circles_search_empty_message),
                        )
                    }
                }
                else -> {
                    if (state.errorMessage != null) {
                        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                        UpliftCard(containerColor = UpliftTheme.colors.errorContainer) {
                            Text(
                                text = state.errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = UpliftTheme.colors.error,
                            )
                        }
                    }
                    LazyColumn(
                        contentPadding = PaddingValues(
                            top = UpliftTheme.spacing.space4,
                            bottom = UpliftTheme.spacing.space6,
                        ),
                        verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(state.filteredCircles, key = { it.id }) { circle ->
                            CircleListItemCard(
                                circle = circle,
                                onOpen = { onOpenCircle(circle.id) },
                                onLeave = { onRequestLeave(circle) },
                            )
                        }
                    }
                }
            }
        }
    }

    val leaveTarget = state.leaveTarget
    if (leaveTarget != null) {
        UpliftConfirmDialog(
            title = stringResource(R.string.circles_leave_confirm_title, leaveTarget.name),
            message = stringResource(R.string.circles_leave_confirm_message),
            confirmLabel = stringResource(R.string.circles_leave_action),
            isDestructive = true,
            onConfirm = onConfirmLeave,
            onDismiss = onDismissLeave,
        )
    }
}

@Composable
private fun CircleListItemCard(
    circle: Circle,
    onOpen: () -> Unit,
    onLeave: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }

    Box(modifier = Modifier.fillMaxWidth()) {
        UpliftCircleCard(
            name = circle.name,
            memberCountText = formatMemberCount(circle.memberCount),
            memberNames = circle.previewMembers.map { it.displayName },
            memberImageModels = circle.previewMembers.map { it.avatarSignedUrl },
            imageModel = circle.imageSignedUrl,
            recentActivity = circle.latestActivityType?.shortSnippet(),
            onClick = onOpen,
        )
        if (circle.myRole != CircleRole.OWNER) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = UpliftTheme.spacing.space1, end = UpliftTheme.spacing.space1),
            ) {
                UpliftIconButton(
                    icon = Icons.Outlined.MoreVert,
                    contentDescription = stringResource(R.string.cd_more_options),
                    onClick = { menuOpen = true },
                )
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.circles_leave_action)) },
                        onClick = {
                            menuOpen = false
                            onLeave()
                        },
                    )
                }
            }
        }
    }
}
