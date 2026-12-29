package com.uplift.app.data.repository

import com.uplift.app.core.config.AppConfig
import com.uplift.app.data.local.db.dao.LocalAlarmDao
import com.uplift.app.data.local.db.entity.LocalAlarmEntity
import com.uplift.app.data.local.preferences.AlarmPreferencesStore
import com.uplift.app.domain.model.AlarmStatus
import com.uplift.app.domain.model.AlarmType
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SaveLocalAlarmDraft
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.platform.alarm.AlarmPermissionChecker
import com.uplift.app.platform.alarm.AlarmScheduler
import com.uplift.app.platform.alarm.AlarmTriggerCoordinator
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class LocalAlarmRepositoryRemoteGuardTest {

    private val userId = "11111111-1111-4111-8111-111111111111"
    private val now = Instant.parse("2026-12-26T06:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    private fun entity(id: String, type: AlarmType, reqCode: Int = 1) = LocalAlarmEntity.fromDomain(
        LocalAlarm(
            id = id,
            ownerUserId = userId,
            alarmRequestCode = reqCode,
            alarmType = type,
            hour = 7,
            minute = 0,
            scheduledDateIso = "2026-12-26",
            timezoneId = "UTC",
            nextTriggerAtEpochMs = now.plusSeconds(3600).toEpochMilli(),
            enabled = true,
            schedulingPrecision = SchedulingPrecision.EXACT,
            status = AlarmStatus.SCHEDULED,
            createdAtEpochMs = now.toEpochMilli(),
            updatedAtEpochMs = now.toEpochMilli(),
        ),
    )

    @Test
    fun personalCrudMethods_rejectRemoteAlarmsWithoutMutatingDbOrScheduler() = runTest {
        val dao = mockk<LocalAlarmDao>(relaxed = true)
        val auth = mockk<AuthRepository> { every { currentUserIdOrNull() } returns userId }
        val scheduler = mockk<AlarmScheduler>(relaxed = true)
        val permissions = mockk<AlarmPermissionChecker>(relaxed = true) { every { canScheduleExactAlarms() } returns true }
        val prefs = mockk<AlarmPreferencesStore>(relaxed = true)
        val coordinator = mockk<AlarmTriggerCoordinator>(relaxed = true)
        val repo = LocalAlarmRepositoryImpl(dao, auth, scheduler, permissions, prefs, coordinator, clock, AppConfig())

        coEvery { dao.getAlarm("remote-1") } returns entity("remote-1", AlarmType.REMOTE)

        val saveRes = repo.saveAlarm(SaveLocalAlarmDraft(id = "remote-1", hour = 8, minute = 0, scheduledDateIso = "2026-12-26"))
        assertEquals(AppResult.Failure(AppError.InvalidStateTransition), saveRes)

        val toggleRes = repo.setAlarmEnabled("remote-1", enabled = false)
        assertEquals(AppResult.Failure(AppError.InvalidStateTransition), toggleRes)

        val deleteRes = repo.deleteAlarm("remote-1")
        assertEquals(AppResult.Failure(AppError.InvalidStateTransition), deleteRes)

        coVerify(exactly = 0) { dao.upsertAlarm(any()) }
        coVerify(exactly = 0) { dao.deleteAlarmById(any()) }
        verify(exactly = 0) { scheduler.cancelAllForAlarm(any()) }
        verify(exactly = 0) { scheduler.cancelPrimary(any()) }
    }

    @Test
    fun personalCrudMethods_stillOperateNormallyOnPersonalAlarms() = runTest {
        val dao = mockk<LocalAlarmDao>(relaxed = true)
        val auth = mockk<AuthRepository> { every { currentUserIdOrNull() } returns userId }
        val scheduler = mockk<AlarmScheduler>(relaxed = true) {
            every { scheduleAlarmTrigger(any(), any(), any(), any(), any(), any()) } returns SchedulingPrecision.EXACT
        }
        val permissions = mockk<AlarmPermissionChecker>(relaxed = true) { every { canScheduleExactAlarms() } returns true }
        val prefs = mockk<AlarmPreferencesStore>(relaxed = true)
        val coordinator = mockk<AlarmTriggerCoordinator>(relaxed = true)
        val repo = LocalAlarmRepositoryImpl(dao, auth, scheduler, permissions, prefs, coordinator, clock, AppConfig())

        coEvery { dao.getAlarm("personal-1") } returns entity("personal-1", AlarmType.PERSONAL, reqCode = 3)

        val toggleOff = repo.setAlarmEnabled("personal-1", enabled = false)
        assertTrue(toggleOff is AppResult.Success)
        verify(exactly = 1) { scheduler.cancelAllForAlarm(3) }

        val deleted = repo.deleteAlarm("personal-1")
        assertTrue(deleted is AppResult.Success)
        coVerify(exactly = 1) { dao.deleteAlarmById("personal-1") }
    }
}
