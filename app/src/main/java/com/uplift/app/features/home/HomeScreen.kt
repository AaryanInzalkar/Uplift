package com.uplift.app.features.home

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftEmptyState
import com.uplift.app.core.designsystem.components.UpliftFeaturedCard
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftStatusChip
import com.uplift.app.core.designsystem.components.UpliftStatusTone
import com.uplift.app.core.designsystem.components.UpliftTextButton
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.core.designsystem.tokens.tabularNumbers
import com.uplift.app.domain.model.AlarmRepeatMask
import com.uplift.app.features.alarms.AlarmRingingActivity
import com.uplift.app.features.alarms.alarmStatusDisplay
import com.uplift.app.platform.alarm.AlarmActions
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * S-010 — Home tab showing greeting, live Next Upcoming Alarm card,
 * open 15-minute wake-up confirmation banner, and implemented Quick Actions only
 * (Set Alarm & Circles; zero dead controls or fake XP).
 */
@Composable
fun HomeScreen(
    onOpenAlarmList: () -> Unit = {},
    onAddAlarm: () -> Unit = {},
    onOpenAlarmDetail: (String) -> Unit = {},
    onOpenCircles: () -> Unit = {},
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        viewModel.refreshOnStart()
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            horizontal = UpliftTheme.spacing.pageHorizontalStandard,
            vertical = UpliftTheme.spacing.space4,
        ),
        verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
    ) {
        item {
            Column {
                val greeting = state.displayName?.takeIf { it.isNotBlank() }?.let {
                    "Welcome back, $it"
                } ?: "Welcome back"
                Text(
                    text = greeting,
                    style = MaterialTheme.typography.headlineLarge,
                    color = UpliftTheme.colors.textPrimary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                Text(
                    text = state.todayDateText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = UpliftTheme.colors.textSecondary,
                )
            }
        }

        state.openConfirmationInstance?.let { openInst ->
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
                                    putExtra(AlarmActions.EXTRA_ALARM_ID, openInst.alarmId)
                                    putExtra(AlarmActions.EXTRA_INSTANCE_ID, openInst.id)
                                    putExtra(AlarmRingingActivity.EXTRA_OPEN_CHALLENGE, true)
                                },
                            )
                        },
                    )
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.home_next_alarm_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = UpliftTheme.colors.textPrimary,
                )
                UpliftTextButton(
                    text = stringResource(R.string.home_view_alarms),
                    onClick = onOpenAlarmList,
                )
            }
            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))

            val next = state.nextAlarm
            if (next != null) {
                val timeText = LocalTime.of(next.hour, next.minute)
                    .format(DateTimeFormatter.ofPattern("HH:mm"))
                val (statusLabel, statusTone) = alarmStatusDisplay(next)
                val labelText = next.label?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.alarm_ringing_default_label)
                val repeatText = if (next.isRecurring) {
                    AlarmRepeatMask.formatSummary(next.repeatDaysMask)
                } else {
                    next.scheduledDateIso
                }
                UpliftFeaturedCard(onClick = { onOpenAlarmDetail(next.id) }) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = timeText,
                                style = MaterialTheme.typography.headlineMedium.tabularNumbers(),
                                color = UpliftTheme.colors.textPrimary,
                            )
                            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                            Text(
                                text = labelText,
                                style = MaterialTheme.typography.bodyMedium,
                                color = UpliftTheme.colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!repeatText.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                                Text(
                                    text = repeatText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = UpliftTheme.colors.textSecondary,
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(UpliftTheme.spacing.space3))
                        Icon(
                            imageVector = Icons.Outlined.ChevronRight,
                            contentDescription = null,
                            tint = UpliftTheme.colors.iconSecondary,
                        )
                    }
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
                    Row(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2)) {
                        UpliftStatusChip(
                            label = stringResource(R.string.alarm_type_personal),
                            tone = UpliftStatusTone.Neutral,
                        )
                        UpliftStatusChip(label = statusLabel, tone = statusTone)
                    }
                }
            } else {
                UpliftEmptyState(
                    icon = Icons.Outlined.Alarm,
                    title = stringResource(R.string.home_no_alarms_title),
                    message = stringResource(R.string.home_no_alarms_message),
                    actionLabel = stringResource(R.string.alarms_add_action),
                    onActionClick = onAddAlarm,
                )
            }
        }

        item {
            Text(
                text = stringResource(R.string.home_quick_actions),
                style = MaterialTheme.typography.titleLarge,
                color = UpliftTheme.colors.textPrimary,
            )
            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3),
            ) {
                UpliftCard(
                    onClick = onAddAlarm,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Alarm,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    Text(
                        text = stringResource(R.string.alarms_add_action),
                        style = MaterialTheme.typography.titleMedium,
                        color = UpliftTheme.colors.textPrimary,
                    )
                }
                UpliftCard(
                    onClick = onOpenCircles,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Groups,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    Text(
                        text = stringResource(R.string.home_action_circles),
                        style = MaterialTheme.typography.titleMedium,
                        color = UpliftTheme.colors.textPrimary,
                    )
                }
            }
        }
    }
}
