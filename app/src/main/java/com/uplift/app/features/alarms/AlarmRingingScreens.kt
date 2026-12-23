package com.uplift.app.features.alarms

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.AlarmOff
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Snooze
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftCard
import com.uplift.app.core.designsystem.components.UpliftDestructiveButton
import com.uplift.app.core.designsystem.components.UpliftFeaturedCard
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.components.UpliftStatusChip
import com.uplift.app.core.designsystem.components.UpliftStatusTone
import com.uplift.app.core.designsystem.components.UpliftTextButton
import com.uplift.app.core.designsystem.components.UpliftTextField
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.core.designsystem.tokens.tabularNumbers
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.domain.model.AlarmResolutionReason
import com.uplift.app.platform.alarm.AlarmNotificationHelper
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Pure stateless UI for S-027 (Alarm Ringing), S-028 (Wake-Up Maths Challenge),
 * S-029 (Alarm Stopped / Unconfirmed), Snoozed, and Wake-Up Confirmed (Stage 7 bridge).
 *
 * Stop alarm is ALWAYS immediately accessible on both S-027 and S-028 without solving maths.
 */
@Composable
fun AlarmRingingContent(
    state: AlarmRingingUiState,
    onConfirmWakeUp: () -> Unit,
    onStopAlarm: () -> Unit,
    onSnoozeAlarm: () -> Unit,
    onAnswerChanged: (String) -> Unit,
    onSubmitAnswer: () -> Unit,
    onNewQuestion: () -> Unit,
    onBackFromChallenge: () -> Unit,
    onViewAlarm: () -> Unit,
    onFinish: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(UpliftTheme.colors.background)
            .safeDrawingPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard)
                .padding(vertical = UpliftTheme.spacing.space6),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
        ) {
            when (state.phase) {
                AlarmRingingPhase.LOADING -> {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }

                AlarmRingingPhase.MISSING -> {
                    Icon(
                        imageVector = Icons.Outlined.AlarmOff,
                        contentDescription = null,
                        tint = UpliftTheme.colors.iconSecondary,
                        modifier = Modifier.size(48.dp),
                    )
                    Text(
                        text = stringResource(R.string.alarm_detail_unavailable_title),
                        style = MaterialTheme.typography.headlineSmall,
                        color = UpliftTheme.colors.textPrimary,
                        textAlign = TextAlign.Center,
                    )
                    UpliftPrimaryButton(
                        text = stringResource(R.string.alarm_back_to_home),
                        onClick = onFinish,
                    )
                }

                AlarmRingingPhase.RINGING -> {
                    val alarm = state.alarm
                    val instance = state.instance
                    val timeText = alarm?.let {
                        LocalTime.of(it.hour, it.minute).format(DateTimeFormatter.ofPattern("HH:mm"))
                    } ?: "--:--"
                    val snoozeAllowed = alarm != null && instance != null && instance.canSnooze(alarm)
                    val snoozeExhausted = alarm != null &&
                        alarm.snoozeEnabled &&
                        instance != null &&
                        instance.snoozeCount >= alarm.maxSnoozeCount

                    Icon(
                        imageVector = Icons.Outlined.Alarm,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(48.dp),
                    )
                    Text(
                        text = timeText,
                        style = MaterialTheme.typography.displayLarge.copy(
                            fontSize = MaterialTheme.typography.displayLarge.fontSize * 1.45f,
                        ).tabularNumbers(),
                        color = UpliftTheme.colors.textPrimary,
                    )
                    Text(
                        text = alarm?.label?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.alarm_ringing_default_label),
                        style = MaterialTheme.typography.headlineSmall,
                        color = UpliftTheme.colors.textSecondary,
                        textAlign = TextAlign.Center,
                    )

                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space6))

                    UpliftPrimaryButton(
                        text = stringResource(R.string.alarm_action_confirm_awake),
                        onClick = onConfirmWakeUp,
                        loading = state.isActing,
                    )

                    if (snoozeAllowed) {
                        UpliftSecondaryButton(
                            text = stringResource(R.string.alarm_action_snooze, alarm!!.snoozeDurationMinutes),
                            leadingIcon = Icons.Outlined.Snooze,
                            onClick = onSnoozeAlarm,
                            enabled = !state.isActing,
                        )
                    } else if (snoozeExhausted) {
                        UpliftStatusChip(
                            label = stringResource(R.string.alarm_snooze_exhausted, alarm!!.maxSnoozeCount),
                            tone = UpliftStatusTone.Warning,
                        )
                    }

                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))

                    UpliftDestructiveButton(
                        text = stringResource(R.string.alarm_action_stop),
                        onClick = onStopAlarm,
                        enabled = !state.isActing,
                    )
                }

                AlarmRingingPhase.CHALLENGE -> {
                    val isStillRinging = state.instance?.state == AlarmInstanceState.RINGING
                    Text(
                        text = stringResource(R.string.alarm_challenge_title),
                        style = MaterialTheme.typography.headlineSmall,
                        color = UpliftTheme.colors.textPrimary,
                        textAlign = TextAlign.Center,
                    )
                    if (isStillRinging) {
                        Text(
                            text = stringResource(R.string.alarm_challenge_volume_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = UpliftTheme.colors.textSecondary,
                            textAlign = TextAlign.Center,
                        )
                    }

                    UpliftFeaturedCard {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
                        ) {
                            Text(
                                text = state.challenge?.prompt.orEmpty(),
                                style = MaterialTheme.typography.displayLarge.tabularNumbers(),
                                color = UpliftTheme.colors.textPrimary,
                            )
                            UpliftTextField(
                                value = state.answerInput,
                                onValueChange = onAnswerChanged,
                                label = stringResource(R.string.alarm_challenge_answer_label),
                                errorText = state.challengeError,
                                enabled = !state.isActing,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Number,
                                    imeAction = ImeAction.Done,
                                ),
                                keyboardActions = KeyboardActions(onDone = { onSubmitAnswer() }),
                            )
                            UpliftPrimaryButton(
                                text = stringResource(R.string.alarm_challenge_submit),
                                onClick = onSubmitAnswer,
                                loading = state.isActing,
                            )
                            UpliftTextButton(
                                text = stringResource(R.string.alarm_challenge_new_question),
                                onClick = onNewQuestion,
                                enabled = !state.isActing,
                            )
                        }
                    }

                    if (state.actionError != null) {
                        ErrorRow(message = state.actionError)
                    }

                    // Safety invariant: Stop alarm stays immediately accessible without solving maths.
                    if (isStillRinging) {
                        UpliftDestructiveButton(
                            text = stringResource(R.string.alarm_action_stop),
                            onClick = onStopAlarm,
                            enabled = !state.isActing,
                        )
                    }

                    UpliftTextButton(
                        text = stringResource(R.string.action_cancel),
                        onClick = onBackFromChallenge,
                        enabled = !state.isActing,
                    )
                }

                AlarmRingingPhase.UNCONFIRMED -> {
                    val instance = state.instance
                    val isAutoSilenced = instance?.resolutionReason == AlarmResolutionReason.AUTO_SILENCED
                    val remainingSec = state.remainingWindowSeconds
                    val canStillConfirm = !isAutoSilenced && remainingSec != null && remainingSec > 0L

                    Icon(
                        imageVector = Icons.Outlined.AlarmOff,
                        contentDescription = null,
                        tint = UpliftTheme.colors.warning,
                        modifier = Modifier.size(48.dp),
                    )
                    Text(
                        text = stringResource(R.string.alarm_unconfirmed_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = UpliftTheme.colors.textPrimary,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = if (isAutoSilenced) {
                            stringResource(R.string.alarm_auto_silenced_subtitle)
                        } else {
                            stringResource(R.string.alarm_unconfirmed_subtitle)
                        },
                        style = MaterialTheme.typography.bodyLarge,
                        color = UpliftTheme.colors.textSecondary,
                        textAlign = TextAlign.Center,
                    )

                    if (canStillConfirm) {
                        val mins = remainingSec / 60L
                        val secs = remainingSec % 60L
                        val formatted = "%d:%02d".format(mins, secs)
                        UpliftStatusChip(
                            label = stringResource(R.string.alarm_confirm_window_remaining, formatted),
                            tone = UpliftStatusTone.Warning,
                        )
                        UpliftPrimaryButton(
                            text = stringResource(R.string.alarm_im_awake_now),
                            onClick = onConfirmWakeUp,
                            loading = state.isActing,
                        )
                    } else if (!isAutoSilenced) {
                        UpliftStatusChip(
                            label = stringResource(R.string.alarm_confirm_window_closed),
                            tone = UpliftStatusTone.Neutral,
                        )
                    }

                    instance?.followUpAtEpochMs?.let { followUpMs ->
                        UpliftCard {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Refresh,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    text = stringResource(
                                        R.string.alarm_follow_up_scheduled_note,
                                        AlarmNotificationHelper.formatEpochClock(followUpMs),
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = UpliftTheme.colors.textPrimary,
                                )
                            }
                        }
                    }

                    UpliftSecondaryButton(
                        text = stringResource(R.string.alarm_view_alarm),
                        onClick = onViewAlarm,
                    )
                    UpliftTextButton(
                        text = stringResource(R.string.alarm_back_to_home),
                        onClick = onFinish,
                    )
                }

                AlarmRingingPhase.SNOOZED -> {
                    Icon(
                        imageVector = Icons.Outlined.Snooze,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(48.dp),
                    )
                    val snoozeUntil = state.instance?.snoozeUntilEpochMs
                        ?.let(AlarmNotificationHelper::formatEpochClock)
                        ?: "--:--"
                    Text(
                        text = stringResource(R.string.alarm_snoozed_until, snoozeUntil),
                        style = MaterialTheme.typography.headlineSmall,
                        color = UpliftTheme.colors.textPrimary,
                        textAlign = TextAlign.Center,
                    )
                    UpliftPrimaryButton(
                        text = stringResource(R.string.alarm_done),
                        onClick = onFinish,
                    )
                }

                AlarmRingingPhase.CONFIRMED -> {
                    Icon(
                        imageVector = Icons.Outlined.CheckCircle,
                        contentDescription = null,
                        tint = UpliftTheme.colors.success,
                        modifier = Modifier.size(56.dp),
                    )
                    Text(
                        text = stringResource(R.string.alarm_confirmed_title),
                        style = MaterialTheme.typography.headlineLarge,
                        color = UpliftTheme.colors.textPrimary,
                        textAlign = TextAlign.Center,
                    )
                    state.instance?.confirmedAtEpochMs?.let { confirmedAt ->
                        Text(
                            text = stringResource(
                                R.string.alarm_confirmed_subtitle,
                                AlarmNotificationHelper.formatEpochClock(confirmedAt),
                            ),
                            style = MaterialTheme.typography.bodyLarge,
                            color = UpliftTheme.colors.textSecondary,
                            textAlign = TextAlign.Center,
                        )
                    }
                    if (state.followUpCancelledOnConfirm) {
                        UpliftStatusChip(
                            label = stringResource(R.string.alarm_confirmed_followup_cancelled),
                            tone = UpliftStatusTone.Success,
                        )
                    }
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
                    UpliftPrimaryButton(
                        text = stringResource(R.string.alarm_done),
                        onClick = onFinish,
                    )
                }
            }
        }
    }
}

@Composable
private fun ErrorRow(message: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2),
    ) {
        Icon(
            imageVector = Icons.Outlined.ErrorOutline,
            contentDescription = null,
            tint = UpliftTheme.colors.error,
        )
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = UpliftTheme.colors.error,
        )
    }
}
