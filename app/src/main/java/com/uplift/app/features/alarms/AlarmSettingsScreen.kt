package com.uplift.app.features.alarms

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftPermissionCard
import com.uplift.app.core.designsystem.components.UpliftPermissionStatus
import com.uplift.app.core.designsystem.components.UpliftSwitchRow
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.domain.model.ConfirmationMethod
import com.uplift.app.platform.alarm.AndroidAlarmPermissionChecker

/**
 * S-083 — Alarm Settings & Android Capability Health (`docs/APP_FLOW.md` §9.4).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AlarmSettingsScreen(
    onBack: () -> Unit,
    viewModel: AlarmSettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val checker = remember(context) { AndroidAlarmPermissionChecker(context) }

    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        viewModel.refreshCapabilities()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        UpliftTopBar(
            title = stringResource(R.string.alarm_settings_title),
            onNavigateBack = onBack,
        )

        val caps = state.capability
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                horizontal = UpliftTheme.spacing.pageHorizontalStandard,
                vertical = UpliftTheme.spacing.space3,
            ),
            verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3),
        ) {
            item {
                Text(
                    text = stringResource(R.string.alarm_settings_permissions_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = UpliftTheme.colors.textSecondary,
                )
            }

            item {
                UpliftPermissionCard(
                    title = stringResource(R.string.alarm_settings_exact_title),
                    description = stringResource(R.string.alarm_settings_exact_desc),
                    status = if (caps?.canScheduleExactAlarms == true) {
                        UpliftPermissionStatus.Granted
                    } else {
                        UpliftPermissionStatus.NeedsSetup
                    },
                    actionLabel = stringResource(R.string.alarms_open_settings),
                    onActionClick = {
                        runCatching { context.startActivity(checker.createExactAlarmSettingsIntent()) }
                    },
                )
            }

            item {
                val ok = caps?.areNotificationsEnabled == true &&
                    caps.isRingingChannelEnabled &&
                    caps.isFallbackChannelEnabled
                UpliftPermissionCard(
                    title = stringResource(R.string.alarm_settings_notif_title),
                    description = stringResource(R.string.alarm_settings_notif_desc),
                    status = if (ok) {
                        UpliftPermissionStatus.Granted
                    } else {
                        UpliftPermissionStatus.NeedsSetup
                    },
                    actionLabel = stringResource(R.string.alarms_open_settings),
                    onActionClick = {
                        runCatching { context.startActivity(checker.createNotificationSettingsIntent()) }
                    },
                )
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                item {
                    UpliftPermissionCard(
                        title = stringResource(R.string.alarm_settings_fsi_title),
                        description = stringResource(R.string.alarm_settings_fsi_desc),
                        status = if (caps?.canUseFullScreenIntent == true) {
                            UpliftPermissionStatus.Granted
                        } else {
                            UpliftPermissionStatus.NeedsSetup
                        },
                        actionLabel = stringResource(R.string.alarms_open_settings),
                        onActionClick = {
                            runCatching { context.startActivity(checker.createFullScreenIntentSettingsIntent()) }
                        },
                    )
                }
            }

            item {
                UpliftPermissionCard(
                    title = stringResource(R.string.alarm_settings_battery_title),
                    description = stringResource(R.string.alarm_settings_battery_desc),
                    status = if (caps?.isIgnoringBatteryOptimizations == true) {
                        UpliftPermissionStatus.Granted
                    } else {
                        UpliftPermissionStatus.NeedsSetup
                    },
                    actionLabel = stringResource(R.string.alarm_settings_battery_open),
                    onActionClick = {
                        runCatching { context.startActivity(checker.createBatteryOptimizationSettingsIntent()) }
                    },
                )
            }

            item {
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                Text(
                    text = stringResource(R.string.alarm_settings_defaults_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = UpliftTheme.colors.textSecondary,
                )
            }

            item {
                val prefs = state.preferences
                UpliftCard {
                    Text(
                        text = stringResource(R.string.alarm_editor_confirmation_section),
                        style = MaterialTheme.typography.titleMedium,
                        color = UpliftTheme.colors.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    Row(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2)) {
                        FilterChip(
                            selected = prefs.defaultConfirmationMethod == ConfirmationMethod.MATHS,
                            onClick = { viewModel.updateConfirmationMethod(ConfirmationMethod.MATHS) },
                            label = { Text(stringResource(R.string.alarm_editor_method_maths)) },
                        )
                        FilterChip(
                            selected = prefs.defaultConfirmationMethod == ConfirmationMethod.ONE_TAP,
                            onClick = { viewModel.updateConfirmationMethod(ConfirmationMethod.ONE_TAP) },
                            label = { Text(stringResource(R.string.alarm_editor_method_one_tap)) },
                        )
                    }

                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))

                    UpliftSwitchRow(
                        title = stringResource(R.string.alarm_editor_snooze_title),
                        checked = prefs.defaultSnoozeEnabled,
                        onCheckedChange = viewModel::updateSnoozeEnabled,
                    )
                    if (prefs.defaultSnoozeEnabled) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2)) {
                            state.snoozePresets.forEach { mins ->
                                FilterChip(
                                    selected = prefs.defaultSnoozeDurationMinutes == mins,
                                    onClick = { viewModel.updateSnoozeDuration(mins) },
                                    label = { Text("${mins}m") },
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))

                    UpliftSwitchRow(
                        title = stringResource(R.string.alarm_editor_followup_title),
                        checked = prefs.defaultFollowUpEnabled,
                        onCheckedChange = viewModel::updateFollowUpEnabled,
                    )
                    if (prefs.defaultFollowUpEnabled) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2)) {
                            state.followUpPresets.forEach { mins ->
                                FilterChip(
                                    selected = prefs.defaultFollowUpDelayMinutes == mins,
                                    onClick = { viewModel.updateFollowUpDelay(mins) },
                                    label = { Text("${mins}m") },
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))

                    UpliftSwitchRow(
                        title = stringResource(R.string.alarm_editor_vibrate_title),
                        checked = prefs.defaultVibrateEnabled,
                        onCheckedChange = viewModel::updateVibrateEnabled,
                    )
                }
            }

            item {
                UpliftCard(containerColor = UpliftTheme.colors.surfaceSubtle) {
                    Text(
                        text = stringResource(R.string.alarm_settings_limits_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = UpliftTheme.colors.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    Text(
                        text = stringResource(R.string.alarm_settings_limits_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = UpliftTheme.colors.textSecondary,
                    )
                }
            }
        }
    }
}
