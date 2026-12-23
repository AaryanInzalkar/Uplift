package com.uplift.app.features.alarms

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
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
import com.uplift.app.core.designsystem.components.UpliftAlarmRow
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftConfirmDialog
import com.uplift.app.core.designsystem.components.UpliftEmptyState
import com.uplift.app.core.designsystem.components.UpliftOverflowAction
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.components.UpliftStatusTone
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.domain.model.AlarmRepeatMask
import com.uplift.app.domain.model.AlarmStatus
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * S-020 — Local Alarm List (`docs/APP_FLOW.md` §4.2).
 */
@Composable
fun AlarmListScreen(
    onBack: () -> Unit,
    onAddAlarm: () -> Unit,
    onOpenAlarm: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onShowMessage: (String) -> Unit = {},
    viewModel: AlarmListViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        viewModel.refreshCapabilitiesAndReconcile()
    }

    LaunchedEffect(state.message) {
        val msg = state.message ?: return@LaunchedEffect
        viewModel.consumeMessage()
        onShowMessage(msg)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        UpliftTopBar(
            title = stringResource(R.string.alarms_title),
            onNavigateBack = onBack,
            overflowActions = listOf(
                UpliftOverflowAction(
                    label = stringResource(R.string.alarm_settings_title),
                    onClick = onOpenSettings,
                ),
            ),
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                horizontal = UpliftTheme.spacing.pageHorizontalStandard,
                vertical = UpliftTheme.spacing.space3,
            ),
            verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3),
        ) {
            if (state.showExactRevokedBanner) {
                item {
                    UpliftCard(containerColor = UpliftTheme.colors.warningContainer) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.WarningAmber,
                                contentDescription = null,
                                tint = UpliftTheme.colors.warning,
                            )
                            Text(
                                text = stringResource(R.string.alarms_exact_revoked_banner),
                                style = MaterialTheme.typography.bodyMedium,
                                color = UpliftTheme.colors.textPrimary,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                        UpliftSecondaryButton(
                            text = stringResource(R.string.alarms_open_settings),
                            onClick = onOpenSettings,
                        )
                    }
                }
            }

            item {
                UpliftPrimaryButton(
                    text = stringResource(R.string.alarms_add_action),
                    leadingIcon = Icons.Outlined.Add,
                    onClick = onAddAlarm,
                )
            }

            if (state.upcomingAlarms.isEmpty() && state.pastAlarms.isEmpty()) {
                item {
                    UpliftEmptyState(
                        icon = Icons.Outlined.Alarm,
                        title = stringResource(R.string.alarms_empty_title),
                        message = stringResource(R.string.alarms_empty_message),
                        actionLabel = stringResource(R.string.alarms_add_action),
                        onActionClick = onAddAlarm,
                    )
                }
            } else {
                if (state.upcomingAlarms.isNotEmpty()) {
                    item {
                        Text(
                            text = stringResource(R.string.alarms_upcoming_section),
                            style = MaterialTheme.typography.titleMedium,
                            color = UpliftTheme.colors.textSecondary,
                        )
                    }
                    items(state.upcomingAlarms, key = { it.id }) { alarm ->
                        AlarmListItem(
                            alarm = alarm,
                            onClick = { onOpenAlarm(alarm.id) },
                            onToggle = { enabled -> viewModel.onToggleAlarm(alarm, enabled) },
                        )
                    }
                }
                if (state.pastAlarms.isNotEmpty()) {
                    item {
                        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                        Text(
                            text = stringResource(R.string.alarms_past_section),
                            style = MaterialTheme.typography.titleMedium,
                            color = UpliftTheme.colors.textSecondary,
                        )
                    }
                    items(state.pastAlarms, key = { it.id }) { alarm ->
                        AlarmListItem(
                            alarm = alarm,
                            onClick = { onOpenAlarm(alarm.id) },
                            onToggle = { enabled -> viewModel.onToggleAlarm(alarm, enabled) },
                        )
                    }
                }
            }
        }
    }

    if (state.exactAlarmDialogAlarmId != null) {
        UpliftConfirmDialog(
            title = stringResource(R.string.alarm_exact_dialog_title),
            message = stringResource(R.string.alarm_exact_dialog_message),
            confirmLabel = stringResource(R.string.alarm_save_approximate),
            dismissLabel = stringResource(R.string.action_cancel),
            onConfirm = viewModel::onConfirmEnableApproximate,
            onDismiss = viewModel::dismissExactAlarmDialog,
        )
    }
}

@Composable
private fun AlarmListItem(
    alarm: LocalAlarm,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val timeText = LocalTime.of(alarm.hour, alarm.minute)
        .format(DateTimeFormatter.ofPattern("HH:mm"))
    val labelText = alarm.label?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.alarm_ringing_default_label)
    val repeatText = if (alarm.isRecurring) {
        AlarmRepeatMask.formatSummary(alarm.repeatDaysMask)
    } else {
        alarm.scheduledDateIso ?: stringResource(R.string.alarm_type_personal)
    }
    val (statusText, statusTone) = alarmStatusDisplay(alarm)

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2),
        ) {
            UpliftAlarmRow(
                timeText = timeText,
                label = labelText,
                typeLabel = stringResource(R.string.alarm_type_personal),
                statusLabel = statusText,
                statusTone = statusTone,
                repeatText = repeatText,
                onClick = onClick,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = alarm.enabled,
                onCheckedChange = onToggle,
            )
        }
    }
}

@Composable
fun alarmStatusDisplay(alarm: LocalAlarm): Pair<String, UpliftStatusTone> {
    if (alarm.enabled) {
        return when (alarm.schedulingPrecision) {
            SchedulingPrecision.EXACT ->
                stringResource(R.string.alarm_status_scheduled) to UpliftStatusTone.Success
            SchedulingPrecision.INEXACT_FALLBACK ->
                stringResource(R.string.alarm_status_approximate) to UpliftStatusTone.Warning
            SchedulingPrecision.UNSCHEDULED ->
                stringResource(R.string.alarm_status_failed) to UpliftStatusTone.Error
        }
    }
    return when (alarm.status) {
        AlarmStatus.COMPLETED -> stringResource(R.string.alarm_status_completed) to UpliftStatusTone.Success
        AlarmStatus.UNCONFIRMED -> stringResource(R.string.alarm_status_unconfirmed) to UpliftStatusTone.Warning
        AlarmStatus.MISSED -> stringResource(R.string.alarm_status_missed) to UpliftStatusTone.Warning
        AlarmStatus.SCHEDULING_FAILED -> stringResource(R.string.alarm_status_failed) to UpliftStatusTone.Error
        else -> stringResource(R.string.alarm_status_disabled) to UpliftStatusTone.Neutral
    }
}
