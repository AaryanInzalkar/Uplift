package com.uplift.app.features.circles

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftFeaturedCard
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.components.UpliftSectionHeader
import com.uplift.app.core.designsystem.components.UpliftTextButton
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-045 — Invite Members (`docs/APP_FLOW.md` §5.6).
 * Raw invite token is shown ONLY upon creation/regeneration; server stores SHA-256 hash only.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InviteMembersScreen(
    onBack: () -> Unit,
    onShowMessage: (String) -> Unit = {},
    viewModel: InviteMembersViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val copiedMessage = stringResource(R.string.invite_link_copied)

    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        viewModel.refreshInvites()
        viewModel.startRealtime()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        viewModel.stopRealtime()
    }

    LaunchedEffect(state.noticeMessage) {
        val msg = state.noticeMessage ?: return@LaunchedEffect
        viewModel.consumeNotice()
        onShowMessage(msg)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        UpliftTopBar(
            title = stringResource(R.string.invite_members_title),
            onNavigateBack = onBack,
        )

        LazyColumn(
            contentPadding = PaddingValues(
                horizontal = UpliftTheme.spacing.pageHorizontalStandard,
                vertical = UpliftTheme.spacing.space3,
            ),
            verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
            modifier = Modifier.fillMaxSize(),
        ) {
            item {
                Text(
                    text = stringResource(R.string.invite_members_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = UpliftTheme.colors.textSecondary,
                )
            }

            state.latestCreated?.let { created ->
                item {
                    UpliftFeaturedCard {
                        Text(
                            text = stringResource(R.string.invite_one_time_label),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                        Text(
                            text = created.inviteUrl,
                            style = MaterialTheme.typography.bodyMedium,
                            color = UpliftTheme.colors.textPrimary,
                        )
                        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                        Text(
                            text = stringResource(
                                R.string.invite_meta_summary,
                                created.invite.usesCount,
                                created.invite.maxUses,
                                formatShortTimestamp(created.invite.expiresAt),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = UpliftTheme.colors.textSecondary,
                        )
                        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3),
                        ) {
                            UpliftPrimaryButton(
                                text = stringResource(R.string.invite_copy_link),
                                onClick = {
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    clipboard.setPrimaryClip(ClipData.newPlainText("Uplift Invite", created.inviteUrl))
                                    onShowMessage(copiedMessage)
                                },
                                leadingIcon = Icons.Outlined.ContentCopy,
                                fullWidth = false,
                                modifier = Modifier.weight(1f),
                            )
                            UpliftSecondaryButton(
                                text = stringResource(R.string.invite_share_link),
                                onClick = {
                                    val share = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, "Join my Circle on Uplift: ${created.inviteUrl}")
                                    }
                                    context.startActivity(Intent.createChooser(share, null))
                                },
                                leadingIcon = Icons.Outlined.Share,
                                fullWidth = false,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            item {
                UpliftCard {
                    Text(
                        text = stringResource(R.string.invite_expiry_label),
                        style = MaterialTheme.typography.titleMedium,
                        color = UpliftTheme.colors.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2)) {
                        state.expiryPresetDays.forEach { days ->
                            FilterChip(
                                selected = state.selectedExpiryDays == days,
                                onClick = { viewModel.selectExpiryDays(days) },
                                label = { Text(if (days == 1) "24 hours" else "$days days") },
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
                    Text(
                        text = stringResource(R.string.invite_max_uses_label),
                        style = MaterialTheme.typography.titleMedium,
                        color = UpliftTheme.colors.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2)) {
                        state.maxUsesPresets.forEach { uses ->
                            FilterChip(
                                selected = state.selectedMaxUses == uses,
                                onClick = { viewModel.selectMaxUses(uses) },
                                label = { Text(if (uses == 1) "1 use" else "$uses uses") },
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
                    UpliftPrimaryButton(
                        text = stringResource(R.string.invite_create_link),
                        onClick = { viewModel.createInvite(revokeExisting = false) },
                        loading = state.isCreating,
                    )
                    if (state.invites.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                        UpliftSecondaryButton(
                            text = stringResource(R.string.invite_regenerate_link),
                            onClick = { viewModel.createInvite(revokeExisting = true) },
                            enabled = !state.isCreating,
                        )
                    }
                }
            }

            if (state.errorMessage != null) {
                item {
                    UpliftCard(containerColor = UpliftTheme.colors.errorContainer) {
                        Text(
                            text = state.errorMessage.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = UpliftTheme.colors.error,
                        )
                    }
                }
            }

            item {
                UpliftSectionHeader(title = stringResource(R.string.invite_active_title))
            }

            when {
                state.isLoading -> {
                    item { CircleListSkeleton(count = 2) }
                }
                state.invites.isEmpty() -> {
                    item {
                        UpliftCard {
                            Text(
                                text = stringResource(R.string.invite_active_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = UpliftTheme.colors.textSecondary,
                            )
                        }
                    }
                }
                else -> {
                    items(state.invites, key = { it.id }) { invite ->
                        UpliftCard {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(
                                            R.string.invite_uses_count,
                                            invite.usesCount,
                                            invite.maxUses,
                                        ),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = UpliftTheme.colors.textPrimary,
                                    )
                                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                                    Text(
                                        text = stringResource(
                                            R.string.invite_expires_at,
                                            formatShortTimestamp(invite.expiresAt),
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = UpliftTheme.colors.textSecondary,
                                    )
                                }
                                UpliftTextButton(
                                    text = stringResource(R.string.invite_revoke_action),
                                    onClick = { viewModel.revokeInvite(invite.id) },
                                    enabled = state.isRevokingId != invite.id,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
