package com.uplift.app.platform.alarm

import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.data.local.db.dao.LocalAlarmDao
import com.uplift.app.data.local.db.entity.AlarmInstanceEntity
import com.uplift.app.data.local.db.entity.LocalAlarmEntity
import com.uplift.app.domain.model.AlarmCapabilityStatus
import com.uplift.app.domain.model.AlarmDeliveryMode
import com.uplift.app.domain.model.AlarmInstanceKind
import com.uplift.app.domain.model.AlarmInstanceState
import com.uplift.app.domain.model.AlarmResolutionReason
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class AlarmTriggerCoordinatorTest {

    private val config = AppConfig()
    private val now = Instant.parse("2026-12-23T07:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    private fun testAlarm(
        followUpEnabled: Boolean = true,
        snoozeEnabled: Boolean = true,
        maxSnoozeCount: Int = 3,
    ) = LocalAlarmEntity.fromDomain(
        LocalAlarm(
            id = "alarm-1",
            ownerUserId = "user-1",
            alarmRequestCode = 5,
            hour = 7,
            minute = 0,
            scheduledDateIso = "2026-12-23",
            repeatDaysMask = 0,
            timezoneId = "UTC",
            nextTriggerAtEpochMs = now.toEpochMilli(),
            enabled = true,
            snoozeEnabled = snoozeEnabled,
            snoozeDurationMinutes = 10,
            maxSnoozeCount = maxSnoozeCount,
            followUpEnabled = followUpEnabled,
            followUpDelayMinutes = 10,
            schedulingPrecision = SchedulingPrecision.EXACT,
            createdAtEpochMs = now.toEpochMilli() - 60_000L,
            updatedAtEpochMs = now.toEpochMilli() - 60_000L,
        ),
    )

    private fun createBarrier(userId: String = "user-1"): AccountTransitionBarrier {
        val store = object : BarrierStateStore {
            override var isCleanupInProgress: Boolean = false
            override var lastActiveUserId: String? = userId
            override var failedStageName: String? = null
            override fun commitState(
                cleanupInProgress: Boolean,
                lastActiveUserId: String?,
                failedStageName: String?,
            ): Boolean = true
        }
        return AccountTransitionBarrier(
            stateStore = store,
            stageRunners = com.uplift.app.core.security.AccountCleanupStage.entries.associateWith { {} },
        )
    }

    @Test
    fun whenFgsStartBlocked_postsAudibleFallbackNotification_andSchedulesPersistedTimeout() = runTest {
        val dao = mockk<LocalAlarmDao>(relaxed = true)
        val scheduler = mockk<AlarmScheduler>(relaxed = true)
        val presenter = mockk<AlarmRingingPresenter>(relaxed = true)
        val permissions = mockk<AlarmPermissionChecker>()

        coEvery { dao.getAlarm("alarm-1") } returns testAlarm()
        coEvery { dao.getAllRingingInstances() } returns emptyList()
        every { presenter.tryStartForegroundService(any()) } returns false
        every { permissions.areNotificationsEnabled() } returns true
        every { permissions.isChannelEnabled(AlarmNotificationHelper.CHANNEL_FALLBACK_AUDIBLE) } returns true

        val savedInstances = mutableListOf<AlarmInstanceEntity>()
        coEvery { dao.upsertInstance(capture(savedInstances)) } returns Unit

        val coordinator = AlarmTriggerCoordinator(
            dao = dao,
            scheduler = scheduler,
            presenter = presenter,
            permissionChecker = permissions,
            accountTransitionBarrier = createBarrier(),
            clock = clock,
            appConfig = config,
        )

        val mode = coordinator.handleAlarmTriggered("alarm-1", AlarmInstanceKind.PRIMARY)

        assertEquals(AlarmDeliveryMode.FALLBACK_AUDIBLE_NOTIFICATION, mode)
        verify(exactly = 1) { presenter.postAudibleFallbackNotification(any()) }
        verify(exactly = 1) {
            scheduler.scheduleRingTimeout(
                alarmId = "alarm-1",
                instanceId = any(),
                alarmRequestCode = 5,
                autoSilenceAtEpochMs = now.toEpochMilli() + 15 * 60_000L,
            )
        }
        assertEquals(AlarmDeliveryMode.FALLBACK_AUDIBLE_NOTIFICATION.name, savedInstances.last().deliveryMode)
    }

    @Test
    fun handleRingTimeout_closesConfirmationWindow_cancelsNotifications_andArmsFollowUp() = runTest {
        val dao = mockk<LocalAlarmDao>(relaxed = true)
        val scheduler = mockk<AlarmScheduler>(relaxed = true)
        val presenter = mockk<AlarmRingingPresenter>(relaxed = true)
        val permissions = mockk<AlarmPermissionChecker>(relaxed = true)

        val triggeredAt = now.toEpochMilli() - 15 * 60_000L
        val ringing = AlarmInstanceEntity(
            id = "inst-timeout",
            alarmId = "alarm-1",
            ownerUserId = "user-1",
            instanceKind = AlarmInstanceKind.PRIMARY.name,
            scheduledForEpochMs = triggeredAt,
            state = AlarmInstanceState.RINGING.name,
            deliveryMode = AlarmDeliveryMode.FALLBACK_AUDIBLE_NOTIFICATION.name,
            resolutionReason = null,
            snoozeCount = 0,
            snoozeUntilEpochMs = null,
            followUpAtEpochMs = null,
            triggeredAtEpochMs = triggeredAt,
            autoSilenceAtEpochMs = now.toEpochMilli(),
            stoppedAtEpochMs = null,
            confirmedAtEpochMs = null,
            confirmationDeadlineEpochMs = null,
            createdAtEpochMs = triggeredAt,
        )
        coEvery { dao.getAlarm("alarm-1") } returns testAlarm(followUpEnabled = true)
        coEvery { dao.getInstance("inst-timeout") } returns ringing
        val savedSlot = slot<AlarmInstanceEntity>()
        coEvery { dao.upsertInstance(capture(savedSlot)) } returns Unit

        val coordinator = AlarmTriggerCoordinator(
            dao = dao,
            scheduler = scheduler,
            presenter = presenter,
            permissionChecker = permissions,
            accountTransitionBarrier = createBarrier(),
            clock = clock,
            appConfig = config,
        )

        val result = coordinator.handleRingTimeout("alarm-1", "inst-timeout")

        assertEquals(AlarmInstanceState.UNCONFIRMED, result?.state)
        assertEquals(AlarmResolutionReason.AUTO_SILENCED, result?.resolutionReason)
        assertNull(result?.confirmationDeadlineEpochMs)
        assertEquals(AlarmInstanceState.UNCONFIRMED.name, savedSlot.captured.state)
        verify(exactly = 1) { presenter.stopForegroundService() }
        verify(exactly = 1) { presenter.cancelRingingAndFallbackNotifications() }
        verify(exactly = 1) { presenter.postAutoSilencedNotification(any()) }
        verify(exactly = 1) {
            scheduler.scheduleAlarmTrigger(
                alarmId = "alarm-1",
                alarmRequestCode = 5,
                kind = AlarmInstanceKind.FOLLOW_UP,
                triggerAtEpochMs = now.toEpochMilli() + 10 * 60_000L,
                allowApproximateFallback = true,
                snoozeCount = 0,
            )
        }
    }

    @Test
    fun promoteFallbackToForegroundAudio_startsFgsAndCancelsFallbackNotification() = runTest {
        val dao = mockk<LocalAlarmDao>(relaxed = true)
        val scheduler = mockk<AlarmScheduler>(relaxed = true)
        val presenter = mockk<AlarmRingingPresenter>(relaxed = true)
        val permissions = mockk<AlarmPermissionChecker>(relaxed = true)

        val ringing = AlarmInstanceEntity(
            id = "inst-fb",
            alarmId = "alarm-1",
            ownerUserId = "user-1",
            instanceKind = AlarmInstanceKind.PRIMARY.name,
            scheduledForEpochMs = now.toEpochMilli(),
            state = AlarmInstanceState.RINGING.name,
            deliveryMode = AlarmDeliveryMode.FALLBACK_AUDIBLE_NOTIFICATION.name,
            resolutionReason = null,
            snoozeCount = 0,
            snoozeUntilEpochMs = null,
            followUpAtEpochMs = null,
            triggeredAtEpochMs = now.toEpochMilli(),
            autoSilenceAtEpochMs = now.toEpochMilli() + 15 * 60_000L,
            stoppedAtEpochMs = null,
            confirmedAtEpochMs = null,
            confirmationDeadlineEpochMs = null,
            createdAtEpochMs = now.toEpochMilli(),
        )
        coEvery { dao.getAlarm("alarm-1") } returns testAlarm()
        coEvery { dao.getInstance("inst-fb") } returns ringing
        every { presenter.tryStartForegroundService(any()) } returns true

        val coordinator = AlarmTriggerCoordinator(
            dao = dao,
            scheduler = scheduler,
            presenter = presenter,
            permissionChecker = permissions,
            accountTransitionBarrier = createBarrier(),
            clock = clock,
            appConfig = config,
        )

        assertTrue(coordinator.promoteFallbackToForegroundAudio("inst-fb"))
        verify(exactly = 1) { presenter.cancelRingingAndFallbackNotifications() }
    }

    @Test
    fun handleSnooze_rejectsFourthSnooze_andDoesNotScheduleFollowUp() = runTest {
        val dao = mockk<LocalAlarmDao>(relaxed = true)
        val scheduler = mockk<AlarmScheduler>(relaxed = true)
        val presenter = mockk<AlarmRingingPresenter>(relaxed = true)
        val permissions = mockk<AlarmPermissionChecker>(relaxed = true)

        val exhausted = AlarmInstanceEntity(
            id = "inst-s3",
            alarmId = "alarm-1",
            ownerUserId = "user-1",
            instanceKind = AlarmInstanceKind.SNOOZE.name,
            scheduledForEpochMs = now.toEpochMilli(),
            state = AlarmInstanceState.RINGING.name,
            deliveryMode = AlarmDeliveryMode.FOREGROUND_SERVICE.name,
            resolutionReason = null,
            snoozeCount = 3,
            snoozeUntilEpochMs = null,
            followUpAtEpochMs = null,
            triggeredAtEpochMs = now.toEpochMilli(),
            autoSilenceAtEpochMs = now.toEpochMilli() + 15 * 60_000L,
            stoppedAtEpochMs = null,
            confirmedAtEpochMs = null,
            confirmationDeadlineEpochMs = null,
            createdAtEpochMs = now.toEpochMilli(),
        )
        coEvery { dao.getAlarm("alarm-1") } returns testAlarm(maxSnoozeCount = 3, followUpEnabled = true)
        coEvery { dao.getInstance("inst-s3") } returns exhausted

        val coordinator = AlarmTriggerCoordinator(
            dao = dao,
            scheduler = scheduler,
            presenter = presenter,
            permissionChecker = permissions,
            accountTransitionBarrier = createBarrier(),
            clock = clock,
            appConfig = config,
        )

        val result = coordinator.handleSnooze("alarm-1", "inst-s3")
        assertNull(result)
        verify(exactly = 0) {
            scheduler.scheduleAlarmTrigger(any(), any(), AlarmInstanceKind.FOLLOW_UP, any(), any(), any())
        }
    }
}
