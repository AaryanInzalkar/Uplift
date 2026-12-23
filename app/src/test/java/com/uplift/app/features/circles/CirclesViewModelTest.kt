package com.uplift.app.features.circles

import com.uplift.app.core.network.CircleRealtimeManager
import com.uplift.app.core.network.NetworkMonitor
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.Circle
import com.uplift.app.domain.model.CircleRole
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.CircleRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CirclesViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    private fun sampleCircle(id: String, name: String, role: CircleRole = CircleRole.MEMBER) = Circle(
        id = id,
        name = name,
        description = "Focus group",
        imagePath = null,
        ownerUserId = "owner-1",
        myRole = role,
        memberCount = 3,
        createdAt = "2026-12-23T00:00:00Z",
        updatedAt = "2026-12-23T00:00:00Z",
    )

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun realtimeInvalidation_triggersAuthoritativeRefresh() = runTest {
        val circlesFlow = MutableStateFlow(listOf(sampleCircle("c1", "Study Squad")))
        val invalidations = MutableSharedFlow<Unit>()
        val repo = mockk<CircleRepository>()
        val auth = mockk<AuthRepository>()
        val rt = mockk<CircleRealtimeManager>()
        val net = mockk<NetworkMonitor>()

        every { repo.observeCircles() } returns circlesFlow
        coEvery { repo.refreshCircles() } returns AppResult.Success(circlesFlow.value)
        every { auth.currentUserIdOrNull() } returns "u1"
        every { rt.observeCirclesListInvalidations("u1") } returns invalidations
        every { net.onlineFlow } returns MutableStateFlow(true)

        val vm = CirclesViewModel(repo, auth, rt, net)
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.circles.size)

        vm.startRealtime()
        advanceUntilIdle()
        invalidations.emit(Unit)
        advanceUntilIdle()

        coVerify(atLeast = 2) { repo.refreshCircles() }
        vm.stopRealtime()
    }

    @Test
    fun searchFilter_filtersUserCirclesOnly() = runTest {
        val circles = listOf(sampleCircle("c1", "Study Squad"), sampleCircle("c2", "Morning Gym"))
        val repo = mockk<CircleRepository>()
        val net = mockk<NetworkMonitor>()
        every { repo.observeCircles() } returns MutableStateFlow(circles)
        coEvery { repo.refreshCircles() } returns AppResult.Success(circles)
        every { net.onlineFlow } returns MutableStateFlow(false)

        val vm = CirclesViewModel(repo, mockk(relaxed = true), mockk(relaxed = true), net)
        advanceUntilIdle()
        assertEquals(true, vm.uiState.value.isOffline)

        vm.onSearchQueryChanged("gym")
        assertEquals(1, vm.uiState.value.filteredCircles.size)
        assertEquals("Morning Gym", vm.uiState.value.filteredCircles.first().name)
    }

    @Test
    fun confirmLeave_handlesOwnerTransferRequiredSafely() = runTest {
        val owned = sampleCircle("c1", "Owned Circle", CircleRole.OWNER)
        val repo = mockk<CircleRepository>()
        every { repo.observeCircles() } returns MutableStateFlow(listOf(owned))
        coEvery { repo.refreshCircles() } returns AppResult.Success(listOf(owned))
        coEvery { repo.leaveCircle("c1") } returns AppResult.Failure(AppError.OwnerTransferRequired)

        val net = mockk<NetworkMonitor>()
        every { net.onlineFlow } returns MutableStateFlow(true)

        val vm = CirclesViewModel(repo, mockk(relaxed = true), mockk(relaxed = true), net)
        advanceUntilIdle()

        vm.requestLeaveCircle(owned)
        vm.confirmLeaveCircle()
        advanceUntilIdle()

        assertNull(vm.uiState.value.leaveTarget)
        assertNotNull(vm.uiState.value.noticeMessage)
    }
}
