package com.uplift.app.features.alarms

import com.uplift.app.domain.model.AlarmCapabilityStatus
import com.uplift.app.domain.model.LocalAlarm
import com.uplift.app.domain.model.SchedulingPrecision
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.LocalAlarmRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AlarmListViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun splitsUpcomingAndPast_andShowsRevokedBannerWhenExactAlarmIsOff() = runTest {
        val activeAlarm = LocalAlarm(
            id = "a1",
            ownerUserId = "u1",
            alarmRequestCode = 1,
            hour = 7,
            minute = 0,
            enabled = true,
            schedulingPrecision = SchedulingPrecision.EXACT,
            createdAtEpochMs = 0L,
            updatedAtEpochMs = 0L,
        )
        val disabledAlarm = activeAlarm.copy(
            id = "a2",
            alarmRequestCode = 2,
            enabled = false,
            schedulingPrecision = SchedulingPrecision.UNSCHEDULED,
        )

        val repo = mockk<LocalAlarmRepository>()
        val auth = mockk<AuthRepository>()
        every { auth.currentUserIdOrNull() } returns "u1"
        every { repo.observeAlarms("u1") } returns flowOf(listOf(activeAlarm, disabledAlarm))
        every { repo.currentCapabilityStatus() } returns AlarmCapabilityStatus(
            canScheduleExactAlarms = false,
            areNotificationsEnabled = true,
            isRingingChannelEnabled = true,
            isFallbackChannelEnabled = true,
            canUseFullScreenIntent = true,
            isIgnoringBatteryOptimizations = false,
        )
        coEvery { repo.reconcileAlarms() } returns Unit

        val vm = AlarmListViewModel(repo, auth)
        val job = launch { vm.uiState.collect() }
        vm.refreshCapabilitiesAndReconcile()
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(1, state.upcomingAlarms.size)
        assertEquals(1, state.pastAlarms.size)
        assertTrue(state.showExactRevokedBanner)
        job.cancel()
    }
}
