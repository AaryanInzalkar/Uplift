package com.uplift.app.features.alarms

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.domain.model.AlarmInstanceKind
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.domain.model.AlarmOccurrenceInstance
import com.uplift.app.domain.model.AlarmResolutionReason
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.MathChallenge
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AlarmRingingUiTest {

    @get:Rule
    val rule = createComposeRule()

    private fun alarm(snoozeEnabled: Boolean = true, maxSnoozeCount: Int = 3) = LocalAlarm(
        id = "a1",
        ownerUserId = "u1",
        alarmRequestCode = 1,
        label = "Wake up",
        hour = 7,
        minute = 0,
        snoozeEnabled = snoozeEnabled,
        snoozeDurationMinutes = 10,
        maxSnoozeCount = maxSnoozeCount,
        followUpEnabled = true,
        followUpDelayMinutes = 10,
        createdAtEpochMs = 0L,
        updatedAtEpochMs = 0L,
    )

    private fun instance(
        state: AlarmInstanceState = AlarmInstanceState.RINGING,
        snoozeCount: Int = 0,
        resolutionReason: AlarmResolutionReason? = null,
        deadline: Long? = null,
        followUpAt: Long? = null,
    ) = AlarmOccurrenceInstance(
        id = "i1",
        alarmId = "a1",
        ownerUserId = "u1",
        instanceKind = AlarmInstanceKind.PRIMARY,
        scheduledForEpochMs = 0L,
        state = state,
        resolutionReason = resolutionReason,
        snoozeCount = snoozeCount,
        confirmationDeadlineEpochMs = deadline,
        followUpAtEpochMs = followUpAt,
        createdAtEpochMs = 0L,
    )

    @Test
    fun ringingScreen_showsSnoozeWhenAvailable_andDisablesWhenExhausted() {
        rule.setContent {
            UpliftTheme {
                AlarmRingingContent(
                    state = AlarmRingingUiState(
                        phase = AlarmRingingPhase.RINGING,
                        alarm = alarm(maxSnoozeCount = 3),
                        instance = instance(snoozeCount = 3),
                    ),
                    onConfirmWakeUp = {},
                    onStopAlarm = {},
                    onSnoozeAlarm = {},
                    onAnswerChanged = {},
                    onSubmitAnswer = {},
                    onNewQuestion = {},
                    onBackFromChallenge = {},
                    onViewAlarm = {},
                    onFinish = {},
                )
            }
        }
        rule.onNodeWithText("Confirm wake-up").assertIsDisplayed()
        rule.onNodeWithText("Stop alarm").assertIsDisplayed()
        rule.onNodeWithText("Snooze limit reached (3 of 3 used).").assertIsDisplayed()
        rule.onNodeWithText("Snooze (10 min)").assertDoesNotExist()
    }

    @Test
    fun mathsChallengeScreen_keepsStopAlarmImmediatelyAccessible() {
        var stopped = false
        rule.setContent {
            UpliftTheme {
                AlarmRingingContent(
                    state = AlarmRingingUiState(
                        phase = AlarmRingingPhase.CHALLENGE,
                        alarm = alarm(),
                        instance = instance(state = AlarmInstanceState.RINGING),
                        challenge = MathChallenge("12 + 8 = ?", 20),
                        isVolumeDucked = true,
                    ),
                    onConfirmWakeUp = {},
                    onStopAlarm = { stopped = true },
                    onSnoozeAlarm = {},
                    onAnswerChanged = {},
                    onSubmitAnswer = {},
                    onNewQuestion = {},
                    onBackFromChallenge = {},
                    onViewAlarm = {},
                    onFinish = {},
                )
            }
        }
        rule.onNodeWithText("12 + 8 = ?").assertIsDisplayed()
        rule.onNodeWithText("Stop alarm").assertIsDisplayed().performClick()
        assertTrue(stopped)
    }

    @Test
    fun unconfirmedAfterManualStop_showsConfirmWindow_andAutoSilencedHidesIt() {
        rule.setContent {
            UpliftTheme {
                AlarmRingingContent(
                    state = AlarmRingingUiState(
                        phase = AlarmRingingPhase.UNCONFIRMED,
                        alarm = alarm(),
                        instance = instance(
                            state = AlarmInstanceState.UNCONFIRMED,
                            resolutionReason = AlarmResolutionReason.AUTO_SILENCED,
                            deadline = null,
                        ),
                        remainingWindowSeconds = null,
                    ),
                    onConfirmWakeUp = {},
                    onStopAlarm = {},
                    onSnoozeAlarm = {},
                    onAnswerChanged = {},
                    onSubmitAnswer = {},
                    onNewQuestion = {},
                    onBackFromChallenge = {},
                    onViewAlarm = {},
                    onFinish = {},
                )
            }
        }
        rule.onNodeWithText("Alarm stopped.").assertIsDisplayed()
        rule.onNodeWithText("I'm awake now").assertDoesNotExist()
    }
}
