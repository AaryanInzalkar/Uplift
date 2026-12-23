package com.uplift.app.features.circles

import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.Circle
import com.uplift.app.domain.model.CircleRole
import com.uplift.app.domain.repository.CircleRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CreateCircleViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun submit_validatesNameBeforeCallingBackend() = runTest {
        val repo = mockk<CircleRepository>(relaxed = true)
        val vm = CreateCircleViewModel(repo, AppConfig())

        vm.onNameChanged("A")
        vm.submit()
        advanceUntilIdle()

        assertNotNull(vm.uiState.value.nameError)
        coVerify(exactly = 0) { repo.createCircle(any(), any(), any()) }
    }

    @Test
    fun submit_reusesStableIdempotencyKeyAcrossRetry() = runTest {
        val capturedKeys = mutableListOf<String>()
        val repo = mockk<CircleRepository>()
        coEvery { repo.createCircle(any(), any(), capture(capturedKeys)) } returnsMany listOf(
            AppResult.Failure(AppError.NetworkUnavailable),
            AppResult.Success(
                Circle(
                    id = "c-new",
                    name = "Study Crew",
                    description = null,
                    imagePath = null,
                    ownerUserId = "u1",
                    myRole = CircleRole.OWNER,
                    memberCount = 1,
                    createdAt = "2026-12-23T00:00:00Z",
                    updatedAt = "2026-12-23T00:00:00Z",
                ),
            ),
        )

        val vm = CreateCircleViewModel(repo, AppConfig())
        vm.onNameChanged("Study Crew")
        vm.submit()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.generalError != null)

        vm.submit()
        advanceUntilIdle()
        assertEquals("c-new", vm.uiState.value.createdCircleId)
        assertEquals(2, capturedKeys.size)
        assertEquals(capturedKeys[0], capturedKeys[1])
    }
}
