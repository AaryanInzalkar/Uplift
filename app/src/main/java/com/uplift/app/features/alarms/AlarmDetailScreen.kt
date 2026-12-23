package com.uplift.app.features.alarms

import android.content.Intent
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
import androidx.compose.material.icons.outlined.AlarmOff
import androidx.compose.material.icons.outlined.Edit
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftConfirmDialog
import com.uplift.app.core.designsystem.components.UpliftDestructiveButton
import com.uplift.app.core.designsystem.components.UpliftEmptyState
import com.uplift.app.core.designsystem.components.UpliftFeaturedCard
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.components.UpliftStatusChip
import com.uplift.app.core.designsystem.components.UpliftStatusTone
import com.uplift.app.core.designsystem.components.UpliftSwitchRow
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.core.designsystem.tokens.tabularNumbers
import com.uplift.app.domain.model.AlarmRepeatMask
import com.uplift.app.domain.model.ConfirmationMethod
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.platform.alarm.AlarmActions
import com.uplift.app.platform.alarm.AlarmNotificationHelper
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * S-022 — Alarm Details (`docs/APP_FLOW.md` §4.4).
 */
@Composable
fun AlarmDetailScreen(
    onBack: () -> Unit,
    onEdit: (String) -> Unit,
    onDeleted: () -> Unit,
    onShowMessage: (String) -> Unit = {},
    viewModel: AlarmDetailViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LaunchedEffect(state.deleted) {
        if (state.deleted) onDeleted()
    }
    LaunchedEffect(state.message) {
        val msg = state.message ?: return@LaunchedEffect
        viewModel.consumeMessage()
        onShowMessage(msg)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        UpliftTopBar(
            title = stringResource(R.string.alarm_detail_title),
            onNavigateBack = onBack,
        )

        val alarm = state.alarm
        if (alarm == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard),
                contentAlignment = Alignment.Center,
            ) {
                UpliftEmptyState(
                    icon = Icons.Outlined.AlarmOff,
                    title = stringResource(R.string.alarm_detail_unavailable_title),
                    message = stringResource(R.string.alarm_detail_unavailable_message),
                    actionLabel = stringResource(R.string.alarm_back_to_home),
                    onActionClick = onBack,
                )
            }
            return@Column
        }

        val timeText = LocalTime.of(alarm.hour, alarm.minute)
            .format(DateTimeFormatter.ofPattern("HH:mm"))
        val (statusLabel, statusTone) = alarmStatusDisplay(alarm)
        val openConfirmInstance = state.instances.firstOrNull {
            it.canConfirmAt(System.currentTimeMillis()) &&
                it.state == com.uplift.app.domain.model.AlarmInstanceState.UNCONFIRMED
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                horizontal = UpliftTheme.spacing.pageHorizontalStandard,
                vertical = UpliftTheme.spacing.space3,
            ),
            verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
        ) {
            item {
                UpliftFeaturedCard {
                    Text(
                        text = timeText,
                        style = MaterialTheme.typography.displayLarge.tabularNumbers(),
                        color = UpliftTheme.colors.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                    Text(
                        text = alarm.label?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.alarm_ringing_default_label),
                        style = MaterialTheme.typography.titleLarge,
                        color = UpliftTheme.colors.textSecondary,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                    Row(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2)) {
                        UpliftStatusChip(
                            label = stringResource(R.string.alarm_type_personal),
                            tone = UpliftStatusTone.Neutral,
                        )
                        UpliftStatusChip(label = statusLabel, tone = statusTone)
                    }
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                    Text(
                        text = when (alarm.schedulingPrecision) {
                            SchedulingPrecision.EXACT -> stringResource(R.string.alarm_detail_precision_exact)
                            SchedulingPrecision.INEXACT_FALLBACK -> stringResource(R.string.alarm_detail_precision_approx)
                            SchedulingPrecision.UNSCHEDULED -> stringResource(R.string.alarm_detail_precision_none)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = UpliftTheme.colors.textSecondary,
                    )
                }
            }

            if (openConfirmInstance != null) {
                item {
                    UpliftCard(containerColor = UpliftTheme.colors.warningContainer) {
                        Text(
                            text = stringResource(R.string.home_confirm_banner_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = UpliftTheme.colors.textPrimary,
                        )
                        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                        Text(
                            text = stringResource(R.string.home_confirm_banner_message),
                            style = MaterialTheme.typography.bodyMedium,
                            color = UpliftTheme.colors.textSecondary,
                        )
                        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                        UpliftPrimaryButton(
                            text = stringResource(R.string.alarm_im_awake_now),
                            onClick = {
                                context.startActivity(
                                    Intent(context, AlarmRingingActivity::class.java).apply {
                                        putExtra(AlarmActions.EXTRA_ALARM_ID, alarm.id)
                                        putExtra(AlarmActions.EXTRA_INSTANCE_ID, openConfirmInstance.id)
                                        putExtra(AlarmRingingActivity.EXTRA_OPEN_CHALLENGE, true)
                                    },
                                )
                            },
                        )
                    }
                }
            }

            item {
                UpliftCard {
                    UpliftSwitchRow(
                        title = stringResource(R.string.alarm_detail_enabled_label),
                        checked = alarm.enabled,
                        onCheckedChange = { enabled -> viewModel.onToggleEnabled(enabled) },
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    DetailLine("Repeat", AlarmRepeatMask.formatSummary(alarm.repeatDaysMask))
                    DetailLine(
                        "Confirmation",
                        if (alarm.confirmationMethod == ConfirmationMethod.MATHS) {
                            stringResource(R.string.alarm_editor_method_maths)
                        } else {
                            stringResource(R.string.alarm_editor_method_one_tap)
                        },
                    )
                    DetailLine(
                        "Snooze",
                        if (alarm.snoozeEnabled) {
                            "${alarm.snoozeDurationMinutes} min (max ${alarm.maxSnoozeCount})"
                        } else {
                            "Off"
                        },
                    )
                    DetailLine(
                        "Follow-up",
                        if (alarm.followUpEnabled) {
                            "${alarm.followUpDelayMinutes ?: 10} min after unconfirmed stop"
                        } else {
                            "Off"
                        },
                    )
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3),
                ) {
                    UpliftSecondaryButton(
                        text = stringResource(R.string.alarm_detail_edit),
                        leadingIcon = Icons.Outlined.Edit,
                        onClick = { onEdit(alarm.id) },
                        modifier = Modifier.weight(1f),
                    )
                    UpliftDestructiveButton(
                        text = stringResource(R.string.alarm_editor_delete),
                        onClick = viewModel::requestDelete,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            item {
                Text(
                    text = stringResource(R.string.alarm_detail_history_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = UpliftTheme.colors.textSecondary,
                )
            }

            if (state.instances.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.alarm_detail_no_history),
                        style = MaterialTheme.typography.bodyMedium,
                        color = UpliftTheme.colors.textSecondary,
                    )
                }
            } else {
                items(state.instances, key = { it.id }) { inst ->
                    UpliftCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${inst.instanceKind.name.lowercase().replaceFirstChar { it.uppercase() }} • ${AlarmNotificationHelper.formatEpochClock(inst.scheduledForEpochMs)}",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = UpliftTheme.colors.textPrimary,
                                )
                                inst.resolutionReason?.let { reason ->
                                    Text(
                                        text = reason.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = UpliftTheme.colors.textSecondary,
                                    )
                                }
                            }
                            UpliftStatusChip(
                                label = inst.state.name.lowercase().replaceFirstChar { it.uppercase() },
                                tone = when (inst.state) {
                                    com.uplift.app.domain.model.AlarmInstanceState.CONFIRMED -> UpliftStatusTone.Success
                                    com.uplift.app.domain.model.AlarmInstanceState.UNCONFIRMED,
                                    com.uplift.app.domain.model.AlarmInstanceState.MISSED,
                                    -> UpliftStatusTone.Warning
                                    else -> UpliftStatusTone.Neutral
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (state.showExactDialog) {
        UpliftConfirmDialog(
            title = stringResource(R.string.alarm_exact_dialog_title),
            message = stringResource(R.string.alarm_exact_dialog_message),
            confirmLabel = stringResource(R.string.alarm_save_approximate),
            dismissLabel = stringResource(R.string.action_cancel),
            onConfirm = { viewModel.onToggleEnabled(enabled = true, allowApproximate = true) },
            onDismiss = viewModel::dismissExactDialog,
        )
    }

    if (state.showDeleteConfirm) {
        UpliftConfirmDialog(
            title = stringResource(R.string.alarm_editor_delete_confirm_title),
            message = stringResource(R.string.alarm_editor_delete_confirm_message),
            confirmLabel = stringResource(R.string.alarm_editor_delete),
            isDestructive = true,
            onConfirm = viewModel::confirmDelete,
            onDismiss = viewModel::dismissDelete,
        )
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = UpliftTheme.spacing.space1),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = UpliftTheme.colors.textSecondary,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = UpliftTheme.colors.textPrimary,
        )
    }
}
