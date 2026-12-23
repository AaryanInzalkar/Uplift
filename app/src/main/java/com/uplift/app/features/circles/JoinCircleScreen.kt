package com.uplift.app.features.circles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftFeaturedCard
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.components.UpliftStatusChip
import com.uplift.app.core.designsystem.components.UpliftStatusTone
import com.uplift.app.core.designsystem.components.UpliftTextButton
import com.uplift.app.core.designsystem.components.UpliftTextField
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-042 — Join Circle (`docs/APP_FLOW.md` §5.3).
 * Uses link/code invitations with validated preview and explicit Accept & Join / Decline.
 */
@Composable
fun JoinCircleScreen(
    onBack: () -> Unit,
    onJoined: (circleId: String, circleName: String) -> Unit,
    viewModel: JoinCircleViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(state.joinedOutcome) {
        val outcome = state.joinedOutcome ?: return@LaunchedEffect
        onJoined(outcome.circleId, outcome.circleName)
    }

    LaunchedEffect(state.declined) {
        if (state.declined) onBack()
    }

    JoinCircleContent(
        state = state,
        onBack = {
            viewModel.clearPendingOnCancel()
            onBack()
        },
        onInputChanged = viewModel::onInputChanged,
        onCheckInvite = viewModel::checkInvite,
        onAccept = viewModel::acceptInvite,
        onDecline = viewModel::declineInvite,
    )
}

@Composable
fun JoinCircleContent(
    state: JoinCircleUiState,
    onBack: () -> Unit,
    onInputChanged: (String) -> Unit,
    onCheckInvite: () -> Unit,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        UpliftTopBar(
            title = stringResource(R.string.join_circle_title),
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
            Text(
                text = stringResource(R.string.join_circle_subtitle),
                style = MaterialTheme.typography.bodyLarge,
                color = UpliftTheme.colors.textSecondary,
            )

            if (state.expiredDeepLinkNotice) {
                UpliftCard(containerColor = UpliftTheme.colors.warningContainer) {
                    Text(
                        text = stringResource(R.string.circle_invite_link_expired_reopen),
                        style = MaterialTheme.typography.bodyMedium,
                        color = UpliftTheme.colors.warning,
                    )
                }
            }

            UpliftTextField(
                value = state.inputText,
                onValueChange = onInputChanged,
                label = stringResource(R.string.join_circle_input_label),
                placeholder = stringResource(R.string.join_circle_input_placeholder),
                errorText = state.inputError,
                enabled = !state.isChecking && !state.isJoining,
                singleLine = true,
            )

            val preview = state.preview
            if (preview == null) {
                UpliftPrimaryButton(
                    text = stringResource(R.string.join_circle_check_action),
                    onClick = onCheckInvite,
                    loading = state.isChecking,
                )
            } else {
                UpliftFeaturedCard {
                    Text(
                        text = preview.circleName,
                        style = MaterialTheme.typography.headlineSmall,
                        color = UpliftTheme.colors.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    Text(
                        text = formatMemberCount(preview.memberCount),
                        style = MaterialTheme.typography.bodyMedium,
                        color = UpliftTheme.colors.textSecondary,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                    Text(
                        text = stringResource(
                            R.string.invite_expires_at,
                            formatShortTimestamp(preview.expiresAt),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = UpliftTheme.colors.textSecondary,
                    )
                    if (preview.alreadyMember) {
                        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                        UpliftStatusChip(
                            label = stringResource(R.string.join_circle_already_member_badge),
                            tone = UpliftStatusTone.Info,
                        )
                    }
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
                    if (!preview.alreadyMember) {
                        UpliftPrimaryButton(
                            text = stringResource(R.string.join_circle_accept_action),
                            onClick = onAccept,
                            loading = state.isJoining,
                        )
                        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    }
                    UpliftSecondaryButton(
                        text = stringResource(R.string.join_circle_decline_action),
                        onClick = onDecline,
                        enabled = !state.isJoining,
                    )
                }
            }

            if (state.generalError != null) {
                UpliftCard(containerColor = UpliftTheme.colors.errorContainer) {
                    Text(
                        text = state.generalError,
                        style = MaterialTheme.typography.bodyMedium,
                        color = UpliftTheme.colors.error,
                    )
                }
            }

            UpliftTextButton(
                text = stringResource(R.string.action_cancel),
                onClick = onBack,
                enabled = !state.isJoining,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
        }
    }
}
