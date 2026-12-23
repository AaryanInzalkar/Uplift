package com.uplift.app.features.alarms

import androidx.lifecycle.SavedStateHandle
import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AlarmCapabilityStatus
import com.uplift.app.domain.model.AlarmPreferences
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.domain.repository.LocalAlarmRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class AlarmEditorViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val clock = Clock.fixed(Instant.parse("2026-12-23T06:00:00Z"), ZoneOffset.UTC)
    private val config = AppConfig()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun saveWithoutExactAlarmPermission_showsDialog_andApproximateFallbackSaves() = runTest {
        val repo = mockk<LocalAlarmRepository>()
        every { repo.observePreferences() } returns flowOf(AlarmPreferences())
        every { repo.currentCapabilityStatus() } returns AlarmCapabilityStatus(
            canScheduleExactAlarms = false,
            areNotificationsEnabled = true,
            isRingingChannelEnabled = true,
            isFallbackChannelEnabled = true,
            canUseFullScreenIntent = true,
            isIgnoringBatteryOptimizations = false,
        )
        val savedAlarm = LocalAlarm(
            id = "al-approx",
            ownerUserId = "u1",
            alarmRequestCode = 1,
            hour = 7,
            minute = 0,
            schedulingPrecision = SchedulingPrecision.INEXACT_FALLBACK,
            createdAtEpochMs = 0L,
            updatedAtEpochMs = 0L,
        )
        coEvery { repo.saveAlarm(any()) } returns AppResult.Success(savedAlarm)

        val vm = AlarmEditorViewModel(
            savedStateHandle = SavedStateHandle(mapOf("alarmId" to null)),
            repository = repo,
            clock = clock,
            appConfig = config,
        )
        advanceUntilIdle()

        vm.onSaveClicked(allowApproximateFallback = false)
        assertTrue(vm.uiState.value.showExactAlarmDialog)

        vm.onSaveClicked(allowApproximateFallback = true)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.showExactAlarmDialog)
        assertEquals("al-approx", vm.uiState.value.savedResultAlarmId)
        assertTrue(vm.uiState.value.savedWithApproximateTiming)
    }

    @Test
    fun requestBack_whenDirty_promptsDiscardDialog() = runTest {
        val repo = mockk<LocalAlarmRepository>()
        every { repo.observePreferences() } returns flowOf(AlarmPreferences())
        val vm = AlarmEditorViewModel(
            savedStateHandle = SavedStateHandle(mapOf("alarmId" to null)),
            repository = repo,
            clock = clock,
            appConfig = config,
        )
        advanceUntilIdle()

        var backedOut = false
        vm.onLabelChanged("Study")
        vm.requestBack { backedOut = true }
        assertFalse(backedOut)
        assertTrue(vm.uiState.value.showDiscardConfirm)
    }
}
