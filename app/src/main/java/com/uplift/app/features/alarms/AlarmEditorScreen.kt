package com.uplift.app.features.alarms

import android.Manifest
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.components.UpliftSwitchRow
import com.uplift.app.core.designsystem.components.UpliftTextField
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.domain.model.AlarmRepeatMask
import com.uplift.app.domain.model.ConfirmationMethod
import com.uplift.app.platform.alarm.AndroidAlarmPermissionChecker
import java.time.DayOfWeek

/**
 * S-021 — Personal Alarm Editor (`docs/APP_FLOW.md` §4.3).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AlarmEditorScreen(
    onBack: () -> Unit,
    onSaved: (alarmId: String, approximate: Boolean) -> Unit,
    onDeleted: () -> Unit,
    viewModel: AlarmEditorViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val permissionChecker = remember(context) { AndroidAlarmPermissionChecker(context) }

    var showNotifPrompt by remember { mutableStateOf(false) }
    val notifLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        // Proceed with save regardless; Alarm Settings truthfully shows notification status.
        viewModel.onSaveClicked()
    }

    LaunchedEffect(state.savedResultAlarmId) {
        val id = state.savedResultAlarmId ?: return@LaunchedEffect
        onSaved(id, state.savedWithApproximateTiming)
    }
    LaunchedEffect(state.deleted) {
        if (state.deleted) onDeleted()
    }

    BackHandler {
        viewModel.requestBack(onBack)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        UpliftTopBar(
            title = stringResource(
                if (state.editingAlarmId == null) {
                    R.string.alarm_editor_new_title
                } else {
                    R.string.alarm_editor_edit_title
                },
            ),
            onNavigateBack = { viewModel.requestBack(onBack) },
        )

        if (state.isLoading) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
            return@Column
        }

        val timePickerState = rememberTimePickerState(
            initialHour = state.hour,
            initialMinute = state.minute,
            is24Hour = true,
        )
        LaunchedEffect(timePickerState.hour, timePickerState.minute) {
            if (timePickerState.hour != state.hour || timePickerState.minute != state.minute) {
                viewModel.onTimeChanged(timePickerState.hour, timePickerState.minute)
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard)
                .padding(vertical = UpliftTheme.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                TimePicker(state = timePickerState)
            }

            UpliftTextField(
                value = state.label,
                onValueChange = viewModel::onLabelChanged,
                label = stringResource(R.string.alarm_editor_label),
                placeholder = stringResource(R.string.alarm_editor_label_hint),
                helperText = "${state.label.length}/${state.maxLabelLength}",
            )

            UpliftCard {
                Text(
                    text = stringResource(R.string.alarm_editor_repeat),
                    style = MaterialTheme.typography.titleMedium,
                    color = UpliftTheme.colors.textPrimary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2),
                ) {
                    val labels = listOf(
                        DayOfWeek.MONDAY to "Mon",
                        DayOfWeek.TUESDAY to "Tue",
                        DayOfWeek.WEDNESDAY to "Wed",
                        DayOfWeek.THURSDAY to "Thu",
                        DayOfWeek.FRIDAY to "Fri",
                        DayOfWeek.SATURDAY to "Sat",
                        DayOfWeek.SUNDAY to "Sun",
                    )
                    labels.forEach { (day, text) ->
                        val selected = (state.repeatDaysMask and AlarmRepeatMask.bitFor(day)) != 0
                        FilterChip(
                            selected = selected,
                            onClick = { viewModel.onToggleRepeatDay(day) },
                            label = { Text(text) },
                        )
                    }
                }
            }

            UpliftCard {
                Text(
                    text = stringResource(R.string.alarm_editor_confirmation_section),
                    style = MaterialTheme.typography.titleMedium,
                    color = UpliftTheme.colors.textPrimary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                Row(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2)) {
                    FilterChip(
                        selected = state.confirmationMethod == ConfirmationMethod.MATHS,
                        onClick = { viewModel.onConfirmationMethodChanged(ConfirmationMethod.MATHS) },
                        label = { Text(stringResource(R.string.alarm_editor_method_maths)) },
                    )
                    FilterChip(
                        selected = state.confirmationMethod == ConfirmationMethod.ONE_TAP,
                        onClick = { viewModel.onConfirmationMethodChanged(ConfirmationMethod.ONE_TAP) },
                        label = { Text(stringResource(R.string.alarm_editor_method_one_tap)) },
                    )
                }

                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))

                UpliftSwitchRow(
                    title = stringResource(R.string.alarm_editor_snooze_title),
                    description = stringResource(R.string.alarm_editor_snooze_desc),
                    checked = state.snoozeEnabled,
                    onCheckedChange = viewModel::onSnoozeEnabledChanged,
                )
                if (state.snoozeEnabled) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2)) {
                        state.snoozePresets.forEach { mins ->
                            FilterChip(
                                selected = state.snoozeDurationMinutes == mins,
                                onClick = { viewModel.onSnoozeDurationChanged(mins) },
                                label = { Text("${mins}m") },
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))

                UpliftSwitchRow(
                    title = stringResource(R.string.alarm_editor_followup_title),
                    description = stringResource(R.string.alarm_editor_followup_desc),
                    checked = state.followUpEnabled,
                    onCheckedChange = viewModel::onFollowUpEnabledChanged,
                )
                if (state.followUpEnabled) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2)) {
                        state.followUpPresets.forEach { mins ->
                            FilterChip(
                                selected = state.followUpDelayMinutes == mins,
                                onClick = { viewModel.onFollowUpDelayChanged(mins) },
                                label = { Text("${mins}m") },
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))

                UpliftSwitchRow(
                    title = stringResource(R.string.alarm_editor_vibrate_title),
                    checked = state.vibrateEnabled,
                    onCheckedChange = viewModel::onVibrateEnabledChanged,
                )
            }

            if (state.errorMessage != null) {
                UpliftCard(containerColor = UpliftTheme.colors.errorContainer) {
                    Text(
                        text = state.errorMessage.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = UpliftTheme.colors.error,
                    )
                }
            }

            UpliftPrimaryButton(
                text = stringResource(R.string.alarm_editor_save),
                loading = state.isSaving,
                onClick = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        !permissionChecker.areNotificationsEnabled()
                    ) {
                        showNotifPrompt = true
                    } else {
                        viewModel.onSaveClicked()
                    }
                },
            )

            if (state.editingAlarmId != null) {
                UpliftDestructiveButton(
                    text = stringResource(R.string.alarm_editor_delete),
                    enabled = !state.isSaving,
                    onClick = viewModel::requestDelete,
                )
            }

            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
        }
    }

    if (showNotifPrompt) {
        UpliftConfirmDialog(
            title = stringResource(R.string.alarm_notif_dialog_title),
            message = stringResource(R.string.alarm_notif_dialog_message),
            confirmLabel = stringResource(R.string.alarm_notif_continue),
            dismissLabel = stringResource(R.string.alarm_notif_not_now),
            onConfirm = {
                showNotifPrompt = false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            },
            onDismiss = {
                showNotifPrompt = false
                viewModel.onSaveClicked()
            },
        )
    }

    if (state.showExactAlarmDialog) {
        UpliftConfirmDialog(
            title = stringResource(R.string.alarm_exact_dialog_title),
            message = stringResource(R.string.alarm_exact_dialog_message),
            confirmLabel = stringResource(R.string.alarms_open_settings),
            dismissLabel = stringResource(R.string.alarm_save_approximate),
            onConfirm = {
                viewModel.dismissExactAlarmDialog()
                runCatching { context.startActivity(permissionChecker.createExactAlarmSettingsIntent()) }
            },
            onDismiss = {
                viewModel.onSaveClicked(allowApproximateFallback = true)
            },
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

    if (state.showDiscardConfirm) {
        UpliftConfirmDialog(
            title = stringResource(R.string.alarm_editor_discard_title),
            message = stringResource(R.string.alarm_editor_discard_message),
            confirmLabel = stringResource(R.string.alarm_editor_discard),
            dismissLabel = stringResource(R.string.alarm_editor_keep_editing),
            isDestructive = true,
            onConfirm = {
                viewModel.dismissDiscard()
                onBack()
            },
            onDismiss = viewModel::dismissDiscard,
        )
    }
}
